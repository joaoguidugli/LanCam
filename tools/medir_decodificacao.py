"""Mede o atraso até o quadro estar DECODIFICADO no PC, em um modo de decodificação.

Uso: python medir_decodificacao.py software|hardware|hardware-baixo-atraso [segundos]
Usa as portas 9000 e 9001 (feche a Fonte de mídia do OBS). Depois toque em Iniciar no app.
"""
import re
import struct
import subprocess
import sys
import threading
import time

from medir_atraso import AQUECIMENTO, resumo
from receptor import responder_relogio

MODOS = {
    "software": [],
    "software-baixo-atraso": ["-flags", "low_delay"],
    "hardware": ["-hwaccel", "d3d11va"],
    "hardware-baixo-atraso": ["-hwaccel", "d3d11va", "-flags", "low_delay"],
}


def medir(modo, segundos):
    threading.Thread(target=responder_relogio, daemon=True).start()
    ffmpeg = subprocess.Popen([
        "ffmpeg", "-hide_banner", "-nostats", "-loglevel", "info",
        "-fflags", "nobuffer", "-probesize", "500000", "-analyzeduration", "0",
        *MODOS[modo],
        "-i", "srt://0.0.0.0:9000?mode=listener&latency=40000",
        "-map", "0:v:0", "-fps_mode", "passthrough", "-vf", "showinfo=checksum=0", "-f", "null", "-",
    ], stderr=subprocess.PIPE, text=True, errors="replace")

    amostras, inicio = [], None
    for linha in ffmpeg.stderr:
        agora = time.time_ns() // 1000
        achado = re.search(r"User Data=([0-9a-f]{72})", linha)
        if not achado:
            continue
        inicio = inicio or agora
        _, _, _, captura_pc, _, codificado = struct.unpack(">IQQQII", bytes.fromhex(achado[1]))
        if captura_pc and agora - inicio > AQUECIMENTO * 1_000_000:
            amostras.append(((agora - captura_pc) / 1000, codificado / 1000))
        if agora - inicio > (AQUECIMENTO + segundos) * 1_000_000:
            break
    ffmpeg.kill()
    return amostras


if __name__ == "__main__":
    modo = sys.argv[1]
    amostras = medir(modo, int(sys.argv[2]) if len(sys.argv) > 2 else 15)
    if not amostras:
        sys.exit("Nenhum quadro com relógio do PC.")
    print(f"{modo}: {len(amostras)} quadros")
    resumo("TOTAL até decodificado", [t for t, _ in amostras])
