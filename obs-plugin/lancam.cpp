// Fonte "LanCam" para o OBS: recebe o celular por TCP, decodifica HEVC ou H.264 por hardware com
// baixo atraso e mostra sem fila.
// Se o celular mandar o som dele, entrega-o alinhado com a imagem.
// Avisa o celular do tally e serve o painel das câmeras (estado e controle remoto).
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>

#include <obs-module.h>
#include <util/platform.h>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/hwcontext.h>
#include <libavutil/timecode.h>
}

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "segurar_quadros.h"
#include "servidor_painel.h"
#include "sincronia.h"
#include "vendor/qrcodegen/qrcodegen.hpp"

OBS_DECLARE_MODULE()

#include "pareamento.h" // usa o módulo declarado acima

#define LOG(level, ...) blog(level, "[LanCam] " __VA_ARGS__)

namespace {

constexpr uint16_t VIDEO_PORT = 9002;
constexpr uint16_t CLOCK_PORT = 9001;
constexpr uint32_t MAX_FRAME = 8 * 1024 * 1024;
const char UUID[] = "LanCam-tempo-001";
// Tipos de mensagem do protocolo de vídeo.
constexpr uint8_t MSG_HELLO = 1;
constexpr uint8_t MSG_VIDEO = 2;
constexpr uint8_t MSG_STATUS = 3;
constexpr uint8_t MSG_AUDIO = 4;
constexpr uint8_t MSG_PROOF = 5;
constexpr uint8_t MSG_WELCOME = 0x81;
constexpr uint8_t MSG_TALLY = 0x82;
constexpr uint8_t MSG_COMMAND = 0x83;
constexpr uint8_t MSG_CHALLENGE = 0x84;
// Quem não se identifica neste prazo sai, para não segurar a porta do celular.
constexpr uint64_t PAIRING_NS = 4000000000ULL;
constexpr int TALLY_OFF = 0;
constexpr int TALLY_PREVIEW = 1;
constexpr int TALLY_PROGRAM = 2;
constexpr float TALLY_CHECK_SECONDS = 0.2f;
// O celular manda ao menos o estado a cada 2 s; o plugin repete o tally no mesmo ritmo.
constexpr uint64_t HEARTBEAT_NS = 2000000000ULL;
constexpr DWORD SILENCE_MS = 6000;

struct LanCam {
	obs_source_t *source = nullptr;
	std::atomic<bool> running{true};
	std::atomic<SOCKET> listener{INVALID_SOCKET};
	std::atomic<SOCKET> client{INVALID_SOCKET};
	std::thread videoThread;
	uint16_t port = VIDEO_PORT;

	std::mutex settingsLock;
	std::string phoneState; // bateria e temperatura, em texto; vazio sem celular
	bool heating = false;
	// Para o painel: o JSON que o celular mandou e os comandos esperando envio.
	std::string hello;
	std::string status;
	std::vector<std::string> commands;
	std::atomic<int> delayMs{-1};   // da captura até aparecer no OBS
	std::atomic<int> arrivalMs{-1}; // da captura até chegar decodificado (95% dos quadros)
	FrameHolder holder;             // usado quando a sincronia está ligada
	bool holding = false;
	std::atomic<bool> inSync{true}; // escolhida no painel para a sincronia

	std::atomic<int> tally{TALLY_OFF};
	float sinceTallyCheck = 0;

	AVCodecContext *codec = nullptr;
	AVBufferRef *device = nullptr;
	AVFrame *frame = nullptr;
	AVFrame *copy = nullptr;
	AVPacket *packet = nullptr;

