"""Experimento: atraso com quadros direto por TCP (porta 9002), cada um precedido do tamanho.

Uso: python medir_tcp.py [segundos]
Com a variável PC_SALVAR=arquivo, grava o vídeo recebido (Annex-B) para conferência.
"""
import hmac
import os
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


def codigo_pareamento():
    """O da variável LANCAM_CODIGO ou o que o plugin guardou neste PC."""
    arquivo = os.path.join(os.environ.get("APPDATA", ""), "obs-studio", "plugin_config", "lancam", "pareamento.txt")
    codigo = os.environ.get("LANCAM_CODIGO") or open(arquivo, encoding="ascii").read()
    return codigo.replace("-", "").strip().upper().encode()


def parear(conexao, codigo):
    """O lado do plugin no pareamento (docs/protocolo-video.md). Falso se o celular não provar."""
    if ler(conexao, 4) != b"PCV3":
        return False
    celular, pc = ler(conexao, 16), os.urandom(16)
    desafio = b"\x84" + pc + hmac.digest(codigo, b"pc" + celular + pc, "sha256")
    conexao.sendall(struct.pack(">I", len(desafio)) + desafio)
    if struct.unpack(">I", ler(conexao, 4))[0] != 33:
        return False
    resposta = ler(conexao, 33)
    return resposta[0] == 5 and hmac.compare_digest(resposta[1:], hmac.digest(codigo, b"cel" + celular + pc, "sha256"))


def medir(segundos):
    threading.Thread(target=responder_relogio, daemon=True).start()
    servidor = socket.create_server(("0.0.0.0", 9002))
    servidor.settimeout(30)
    amostras, inicio, recebidos = [], None, 0
    salvar = open(os.environ["PC_SALVAR"], "wb") if os.environ.get("PC_SALVAR") else None
    while inicio is None:  # a ligação em espera do app não traz vídeo
        conexao, _ = servidor.accept()
        amostras, inicio, recebidos = receber(conexao, segundos, salvar)
        conexao.close()
    if salvar:
        salvar.close()
    print(f"bitrate recebido: {recebidos * 8 / segundos / 1e6:.1f} Mbps")
    return amostras


def receber(conexao, segundos, salvar):
    amostras, inicio, recebidos = [], None, 0
    try:
        if not parear(conexao, codigo_pareamento()):
            sys.exit("O celular não provou o código de pareamento.")
        while True:
            mensagem = ler(conexao, struct.unpack(">I", ler(conexao, 4))[0])
            tipo, quadro = mensagem[0], mensagem[1:]
            if tipo == 1:
                print("apresentação:", quadro.decode())
                resposta = b'\x81{"protocolo":2}'
                conexao.sendall(struct.pack(">I", len(resposta)) + resposta)
            if tipo != 2:
                continue
            if salvar:
                salvar.write(quadro)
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
    return amostras, inicio, recebidos


if __name__ == "__main__":
    amostras = medir(int(sys.argv[1]) if len(sys.argv) > 1 else 20)
    if not amostras:
        sys.exit("Nenhum quadro com relógio do PC.")
    print(f"{len(amostras)} quadros")
    resumo("codificado -> chegou ao PC", [t - c for t, c in amostras])
    resumo("TOTAL até chegar ao PC", [t for t, _ in amostras])
