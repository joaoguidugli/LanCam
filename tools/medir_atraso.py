"""Mede o atraso de cada quadro, do início da exposição até ele chegar inteiro ao PC.

Uso: python medir_atraso.py [segundos]   (feche a Fonte de mídia do OBS; usa as portas 9000 e 9001)
Depois toque em Iniciar no app.

Inclui câmera, codificador, rede, buffer SRT e a separação do MPEG-TS pelo FFmpeg.
Não inclui decodificação, composição do OBS nem o monitor.
Variáveis: PC_BUFFER_MS (buffer SRT), PC_CODEC=h264 (padrão hevc), PC_SALVAR=arquivo.
"""
import os
import statistics
import struct
import subprocess
import sys
import threading
import time

from receptor import responder_relogio

UUID = b"LanCam-tempo-001"
AQUECIMENTO = 5  # segundos iniciais descartados


def medir(segundos):
    threading.Thread(target=responder_relogio, daemon=True).start()
    ffmpeg = subprocess.Popen([
        "ffmpeg", "-hide_banner", "-loglevel", "error",
        "-fflags", "nobuffer", "-flags", "low_delay", "-probesize", "500000", "-analyzeduration", "0",
        "-i", f"srt://0.0.0.0:9000?mode=listener&latency={int(os.environ.get('PC_BUFFER_MS', 40)) * 1000}",
        "-map", "0:v:0", "-c", "copy", "-flush_packets", "1", "-f", os.environ.get("PC_CODEC", "hevc"), "-",
    ], stdout=subprocess.PIPE)
    print("Esperando o app. Toque em Iniciar.", flush=True)

    amostras, resto, inicio = [], b"", None
    recebidos = 0
    salvar = open(os.environ["PC_SALVAR"], "wb") if os.environ.get("PC_SALVAR") else None
    while True:
        bloco = ffmpeg.stdout.read1(1 << 20)
        agora = time.time_ns() // 1000
        if not bloco:
            break
        inicio = inicio or agora
        if salvar:
            salvar.write(bloco)
        dados = resto + bloco
        if agora - inicio > AQUECIMENTO * 1_000_000:
            recebidos += len(bloco)
        pos = 0
        while (i := dados.find(UUID, pos)) >= 0 and len(dados) >= i + 64:
            campos = dados[i + 16:i + 64].replace(b"\x00\x00\x03", b"\x00\x00")
            _, _, _, captura_pc, _, codificado = struct.unpack_from(">IQQQII", campos)
            if captura_pc and agora - inicio > AQUECIMENTO * 1_000_000:
                amostras.append(((agora - captura_pc) / 1000, codificado / 1000))
            pos = i + 16
        resto = dados[max(pos, len(dados) - 63):]
        if agora - inicio > (AQUECIMENTO + segundos) * 1_000_000:
            break
    ffmpeg.kill()
    print(f"bitrate recebido: {recebidos * 8 / segundos / 1e6:.1f} Mbps")
    return amostras


def resumo(nome, valores):
    v = sorted(valores)
    print(f"{nome:<28} mediana {statistics.median(v):6.1f} ms   "
          f"95% abaixo de {v[int(len(v) * 0.95)]:6.1f} ms   mín {v[0]:6.1f}")


if __name__ == "__main__":
    amostras = medir(int(sys.argv[1]) if len(sys.argv) > 1 else 20)
    if not amostras:
        sys.exit("Nenhum quadro com relógio do PC.")
    print(f"{len(amostras)} quadros")
    resumo("exposição -> codificado", [c for _, c in amostras])
    resumo("codificado -> chegou ao PC", [t - c for t, c in amostras])
    resumo("TOTAL até chegar ao PC", [t for t, _ in amostras])
