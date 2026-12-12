// Segura os quadros de uma câmera até a hora de mostrar, para todas as câmeras exibirem o mesmo
// instante com o mesmo atraso.
#pragma once

#include <obs-module.h>
#include <util/platform.h>

extern "C" {
#include <libavutil/frame.h>
}

#include <condition_variable>
#include <deque>
#include <mutex>
#include <thread>

// Entrega um quadro decodificado (em memória comum) ao OBS.
inline void showFrame(obs_source_t *source, const AVFrame *image)
{
	obs_source_frame out{};
	out.width = uint32_t(image->width);
	out.height = uint32_t(image->height);
	out.timestamp = os_gettime_ns();
	if (image->format == AV_PIX_FMT_NV12)
		out.format = VIDEO_FORMAT_NV12;
	else if (image->format == AV_PIX_FMT_YUV420P)
		out.format = VIDEO_FORMAT_I420;
	else
		return;
	for (int i = 0; i < 3 && image->data[i]; i++) {
		out.data[i] = image->data[i];
		out.linesize[i] = uint32_t(image->linesize[i]);
	}
	video_format_get_parameters_for_format(VIDEO_CS_709, VIDEO_RANGE_PARTIAL, out.format, out.color_matrix,
					       out.color_range_min, out.color_range_max);
	obs_source_output_video(source, &out);
}

class FrameHolder {
public:
	void start(obs_source_t *target)
	{
		source = target;
		running = true;
		worker = std::thread([this] { run(); });
	}

	void stop()
	{
		{
			std::lock_guard<std::mutex> guard(lock);
			running = false;
		}
		changed.notify_all();
		if (worker.joinable())
			worker.join();
		clear();
	}

	// Guarda uma referência ao quadro, para mostrar em "due" (relógio os_gettime_ns).
	void push(const AVFrame *image, uint64_t due)
	{
		AVFrame *kept = av_frame_clone(image);
		if (!kept)
			return;
		{
			std::lock_guard<std::mutex> guard(lock);
			if (queue.size() >= LIMIT) {
				av_frame_free(&queue.front().image);
				queue.pop_front();
			}
			queue.push_back({kept, due});
		}
		changed.notify_all();
	}

	// Descarta o que está esperando. Ao voltar, nenhum quadro antigo ainda será mostrado.
	void clear()
	{
		{
			std::lock_guard<std::mutex> guard(lock);
			generation++;
			for (Held &held : queue)
				av_frame_free(&held.image);
			queue.clear();
		}
		std::lock_guard<std::mutex> wait(showing);
	}

private:
	struct Held {
		AVFrame *image;
		uint64_t due;
	};
	static constexpr size_t LIMIT = 40;
	static constexpr uint64_t FINE_NS = 3000000; // o fim da espera é feito com o relógio preciso

	obs_source_t *source = nullptr;
	std::mutex lock;
	std::mutex showing;
	std::condition_variable changed;
	std::deque<Held> queue;
	std::thread worker;
	bool running = false;
	unsigned generation = 0;

	void run()
	{
		std::unique_lock<std::mutex> guard(lock);
		while (running) {
			if (queue.empty()) {
				changed.wait(guard);
				continue;
			}
			uint64_t due = queue.front().due;
			uint64_t now = os_gettime_ns();
			if (due > now + FINE_NS) {
				changed.wait_for(guard, std::chrono::nanoseconds(due - now - FINE_NS));
				continue;
			}
			Held held = queue.front();
			queue.pop_front();
			unsigned wanted = generation;
			guard.unlock();
			os_sleepto_ns(held.due);
			{
				std::lock_guard<std::mutex> busy(showing);
				bool current;
				{
					std::lock_guard<std::mutex> check(lock);
					current = wanted == generation;
				}
				if (current)
					showFrame(source, held.image);
			}
			av_frame_free(&held.image);
			guard.lock();
		}
	}
};
