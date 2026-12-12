// Testa a medição de atraso entre dois áudios com sinais de atraso conhecido.
// Compilar (no prompt do Visual Studio): cl /EHsc /O2 /std:c++17 /utf-8 testar_correlacao.cpp
#include "../obs-plugin/correlacao.h"

#include <cstdio>
#include <random>

namespace {

constexpr double SOURCE_RATE = 48000;

// "Fala": rajadas de ruído filtrado com pausas.
std::vector<float> speech(double seconds, unsigned seed)
{
	std::mt19937 random(seed);
	std::uniform_real_distribution<float> noise(-1, 1);
	std::vector<float> out(size_t(seconds * SOURCE_RATE));
	float smooth = 0, level = 0;
	for (size_t i = 0; i < out.size(); i++) {
		if (i % 4800 == 0)
			level = random() % 3 == 0 ? 0.0f : 0.05f + 0.25f * float(random() % 100) / 100.0f;
		smooth += 0.35f * (noise(random) - smooth);
		out[i] = smooth * level;
	}
	return out;
}

// O mesmo som ouvido por um microfone: atrasado, mais fraco, com eco e ruído próprio.
std::vector<float> heard(const std::vector<float> &sound, double delayMs, float gain, float echo, float hiss,
			 unsigned seed)
{
	std::mt19937 random(seed);
	std::uniform_real_distribution<float> noise(-hiss, hiss);
	long delay = long(delayMs / 1000 * SOURCE_RATE);
	long echoDelay = long(0.023 * SOURCE_RATE);
	std::vector<float> out(sound.size());
	for (long i = 0; i < long(sound.size()); i++) {
		float direct = i - delay >= 0 && i - delay < long(sound.size()) ? sound[i - delay] : 0;
		float late = i - delay - echoDelay >= 0 && i - delay - echoDelay < long(sound.size())
				     ? sound[i - delay - echoDelay]
				     : 0;
		out[i] = gain * (direct + echo * late) + noise(random);
	}
	return out;
}

// Entrega em blocos, com a hora de cada um oscilando alguns milissegundos.
align::Track track(const std::vector<float> &audio, double start, double jitterMs, unsigned seed)
{
	std::mt19937 random(seed);
	std::uniform_real_distribution<double> jitter(-jitterMs / 1000, jitterMs / 1000);
	align::Track out;
	for (size_t at = 0; at < audio.size(); at += 1024) {
		size_t count = std::min<size_t>(1024, audio.size() - at);
		out.add(audio.data() + at, count, SOURCE_RATE, start + double(at) / SOURCE_RATE + jitter(random));
	}
	return out;
}

int failures = 0;

void check(const char *name, bool ok, const align::Result &r)
{
	printf("%s  %-44s atraso %8.2f ms, clareza %.2f\n", ok ? "ok    " : "FALHOU", name, r.lagMs, r.clarity);
	failures += !ok;
}

} // namespace

int main()
{
	std::vector<float> sound = speech(8, 1);
	std::vector<float> phone = heard(sound, 0, 0.5f, 0.2f, 0.004f, 2);
	align::Track reference = track(phone, 1000.0, 0.3, 3);

	for (double expected : {0.0, 12.0, 47.5, 180.0, -60.0}) {
		align::Track desk = track(heard(sound, 0, 0.9f, 0.4f, 0.006f, 4), 1000.0 + expected / 1000, 2.0, 5);
		align::Result r = align::measure(reference, desk);
		char name[64];
		snprintf(name, sizeof(name), "atraso de %.1f ms nas horas", expected);
		check(name, r.outcome == align::Outcome::Ok && std::fabs(r.lagMs - expected) < 1.5, r);
	}
	{
		// Atraso dentro do próprio som, com os dois começando em horas diferentes.
		align::Track desk = track(heard(sound, 85, 0.3f, 0.3f, 0.006f, 6), 1000.0, 1.0, 7);
		align::Result r = align::measure(reference, desk);
		check("atraso de 85 ms no som", r.outcome == align::Outcome::Ok && std::fabs(r.lagMs - 85) < 1.5, r);
	}
	{
		align::Track desk = track(heard(sound, 30, -0.7f, 0.2f, 0.004f, 8), 1000.0, 1.0, 9);
		align::Result r = align::measure(reference, desk);
		check("polaridade invertida, 30 ms", r.outcome == align::Outcome::Ok && std::fabs(r.lagMs - 30) < 1.5, r);
	}
	{
		align::Track other = track(speech(8, 99), 1000.0, 1.0, 10);
		align::Result r = align::measure(reference, other);
		check("sons diferentes: tem de recusar", r.outcome == align::Outcome::Unclear, r);
	}
	{
		align::Track quiet = track(std::vector<float>(size_t(8 * SOURCE_RATE), 0.0f), 1000.0, 0.0, 11);
		align::Result r = align::measure(reference, quiet);
		check("silêncio: tem de recusar", r.outcome == align::Outcome::Silent, r);
	}
	{
		align::Track brief = track(speech(1, 1), 1000.0, 0.0, 12);
		align::Result r = align::measure(reference, brief);
		check("trecho curto: tem de recusar", r.outcome == align::Outcome::TooShort, r);
	}
	printf("%d falha(s)\n", failures);
	return failures != 0;
}
