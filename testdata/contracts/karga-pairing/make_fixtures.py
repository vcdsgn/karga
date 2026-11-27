#!/usr/bin/env python3
"""Generate the Karga pairing v1 fixtures (docs/contracts/karga-pairing.md).

Keys are SYNTHETIC: each seed is sha256 of a public label, so anyone can
regenerate them and nothing here is a credential. Never reuse them for a
real device.

Run from the repository root:
    python3 testdata/contracts/karga-pairing/make_fixtures.py
Writes testdata/contracts/karga-pairing/pairing-v1.json and self-checks it.
"""

import base64
import hashlib
import json
import re
import sys
from pathlib import Path

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

OUT = Path(__file__).with_name("pairing-v1.json")
DOMAIN = b"karga-pair-v1"
LEGACY_DOMAIN = b"vexline-hs1"


def key_from_label(label: str) -> Ed25519PrivateKey:
    return Ed25519PrivateKey.from_private_bytes(hashlib.sha256(label.encode()).digest())


def pub_b64(key: Ed25519PrivateKey) -> str:
    raw = key.public_key().public_bytes_raw()
    return base64.b64encode(raw).decode()


def nonce_for(label: str) -> str:
    # 32 bytes, base64url without padding -> always 43 characters.
    raw = hashlib.sha256(("nonce:" + label).encode()).digest()
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def sign(key: Ed25519PrivateKey, domain: bytes, nonce_text: str) -> str:
    return base64.b64encode(key.sign(domain + nonce_text.encode())).decode()


def body(name, key, nonce_text, sig, version=1):
    return {
        "v": version,
        "name": name,
        "pubkey_b64": pub_b64(key),
        "nonce_b64": nonce_text,
        "sig_b64": sig,
    }


DEVICE_A = key_from_label("karga-fixture-device-a")
DEVICE_B = key_from_label("karga-fixture-device-b")
NONCE = nonce_for("session-1")
NAME = "phone-fixture"
HOST = "192.0.2.10"  # RFC 5737 documentation address
PORT = 8904
URI = f"karga-pair://{HOST}:{PORT}/{NAME}/{NONCE}?v=1"
GOOD_SIG = sign(DEVICE_A, DOMAIN, NONCE)


