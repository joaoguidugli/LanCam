"""Receptor de teste: responde à sincronia de relógio (UDP 9001) e grava o SRT (porta 9000).

Uso: python receptor.py saida.ts [segundos]
Precisa do ffmpeg no PATH. Para uso normal no OBS, rode com --so-relogio.
"""
import socket
import struct
import subprocess
import sys
import threading
import time


def responder_relogio():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.bind(("0.0.0.0", 9001))
    while True:
        data, addr = s.recvfrom(64)
        if len(data) == 12 and data[:4] == b"PCTQ":
            s.sendto(b"PCTR" + data[4:] + struct.pack(">Q", time.time_ns() // 1000), addr)


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    if sys.argv[1] == "--so-relogio":
        print("Respondendo a hora na porta UDP 9001. Ctrl+C para sair.")
        responder_relogio()

    threading.Thread(target=responder_relogio, daemon=True).start()
    segundos = sys.argv[2] if len(sys.argv) > 2 else "15"
    subprocess.run([
        "ffmpeg", "-hide_banner", "-loglevel", "warning", "-y",
        "-i", "srt://0.0.0.0:9000?mode=listener&latency=40000",
        "-t", segundos, "-c", "copy", sys.argv[1],
    ], check=True)
