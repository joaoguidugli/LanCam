// Pareamento: o celular e o plugin provam um ao outro que sabem o mesmo código, sem enviá-lo.
// Ver "Pareamento" em docs/protocolo-video.md. O código vale para todas as fontes deste PC.
#pragma once

#include <windows.h>
#include <bcrypt.h>

#include <obs-module.h>
#include <util/platform.h>

#include <array>
#include <atomic>
#include <mutex>
#include <string>

namespace pairing {

constexpr size_t LENGTH = 12;
constexpr size_t NONCE = 16;
constexpr size_t PROOF = 32;
// Sem letras e números que se confundem (0/O, 1/I/L). 31^12: cerca de 59 bits.
constexpr char ALPHABET[] = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

inline std::mutex lock;
inline std::string current;
inline std::atomic<int> generation{0}; // muda com o código: derruba quem está ligado

inline bool random(uint8_t *out, size_t size)
{
	return BCryptGenRandom(nullptr, out, ULONG(size), BCRYPT_USE_SYSTEM_PREFERRED_RNG) == 0;
}

inline std::string create()
{
	std::string code;
	const int letters = int(sizeof(ALPHABET)) - 1;
	while (code.size() < LENGTH) {
		uint8_t byte = 0;
		if (!random(&byte, 1))
			return "";
		if (byte < 256 / letters * letters) // sem favorecer as primeiras letras
			code += ALPHABET[byte % letters];
	}
	return code;
}

inline void save(const std::string &code)
{
	char *folder = obs_module_config_path("");
	char *file = obs_module_config_path("pareamento.txt");
	if (folder && file) {
		os_mkdirs(folder);
		os_quick_write_utf8_file(file, code.c_str(), code.size(), false);
	}
	bfree(folder);
	bfree(file);
}

// Lê o código guardado; na primeira vez, cria um.
inline void load()
{
	std::lock_guard<std::mutex> guard(lock);
	char *file = obs_module_config_path("pareamento.txt");
	char *text = file ? os_quick_read_utf8_file(file) : nullptr;
	if (text)
		current = std::string(text).substr(0, LENGTH);
	bfree(text);
	bfree(file);
	if (current.size() != LENGTH) {
		current = create();
		save(current);
	}
}

inline void renew()
{
	std::lock_guard<std::mutex> guard(lock);
	current = create();
	save(current);
	generation++;
}

// XXXX-XXXX-XXXX, para ler e digitar.
inline std::string shown()
{
	std::lock_guard<std::mutex> guard(lock);
	if (current.size() != LENGTH)
		return "indisponível";
	return current.substr(0, 4) + "-" + current.substr(4, 4) + "-" + current.substr(8, 4);
}

// HMAC-SHA256(código, rótulo + número do celular + número do PC).
inline bool proof(const char *label, const uint8_t *phone, const uint8_t *pc, std::array<uint8_t, PROOF> &out)
{
	std::string key;
	{
		std::lock_guard<std::mutex> guard(lock);
		key = current;
	}
	if (key.size() != LENGTH)
		return false;
	std::string data = label;
	data.append(reinterpret_cast<const char *>(phone), NONCE);
	data.append(reinterpret_cast<const char *>(pc), NONCE);
	return BCryptHash(BCRYPT_HMAC_SHA256_ALG_HANDLE, reinterpret_cast<PUCHAR>(key.data()), ULONG(key.size()),
			  reinterpret_cast<PUCHAR>(data.data()), ULONG(data.size()), out.data(), ULONG(out.size())) == 0;
}

// Comparação em tempo constante.
inline bool same(const uint8_t *a, const uint8_t *b)
{
	uint8_t difference = 0;
	for (size_t i = 0; i < PROOF; i++)
		difference |= uint8_t(a[i] ^ b[i]);
	return difference == 0;
}

} // namespace pairing
