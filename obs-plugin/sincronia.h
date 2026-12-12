// Sincronia entre as câmeras e o áudio de mesas ou interfaces. Com ela ligada, as câmeras
// escolhidas são mostradas com o mesmo atraso desde a captura, e cada entrada de áudio escolhida é
// atrasada para coincidir com elas. Tudo é comandado pelo painel; o atraso do áudio é feito por um
// filtro que o painel põe e tira das fontes. A calibração compara a entrada com o microfone de um
// celular.
#pragma once

#include <obs-module.h>
#include <util/platform.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "correlacao.h"

namespace avsync {

constexpr char FILTER_ID[] = "lancam_sync_filter";
constexpr char CAMERA_ID[] = "lancam_source";
constexpr int DEFAULT_HOLD_MS = 180;
constexpr int MIN_HOLD_MS = 80;
constexpr int MAX_HOLD_MS = 600;
constexpr int MAX_FINE_MS = 300;
constexpr int MAX_DELAY_MS = 900;
constexpr double LISTEN_SECONDS = 9;
constexpr uint64_t GIVE_UP_NS = 15000000000ULL;

inline std::atomic<bool> on{false};
inline std::atomic<int> hold{DEFAULT_HOLD_MS};
inline std::string statePath; // onde guardar "ligada" e o atraso; vazio não guarda

// Atraso com que as câmeras escolhidas devem ser mostradas; 0 com a sincronia desligada.
inline int holdMs()
{
	return on ? hold.load() : 0;
}

inline void load(const char *path)
{
	statePath = path;
	obs_data_t *saved = obs_data_create_from_json_file(path);
	if (!saved)
		return;
	on = obs_data_get_bool(saved, "ligada");
	if (obs_data_has_user_value(saved, "atraso_ms"))
		hold = std::clamp(int(obs_data_get_int(saved, "atraso_ms")), MIN_HOLD_MS, MAX_HOLD_MS);
	obs_data_release(saved);
}

inline void save()
{
	if (statePath.empty())
		return;
	obs_data_t *data = obs_data_create();
	obs_data_set_bool(data, "ligada", on);
	obs_data_set_int(data, "atraso_ms", hold);
	obs_data_save_json(data, statePath.c_str());
	obs_data_release(data);
}

struct Filter {
	obs_source_t *self = nullptr;
	std::atomic<int> fine{0};

	// Linha de atraso, um segundo por canal; só a thread de áudio mexe.
	std::vector<float> line[MAX_AUDIO_CHANNELS];
	size_t position = 0;

