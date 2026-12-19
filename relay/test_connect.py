import base64
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from cryptography.hazmat.primitives.asymmetric import rsa, ec
from cryptography.hazmat.primitives import serialization as ser
from connector import seal, origin, sample
from server import create


def keys():
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    pub = key.public_key().public_bytes(ser.Encoding.DER, ser.PublicFormat.SubjectPublicKeyInfo)
    return key, pub, base64.b64encode(pub).decode(), hashlib.sha256(pub).hexdigest()


class Connect(unittest.TestCase):
    def setUp(self):
        def verify(token, transport, audience):
            if token == "expired":
                raise ValueError()
            aud, sub = token.split(":")
            return dict(aud=aud, sub=sub)
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.now = 100
        self.client = create(str(Path(folder.name)/"test.db"), "desktop", "phone",
                             verify, lambda: self.now).test_client()
        self.vm = self.post("enroll", "desktop:one", name="Windows").json
        self.secret = self.vm["secret"]
        self.key, self.pub, self.encoded, self.fp = keys()

    def post(self, path, token, **data):
        return self.client.post("/v1/"+path, json=data, headers={"Authorization":"Bearer "+token})

    def discover(self, account="one"):
        return self.post("discover", "phone:"+account, pub=self.encoded).json["servers"]

    def test_isolation(self):
        self.assertEqual(self.discover("two"), [])
        self.assertFalse(self.discover()[0]["online"])
        self.assertEqual(self.post("publish","phone:one",packets={}).status_code,401)
        self.assertEqual(self.post("discover","desktop:one",pub=self.encoded).status_code,401)
        self.assertEqual(self.post("enroll","phone:one",name="fake").status_code,401)
        self.assertEqual(self.post("discover","expired",pub=self.encoded).status_code,401)
        self.assertEqual(self.post("discover","phone:one",pub="bad").status_code,400)

    def test_delivery_offline_revocation(self):
        self.assertIsNone(self.discover()[0]["packet"])
        phones = self.client.get("/v1/phones", headers={"Authorization":"Bearer "+self.secret}).json["phones"]
        self.assertEqual(phones, {self.fp:self.encoded})
        packet = seal(self.vm["vm"],self.pub,ec.generate_private_key(ec.SECP256R1()),sample())
        self.post("publish",self.secret,packets={self.fp:packet})
        self.assertEqual(self.discover()[0]["packet"],packet)
        self.assertIsNone(self.post("discover","phone:one",pub=keys()[2]).json["servers"][0]["packet"])
        self.now += 45
        self.assertTrue(self.discover()[0]["online"])
        self.now += 1
        self.assertFalse(self.discover()[0]["online"])
        self.post("revoke",self.secret,fingerprint=self.fp)
        self.post("publish",self.secret,packets={self.fp:packet})
        self.assertEqual(self.discover(),[])

    def test_origin(self):
        for url in ("http://example.org","https://user@example.org","https://example.org/path"):
            with self.assertRaises(ValueError):
                origin(url)


if __name__ == "__main__":
    unittest.main()