	std::vector<int64_t> delays;
	uint64_t lastReport = 0;
	uint64_t lastAudio = 0; // 0 enquanto o celular não manda som
};

// Todas as fontes abertas, para o painel. Ordem das travas: esta antes da settingsLock.
std::mutex registryLock;
std::vector<LanCam *> registry;
PanelServer panel;

uint64_t unixMicros()
{
	FILETIME ft;
	GetSystemTimePreciseAsFileTime(&ft);
	uint64_t ticks = (uint64_t(ft.dwHighDateTime) << 32) | ft.dwLowDateTime;
	return (ticks - 116444736000000000ULL) / 10;
}

uint64_t readBigEndian(const uint8_t *p, int bytes)
{
	uint64_t value = 0;
	for (int i = 0; i < bytes; i++)
		value = (value << 8) | p[i];
	return value;
}

SOCKET openSocket(int type, uint16_t port)
{
	SOCKET s = socket(AF_INET, type, 0);
	if (s == INVALID_SOCKET)
		return s;
	sockaddr_in address{};
	address.sin_family = AF_INET;
	address.sin_port = htons(port);
	address.sin_addr.s_addr = INADDR_ANY;
	if (bind(s, reinterpret_cast<sockaddr *>(&address), sizeof(address)) != 0) {
		LOG(LOG_ERROR, "porta %u ocupada (feche o receptor.py ou outra fonte)", port);
		closesocket(s);
		return INVALID_SOCKET;
	}
	return s;
}

void closeAtomic(std::atomic<SOCKET> &holder)
{
	SOCKET s = holder.exchange(INVALID_SOCKET);
	if (s != INVALID_SOCKET)
		closesocket(s);
}

// Um só respondedor de relógio para todas as fontes; vive enquanto houver alguma.
struct ClockServer {
	std::mutex lock;
	std::atomic<SOCKET> socket{INVALID_SOCKET};
	std::thread thread;
	int users = 0;
} clockServer;

void clockLoop()
{
	SOCKET s;
	while ((s = clockServer.socket) != INVALID_SOCKET) {
		char query[64];
		sockaddr_in from{};
		int fromSize = sizeof(from);
		int size = recvfrom(s, query, sizeof(query), 0, reinterpret_cast<sockaddr *>(&from), &fromSize);
		if (size != 12 || memcmp(query, "PCTQ", 4) != 0)
			continue;
		uint8_t reply[20];
		memcpy(reply, "PCTR", 4);
		memcpy(reply + 4, query + 4, 8);
		uint64_t now = unixMicros();
		for (int i = 0; i < 8; i++)
			reply[12 + i] = uint8_t(now >> (56 - 8 * i));
		sendto(s, reinterpret_cast<char *>(reply), sizeof(reply), 0, reinterpret_cast<sockaddr *>(&from), fromSize);
	}
}

void clockAcquire()
{
	std::lock_guard<std::mutex> guard(clockServer.lock);
	if (clockServer.users++ == 0) {
		clockServer.socket = openSocket(SOCK_DGRAM, CLOCK_PORT);
		clockServer.thread = std::thread(clockLoop);
	}
}

void clockRelease()
{
	std::lock_guard<std::mutex> guard(clockServer.lock);
	if (--clockServer.users == 0) {
		closeAtomic(clockServer.socket);
		clockServer.thread.join();
	}
}

AVPixelFormat chooseFormat(AVCodecContext *, const AVPixelFormat *formats)
{
	for (const AVPixelFormat *f = formats; *f != AV_PIX_FMT_NONE; f++)
		if (*f == AV_PIX_FMT_D3D11)
			return *f;
	LOG(LOG_WARNING, "sem decodificação por hardware; 4K30 por software não acompanha");
	return formats[0];
}

bool openDecoder(LanCam *cam, AVCodecID id)
{
	const AVCodec *decoder = avcodec_find_decoder(id);
	if (!decoder)
		return false;
	cam->codec = avcodec_alloc_context3(decoder);
	cam->codec->flags |= AV_CODEC_FLAG_LOW_DELAY;
	cam->codec->thread_count = 1;
	if (av_hwdevice_ctx_create(&cam->device, AV_HWDEVICE_TYPE_D3D11VA, nullptr, nullptr, 0) == 0) {
		cam->codec->hw_device_ctx = av_buffer_ref(cam->device);
		cam->codec->get_format = chooseFormat;
	}
	cam->frame = av_frame_alloc();
	cam->copy = av_frame_alloc();
	cam->packet = av_packet_alloc();
	return avcodec_open2(cam->codec, decoder, nullptr) == 0;
}

void closeDecoder(LanCam *cam)
{
	av_packet_free(&cam->packet);
	av_frame_free(&cam->frame);
	av_frame_free(&cam->copy);
	avcodec_free_context(&cam->codec);
	av_buffer_unref(&cam->device);
}

// Hora de captura no relógio do PC, lida do SEI; 0 se não houver.
uint64_t captureTime(const uint8_t *data, size_t size)
{
	const uint8_t *end = data + std::min<size_t>(size, 512);
	const uint8_t *found = std::search(data, end, UUID, UUID + 16);
	if (found == end)
		return 0;
	uint8_t fields[36];
	size_t n = 0;
	int zeros = 0;
	for (const uint8_t *p = found + 16; p < data + size && n < sizeof(fields); p++) {
		if (zeros >= 2 && *p == 3) { // prevenção de emulação
			zeros = 0;
			continue;
		}
		zeros = *p == 0 ? zeros + 1 : 0;
		fields[n++] = *p;
	}
	return n < 28 ? 0 : readBigEndian(fields + 20, 8);
}

void report(LanCam *cam, uint64_t captured, const AVFrame *decoded)
{
	uint64_t now = unixMicros();
	if (captured && now > captured)
		cam->delays.push_back(int64_t(now - captured));
	if (now - cam->lastReport < 2000000 || cam->delays.empty())
		return;
	cam->lastReport = now;
	std::sort(cam->delays.begin(), cam->delays.end());
	int64_t median = cam->delays[cam->delays.size() / 2];
	int64_t slow = cam->delays[cam->delays.size() * 95 / 100];
	cam->delays.clear();
	int hold = cam->inSync ? avsync::holdMs() : 0;
	cam->arrivalMs = int((slow + 500) / 1000);
	cam->delayMs = std::max(int((median + 500) / 1000), hold);

	char timecode[AV_TIMECODE_STR_SIZE] = "--:--:--:--";
	const AVFrameSideData *side = av_frame_get_side_data(decoded, AV_FRAME_DATA_S12M_TIMECODE);
	if (side)
		av_timecode_make_smpte_tc_string(timecode, reinterpret_cast<const uint32_t *>(side->data)[1], 1);
	if (!hold)
		LOG(LOG_INFO, "atraso até o OBS %.1f ms, TC %s", median / 1000.0, timecode);
	else
		LOG(slow / 1000 > hold ? LOG_WARNING : LOG_INFO,
		    "atraso até o OBS %.1f ms (95%% até %.1f), mostrado em %d ms para sincronizar%s, TC %s",
		    median / 1000.0, slow / 1000.0, hold,
		    slow / 1000 > hold ? ": CHEGA TARDE, aumente o atraso das câmeras" : "", timecode);
}

// Mostra já ou, com a sincronia ligada, no instante "captura + atraso das câmeras".
void present(LanCam *cam, const AVFrame *image, uint64_t captured)
{
	int hold = captured && cam->inSync ? avsync::holdMs() : 0;
	if (!hold) {
		if (cam->holding)
			cam->holder.clear();
		cam->holding = false;
		showFrame(cam->source, image);
		return;
	}
	cam->holding = true;
	int64_t wait = int64_t(captured) + int64_t(hold) * 1000 - int64_t(unixMicros());
	if (wait > 0 && wait < 1000000)
		cam->holder.push(image, os_gettime_ns() + uint64_t(wait) * 1000);
	else
		showFrame(cam->source, image);
}

void decode(LanCam *cam, std::vector<uint8_t> &data, uint32_t size)
{
	cam->packet->data = data.data();
	cam->packet->size = int(size);
	if (avcodec_send_packet(cam->codec, cam->packet) < 0)
		return;
	uint64_t captured = captureTime(data.data(), size);
	while (avcodec_receive_frame(cam->codec, cam->frame) == 0) {
		AVFrame *image = cam->frame;
		if (image->format == AV_PIX_FMT_D3D11) {
			av_frame_unref(cam->copy);
			if (av_hwframe_transfer_data(cam->copy, cam->frame, 0) < 0)
				continue;
			image = cam->copy;
		}
		// A cópia da placa de vídeo pode vir com sobra nas bordas.
		image->width = cam->frame->width;
		image->height = cam->frame->height;
		present(cam, image, captured);
		report(cam, captured, cam->frame);
	}
}

// Bloco de som: [hora de captura u64][canais u8][PCM 16 bits, 48 kHz].
void playAudio(LanCam *cam, const std::vector<uint8_t> &data, uint32_t size)
{
	if (size <= 9)
		return;
	uint64_t captured = readBigEndian(data.data(), 8);
	uint32_t channels = data[8];
	if (channels != 1 && channels != 2)
		return;

	uint64_t now = os_gettime_ns();
	uint64_t timestamp = now;
	if (captured) {
		// Para a calibração da sincronia, que compara este som com o da mesa.
		double heardAt = double(now) / 1e9 - double(int64_t(unixMicros()) - int64_t(captured)) / 1e6;
		avsync::phoneAudio(cam, data.data() + 9, (size - 9) / (2 * channels), channels, heardAt);

		// Toca quando o quadro capturado no mesmo instante estiver na tela: o OBS segura o som
		// até lá. Antes de saber o atraso do vídeo não há como alinhar.
		int delay = cam->delayMs;
		if (delay < 0)
			return;
		int64_t age = int64_t(unixMicros()) - int64_t(captured);
		timestamp = now - age * 1000 + int64_t(delay) * 1000000 + obs_get_frame_interval_ns();
	}
	if (!cam->lastAudio) {
		obs_source_set_audio_active(cam->source, true);
		LOG(LOG_INFO, "recebendo o áudio do celular, %u canal(is)%s", channels,
		    captured ? "" : " (sem relógio: sem alinhamento)");
	}
	cam->lastAudio = now;

	obs_source_audio audio{};
	audio.data[0] = data.data() + 9;
	audio.frames = (size - 9) / (2 * channels);
	audio.speakers = channels == 2 ? SPEAKERS_STEREO : SPEAKERS_MONO;
	audio.format = AUDIO_FORMAT_16BIT;
	audio.samples_per_sec = 48000;
	audio.timestamp = timestamp;
	obs_source_output_audio(cam->source, &audio);
}

// Sem som há um segundo: a fonte sai do mixer.
void stopAudio(LanCam *cam)
{
	if (cam->lastAudio) {
		cam->lastAudio = 0;
		obs_source_set_audio_active(cam->source, false);
		LOG(LOG_INFO, "áudio do celular parado");
	}
}

bool readAll(SOCKET s, uint8_t *buffer, uint32_t size)
{
	uint32_t done = 0;
	while (done < size) {
		int got = recv(s, reinterpret_cast<char *>(buffer + done), int(size - done), 0);
		if (got <= 0)
			return false;
		done += uint32_t(got);
	}
	return true;
}

// Uma mensagem do protocolo: [u32 tamanho][u8 tipo][conteúdo]. O buffer sobra com folga para o FFmpeg.
bool readMessage(SOCKET s, uint8_t &type, std::vector<uint8_t> &data, uint32_t &size)
{
	uint8_t header[5];
	if (!readAll(s, header, 5))
		return false;
	uint32_t total = uint32_t(readBigEndian(header, 4));
	if (total == 0 || total > MAX_FRAME)
		return false;
	type = header[4];
	size = total - 1;
	data.assign(size_t(size) + AV_INPUT_BUFFER_PADDING_SIZE, 0);
	return readAll(s, data.data(), size);
}

void sendMessage(SOCKET s, uint8_t type, const std::string &payload)
{
	std::string message;
	uint32_t total = uint32_t(payload.size()) + 1;
	for (int i = 0; i < 4; i++)
		message += char(total >> (24 - 8 * i));
	message += char(type);
	message += payload;
	send(s, message.data(), int(message.size()), 0);
}

// Há o que ler? Espera pouco, para os comandos saírem mesmo com o celular em espera.
int waitData(SOCKET s)
{
	fd_set set;
	FD_ZERO(&set);
	FD_SET(s, &set);
	timeval timeout{0, 100000};
	return select(0, &set, nullptr, nullptr, &timeout);
}

// Como readAll, mas com prazo para o conjunto todo.
bool readBy(SOCKET s, uint8_t *buffer, uint32_t size, uint64_t deadline)
{
	uint32_t done = 0;
	while (done < size) {
		int ready = waitData(s);
		if (ready < 0 || os_gettime_ns() > deadline)
			return false;
		if (ready == 0)
			continue;
		int got = recv(s, reinterpret_cast<char *>(buffer + done), int(size - done), 0);
		if (got <= 0)
			return false;
		done += uint32_t(got);
	}
	return true;
}

// Avisa no máximo uma vez por minuto: um celular com o código errado insiste sem parar.
void warnStranger(const char *reason)
{
	static std::atomic<uint64_t> last{0};
	uint64_t now = os_gettime_ns();
	uint64_t before = last;
	if (before && now - before < 60000000000ULL)
		return;
	last = now;
	LOG(LOG_WARNING, "conexão recusada: %s", reason);
}

// Nada do que chega é usado antes de o outro lado provar que sabe o código de pareamento.
bool authenticate(SOCKET s)
{
	uint64_t deadline = os_gettime_ns() + PAIRING_NS;
	uint8_t magic[4];
	uint8_t phone[pairing::NONCE];
	uint8_t pc[pairing::NONCE];
	if (!readBy(s, magic, 4, deadline) || memcmp(magic, "PCV3", 4) != 0) {
		warnStranger("app desatualizado ou conexão desconhecida (atualize o app e o plugin juntos)");
		return false;
	}
	std::array<uint8_t, pairing::PROOF> ours{}, expected{};
	if (!readBy(s, phone, sizeof(phone), deadline) || !pairing::random(pc, sizeof(pc)) ||
	    !pairing::proof("pc", phone, pc, ours) || !pairing::proof("cel", phone, pc, expected))
		return false;
	std::string challenge(reinterpret_cast<char *>(pc), sizeof(pc));
	challenge.append(reinterpret_cast<char *>(ours.data()), ours.size());
	sendMessage(s, MSG_CHALLENGE, challenge);

	uint8_t answer[5 + pairing::PROOF];
	if (!readBy(s, answer, sizeof(answer), deadline) || readBigEndian(answer, 4) != 1 + pairing::PROOF ||
	    answer[4] != MSG_PROOF || !pairing::same(answer + 5, expected.data())) {
		warnStranger("código de pareamento diferente ou ausente no celular");
		return false;
	}
	return true;
}

// Confere o pareamento, lê a apresentação do celular, abre o decodificador certo e responde.
bool handshake(LanCam *cam, std::vector<uint8_t> &data)
{
	uint8_t type = 0;
	uint32_t size = 0;
	if (!authenticate(cam->client))
		return false;
	if (!readMessage(cam->client, type, data, size) || type != MSG_HELLO)
		return false;
	std::string text = reinterpret_cast<const char *>(data.data());

	obs_data_t *hello = obs_data_create_from_json(reinterpret_cast<const char *>(data.data()));
	if (!hello)
		return false;
	std::string codec = obs_data_get_string(hello, "codec");
	LOG(LOG_INFO, "celular conectado: %s, %s %lldx%lld a %lld fps", obs_data_get_string(hello, "modelo"),
	    codec.c_str(), obs_data_get_int(hello, "largura"), obs_data_get_int(hello, "altura"),
	    obs_data_get_int(hello, "fps"));
	obs_data_release(hello);

	if (codec != "hevc" && codec != "h264") {
		LOG(LOG_ERROR, "codec desconhecido: %s", codec.c_str());
		return false;
	}
	sendMessage(cam->client, MSG_WELCOME, "{\"protocolo\":2,\"pulso\":2}");
	{
		std::lock_guard<std::mutex> guard(cam->settingsLock);
		cam->hello = text;
	}
	return openDecoder(cam, codec == "hevc" ? AV_CODEC_ID_HEVC : AV_CODEC_ID_H264);
}

// O que o celular informa de si a cada 2 s.
void phoneStatus(LanCam *cam, const std::vector<uint8_t> &data)
{
	obs_data_t *status = obs_data_create_from_json(reinterpret_cast<const char *>(data.data()));
	if (!status)
		return;
	bool heating = obs_data_get_bool(status, "aquecendo");
	char text[128];
	snprintf(text, sizeof(text), "bateria %lld%%%s, %.0f °C%s", obs_data_get_int(status, "bateria"),
		 obs_data_get_bool(status, "carregando") ? " (carregando)" : "",
		 obs_data_get_double(status, "temperatura"), heating ? ", AQUECENDO" : "");
	obs_data_release(status);

	std::lock_guard<std::mutex> guard(cam->settingsLock);
	if (cam->phoneState.empty())
		LOG(LOG_INFO, "celular: %s", text);
	if (heating != cam->heating)
		LOG(heating ? LOG_WARNING : LOG_INFO, "celular %s: %s", heating ? "aquecendo" : "esfriou", text);
	cam->heating = heating;
	cam->phoneState = text;
	cam->status = reinterpret_cast<const char *>(data.data());
}

void videoLoop(LanCam *cam)
{
	cam->listener = openSocket(SOCK_STREAM, cam->port);
	if (cam->listener == INVALID_SOCKET || listen(cam->listener, 1) != 0)
		return;
	std::vector<uint8_t> data;
	while (cam->running) {
		cam->client = accept(cam->listener, nullptr, nullptr);
		if (cam->client == INVALID_SOCKET)
			continue;
		// Sem isto, um celular que some da rede prende a porta e não consegue voltar.
		DWORD limit = SILENCE_MS;
		setsockopt(cam->client, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char *>(&limit), sizeof(limit));
		setsockopt(cam->client, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char *>(&limit), sizeof(limit));
		int paired = pairing::generation;
		if (handshake(cam, data)) {
			uint8_t type = 0;
			uint32_t size = 0;
			int sentTally = -1;
			uint64_t sentAt = 0;
			uint64_t heard = os_gettime_ns();
			while (cam->running && paired == pairing::generation) {
				int ready = waitData(cam->client);
				if (ready < 0)
					break;
				uint64_t now = os_gettime_ns();
				if (ready > 0) {
					if (!readMessage(cam->client, type, data, size))
						break;
					heard = now;
					if (type == MSG_VIDEO)
						decode(cam, data, size);
					else if (type == MSG_STATUS)
						phoneStatus(cam, data);
					else if (type == MSG_AUDIO)
						playAudio(cam, data, size);
				} else if (now - heard > uint64_t(SILENCE_MS) * 1000000) {
					LOG(LOG_INFO, "sem sinal do celular");
					break;
				}
				if (cam->lastAudio && os_gettime_ns() - cam->lastAudio > 1000000000ULL)
					stopAudio(cam);
				// Só esta thread escreve no soquete.
				std::vector<std::string> commands;
				{
					std::lock_guard<std::mutex> guard(cam->settingsLock);
					commands.swap(cam->commands);
				}
				for (const std::string &command : commands)
					sendMessage(cam->client, MSG_COMMAND, command);
				int tally = cam->tally;
				if (tally != sentTally || now - sentAt > HEARTBEAT_NS) {
					sendMessage(cam->client, MSG_TALLY, std::string(1, char(tally)));
					sentAt = now;
					if (tally != sentTally)
						LOG(LOG_INFO, "tally: %s",
						    tally == TALLY_PROGRAM ? "no ar" : tally == TALLY_PREVIEW ? "prévia" : "fora");
					sentTally = tally;
				}
			}
			LOG(LOG_INFO, "celular desconectado");
		}
		{
			std::lock_guard<std::mutex> guard(cam->settingsLock);
			cam->phoneState.clear();
			cam->heating = false;
			cam->hello.clear();
			cam->status.clear();
			cam->commands.clear();
		}
		cam->delayMs = -1;
		cam->arrivalMs = -1;
		cam->delays.clear();
		cam->lastReport = 0;
		stopAudio(cam);
		closeDecoder(cam);
		closeAtomic(cam->client);
		cam->holder.clear();
		obs_source_output_video(cam->source, nullptr);
	}
}

// A prévia do modo estúdio só se descobre pela API da interface; carregada em tempo de execução
// para o plugin não depender dela para compilar.
using StudioModeFn = bool (*)();
using PreviewSceneFn = obs_source_t *(*)();

struct Search {
	obs_source_t *wanted;
	bool found;
};

bool inStudioPreview(obs_source_t *source)
{
	HMODULE frontend = GetModuleHandleW(L"obs-frontend-api.dll");
	if (!frontend)
		return false;
	auto studioMode = reinterpret_cast<StudioModeFn>(
		GetProcAddress(frontend, "obs_frontend_preview_program_mode_active"));
	auto previewScene = reinterpret_cast<PreviewSceneFn>(
		GetProcAddress(frontend, "obs_frontend_get_current_preview_scene"));
	if (!studioMode || !previewScene || !studioMode())
		return false;
	obs_source_t *scene = previewScene();
	if (!scene)
		return false;
	// Só itens visíveis, inclusive dentro de grupos e cenas aninhadas.
	Search search{source, false};
	obs_source_enum_active_tree(
		scene,
		[](obs_source_t *, obs_source_t *child, void *param) {
			auto *s = static_cast<Search *>(param);
			if (child == s->wanted)
				s->found = true;
		},
		&search);
	obs_source_release(scene);
	return search.found;
}

// Roda na thread da interface, a única em que é seguro perguntar pela prévia.
void checkTally(void *param)
{
	auto *weak = static_cast<obs_weak_source_t *>(param);
	obs_source_t *source = obs_weak_source_get_source(weak);
	if (source) {
		auto *cam = static_cast<LanCam *>(obs_obj_get_data(source));
		if (cam) {
			// "Ativa" é aparecer na saída do programa; continua conectada de qualquer forma.
			cam->tally = obs_source_active(source) ? TALLY_PROGRAM
				     : inStudioPreview(source) ? TALLY_PREVIEW
							       : TALLY_OFF;
		}
		obs_source_release(source);
	}
	obs_weak_source_release(weak);
}

void tick(void *data, float seconds)
{
	auto *cam = static_cast<LanCam *>(data);
	cam->sinceTallyCheck += seconds;
	if (cam->sinceTallyCheck < TALLY_CHECK_SECONDS)
		return;
	cam->sinceTallyCheck = 0;
	obs_queue_task(OBS_TASK_UI, checkTally, obs_source_get_weak_source(cam->source), false);
}

// "Câmera nº" N no app usa a porta 9001 + N.
uint16_t portFor(obs_data_t *settings)
{
	return uint16_t(VIDEO_PORT - 1 + std::clamp<long long>(obs_data_get_int(settings, "camera"), 1, 8));
}

void startVideo(LanCam *cam)
{
	cam->running = true;
	cam->videoThread = std::thread(videoLoop, cam);
}

void stopVideo(LanCam *cam)
{
	cam->running = false;
	closeAtomic(cam->listener);
	closeAtomic(cam->client);
	cam->videoThread.join();
}

std::string jsonText(const char *text)
{
	std::string out = "\"";
	for (const char *p = text; *p; p++) {
		unsigned char c = static_cast<unsigned char>(*p);
		if (c == '"' || c == '\\') {
			out += '\\';
			out += *p;
		} else if (c < 0x20) {
			out += ' ';
		} else {
			out += *p;
		}
	}
	return out + "\"";
}

// O que o painel pede a cada instante.
std::string camerasJson()
{
	std::lock_guard<std::mutex> list(registryLock);
	std::string out = "[";
	for (LanCam *cam : registry) {
		std::lock_guard<std::mutex> guard(cam->settingsLock);
		if (out.size() > 1)
			out += ',';
		// apresentacao e estado já foram validados como JSON ao chegar.
		out += "{\"nome\":" + jsonText(obs_source_get_name(cam->source)) +
		       ",\"camera\":" + std::to_string(cam->port - VIDEO_PORT + 1) +
		       ",\"conectado\":" + (cam->hello.empty() ? "false" : "true") +
		       ",\"atraso_ms\":" + std::to_string(cam->delayMs.load()) +
		       ",\"tally\":" + std::to_string(cam->tally.load()) +
		       ",\"apresentacao\":" + (cam->hello.empty() ? std::string("null") : cam->hello) +
		       ",\"estado\":" + (cam->status.empty() ? std::string("null") : cam->status) + "}";
	}
	return out + "]";
}

// Comando do painel para o celular conectado na câmera N; a thread de vídeo o envia.
bool queueCommand(int number, const std::string &command)
{
	obs_data_t *valid = obs_data_create_from_json(command.c_str());
	if (!valid)
		return false;
	obs_data_release(valid);
	std::lock_guard<std::mutex> list(registryLock);
	for (LanCam *cam : registry) {
		std::lock_guard<std::mutex> guard(cam->settingsLock);
		if (cam->port - VIDEO_PORT + 1 != number || cam->hello.empty() || cam->commands.size() >= 32)
			continue;
		cam->commands.push_back(command);
		return true;
	}
	return false;
}

// O que o painel mostra da sincronia: estado geral, câmeras e entradas de áudio.
std::string syncJson()
{
	obs_data_t *out = obs_data_create();
	obs_data_set_bool(out, "ligada", avsync::on);
	obs_data_set_int(out, "atraso_ms", avsync::hold);
	obs_data_array_t *cameras = obs_data_array_create();
	{
		std::lock_guard<std::mutex> list(registryLock);
		for (LanCam *cam : registry) {
			std::lock_guard<std::mutex> guard(cam->settingsLock);
			obs_data_t *item = obs_data_create();
			obs_data_set_string(item, "nome", obs_source_get_name(cam->source));
			obs_data_set_int(item, "camera", cam->port - VIDEO_PORT + 1);
			obs_data_set_bool(item, "incluida", cam->inSync);
			obs_data_set_bool(item, "conectada", !cam->hello.empty());
			obs_data_set_int(item, "chega_ms", cam->arrivalMs);
			obs_data_array_push_back(cameras, item);
			obs_data_release(item);
		}
	}
	obs_data_set_array(out, "cameras", cameras);
	obs_data_array_release(cameras);
	obs_data_array_t *inputs = avsync::inputsData();
	obs_data_set_array(out, "entradas", inputs);
	obs_data_array_release(inputs);
	std::string text = obs_data_get_json(out);
	obs_data_release(out);
	return text;
}

// Põe ou tira uma câmera da sincronia; a escolha fica salva nas configurações da fonte.
bool includeCamera(const std::string &name, bool include)
{
	obs_source_t *source = obs_get_source_by_name(name.c_str());
	if (!source)
		return false;
	bool ours = strcmp(obs_source_get_unversioned_id(source), avsync::CAMERA_ID) == 0;
	if (ours) {
		obs_data_t *settings = obs_source_get_settings(source);
		obs_data_set_bool(settings, "sync", include);
		obs_source_update(source, settings);
		obs_data_release(settings);
	}
	obs_source_release(source);
	return ours;
}

bool syncCommand(const std::string &body)
{
	obs_data_t *request = obs_data_create_from_json(body.c_str());
	if (!request)
		return false;
	bool ok = strcmp(obs_data_get_string(request, "acao"), "camera") == 0
			  ? includeCamera(obs_data_get_string(request, "nome"), obs_data_get_bool(request, "valor"))
			  : avsync::command(request);
	obs_data_release(request);
	return ok;
}

// Os endereços IPv4 deste PC na rede; o celular escolhe o que for da rede dele.
std::string localAddresses()
{
	char name[256] = "";
	addrinfo hints{};
	hints.ai_family = AF_INET;
	addrinfo *found = nullptr;
	std::string out;
	if (gethostname(name, sizeof(name)) != 0 || getaddrinfo(name, nullptr, &hints, &found) != 0)
		return out;
	for (addrinfo *item = found; item; item = item->ai_next) {
		char text[INET_ADDRSTRLEN] = "";
		const auto *address = reinterpret_cast<const sockaddr_in *>(item->ai_addr);
		if (!inet_ntop(AF_INET, &address->sin_addr, text, sizeof(text)))
			continue;
		// Sem o próprio PC e sem endereço de placa sem rede.
		if (strncmp(text, "127.", 4) == 0 || strncmp(text, "169.254.", 8) == 0)
			continue;
		if (!out.empty())
			out += ',';
		out += text;
	}
	freeaddrinfo(found);
	return out;
}

// QR do pareamento da câmera N, em SVG: LANCAM1|número|código|endereços.
std::string pairingQr(int number)
{
	std::string code;
	{
		std::lock_guard<std::mutex> guard(pairing::lock);
		code = pairing::current;
	}
	std::string addresses = localAddresses();
	if (number < 1 || number > 8 || code.size() != pairing::LENGTH || addresses.empty())
		return "";
	std::string text = "LANCAM1|" + std::to_string(number) + "|" + code + "|" + addresses;
	const qrcodegen::QrCode qr = qrcodegen::QrCode::encodeText(text.c_str(), qrcodegen::QrCode::Ecc::MEDIUM);
	constexpr int BORDER = 4;
	std::string side = std::to_string(qr.getSize() + 2 * BORDER);
	std::string svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " + side + " " + side +
			  "\" shape-rendering=\"crispEdges\"><rect width=\"100%\" height=\"100%\" fill=\"#fff\"/><path d=\"";
	for (int y = 0; y < qr.getSize(); y++)
		for (int x = 0; x < qr.getSize(); x++)
			if (qr.getModule(x, y))
				svg += "M" + std::to_string(x + BORDER) + "," + std::to_string(y + BORDER) + "h1v1h-1z";
	return svg + "\"/></svg>";
}

void update(void *data, obs_data_t *settings)
{
	auto *cam = static_cast<LanCam *>(data);
	cam->inSync = obs_data_get_bool(settings, "sync");
	if (portFor(settings) != cam->port) {
		stopVideo(cam);
		{
			std::lock_guard<std::mutex> guard(cam->settingsLock);
			cam->port = portFor(settings);
		}
		startVideo(cam);
	}
}

void *create(obs_data_t *settings, obs_source_t *source)
{
	auto *cam = new LanCam();
	cam->source = source;
	cam->port = portFor(settings);
	obs_source_set_async_unbuffered(source, true);
	obs_source_set_audio_active(source, false); // só entra no mixer quando houver som
	clockAcquire();
	cam->holder.start(source);
	startVideo(cam);
	update(cam, settings);
	{
		std::lock_guard<std::mutex> list(registryLock);
		registry.push_back(cam);
	}
	return cam;
}

void destroy(void *data)
{
	auto *cam = static_cast<LanCam *>(data);
	{
		std::lock_guard<std::mutex> list(registryLock);
		registry.erase(std::remove(registry.begin(), registry.end(), cam), registry.end());
	}
	stopVideo(cam);
	cam->holder.stop();
	clockRelease();
	delete cam;
}

std::string stateLine(LanCam *cam)
{
	std::lock_guard<std::mutex> guard(cam->settingsLock);
	return cam->phoneState.empty() ? "Celular: não conectado" : "Celular: " + cam->phoneState;
}

obs_properties_t *properties(void *data)
{
	obs_properties_t *props = obs_properties_create();
	if (data) {
		auto *cam = static_cast<LanCam *>(data);
		obs_properties_add_text(props, "state", stateLine(cam).c_str(), OBS_TEXT_INFO);
		obs_properties_add_button2(
			props, "refresh", "Atualizar bateria e temperatura",
			[](obs_properties_t *all, obs_property_t *, void *param) {
				obs_property_set_description(obs_properties_get(all, "state"),
							     stateLine(static_cast<LanCam *>(param)).c_str());
				return true;
			},
			cam);
	}
	obs_properties_add_int(props, "camera", "Câmera nº (igual à do app)", 1, 8, 1);
	obs_properties_add_text(props, "code", ("Código de pareamento: " + pairing::shown()).c_str(), OBS_TEXT_INFO);
	obs_properties_add_button2(
		props, "renew", "Gerar outro código (os celulares terão de digitar o novo)",
		[](obs_properties_t *all, obs_property_t *, void *) {
			pairing::renew();
			obs_property_set_description(obs_properties_get(all, "code"),
						     ("Código de pareamento: " + pairing::shown()).c_str());
			return true;
		},
		nullptr);
	obs_properties_add_text(props, "help", "Para parear, use \"Parear celular (QR)\" no painel LanCam e, no app, Ajustes → Ler QR do OBS (ou digite o código). Câmera N usa a porta 9001+N.",
				OBS_TEXT_INFO);
	return props;
}

} // namespace