	std::mutex lock; // protege tudo abaixo
	bool listening = false;
	uint64_t since = 0;
	align::Track desk;
	align::Track phone;
	const void *phoneFrom = nullptr; // um celular só por calibração
	std::string message;
};

inline std::mutex filtersLock;
inline std::vector<Filter *> filters;

inline int totalDelayMs(const Filter *filter)
{
	return on ? std::clamp(hold + filter->fine, 0, MAX_DELAY_MS) : 0;
}

// Som do microfone de um celular; "time" é a hora de captura em segundos (relógio os_gettime_ns).
inline void phoneAudio(const void *camera, const uint8_t *pcm, size_t frames, uint32_t channels, double time)
{
	std::lock_guard<std::mutex> list(filtersLock);
	for (Filter *filter : filters) {
		std::lock_guard<std::mutex> guard(filter->lock);
		if (!filter->listening || (filter->phoneFrom && filter->phoneFrom != camera))
			continue;
		filter->phoneFrom = camera;
		std::vector<float> mono(frames);
		for (size_t i = 0; i < frames; i++) {
			int sum = 0;
			for (uint32_t c = 0; c < channels; c++) {
				const uint8_t *p = pcm + (i * channels + c) * 2;
				sum += int16_t(uint16_t(p[0] | (p[1] << 8)));
			}
			mono[i] = float(sum) / float(32768 * channels);
		}
		filter->phone.add(mono.data(), frames, 48000, time);
	}
}

inline void say(Filter *filter, const std::string &text)
{
	{
		std::lock_guard<std::mutex> guard(filter->lock);
		filter->message = text;
	}
	blog(LOG_INFO, "[LanCam] sincronia: %s", text.c_str());
}

inline void startCalibration(Filter *filter)
{
	std::lock_guard<std::mutex> guard(filter->lock);
	filter->desk.clear();
	filter->phone.clear();
	filter->phoneFrom = nullptr;
	filter->since = os_gettime_ns();
	filter->listening = true;
	filter->message = "Ouvindo… fale ou bata palmas por uns 10 segundos.";
}

inline void setFine(Filter *filter, int fine)
{
	obs_data_t *settings = obs_source_get_settings(filter->self);
	obs_data_set_int(settings, "fine", std::clamp(fine, -MAX_FINE_MS, MAX_FINE_MS));
	obs_source_update(filter->self, settings);
	obs_data_release(settings);
	filter->fine = std::clamp(fine, -MAX_FINE_MS, MAX_FINE_MS);
}

// Roda na thread da interface, depois de ouvir.
inline void conclude(void *param)
{
	auto *weak = static_cast<obs_weak_source_t *>(param);
	obs_source_t *source = obs_weak_source_get_source(weak);
	obs_weak_source_release(weak);
	if (!source)
		return;
	auto *filter = static_cast<Filter *>(obs_obj_get_data(source));
	if (filter) {
		align::Track desk, phone;
		{
			std::lock_guard<std::mutex> guard(filter->lock);
			desk = std::move(filter->desk);
			phone = std::move(filter->phone);
			filter->desk.clear();
			filter->phone.clear();
		}
		char text[320];
		if (phone.seconds() < 3) {
			say(filter, "Não calibrou: nenhum áudio do celular. Nos controles da câmera, ligue o áudio e "
				    "deixe a transmissão no ar.");
		} else {
			align::Result result = align::measure(phone, desk);
			if (result.outcome == align::Outcome::Silent) {
				say(filter, "Não calibrou: silêncio nesta entrada ou no celular.");
			} else if (result.outcome == align::Outcome::TooShort) {
				say(filter, "Não calibrou: o áudio chegou incompleto. Tente de novo.");
			} else if (result.outcome == align::Outcome::Unclear) {
				say(filter, "Não calibrou: a entrada e o celular não parecem ouvir o mesmo som. Fale ou "
					    "bata palmas perto dos dois e tente de novo.");
			} else {
				obs_source_t *parent = obs_filter_get_parent(source);
				double offset = parent ? double(obs_source_get_sync_offset(parent)) / 1e6 : 0;
				double frame = double(obs_get_frame_interval_ns()) / 1e6;
				int fine = int(std::lround(frame - result.lagMs - offset));
				setFine(filter, fine);
				if (hold + fine < 0)
					snprintf(text, sizeof(text),
						 "Esta entrada chega %.0f ms depois do som: aumente o atraso das câmeras "
						 "para pelo menos %d ms.",
						 result.lagMs, -fine + 20);
				else
					snprintf(text, sizeof(text), "Calibrado: o som chega aqui %.0f ms depois de captado.",
						 result.lagMs);
				say(filter, text);
			}
		}
	}
	obs_source_release(source);
}

inline obs_audio_data *process(void *data, obs_audio_data *audio)
{
	auto *filter = static_cast<Filter *>(data);
	const double rate = double(audio_output_get_sample_rate(obs_get_audio()));
	const size_t channels = audio_output_get_channels(obs_get_audio());
	if (rate <= 0 || audio->frames == 0)
		return audio;

	{
		std::lock_guard<std::mutex> guard(filter->lock);
		if (filter->listening) {
			std::vector<float> mono(audio->frames, 0);
			int used = 0;
			for (size_t c = 0; c < channels; c++) {
				const float *in = reinterpret_cast<const float *>(audio->data[c]);
				if (!in)
					continue;
				used++;
				for (uint32_t i = 0; i < audio->frames; i++)
					mono[i] += in[i];
			}
			if (used > 1)
				for (float &sample : mono)
					sample /= float(used);
			uint64_t now = os_gettime_ns();
			double time = double(audio->timestamp) / 1e9;
			// Fonte que não usa o relógio do PC: vale a hora de chegada.
			if (std::fabs(time - double(now) / 1e9) > 1)
				time = double(now) / 1e9 - double(audio->frames) / rate;
			filter->desk.add(mono.data(), mono.size(), rate, time);
			bool enough = filter->desk.seconds() >= LISTEN_SECONDS && filter->phone.seconds() >= LISTEN_SECONDS;
			if (enough || now - filter->since > GIVE_UP_NS) {
				filter->listening = false;
				obs_queue_task(OBS_TASK_UI, conclude, obs_source_get_weak_source(filter->self), false);
			}
		}
	}

	const size_t size = size_t(rate);
	const size_t delay = std::min(size_t(double(totalDelayMs(filter)) / 1000 * rate), size - 1);
	for (size_t c = 0; c < channels; c++) {
		float *samples = reinterpret_cast<float *>(audio->data[c]);
		if (!samples)
			continue;
		std::vector<float> &line = filter->line[c];
		if (line.size() != size)
			line.assign(size, 0);
		size_t at = filter->position;
		for (uint32_t i = 0; i < audio->frames; i++) {
			line[at] = samples[i];
			samples[i] = line[(at + size - delay) % size];
			at = (at + 1) % size;
		}
	}
	filter->position = (filter->position + audio->frames) % size;
	return audio;
}

// O filtro de sincronia de uma fonte, com uma referência; nulo se ela não tiver.
inline obs_source_t *filterOf(obs_source_t *source)
{
	obs_source_t *found = nullptr;
	obs_source_enum_filters(
		source,
		[](obs_source_t *, obs_source_t *child, void *param) {
			auto **out = static_cast<obs_source_t **>(param);
			if (!*out && strcmp(obs_source_get_unversioned_id(child), FILTER_ID) == 0)
				*out = obs_source_get_ref(child);
		},
		&found);
	return found;
}

// As fontes de áudio que podem ser sincronizadas, cada uma com uma referência.
inline std::vector<obs_source_t *> audioSources()
{
	std::vector<obs_source_t *> sources;
	obs_enum_sources(
		[](void *param, obs_source_t *source) {
			if ((obs_source_get_output_flags(source) & OBS_SOURCE_AUDIO) &&
			    strcmp(obs_source_get_unversioned_id(source), CAMERA_ID) != 0) {
				obs_source_t *ref = obs_source_get_ref(source);
				if (ref)
					static_cast<std::vector<obs_source_t *> *>(param)->push_back(ref);
			}
			return true;
		},
		&sources);
	return sources;
}

// Lista das entradas de áudio, para o painel.
inline obs_data_array_t *inputsData()
{
	obs_data_array_t *list = obs_data_array_create();
	for (obs_source_t *source : audioSources()) {
		obs_data_t *item = obs_data_create();
		obs_data_set_string(item, "nome", obs_source_get_name(source));
		obs_source_t *own = filterOf(source);
		auto *filter = own ? static_cast<Filter *>(obs_obj_get_data(own)) : nullptr;
		bool included = filter && obs_source_enabled(own);
		obs_data_set_bool(item, "incluida", included);
		if (included) {
			bool listening;
			std::string message;
			{
				std::lock_guard<std::mutex> guard(filter->lock);
				// Sem áudio chegando, o filtro nunca é chamado para encerrar a escuta.
				if (filter->listening && os_gettime_ns() - filter->since > GIVE_UP_NS + 3000000000ULL) {
					filter->listening = false;
					filter->message = "Não calibrou: não está chegando áudio desta entrada.";
				}
				listening = filter->listening;
				message = filter->message;
			}
			obs_data_set_int(item, "ajuste_ms", filter->fine);
			obs_data_set_int(item, "atraso_ms", totalDelayMs(filter));
			obs_data_set_bool(item, "calibrando", listening);
			obs_data_set_string(item, "mensagem", message.c_str());
		}
		obs_data_array_push_back(list, item);
		obs_data_release(item);
		obs_source_release(own);
		obs_source_release(source);
	}
	return list;
}

struct InputChange {
	std::string name;
	std::string action;
	int value;
};

// Roda na thread da interface.
inline void changeInput(void *param)
{
	auto *change = static_cast<InputChange *>(param);
	obs_source_t *source = obs_get_source_by_name(change->name.c_str());
	if (source) {
		obs_source_t *own = filterOf(source);
		if (change->action == "entrada" && change->value) {
			if (!own) {
				own = obs_source_create(FILTER_ID, "LanCam: sincronia", nullptr, nullptr);
				if (own)
					obs_source_filter_add(source, own);
			}
			if (own)
				obs_source_set_enabled(own, true);
		} else if (change->action == "entrada") {
			if (own)
				obs_source_filter_remove(source, own);
		} else if (own) {
			auto *filter = static_cast<Filter *>(obs_obj_get_data(own));
			if (filter && change->action == "ajuste")
				setFine(filter, change->value);
			else if (filter && change->action == "calibrar")
				startCalibration(filter);
		}
		obs_source_release(own);
		obs_source_release(source);
	}
	delete change;
}

// Pedido do painel; falso se não for um dos conhecidos.
inline bool command(obs_data_t *request)
{
	std::string action = obs_data_get_string(request, "acao");
	if (action == "ligar") {
		on = obs_data_get_bool(request, "valor");
		save();
		blog(LOG_INFO, "[LanCam] sincronia %s", on ? "ligada" : "desligada");
		return true;
	}
	if (action == "atraso") {
		hold = std::clamp(int(obs_data_get_int(request, "valor")), MIN_HOLD_MS, MAX_HOLD_MS);
		save();
		return true;
	}
	if (action == "entrada" || action == "ajuste" || action == "calibrar") {
		int value = action == "entrada" ? int(obs_data_get_bool(request, "valor"))
						: int(obs_data_get_int(request, "valor"));
		obs_queue_task(OBS_TASK_UI, changeInput, new InputChange{obs_data_get_string(request, "nome"), action, value},
			       false);
		return true;
	}
	return false;
}

inline void apply(void *data, obs_data_t *settings)
{
	static_cast<Filter *>(data)->fine = int(obs_data_get_int(settings, "fine"));
}

inline void registerFilter()
{
	static obs_source_info info{};
	info.id = FILTER_ID;
	info.type = OBS_SOURCE_TYPE_FILTER;
	info.output_flags = OBS_SOURCE_AUDIO;
	info.get_name = [](void *) { return "LanCam: sincronia com as câmeras"; };
	info.create = [](obs_data_t *settings, obs_source_t *source) -> void * {
		auto *filter = new Filter();
		filter->self = source;
		apply(filter, settings);
		std::lock_guard<std::mutex> guard(filtersLock);
		filters.push_back(filter);
		return filter;
	};
	info.destroy = [](void *data) {
		auto *filter = static_cast<Filter *>(data);
		{
			std::lock_guard<std::mutex> guard(filtersLock);
			filters.erase(std::remove(filters.begin(), filters.end(), filter), filters.end());
		}
		delete filter;
	};
	info.update = apply;
	info.get_properties = [](void *) {
		obs_properties_t *props = obs_properties_create();
		obs_properties_add_text(props, "help",
					"Este filtro é controlado pelo painel LanCam, em \"Sincronia de áudio\" "
					"(http://127.0.0.1:9020).",
					OBS_TEXT_INFO);
		return props;
	};
	info.filter_audio = process;
	obs_register_source(&info);
}

} // namespace avsync
