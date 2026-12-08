"""Lê a hora de captura gravada em um arquivo recebido da PonteCam (docs/protocolo-tempo.md).

Uso: python ler_tempo.py recebido.ts
"""
import struct
import subprocess
import sys

UUID = b"PonteCam-tempo-1"


def ler(caminho):
    es = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", caminho, "-map", "0:v:0", "-c", "copy", "-f", "hevc", "-"],
        check=True, capture_output=True).stdout
    quadros = []
    for nal in es.split(b"\x00\x00\x01"):
        if len(nal) > 2 and (nal[0] >> 1) & 0x3F == 39:
            rbsp = nal.replace(b"\x00\x00\x03", b"\x00\x00")
            i = rbsp.find(UUID)
            if i >= 0:
                quadros.append(struct.unpack_from(">IQQQI", rbsp, i + 16))
    return quadros


if __name__ == "__main__":
    quadros = ler(sys.argv[1])
    if not quadros:
        sys.exit("Nenhuma hora de captura encontrada.")
    sinc = [q for q in quadros if q[3]]
    print(f"quadros com hora: {len(quadros)}; com relógio do PC: {len(sinc)}")
    saltos = sum(1 for a, b in zip(quadros, quadros[1:]) if b[0] != a[0] + 1)
    print(f"falhas na numeração: {saltos}")
    if sinc:
        passos = [(b[3] - a[3]) / 1000 for a, b in zip(sinc, sinc[1:])]
        rtt = sorted(q[4] / 1000 for q in sinc)
        print(f"intervalo entre capturas: {min(passos):.2f} a {max(passos):.2f} ms")
        print(f"ida e volta da sincronia: {rtt[0]:.1f} a {rtt[-1]:.1f} ms")
        print(f"relógio do PC menos relógio do celular: {(sinc[-1][3] - sinc[-1][2]) / 1000:.1f} ms")
