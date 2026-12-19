"""Generate disposable interoperability data only, never use a real device key."""
from test_connect import keys, seal, ser, ec, hashlib, base64, Path

key, pub, _, _ = keys()
signer = ec.generate_private_key(ec.SECP256R1())
packet = seal("fixture", pub, signer, dict(ts=1000, cpu=42.5, ram=65, disks={"C":33}, uptime=60))
pin = hashlib.sha256(base64.b64decode(packet.split(".")[0])).hexdigest()[:24]
private = key.private_bytes(ser.Encoding.DER, ser.PrivateFormat.PKCS8, ser.NoEncryption())
path = Path(__file__).resolve().parents[1]/"android/app/src/test/resources/relay-fixture.txt"
path.parent.mkdir(parents=True, exist_ok=True)
path.write_text("\n".join([base64.b64encode(private).decode(), pin, packet]), encoding="ascii")