bool obs_module_load(void)
{
	WSADATA wsa;
	if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0)
		return false;
	pairing::load();
	static obs_source_info info{};
	info.id = "lancam_source";
	info.type = OBS_SOURCE_TYPE_INPUT;
	info.output_flags = OBS_SOURCE_ASYNC_VIDEO | OBS_SOURCE_AUDIO | OBS_SOURCE_DO_NOT_DUPLICATE;
	info.get_name = [](void *) { return "LanCam (celular)"; };
	info.create = create;
	info.destroy = destroy;
	info.update = update;
	info.get_properties = properties;
	info.video_tick = tick;
	info.get_defaults = [](obs_data_t *settings) {
		obs_data_set_default_int(settings, "camera", 1);
		obs_data_set_default_bool(settings, "sync", true);
	};
	info.icon_type = OBS_ICON_TYPE_CAMERA;
	obs_register_source(&info);
	avsync::registerFilter();
	if (char *path = obs_module_config_path("sincronia.json")) {
		avsync::load(path);
		bfree(path);
	}
	panel.sync = syncJson;
	panel.syncCommand = syncCommand;

	panel.cameras = camerasJson;
	panel.command = queueCommand;
	panel.qr = pairingQr;
	if (panel.start())
		LOG(LOG_INFO, "painel das câmeras em http://127.0.0.1:%u", PanelServer::PORT);
	else
		LOG(LOG_WARNING, "painel indisponível: porta %u ocupada", PanelServer::PORT);
	return true;
}

void obs_module_unload(void)
{
	panel.stop();
	WSACleanup();
}
