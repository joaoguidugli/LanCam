// Descobre quanto um áudio está atrasado em relação a outro que ouviu o mesmo som (GCC-PHAT).
// Sem dependências do OBS, para poder ser testado sozinho (tools/testar_correlacao.cpp).
#pragma once

#include <algorithm>
#include <cmath>
#include <complex>
#include <cstddef>
#include <vector>

namespace align {

constexpr double RATE = 8000; // basta para localizar o som e deixa a conta leve

// Um áudio mono, reduzido a 8 kHz, com a hora em que começou.
class Track {
public:
	// "time": hora (em segundos) da primeira amostra do bloco.
	void add(const float *mono, size_t count, double rate, double time)
	{
		if (count == 0 || rate < RATE)
			return;
		// Cada bloco dá uma estimativa do início; a mediana ignora a oscilação das horas.
		starts.push_back(time - double(received) / rate);
		received += count;
		for (size_t i = 0; i < count; i++) {
			sum += mono[i];
			summed++;
			phase += RATE / rate;
			if (phase >= 1) {
				phase -= 1;
				samples.push_back(float(sum / summed));
				sum = 0;
				summed = 0;
			}
		}
	}

	double seconds() const { return double(samples.size()) / RATE; }

	double start() const
	{
		if (starts.empty())
			return 0;
		std::vector<double> sorted = starts;
		std::nth_element(sorted.begin(), sorted.begin() + sorted.size() / 2, sorted.end());
		return sorted[sorted.size() / 2];
	}

	void clear() { *this = Track(); }

	std::vector<float> samples;

private:
	std::vector<double> starts;
	size_t received = 0;
	double sum = 0;
	int summed = 0;
	double phase = 0;
};

enum class Outcome { Ok, TooShort, Silent, Unclear };

struct Result {
	Outcome outcome;
	double lagMs;   // quanto "late" está depois de "reference"
	double clarity; // quanto o pico escolhido se destaca do segundo
};

inline void fft(std::vector<std::complex<double>> &data, bool inverse)
{
	const size_t n = data.size();
	for (size_t i = 1, j = 0; i < n; i++) {
		size_t bit = n >> 1;
		for (; j & bit; bit >>= 1)
			j ^= bit;
		j ^= bit;
		if (i < j)
			std::swap(data[i], data[j]);
	}
	for (size_t length = 2; length <= n; length <<= 1) {
		double angle = (inverse ? 2 : -2) * 3.14159265358979323846 / double(length);
		std::complex<double> step(std::cos(angle), std::sin(angle));
		for (size_t i = 0; i < n; i += length) {
			std::complex<double> w(1);
			for (size_t k = 0; k < length / 2; k++) {
				std::complex<double> u = data[i + k];
				std::complex<double> v = data[i + k + length / 2] * w;
				data[i + k] = u + v;
				data[i + k + length / 2] = u - v;
				w *= step;
			}
		}
	}
}

inline Result measure(const Track &reference, const Track &late, double maxLagMs = 500)
{
	// O trecho em que os dois existem, na mesma linha do tempo.
	double from = std::max(reference.start(), late.start());
	double to = std::min(reference.start() + reference.seconds(), late.start() + late.seconds());
	if (to - from < 3)
		return {Outcome::TooShort, 0, 0};
	const size_t count = size_t((to - from) * RATE);
	const size_t skipA = size_t((from - reference.start()) * RATE + 0.5);
	const size_t skipB = size_t((from - late.start()) * RATE + 0.5);

	size_t n = 1;
	while (n < 2 * count)
		n <<= 1;
	std::vector<std::complex<double>> a(n), b(n);
	double energyA = 0, energyB = 0;
	for (size_t i = 0; i < count; i++) {
		double x = skipA + i < reference.samples.size() ? reference.samples[skipA + i] : 0;
		double y = skipB + i < late.samples.size() ? late.samples[skipB + i] : 0;
		a[i] = x;
		b[i] = y;
		energyA += x * x;
		energyB += y * y;
	}
	// Abaixo de -70 dB não há o que comparar.
	if (std::sqrt(energyA / count) < 0.0003 || std::sqrt(energyB / count) < 0.0003)
		return {Outcome::Silent, 0, 0};

	fft(a, false);
	fft(b, false);
	// Só a faixa da voz e das palmas; o peso reduzido do volume (PHAT) afina o pico e tolera
	// microfones com timbres diferentes.
	const size_t low = size_t(150 * double(n) / RATE);
	const size_t high = size_t(3500 * double(n) / RATE);
	std::vector<std::complex<double>> cross(n);
	for (size_t k = low; k <= high; k++) {
		std::complex<double> value = std::conj(a[k]) * b[k];
		double size = std::abs(value);
		if (size > 1e-12) {
			value /= std::pow(size, 0.8);
			cross[k] = value;
			cross[n - k] = std::conj(value);
		}
	}
	fft(cross, true);

	const long reach = long(maxLagMs / 1000 * RATE);
	const long apart = long(0.010 * RATE); // ecos próximos fazem parte do mesmo pico
	auto at = [&](long lag) { return std::abs(cross[size_t((lag + long(n)) % long(n))].real()); };
	long best = 0;
	double peak = 0;
	for (long lag = -reach; lag <= reach; lag++)
		if (at(lag) > peak) {
			peak = at(lag);
			best = lag;
		}
	double second = 0;
	for (long lag = -reach; lag <= reach; lag++)
		if (std::labs(lag - best) > apart)
			second = std::max(second, at(lag));
	double clarity = second > 0 ? peak / second : 0;

	// Ajuste entre duas amostras, pela forma do pico.
	double before = at(best - 1), after = at(best + 1);
	double bend = before - 2 * peak + after;
	double fraction = bend != 0 ? 0.5 * (before - after) / bend : 0;
	double lagMs = (double(best) + fraction) / RATE * 1000;

	if (clarity < 1.5 || std::labs(best) >= reach)
		return {Outcome::Unclear, lagMs, clarity};
	return {Outcome::Ok, lagMs, clarity};
}

} // namespace align
