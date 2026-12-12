// Servidor HTTP mínimo do painel, só para o próprio PC (127.0.0.1).
// O OBS o mostra como "dock de navegador"; os celulares não falam com ele.
#pragma once

#include <winsock2.h>
#include <ws2tcpip.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cstdlib>
#include <functional>
#include <string>
#include <thread>

#include "painel_html.h" // gerado pelo compilar.ps1 a partir de painel.html

class PanelServer {
public:
	static constexpr uint16_t PORT = 9020;

	// cameras: JSON com todas as câmeras. command: entrega um comando à câmera N; falso se não deu.
	std::function<std::string()> cameras;
	std::function<bool(int, const std::string &)> command;
	// QR de pareamento da câmera N, em SVG; vazio se não der.
	std::function<std::string(int)> qr;
	// Sincronia de áudio: estado em JSON e pedidos do painel.
	std::function<std::string()> sync;
	std::function<bool(const std::string &)> syncCommand;

	bool start()
	{
		SOCKET s = socket(AF_INET, SOCK_STREAM, 0);
		if (s == INVALID_SOCKET)
			return false;
		sockaddr_in address{};
		address.sin_family = AF_INET;
		address.sin_port = htons(PORT);
		inet_pton(AF_INET, "127.0.0.1", &address.sin_addr);
		if (bind(s, reinterpret_cast<sockaddr *>(&address), sizeof(address)) != 0 || listen(s, 8) != 0) {
			closesocket(s);
			return false;
		}
		listener = s;
		thread = std::thread([this] { run(); });
		return true;
	}

	void stop()
	{
		SOCKET s = listener.exchange(INVALID_SOCKET);
		if (s != INVALID_SOCKET)
			closesocket(s);
		if (thread.joinable())
			thread.join();
	}

private:
	std::atomic<SOCKET> listener{INVALID_SOCKET};
	std::thread thread;

	void run()
	{
		SOCKET s;
		while ((s = listener) != INVALID_SOCKET) {
			SOCKET client = accept(s, nullptr, nullptr);
			if (client == INVALID_SOCKET)
				continue;
			// Um pedido por vez: conexão calada não pode segurar a fila.
			DWORD timeout = 500;
			setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<char *>(&timeout), sizeof(timeout));
			setsockopt(client, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<char *>(&timeout), sizeof(timeout));
			serve(client);
			shutdown(client, SD_SEND);
			closesocket(client);
		}
	}

	static std::string lower(std::string text)
	{
		std::transform(text.begin(), text.end(), text.begin(),
			       [](unsigned char c) { return char(std::tolower(c)); });
		return text;
	}

	// Valor de um cabeçalho, com o bloco já em minúsculas.
	static std::string header(const std::string &head, const std::string &name)
	{
		size_t at = head.find("\r\n" + name + ":");
		if (at == std::string::npos)
			return "";
		at += name.size() + 3;
		size_t end = head.find("\r\n", at);
		std::string value = head.substr(at, end - at);
		size_t first = value.find_first_not_of(' ');
		return first == std::string::npos ? "" : value.substr(first, value.find_last_not_of(' ') - first + 1);
	}

	static void reply(SOCKET client, const char *status, const char *type, const std::string &body)
	{
		std::string message = std::string("HTTP/1.1 ") + status + "\r\nContent-Type: " + type +
				      "; charset=utf-8\r\nContent-Length: " + std::to_string(body.size()) +
				      "\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n"
				      "Connection: close\r\n\r\n" +
				      body;
		size_t sent = 0;
		while (sent < message.size()) {
			int n = send(client, message.data() + sent, int(message.size() - sent), 0);
			if (n <= 0)
				return;
			sent += size_t(n);
		}
	}

	void serve(SOCKET client)
	{
		std::string request;
		char buffer[2048];
		size_t headEnd = std::string::npos;
		size_t length = 0;
		while (request.size() < 12288) {
			int got = recv(client, buffer, sizeof(buffer), 0);
			if (got <= 0)
				return;
			request.append(buffer, size_t(got));
			if (headEnd == std::string::npos) {
				headEnd = request.find("\r\n\r\n");
				if (headEnd == std::string::npos)
					continue;
				length = size_t(std::strtoul(
					header(lower(request.substr(0, headEnd + 2)), "content-length").c_str(), nullptr, 10));
				if (length > 1024)
					return reply(client, "413 Payload Too Large", "text/plain", "");
			}
			if (request.size() >= headEnd + 4 + length)
				break;
		}
		if (headEnd == std::string::npos || request.size() < headEnd + 4 + length)
			return;

		std::string head = lower(request.substr(0, headEnd + 2));
		// Outro site aberto no navegador não pode usar este servidor: o nome tem de ser o local
		// (contra DNS rebinding) e os comandos exigem um cabeçalho que ele não consegue mandar.
		std::string host = header(head, "host");
		std::string port = ":" + std::to_string(PORT);
		if (host != "127.0.0.1" + port && host != "localhost" + port)
			return reply(client, "403 Forbidden", "text/plain", "");

		std::string line = request.substr(0, request.find("\r\n"));
		if (line.rfind("GET / ", 0) == 0) {
			reply(client, "200 OK", "text/html",
			      std::string(reinterpret_cast<const char *>(PANEL_HTML), sizeof(PANEL_HTML)));
		} else if (line.rfind("GET /api/cameras ", 0) == 0) {
			reply(client, "200 OK", "application/json", cameras());
		} else if (line.rfind("GET /api/sync ", 0) == 0) {
			reply(client, "200 OK", "application/json", sync());
		} else if (line.rfind("POST /api/sync ", 0) == 0) {
			if (header(head, "x-lancam") != "1")
				return reply(client, "403 Forbidden", "text/plain", "");
			bool ok = syncCommand(request.substr(headEnd + 4, length));
			reply(client, ok ? "200 OK" : "409 Conflict", "text/plain", "");
		} else if (line.rfind("GET /api/qr?camera=", 0) == 0) {
			// Leva o código de pareamento: o cabeçalho impede outro site de pedir a imagem.
			if (header(head, "x-lancam") != "1")
				return reply(client, "403 Forbidden", "text/plain", "");
			std::string svg = qr(std::atoi(line.c_str() + 19));
			reply(client, svg.empty() ? "409 Conflict" : "200 OK", "image/svg+xml", svg);
		} else if (line.rfind("POST /api/command?camera=", 0) == 0) {
			if (header(head, "x-lancam") != "1")
				return reply(client, "403 Forbidden", "text/plain", "");
			int camera = std::atoi(line.c_str() + 25);
			bool ok = command(camera, request.substr(headEnd + 4, length));
			reply(client, ok ? "200 OK" : "409 Conflict", "text/plain", "");
		} else {
			reply(client, "404 Not Found", "text/plain", "");
		}
	}
};
