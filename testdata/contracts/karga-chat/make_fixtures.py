#!/usr/bin/env python3
"""Generate the Karga chat v1 fixtures (docs/contracts/karga-chat.md).

Keys and nonces are SYNTHETIC: each seed is sha256 of a public label, so anyone can
regenerate them and nothing here is a credential. Never reuse them for a real device.

Run from the repository root:
    python3 testdata/contracts/karga-chat/make_fixtures.py
Writes testdata/contracts/karga-chat/chat-v1.json and self-checks every case.
"""

import base64
import hashlib
import json
import sys
from pathlib import Path

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

OUT = Path(__file__).with_name("chat-v1.json")
DOMAIN = b"karga-hs1"            # handshake signing prefix (karga-chat.md, section 2)
LEGACY_DOMAIN = b"vexline-hs1"    # the legacy prefix; a Karga server must reject it


def seed(label: str) -> bytes:
    return hashlib.sha256(("karga-chat-fixture-v1 " + label).encode()).digest()


def b64(data: bytes) -> str:
    return base64.b64encode(data).decode()


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def verify(pub: bytes, message: bytes, sig: bytes) -> bool:
    try:
        from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey

        Ed25519PublicKey.from_public_bytes(pub).verify(sig, message)
        return True
    except InvalidSignature:
        return False


def main() -> int:
    device = Ed25519PrivateKey.from_private_bytes(seed("device"))
    other = Ed25519PrivateKey.from_private_bytes(seed("other-device"))
    device_pub = device.public_key().public_bytes_raw()
    other_pub = other.public_key().public_bytes_raw()

    # GET /challenge returns 32 random bytes as base64 text; the signed text is that string.
    nonce_text = b64(hashlib.sha256(b"karga-chat-fixture-v1 nonce").digest())
    other_nonce_text = b64(hashlib.sha256(b"karga-chat-fixture-v1 nonce-2").digest())

    signed_karga = DOMAIN + nonce_text.encode()
    sig_karga = device.sign(signed_karga)
    sig_legacy_domain = device.sign(LEGACY_DOMAIN + nonce_text.encode())

    handshake = {
        "domain": DOMAIN.decode(),
        "headers": {"device": "X-Karga-Device", "nonce": "X-Karga-Nonce", "sig": "X-Karga-Sig", "compress": "X-Karga-Compress"},
        "cases": [
            {
                "name": "valid",
                "headers": {"X-Karga-Device": b64(device_pub), "X-Karga-Nonce": nonce_text, "X-Karga-Sig": b64(sig_karga)},
                "expect": "accept",
            },
            {
                "name": "legacy domain signature is rejected",
                "headers": {"X-Karga-Device": b64(device_pub), "X-Karga-Nonce": nonce_text, "X-Karga-Sig": b64(sig_legacy_domain)},
                "expect": "reject-401",
            },
            {
                "name": "signature over a different nonce is rejected",
                "headers": {"X-Karga-Device": b64(device_pub), "X-Karga-Nonce": other_nonce_text, "X-Karga-Sig": b64(sig_karga)},
                "expect": "reject-401",
            },
            {
                "name": "unknown device key is rejected",
                "headers": {"X-Karga-Device": b64(other_pub), "X-Karga-Nonce": nonce_text, "X-Karga-Sig": b64(sig_karga)},
                "expect": "reject-401",
            },
            {
                "name": "missing signature header is rejected",
                "headers": {"X-Karga-Device": b64(device_pub), "X-Karga-Nonce": nonce_text},
                "expect": "reject-401",
            },
            {
                "name": "a legacy X-Vexline header set is not read",
                "headers": {"X-Vexline-Device": b64(device_pub), "X-Vexline-Nonce": nonce_text, "X-Vexline-Sig": b64(sig_karga)},
                "expect": "reject-401",
            },
        ],
    }

    # Envelope examples: the JSON-RPC shapes Karga sends, all synthetic.
    envelopes = [
        {
            "name": "session.create with an idempotency key",
            "request": {"jsonrpc": "2.0", "id": 1, "method": "session.create",
                        "params": {"source": "karga", "idempotency_key": "fixture-create-0001", "title": "Fixture chat"}},
            "note": "source is karga for new Karga sessions (decision K-chat-2). idempotency_key is in the upstream schema; its replay semantics must be verified before reliance.",
        },
        {
            "name": "prompt.submit returns an admission id",
            "request": {"jsonrpc": "2.0", "id": 2, "method": "prompt.submit",
                        "params": {"session_id": "fixture-session-0001", "text": "Why did the nightly backup fail?"}},
            "response": {"jsonrpc": "2.0", "id": 2, "result": {"status": "accepted", "admission_id": "fixture-admission-0001",
                         "user_row_id": "fixture-row-0007", "forwarded": True}},
            "note": "prompt.submit has no idempotency key upstream. Karga matches a lost response against replay before any resend.",
        },
        {
            "name": "session.events.since after a reconnect",
            "request": {"jsonrpc": "2.0", "id": 3, "method": "session.events.since",
                        "params": {"session_id": "fixture-session-0001", "last_seen": 41, "replay_epoch": "fixture-epoch-a"}},
            "response": {"jsonrpc": "2.0", "id": 3, "result": {"events": [], "latest_seq": 44, "truncated": False,
                         "count": 0, "epoch": "fixture-epoch-a", "open_requests": []}},
            "note": "truncated true or a changed epoch means Karga refetches the session with session.history.",
        },
        {
            "name": "session.events.since truncated",
            "request": {"jsonrpc": "2.0", "id": 4, "method": "session.events.since",
                        "params": {"session_id": "fixture-session-0001", "last_seen": 3, "replay_epoch": "fixture-epoch-a"}},
            "response": {"jsonrpc": "2.0", "id": 4, "result": {"events": [], "latest_seq": 44, "truncated": True,
                         "count": 0, "epoch": "fixture-epoch-a", "open_requests": []}},
            "note": "Refetch with session.history; reset the watermark to latest_seq.",
        },
    ]

    doc = {
        "version": 1,
        "synthetic": True,
        "handshake": handshake,
        "envelopes": envelopes,
    }
    text = json.dumps(doc, indent=2, sort_keys=True) + "\n"
    OUT.write_text(text)

    # Self-check: every handshake case must match its expectation under the Karga rule.
    failures = []
    for case in handshake["cases"]:
        h = case["headers"]
        dev = h.get("X-Karga-Device") or h.get("X-Vexline-Device")
        nonce = h.get("X-Karga-Nonce") or h.get("X-Vexline-Nonce")
        sig = h.get("X-Karga-Sig") or h.get("X-Vexline-Sig")
        accepted = False
        if dev and nonce and sig and "X-Karga-Device" in h and "X-Karga-Nonce" in h and "X-Karga-Sig" in h:
            try:
                accepted = verify(base64.b64decode(dev), DOMAIN + nonce.encode(), base64.b64decode(sig))
            except ValueError:
                accepted = False
        expected = case["expect"] == "accept"
        if accepted != expected:
            failures.append(case["name"])
    if failures:
        print("self-check FAILED:", ", ".join(failures), file=sys.stderr)
        return 1
    print(f"wrote {OUT.name}: {len(handshake['cases'])} handshake cases, {len(envelopes)} envelopes; self-check passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
