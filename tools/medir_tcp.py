"""Experimento: atraso com quadros direto por TCP (porta 9002), cada um precedido do tamanho.

Uso: python medir_tcp.py [segundos]
"""
import socket
import struct
import sys
import threading
import time

from medir_atraso import AQUECIMENTO, UUID, resumo
from receptor import responder_relogio


def ler(conexao, n):
    partes = bytearray()
    while len(partes) < n:
        bloco = conexao.recv(n - len(partes))
        if not bloco:
            raise ConnectionError
        partes += bloco
    return bytes(partes)


def medir(segundos):
    threading.Thread(target=responder_relogio, daemon=True).start()
    servidor = socket.create_server(("0.0.0.0", 9002))
    servidor.settimeout(30)
    conexao, _ = servidor.accept()
    amostras, inicio, recebidos = [], None, 0
    try:
        ler(conexao, 4)  # "PCV1"
        while True:
            quadro = ler(conexao, struct.unpack(">I", ler(conexao, 4))[0])
            agora = time.time_ns() // 1000
            inicio = inicio or agora
            decorrido = agora - inicio
            if decorrido > AQUECIMENTO * 1_000_000:
                recebidos += len(quadro)
                i = quadro.find(UUID)
                campos = quadro[i + 16:i + 64].replace(b"\x00\x00\x03", b"\x00\x00")
                _, _, _, captura_pc, _, codificado = struct.unpack_from(">IQQQII", campos)
                if captura_pc:
                    amostras.append(((agora - captura_pc) / 1000, codificado / 1000))
            if decorrido > (AQUECIMENTO + segundos) * 1_000_000:
                break
    except ConnectionError:
        pass
    conexao.close()
    print(f"bitrate recebido: {recebidos * 8 / segundos / 1e6:.1f} Mbps")
    return amostras


if __name__ == "__main__":
    amostras = medir(int(sys.argv[1]) if len(sys.argv) > 1 else 20)
    if not amostras:
        sys.exit("Nenhum quadro com relógio do PC.")
    print(f"{len(amostras)} quadros")
    resumo("codificado -> chegou ao PC", [t - c for t, c in amostras])
    resumo("TOTAL até chegar ao PC", [t for t, _ in amostras])
