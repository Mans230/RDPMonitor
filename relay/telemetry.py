"""Read-only measurements and per-device authenticated encryption."""
import base64
import json
import os
import time
import psutil
from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec, padding
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

def sample():
    disks = {}
    for part in psutil.disk_partitions():
        try:
            disks[part.mountpoint] = psutil.disk_usage(part.mountpoint).percent
        except OSError:
            continue
    return dict(ts=int(time.time()), cpu=psutil.cpu_percent(interval=0.25),
                ram=psutil.virtual_memory().percent, disks=disks, uptime=int(time.time()-psutil.boot_time()))


def seal(vm, pub, signing, data):
    key, iv = os.urandom(32), os.urandom(12)
    wrapped = ser.load_der_public_key(pub).encrypt(key, padding.OAEP(
        mgf=padding.MGF1(hashes.SHA1()), algorithm=hashes.SHA256(), label=None))
    cipher = AESGCM(key).encrypt(iv, json.dumps(data).encode(), vm.encode())
    body = wrapped + iv + cipher
    signature = signing.sign(vm.encode()+body, ec.ECDSA(hashes.SHA256()))
    public = signing.public_key().public_bytes(ser.Encoding.DER, ser.PublicFormat.SubjectPublicKeyInfo)
    return ".".join(base64.b64encode(x).decode() for x in (public, body, signature))


