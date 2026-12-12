// Testa, com a libobs de verdade e sem abrir o OBS: a precisão da fila de quadros, o atraso do
// filtro de áudio e a calibração. Rodar com tools\testar_sincronia.ps1.
#include <obs-module.h>
#include <util/platform.h>

extern "C" {
#include <libavutil/frame.h>
}

#include <cmath>
#include <cstdio>
#include <mutex>
#include <random>
#include <vector>

// Os quadros "mostrados" são só anotados, com a hora.
static std::mutex shownLock;
static std::vector<uint64_t> shown;
static void recordFrame(obs_source_t *, const obs_source_frame *)
{
	std::lock_guard<std::mutex> guard(shownLock);
	shown.push_back(os_gettime_ns());
}
#define obs_source_output_video recordFrame
#include "../obs-plugin/segurar_quadros.h"
#undef obs_source_output_video

#include "../obs-plugin/sincronia.h"

namespace {

int failures = 0;

void check(const char *name, bool ok, double value, const char *unit)
{
	printf("%s  %-52s %9.2f %s\n", ok ? "ok    " : "FALHOU", name, value, unit);
	fflush(stdout);
	failures += !ok;
}

// Tarefas que o plugin manda para a "interface": guardadas e executadas pelo teste.
std::mutex tasksLock;
std::vector<std::pair<obs_task_t, void *>> tasks;

void runTasks()
{
	std::vector<std::pair<obs_task_t, void *>> now;
	{
		std::lock_guard<std::mutex> guard(tasksLock);
		now.swap(tasks);
	}
	for (auto &task : now)
		task.first(task.second);
}

void testHolder()
{
	FrameHolder holder;
	holder.start(nullptr);
	AVFrame *image = av_frame_alloc();
	image->format = AV_PIX_FMT_NV12;
	image->width = 3840;
	image->height = 2160;
	av_frame_get_buffer(image, 0);

	std::vector<uint64_t> due;
	for (int i = 0; i < 30; i++) {
		due.push_back(os_gettime_ns() + 150000000ULL);
		holder.push(image, due.back());
		os_sleep_ms(33);
	}
	os_sleep_ms(250);
	double worst = 0;
	size_t count;
	{
		std::lock_guard<std::mutex> guard(shownLock);
		count = shown.size();
		for (size_t i = 0; i < count && i < due.size(); i++)
			worst = std::max(worst, std::fabs(double(int64_t(shown[i] - due[i])) / 1e6));
	}
	check("fila: todos os 30 quadros mostrados", count == 30, double(count), "quadros");
	check("fila: maior erro em relação à hora marcada", worst < 5, worst, "ms");

	for (int i = 0; i < 5; i++)
		holder.push(image, os_gettime_ns() + 200000000ULL);
	holder.clear();
	os_sleep_ms(300);
	{
		std::lock_guard<std::mutex> guard(shownLock);
		check("fila: nada aparece depois de limpar", shown.size() == count, double(shown.size() - count), "quadros");
	}
	holder.stop();
	av_frame_free(&image);
}

struct Block {
	std::vector<float> left, right;
	obs_audio_data audio{};
	Block(size_t frames, uint64_t timestamp) : left(frames, 0), right(frames, 0)
	{
		audio.data[0] = reinterpret_cast<uint8_t *>(left.data());
		audio.data[1] = reinterpret_cast<uint8_t *>(right.data());
		audio.frames = uint32_t(frames);
		audio.timestamp = timestamp;
	}
};

void testFilter()
{
	obs_data_t *settings = obs_data_create();
	obs_data_set_int(settings, "fine", 0);
	obs_source_t *source = obs_source_create_private("lancam_sync_filter", "teste", settings);
	obs_data_release(settings);
	auto *filter = source ? static_cast<avsync::Filter *>(obs_obj_get_data(source)) : nullptr;
	if (!filter) {
		check("filtro criado", false, 0, "");
		return;
	}
	avsync::on = false;
	check("sincronia desligada não segura as câmeras", avsync::holdMs() == 0, avsync::holdMs(), "ms");
	avsync::on = true;
	check("sincronia ligada informa o atraso às câmeras", avsync::holdMs() == 180, avsync::holdMs(), "ms");

	// Um estalo na primeira amostra tem de sair 180 ms depois, nos dois canais.
	long found = -1;
	long position = 0;
	for (int i = 0; i < 20; i++) {
		Block block(1024, os_gettime_ns());
		if (i == 0)
			block.left[0] = block.right[0] = 1;
		avsync::process(filter, &block.audio);
		for (size_t k = 0; k < block.left.size(); k++, position++)
			if (found < 0 && block.left[k] > 0.5f && block.right[k] > 0.5f)
				found = position;
	}
	check("atraso do áudio (esperado 180 ms)", found == 8640, found / 48.0, "ms");

	// Calibração: a mesa entrega o mesmo som 35 ms "depois" do microfone do celular.
	const double deskLate = 0.035;
	std::mt19937 random(7);
	std::uniform_real_distribution<float> noise(-1, 1);
	std::vector<float> sound(48000 * 14);
	float smooth = 0, level = 0;
	for (size_t i = 0; i < sound.size(); i++) {
		if (i % 4800 == 0)
			level = random() % 3 == 0 ? 0.0f : 0.05f + 0.25f * float(random() % 100) / 100.0f;
		smooth += 0.35f * (noise(random) - smooth);
		sound[i] = smooth * level;
	}
	avsync::startCalibration(filter);

	uint64_t start = os_gettime_ns();
	for (size_t at = 0; at + 1024 <= sound.size(); at += 1024) {
		uint64_t when = start + uint64_t(double(at) / 48000 * 1e9);
		os_sleepto_ns(when + 21333333);

		std::vector<uint8_t> pcm(1024 * 2);
		for (int k = 0; k < 1024; k++) {
			int16_t value = int16_t(sound[at + k] * 20000);
			pcm[2 * k] = uint8_t(value & 0xff);
			pcm[2 * k + 1] = uint8_t((value >> 8) & 0xff);
		}
		avsync::phoneAudio(&sound, pcm.data(), 1024, 1, double(when) / 1e9);

		Block block(1024, when);
		long behind = long(deskLate * 48000);
		for (long k = 0; k < 1024; k++) {
			long from = long(at) + k - behind;
			block.left[k] = block.right[k] = from >= 0 ? 0.8f * sound[from] : 0;
		}
		avsync::process(filter, &block.audio);
		bool done;
		{
			std::lock_guard<std::mutex> guard(filter->lock);
			done = !filter->listening;
		}
		if (done)
			break;
	}
	runTasks();

	obs_data_t *after = obs_source_get_settings(source);
	long long fine = obs_data_get_int(after, "fine");
	obs_data_release(after);
	double frame = double(obs_get_frame_interval_ns()) / 1e6;
	double expected = frame - deskLate * 1000;
	check("calibração: ajuste encontrado (esperado ~ -35 + 1 quadro)", std::fabs(fine - expected) <= 2, double(fine), "ms");
	printf("        mensagem: %s\n", filter->message.c_str());

	obs_source_release(source);
}

// Um pedido como o painel manda.
void ask(const char *json)
{
	obs_data_t *request = obs_data_create_from_json(json);
	avsync::command(request);
	obs_data_release(request);
	runTasks();
}

// O que o painel vê da entrada "Mesa de teste".
struct Seen {
	bool listed = false, included = false;
	long long delay = -1;
};

Seen look()
{
	Seen seen;
	obs_data_array_t *list = avsync::inputsData();
	for (size_t i = 0; i < obs_data_array_count(list); i++) {
		obs_data_t *item = obs_data_array_item(list, i);
		if (strcmp(obs_data_get_string(item, "nome"), "Mesa de teste") == 0) {
			seen.listed = true;
			seen.included = obs_data_get_bool(item, "incluida");
			if (seen.included)
				seen.delay = obs_data_get_int(item, "atraso_ms");
		}
		obs_data_release(item);
	}
	obs_data_array_release(list);
	return seen;
}

void testPanel()
{
	static obs_source_info device{};
	device.id = "teste_audio";
	device.type = OBS_SOURCE_TYPE_INPUT;
	device.output_flags = OBS_SOURCE_AUDIO;
	device.get_name = [](void *) { return "Entrada de teste"; };
	device.create = [](obs_data_t *, obs_source_t *source) -> void * { return source; };
	device.destroy = [](void *) {};
	obs_register_source(&device);
	obs_source_t *desk = obs_source_create("teste_audio", "Mesa de teste", nullptr, nullptr);

	ask("{\"acao\":\"ligar\",\"valor\":true}");
	ask("{\"acao\":\"atraso\",\"valor\":200}");
	Seen seen = look();
	check("painel: a entrada aparece, desmarcada", seen.listed && !seen.included, seen.listed, "");
	ask("{\"acao\":\"entrada\",\"nome\":\"Mesa de teste\",\"valor\":true}");
	seen = look();
	check("painel: marcar a entrada atrasa o áudio dela", seen.included && seen.delay == 200, double(seen.delay), "ms");
	ask("{\"acao\":\"ajuste\",\"nome\":\"Mesa de teste\",\"valor\":-35}");
	seen = look();
	check("painel: ajuste de -35 ms", seen.delay == 165, double(seen.delay), "ms");
	ask("{\"acao\":\"ligar\",\"valor\":false}");
	seen = look();
	check("painel: desligar tira o atraso", seen.included && seen.delay == 0, double(seen.delay), "ms");
	ask("{\"acao\":\"entrada\",\"nome\":\"Mesa de teste\",\"valor\":false}");
	seen = look();
	check("painel: desmarcar remove o filtro", seen.listed && !seen.included, seen.included, "");
	obs_source_release(desk);
}

} // namespace

int main(int argc, char **argv)
{
	if (!obs_startup("pt-BR", argc > 1 ? argv[1] : nullptr, nullptr))
		return 2;
	obs_audio_info audio{48000, SPEAKERS_STEREO};
	if (!obs_reset_audio(&audio))
		return 2;
	obs_set_ui_task_handler([](obs_task_t task, void *param, bool) {
		std::lock_guard<std::mutex> guard(tasksLock);
		tasks.push_back({task, param});
	});
	avsync::registerFilter();

	testHolder();
	testFilter();
	testPanel();

	obs_wait_for_destroy_queue();
	printf("%d falha(s)\n", failures);
	fflush(stdout);
	obs_shutdown();
	return failures != 0;
}