def build() -> dict:
    valid_body = body(NAME, DEVICE_A, NONCE, GOOD_SIG)
    wrong_key_sig = sign(DEVICE_B, DOMAIN, NONCE)
    legacy_sig = sign(DEVICE_A, LEGACY_DOMAIN, NONCE)
    decoded_sig = base64.b64encode(
        DEVICE_A.sign(DOMAIN + base64.urlsafe_b64decode(NONCE + "=")),
    ).decode()
    other_nonce = nonce_for("session-2")
    return {
        "contract": "karga-pair",
        "version": 1,
        "scope": "QR pairing: karga-pair:// payload and POST /v1/pair join. Legacy vexline-pair and /pair are separate.",
        "synthetic_keys": {
            "device_a": {"seed": "sha256('karga-fixture-device-a')", "pubkey_b64": pub_b64(DEVICE_A)},
            "device_b": {"seed": "sha256('karga-fixture-device-b')", "pubkey_b64": pub_b64(DEVICE_B)},
        },
        "qr": {
            "valid": [
                {"id": "qr-basic", "uri": URI, "name": NAME, "host": HOST, "port": PORT, "nonce_b64": NONCE},
                {"id": "qr-dns-name", "uri": f"karga-pair://phone-host.example:8904/{NAME}/{NONCE}?v=1",
                 "name": NAME, "host": "phone-host.example", "port": 8904, "nonce_b64": NONCE},
            ],
            "invalid": [
                {"id": "legacy-scheme", "uri": f"vexline-pair://{HOST}:{PORT}/{NAME}/{NONCE}", "reason": "wrong scheme"},
                {"id": "missing-version", "uri": f"karga-pair://{HOST}:{PORT}/{NAME}/{NONCE}", "reason": "version missing"},
                {"id": "unknown-version", "uri": f"karga-pair://{HOST}:{PORT}/{NAME}/{NONCE}?v=2", "reason": "version not 1"},
                {"id": "padded-nonce", "uri": f"karga-pair://{HOST}:{PORT}/{NAME}/{NONCE}=?v=1", "reason": "nonce not unpadded base64url"},
                {"id": "standard-alphabet-nonce", "uri": f"karga-pair://{HOST}:{PORT}/{NAME}/{'+' * 43}?v=1", "reason": "nonce uses + (standard alphabet)"},
                {"id": "ipv6-host", "uri": f"karga-pair://[2001:db8::1]:{PORT}/{NAME}/{NONCE}?v=1", "reason": "IPv6 not in v1"},
                {"id": "userinfo", "uri": f"karga-pair://user:pw@{HOST}:{PORT}/{NAME}/{NONCE}?v=1", "reason": "credentials in URI"},
                {"id": "port-zero", "uri": f"karga-pair://{HOST}:0/{NAME}/{NONCE}?v=1", "reason": "port out of range"},
                {"id": "long-name", "uri": f"karga-pair://{HOST}:{PORT}/{'a' * 65}/{NONCE}?v=1", "reason": "name over 64 chars"},
                {"id": "name-with-slash", "uri": f"karga-pair://{HOST}:{PORT}/a/b/{NONCE}?v=1", "reason": "name contains /"},
            ],
        },
        "join": {
            "request": {"method": "POST", "path": "/v1/pair", "content_type": "application/json"},
            "signature_rule": "Ed25519 over the UTF-8 bytes of \"karga-pair-v1\" followed by the exact nonce_b64 text (43 characters).",
            "valid": [
                {"id": "join-ok", "body": valid_body, "expect_status": 200,
                 "expect_body": {"ok": True, "fingerprint": "<16 lowercase hex>"}},
            ],
            "invalid": [
                {"id": "wrong-key", "body": body(NAME, DEVICE_A, NONCE, wrong_key_sig),
                 "expect_status": 401, "expect_body": {"error": "signature mismatch"}},
                {"id": "legacy-domain-signature", "body": body(NAME, DEVICE_A, NONCE, legacy_sig),
                 "expect_status": 401, "expect_body": {"error": "signature mismatch"}},
                {"id": "signed-decoded-nonce", "body": body(NAME, DEVICE_A, NONCE, decoded_sig),
                 "expect_status": 401, "expect_body": {"error": "signature mismatch"}},
                {"id": "nonce-changed-after-signing", "body": body(NAME, DEVICE_A, other_nonce, GOOD_SIG),
                 "expect_status": 401, "expect_body": {"error": "signature mismatch"}},
                {"id": "unknown-session", "body": body(NAME, DEVICE_A, other_nonce, sign(DEVICE_A, DOMAIN, other_nonce)),
                 "expect_status": 404, "expect_body": {"error": "no pairing session for this nonce"}},
                {"id": "version-two", "body": body(NAME, DEVICE_A, NONCE, GOOD_SIG, version=2),
                 "expect_status": 400, "expect_body": {"error": "unsupported contract version"}},
                {"id": "name-mismatch", "body": body("other-name", DEVICE_A, NONCE, GOOD_SIG),
                 "expect_status": 400, "expect_body": {"error": "name does not match the pairing session"}},
                {"id": "short-pubkey", "body": {**valid_body, "pubkey_b64": valid_body["pubkey_b64"][:-4]},
                 "expect_status": 400, "expect_body": {"error": "pubkey wrong length"}},
                {"id": "missing-version-field", "body": {k: v for k, v in valid_body.items() if k != "v"},
                 "expect_status": 400, "expect_body": {"error": "unsupported contract version"}},
            ],
        },
        "responses": {
            "200": "{ok: true, fingerprint}", "400": "malformed, unsupported version, name mismatch",
            "401": "signature does not verify for the offered key", "404": "no live session for nonce (unknown or already used)",
            "410": "session expired (5 minutes)", "429": "rate limited (per source address)",
        },
    }


def self_check(doc: dict) -> None:
    nonce_re = re.compile(r"^[A-Za-z0-9_-]{43}$")
    for item in doc["qr"]["valid"]:
        assert nonce_re.match(item["nonce_b64"]), item["id"]
    for item in doc["join"]["valid"]:
        b = item["body"]
        pub = base64.b64decode(b["pubkey_b64"], validate=True)
        assert len(pub) == 32, item["id"]
        sig = base64.b64decode(b["sig_b64"], validate=True)
        assert len(sig) == 64, item["id"]
        from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
        Ed25519PublicKey.from_public_bytes(pub).verify(sig, DOMAIN + b["nonce_b64"].encode())
    # the wrong-key and legacy-domain cases must genuinely fail verification
    from cryptography.exceptions import InvalidSignature
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
    for item in doc["join"]["invalid"]:
        if item["id"] in ("wrong-key", "legacy-domain-signature", "nonce-changed-after-signing", "signed-decoded-nonce"):
            b = item["body"]
            pub = Ed25519PublicKey.from_public_bytes(base64.b64decode(b["pubkey_b64"]))
            try:
                pub.verify(base64.b64decode(b["sig_b64"]), DOMAIN + b["nonce_b64"].encode())
            except InvalidSignature:
                continue
            raise AssertionError(f"{item['id']} unexpectedly verifies")


def main() -> int:
    doc = build()
    self_check(doc)
    OUT.write_text(json.dumps(doc, indent=2, ensure_ascii=False) + "\n")
    print(f"wrote {OUT.relative_to(Path.cwd()) if OUT.is_relative_to(Path.cwd()) else OUT}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
