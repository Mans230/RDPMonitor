"""Run as Windows Local Service. Only encrypted samples enter the document root."""
from pathlib import Path
import time

import psutil
from cryptography.hazmat.primitives import serialization
from telemetry import sample, seal


def main():
    proc = psutil.Process()
    proc.cpu_affinity([0])
    proc.nice(psutil.BELOW_NORMAL_PRIORITY_CLASS)
    root = Path(__file__).resolve().parent
    key = serialization.load_pem_private_key((root/"signing.key").read_bytes(), password=None)
    phone = (root/"phone.der").read_bytes()
    target = root/"public"/"reading.txt"
    tmp = target.with_suffix(".tmp")
    while True:
        packet = seal("direct", phone, key, sample())
        try:
            tmp.write_text(packet, encoding="ascii")
            tmp.replace(target)
        except PermissionError:
            # A reader can temporarily hold the destination open on Windows.
            time.sleep(1)
            continue
        time.sleep(10)


if __name__ == "__main__":
    main()