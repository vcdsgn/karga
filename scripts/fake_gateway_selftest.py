#!/usr/bin/env python3
"""The fake gateway against itself (`scripts/fake_gateway.py --self-test`). Standard library only.

Every test gets a gateway of its own. The tests before KARGA-CORE talk to the fake's socket directly; the last one runs a
real karga-core (karga-core/target/debug/karga-core when built) against it with a paired phone's socket. With
HERMES_CONTRACT set to Hermes' `gateway-contract.openrpc.json`, every answer and event the fake sent in the run is checked
against the declared shape at the end.

The rows are checked as Hermes 1.1.0 stores and projects them: `session.resume` answers the stored rows (`content`),
`session.history` the display projection (`text`).
"""

import base64
import hashlib
import json
import os
import re
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from collections import deque
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from fake_gateway import (  # noqa: E402
    FAILED_TURN_NOTICE,
    MODEL,
    NO_CHAT,
    PARAGRAPHS,
    STORY,
    FakeGateway,
    mask,
    story_text,
)

ROOT = Path(__file__).resolve().parent.parent
KARGA_CORE = ROOT / "karga-core/target/debug/karga-core"
TIMEOUT = 5.0
PNG = base64.b64encode(b"\x89PNG\r\n\x1a\n" + b"\x00" * 20).decode()
SHA8 = hashlib.sha256(b"\x89PNG\r\n\x1a\n" + b"\x00" * 20).hexdigest()[:8]
SNAPSHOT_KEYS = {"session_id", "stored_session_id", "messages", "message_count", "running", "authority_epoch", "replay_epoch",
                 "last_sequence", "subscription_id", "revision", "execution_generation", "pending", "prompts", "info",
                 "queue_held", "pending_connection", "open_requests", "todo_state"}
STORED = {"row_id", "role", "content", "_db_persisted"}  # every stored row; the rest rides on the kinds below
SHAPES = None  # the contract validator, when HERMES_CONTRACT names one


class Fail(Exception):
    pass


class Refused(Exception):
    def __init__(self, code, message, data):
        super().__init__(f"{code} {message} {data}")
        self.code, self.message, self.data = code, message, data


def check(cond, msg):
    if not cond:
        raise Fail(msg)


def eq(got, want, msg):
    if got != want:
        raise Fail(f"{msg}: got {got!r}, want {want!r}")


def refused(fn, code, reason=None, field=None):
    try:
        fn()
    except Refused as r:
        eq(r.code, code, "refusal code")
        if reason is not None:
            eq(r.data.get("reason"), reason, "refusal reason")
        if field is not None:
            eq(r.data.get("field"), field, "refusal field")
        return r
    raise Fail("the call was answered; a refusal was expected")


def until(fn, timeout=TIMEOUT, what="condition", log=None):
    """Waits for `fn`; on timeout the message carries the end of `log` as it is then, not as it was before the wait."""
    end = time.time() + timeout
    while time.time() < end:
        if fn():
            return
        time.sleep(0.02)
    raise Fail(f"timed out waiting for {what}" + (f"; log tail: {tail(log)}" if log else ""))


def http_get(port, path, headers=None):
    """(status, body) of a plain GET to a loopback port."""
    try:
        with urllib.request.urlopen(urllib.request.Request(f"http://127.0.0.1:{port}{path}", headers=headers or {}),
                                    timeout=TIMEOUT) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as err:
        return err.code, err.read()
    except urllib.error.URLError:  # nothing listens yet
        return 0, b""


class Client:
    """A WebSocket client for the tests: RFC 6455 enough to exercise the fake (masked frames, pings, fragments)."""

    def __init__(self, port, path=None, headers=None):
        self.port, self.path, self.headers = port, path, headers or {}
        self.events, self.next_id, self.status, self.buf = deque(), 0, 0, b""
        self.sock = socket.socket()

    def connect(self, ready=True):
        self.sock.close()
        self.sock = socket.create_connection(("127.0.0.1", self.port), timeout=TIMEOUT)
        key = base64.b64encode(os.urandom(16)).decode()
        head = [f"GET {self.path} HTTP/1.1", "Host: 127.0.0.1", "Connection: Upgrade", "Upgrade: websocket",
                f"Sec-WebSocket-Key: {key}", "Sec-WebSocket-Version: 13"] + [f"{k}: {v}" for k, v in self.headers.items()]
        self.sock.sendall(("\r\n".join(head) + "\r\n\r\n").encode())
        raw = b""
        while b"\r\n\r\n" not in raw:
            chunk = self.sock.recv(4096)
            if not chunk:
                break
            raw += chunk
        self.status = int(raw.split(b" ", 2)[1]) if raw else 0
        self.buf = raw.split(b"\r\n\r\n", 1)[1]  # what came with the head: the first frame, often
        if self.status != 101:
            self.sock.close()
            if ready:
                raise Fail(f"handshake refused: HTTP {self.status}")
        return self

    def _read(self, n):
        data, self.buf = self.buf[:n], self.buf[n:]
        while len(data) < n:
            chunk = self.sock.recv(n - len(data))
            if not chunk:
                raise EOFError("the socket was closed")
            data += chunk
        return data

    def frame(self):
        """(opcode, payload) of the next frame; a ping is answered."""
        b1, b2 = self._read(2)
        opcode, length = b1 & 0x0F, b2 & 0x7F
        if length == 126:
            length = int.from_bytes(self._read(2), "big")
        elif length == 127:
            length = int.from_bytes(self._read(8), "big")
        data = self._read(length)
        if b2 & 0x80:
            data = mask(data, self._read(4))
        if opcode == 9:
            self.send_raw(10, data)
        return opcode, data

    def recv(self, timeout=TIMEOUT):
        """The next JSON frame that is not a control frame; EOFError on a close frame or a dead socket."""
        self.sock.settimeout(timeout)
        while True:
            opcode, data = self.frame()
            if opcode == 8:
                raise EOFError("close frame")
            if opcode in (1, 2):
                return json.loads(data)

    def send_raw(self, opcode, data, fin=True):
        n = len(data)
        head = bytes([0x80 | opcode if fin else opcode])
        head += bytes([0x80 | n]) if n < 126 else bytes([0x80 | 126]) + n.to_bytes(2, "big") if n < 65536 else bytes([0x80 | 127]) + n.to_bytes(8, "big")
        key = os.urandom(4)
        self.sock.sendall(head + key + mask(data, key))

    def send_text(self, text, fragments=1):
        size = len(text) // fragments + 1
        chunks = [text[i * size:(i + 1) * size] for i in range(fragments)]
        for i, chunk in enumerate(chunks):  # the first fragment is a text frame, the rest continuations
            self.send_raw(1 if i == 0 else 0, chunk.encode(), fin=i == len(chunks) - 1)

    def call(self, method, params=None, timeout=TIMEOUT):
        self.next_id += 1
        self.send_text(json.dumps({"jsonrpc": "2.0", "id": self.next_id, "method": method, "params": params or {}}))
        end = time.time() + timeout
        while True:
            frame = self.recv(max(end - time.time(), 0.01))
            if frame.get("id") == self.next_id and "method" not in frame:
                if "error" in frame:
                    raise Refused(frame["error"]["code"], frame["error"]["message"], frame["error"].get("data") or {})
                return frame.get("result")
            self.events.append(frame)

    def event(self, kind, sid=None, timeout=TIMEOUT):
        """The next event of this type (optionally of this chat), parking the others."""
        end = time.time() + timeout
        while True:
            for i, frame in enumerate(self.events):
                p = frame["params"]
                if (kind is None or p.get("type") == kind) and "type" in p and p["type"] != "sessions.changed" and (sid is None or p.get("session_id") == sid):
                    del self.events[i]
                    return frame
            left = end - time.time()
            if left <= 0:
                raise Fail(f"no {kind} event arrived")
            self.events.append(self.recv(left))

    def next(self, sid):
        """The next event of this chat, of any type."""
        return self.event(None, sid)

    def ping(self):
        self.send_raw(9, b"hb")
        self.sock.settimeout(TIMEOUT)
        eq(self.frame(), (10, b"hb"), "pong")

    def close(self):
        try:
            self.send_raw(8, (1000).to_bytes(2, "big"))
            self.sock.close()
        except OSError:
            pass


class Phone(Client):
    """A paired phone's socket through a real karga-core: the `/ws` handshake, then JSON-RPC pass-through."""

    def __init__(self, karga_port, secret):
        super().__init__(karga_port, path="/ws")
        self.secret, self.device = secret, ed25519_public(secret)

    def connect(self, ready=True):
        nonce = json.loads(http_get(self.port, "/challenge")[1])["nonce"]
        sig = ed25519_sign(self.secret, b"karga-hs1" + nonce.encode())
        self.headers = {"x-karga-device": self.device, "x-karga-nonce": nonce, "x-karga-sig": sig}
        return super().connect()

    def asked(self, method, timeout=TIMEOUT):
        """The next request karga-core makes of the phone (`approval`, `clarify`): a frame with an id and a method."""
        end = time.time() + timeout
        while True:
            for i, frame in enumerate(self.events):
                if frame.get("method") == method and "id" in frame:
                    del self.events[i]
                    return frame
            left = end - time.time()
            if left <= 0:
                raise Fail(f"no {method} request arrived")
            self.events.append(self.recv(left))

    def answer(self, request, result):
        """The phone's answer to such a request: a response frame under its id."""
        self.send_text(json.dumps({"jsonrpc": "2.0", "id": request["id"], "result": result}))


# ───────────────────────────── helpers ─────────────────────────────


def drained(fn):
    """A gateway of the test's own, started and stopped around fn(gateway, folder)."""
    def run():
        with tempfile.TemporaryDirectory() as tmp:
            g = FakeGateway(tmp).start()
            if SHAPES:
                g.on_frame = SHAPES.check
            try:
                fn(g, Path(tmp))
            finally:
                g.stop()
    run.__name__ = fn.__name__
    return run


def client(g):
    return Client(g.port, f"/api/ws?token={g.token}").connect(ready=False)


def chat(g, c, bot=None):
    """A new chat of the home bot (or of bot), resumed on client c: its session id."""
    p = {"profile": bot} if bot else {}
    sid = c.call("session.create", p)["session_id"]
    c.call("session.resume", {"session_id": sid, **p})
    return sid


def submit(c, sid, text, sub=None, bot=None, **extra):
    p = {"session_id": sid, "text": text, "submission_id": sub or f"s{time.time_ns()}", **extra}
    if bot:
        p["profile"] = bot
    return c.call("prompt.submit", p)


def reply_of(c, sid, timeout=TIMEOUT):
    """The text the turn streams, up to its `message.complete` (which is put back for the caller)."""
    text = ""
    while True:
        frame = c.next(sid)
        kind = frame["params"]["type"]
        if kind == "message.delta":
            text += frame["params"]["payload"]["text"]
        if kind == "message.complete":
            c.events.appendleft(frame)
            return text


def turn_ends(c, sid, timeout=TIMEOUT):
    """Waits the running turn out: its `message.complete` payload, then the `session.info` that closes it."""
    payload = c.event("message.complete", sid, timeout)["params"]["payload"]
    c.event("session.info", sid, timeout)
    return payload


def bot_reply(c, sid, prompt, bot=None, **extra):
    """The turn's whole reply and its complete payload."""
    submit(c, sid, prompt, bot=bot, **extra)
    text = ""
    while True:
        frame = c.next(sid)
        kind = frame["params"]["type"]
        if kind == "message.delta":
            text += frame["params"]["payload"]["text"]
        if kind == "message.complete":
            return text, frame["params"]["payload"]


def gone(c):
    """The socket is off the air: whatever was buffered drains, then EOF or a reset."""
    try:
        c.sock.settimeout(TIMEOUT)
        while True:
            c.recv()
    except TimeoutError:  # an OSError too: named first, or a socket that stays would count as dropped
        raise Fail("the socket was not dropped") from None
    except (EOFError, OSError):
        return True


def silence(c, seconds=0.3):
    """Nothing but the sessionless `sessions.changed` arrives on the socket for a while."""
    end = time.time() + seconds
    while True:
        try:
            c.sock.settimeout(max(end - time.time(), 0.01))
            frame = c.recv()
        except TimeoutError:
            return
        if frame["params"]["type"] != "sessions.changed":
            raise Fail(f"a {frame['params']['type']} arrived where none was expected")


# ───────────────────────────── the socket ─────────────────────────────


@drained
def t_ready_token_ping_fragments(g, tmp):
    c = client(g)
    eq(c.status, 101, "handshake")
    ready = c.recv()["params"]
    eq(ready["type"], "gateway.ready", "first frame")
    p = ready["payload"]
    check(p.get("session_authority") is True, "session_authority missing")
    check(isinstance(p.get("replay_epoch"), str) and p["replay_epoch"], "replay_epoch")
    check(isinstance(p.get("skin"), dict) and p.get("change_events") is True, "skin and change_events")
    eq(c.call("ping"), {"pong": True}, "ping")
    c.ping()
    c.send_text(json.dumps({"jsonrpc": "2.0", "id": 1, "method": "ping", "params": {}}), fragments=3)
    eq(c.recv()["id"], 1, "a request in three fragments")
    long_value = "x" * 70000  # a 64-bit length
    c.call("config.set", {"key": "model", "value": long_value})
    eq(c.call("config.get", {"key": "model"})["value"], long_value, "a 64-bit length frame")
    c.call("config.set", {"key": "model", "value": MODEL})
    c.send_raw(1, b"{not json")
    eq(c.recv()["error"]["code"], -32700, "parse error")
    c.close()
    for path in ("/api/ws", "/api/ws?token=wrong", f"/nope?token={g.token}"):
        c = Client(g.port, path).connect(ready=False)
        check(c.status in (403, 404), f"{path}: HTTP {c.status}")


@drained
def t_many_sockets_and_fanout(g, tmp):
    idle = [client(g) for _ in range(20)]
    for c in idle:
        c.call("ping")
    a, b, other = client(g), client(g), client(g)
    sid, other_sid = chat(g, a), chat(g, other)
    b.call("session.resume", {"session_id": sid})
    submit(a, sid, "say hello")
    eq(reply_of(a, sid), "hello", "the sender sees the turn")
    eq(reply_of(b, sid), "hello", "a socket resumed on the chat sees the turn")
    silence(other)
    g.drop_sockets()
    for c in idle + [a, b, other]:
        gone(c)
    check(other_sid, "the other chat existed")


@drained
def t_refusals(g, tmp):
    c = client(g)
    r = refused(lambda: c.call("nope.method"), -32601, "unknown_method")
    check(r.message.startswith("unknown method: nope.method"), r.message)
    refused(lambda: c.call("session.create", {"bogus": 1}), 4001, "invalid_params")
    eq(refused(lambda: c.call("config.get", {}), 4001, "invalid_params").data["fields"], ["key"], "missing key named")
    eq(refused(lambda: c.call("session.resume", {"session_id": NO_CHAT}), 4001, "not_found").data, {"reason": "not_found"}, "data")
    refused(lambda: c.call("session.create", {"profile": "nobody"}), 4001, "profile_mismatch")
    refused(lambda: c.call("runtime.describe", {"profile": "karga"}), 4001, "invalid_params")
    refused(lambda: c.call("session.interrupt", {"session_id": NO_CHAT, "execution_generation": 0}), 4001, "not_found")
    refused(lambda: c.call("approval.respond", {"session_id": NO_CHAT, "execution_generation": 0, "prompt_id": "x", "choice": "once"}),
            4001, "not_found")
    refused(lambda: submit(c, NO_CHAT, "x"), 4001, "permission_denied", field="subscription")
    refused(lambda: c.call("prompt.submit", {"session_id": NO_CHAT, "text": "x"}), 4001, "permission_denied")
    sid = chat(g, c)
    c2 = client(g)
    refused(lambda: submit(c2, sid, "x"), 4001, "permission_denied", field="subscription")
    c2.call("session.events.since", {"session_id": sid, "last_seen": 0})  # a replay needs no subscription
    refused(lambda: c.call("prompt.submit", {"session_id": sid, "text": "x"}), 4001, "invalid_params")  # no submission id
    ops_sid = c.call("session.create", {"profile": "ops"})["session_id"]
    refused(lambda: c.call("session.resume", {"session_id": ops_sid}), 4001, "profile_mismatch")  # a chat of another bot
    c.close()
    c2.close()


# ───────────────────────────── chats ─────────────────────────────


@drained
def t_snapshot_ring(g, tmp):
    c = client(g)
    made = c.call("session.create")
    sid = made["session_id"]
    check(sid.startswith("local-") and len(sid) == 70, sid)
    eq(set(made), SNAPSHOT_KEYS, "session.create answers a snapshot")
    eq(made["subscription_id"], c.call("session.resume", {"session_id": sid})["subscription_id"], "the same subscription")
    s = c.call("session.resume", {"session_id": sid})
    eq((s["message_count"], s["messages"], s["running"], s["pending"], s["prompts"]), (0, [], False, [], []), "empty chat")
    eq(s["info"]["desktop_protocol"], "hermes-gateway-v1", "desktop_protocol")
    check(s["info"]["title"] is None, "no title yet")
    submit(c, sid, "say a")
    c.event("message.complete", sid)
    c.event("session.info", sid)
    since = c.call("session.events.since", {"session_id": sid, "last_sequence": 0, "replay_epoch": s["replay_epoch"]})
    kinds = [e["type"] for e in since["events"]]
    eq(kinds[:1], ["message.start"], "ring order")
    check("message.delta" in kinds and kinds[-1] == "session.info", kinds)
    seqs = [e["seq"] for e in since["events"]]
    eq(seqs, sorted(seqs), "seq order")
    eq(since["truncated"], False, "not truncated")
    check(since["events"][0]["execution_generation"] == 1, "the claim's execution stamp")
    eq(c.call("session.events.since", {"session_id": sid, "last_sequence": 0})["truncated"], True, "no replay_epoch: truncated")
    eq(c.call("session.events.since", {"session_id": sid, "last_sequence": 0, "replay_epoch": "0" * 32})["truncated"], True,
       "another epoch: truncated")
    later = c.call("session.events.since", {"session_id": sid, "last_sequence": seqs[1], "replay_epoch": s["replay_epoch"]})
    eq([e["seq"] for e in later["events"]], seqs[2:], "events after the cursor")
    c.close()


@drained
def t_submit_idempotent_queue(g, tmp):
    c = client(g)
    sid = chat(g, c)
    first = submit(c, sid, "say once", sub="same-id")
    second = submit(c, sid, "say once", sub="same-id")
    eq((first["admission_id"], first["sequence"]), (second["admission_id"], second["sequence"]), "same submission, same admission")
    c.event("message.complete", sid)
    eq(g.prompts_run(), ["say once"], "run once")
    a = submit(c, sid, "long 60")
    eq(a["status"], "started", "the first starts")
    b = submit(c, sid, "say second")
    eq(b["status"], "queued", "the second waits")
    s = c.call("session.resume", {"session_id": sid})
    eq([r["status"] for r in s["pending"]], ["started", "queued"], "pending lists the running and the queued admissions")
    eq(s["pending"][1]["text"], "say second", "pending names the prompt")
    c.event("message.complete", sid)
    c.event("session.info", sid)
    c.event("message.complete", sid)
    c.event("session.info", sid)
    eq(g.prompts_run(), ["say once", "long 60", "say second"], "FIFO")
    s = c.call("session.resume", {"session_id": sid})
    eq([r["role"] for r in s["messages"]], ["user", "assistant"] * 3, "rows")
    eq(s["pending"], [], "queue empty")
    eq(c.call("session.history", {"session_id": sid})["count"], 6, "history count")
    c.close()


@drained
def t_attachments(g, tmp):
    c = client(g)
    sid = chat(g, c)
    staged = c.call("image.attach_bytes", {"session_id": sid, "content_base64": PNG, "filename": "a.png"})
    eq((staged["attached"], staged["mime"], staged["name"], staged["bytes"]), (True, "image/png", "a.png", 28), "attached")
    refused(lambda: c.call("image.attach_bytes", {"session_id": sid, "content_base64": "!!!", "filename": "x"}), 4001, "invalid_params")
    refused(lambda: c.call("image.attach_bytes", {"session_id": NO_CHAT, "content_base64": PNG, "filename": "a.png"}), 4001, "not_found")
    refused(lambda: c.call("image.attach_bytes", {"session_id": sid, "content_base64": base64.b64encode(b"not an image").decode()}),
            4001, "invalid_params")
    text, _ = bot_reply(c, sid, "picture")  # no runtime.describe on this socket: the staged picture goes with the plain submit
    eq(text, f"1 picture: {SHA8}", "the sha256 of each picture")
    path = c.call("image.attach_bytes", {"session_id": sid, "content_base64": PNG, "filename": "b.png"})["path"]
    refused(lambda: submit(c, sid, "picture", attachments=[]), 4001, "invalid_params")  # an empty list is refused
    refused(lambda: submit(c, sid, "picture", attachments=[{"path": "attachments/gone.png", "mime": "image/png"}]), 4001, "invalid_params")
    text, _ = bot_reply(c, sid, "picture", attachments=[{"path": path, "mime": "image/png"}])
    eq(text, f"1 picture: {SHA8}", "a submit naming its own attachments takes exactly those")
    eq(c.call("image.detach", {"session_id": sid, "path": path}), {"detached": True, "count": 0}, "detach")
    refused(lambda: c.call("image.detach", {"session_id": NO_CHAT, "path": path}), 4001, "not_found")
    out = c.call("file.attach", {"session_id": sid, "data_url": "data:text/plain;base64,aGk=", "name": "note.txt"})
    eq((out["attached"], out["name"], out["uploaded"]), (True, "note.txt", True), "file.attach")
    check(out["ref_text"].startswith("@file:"), out)
    refused(lambda: c.call("file.attach", {"session_id": sid, "data_url": "not a data url"}), 4001, "invalid_params")
    c.call("runtime.describe")  # from now on a picture is kept, not staged
    c.call("image.attach_bytes", {"session_id": sid, "content_base64": PNG, "filename": "c.png"})
    text, _ = bot_reply(c, sid, "picture")
    eq(text, "No pictures.", "an explicit-attachments client's plain submit names nothing")
    c.close()


@drained
def t_interrupt_steer(g, tmp):
    c = client(g)
    sid = chat(g, c)
    handle = c.call("session.interrupt", {"session_id": sid, "execution_generation": 0})
    eq(handle["execution_state"], "idle", "an idle interrupt")
    check({"ref", "instance_id", "authority_epoch", "revision"} <= set(handle), handle)
    submit(c, sid, "long 400")
    gen = c.event("message.start", sid)["params"]["execution_generation"]
    refused(lambda: c.call("session.interrupt", {"session_id": sid, "execution_generation": 0}), 4001, "stale_generation")
    refused(lambda: c.call("session.steer", {"session_id": sid, "text": "x", "execution_generation": gen + 1}), 4001, "stale_generation")
    eq(c.call("session.steer", {"session_id": sid, "text": "and also", "execution_generation": gen})["status"], "queued", "steer while running")
    c.call("session.interrupt", {"session_id": sid, "execution_generation": gen, "hold_queue": True})
    eq(c.event("message.complete", sid)["params"]["payload"]["status"], "interrupted", "complete says interrupted")
    c.event("session.info", sid)
    s = c.call("session.resume", {"session_id": sid})
    eq((s["running"], s["queue_held"]), (False, True), "stopped, the queue held")
    eq(c.call("session.steer", {"session_id": sid, "text": "x", "execution_generation": gen})["status"], "rejected", "steer while idle")
    c.events.clear()
    submit(c, sid, "say after")
    eq(reply_of(c, sid), "after", "the next submit releases the held queue")
    c.close()


def http_send(port, method, path, token, body=None):
    """(status, JSON) of one request with a body to the dashboard's side of the fake."""
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", method=method, data=json.dumps(body or {}).encode(),
                                 headers={"X-Hermes-Session-Token": token, "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT) as resp:
            return resp.status, json.loads(resp.read())
    except urllib.error.HTTPError as err:
        return err.code, json.loads(err.read())


@drained
def t_jobs_and_restart(g, tmp):
    c, auth = client(g), {"X-Hermes-Session-Token": g.token}
    job = g.seed_job("ops", "Nightly report", "0 8 * * *", deliver="telegram")
    eq(c.call("cron.manage", {"action": "list"})["count"], 0, "another bot's job is not this one's")
    eq(c.call("cron.manage", {"action": "list", "profile": "ops"})["jobs"][0]["job_id"], job, "listed by its bot")
    check(c.call("cron.manage", {"action": "pause", "name": job, "profile": "ops"})["job"]["paused_at"], "paused")
    eq(c.call("cron.manage", {"action": "list", "profile": "ops"})["count"], 0, "a paused job is listed when asked for")
    eq(c.call("cron.manage", {"action": "pause", "name": "no such", "profile": "ops"})["success"], False, "a refusal is an answer")
    eq(http_send(g.port, "PUT", f"/api/cron/jobs/{job}?profile=karga", g.token, {"updates": {"deliver": "bot-chat"}})[0], 404, "not its job")
    eq(http_send(g.port, "PUT", f"/api/cron/jobs/{job}?profile=ops", g.token, {"updates": {"deliver": "bot-chat"}})[1]["deliver"], "bot-chat", "moved")
    eq(json.loads(http_get(g.port, "/api/cron/jobs?profile=ops", auth)[1])[0]["id"], job, "the dashboard's list names it by id")
    check(c.call("cron.manage", {"action": "remove", "name": job, "profile": "ops"})["success"], "removed")
    g.restart_seconds, g.restart_exit = 0.2, 1
    status = lambda: json.loads(http_get(g.port, "/api/actions/gateway-restart/status", auth)[1])  # noqa: E731
    eq((status()["running"], status()["exit_code"]), (False, None), "nothing restarted yet")
    eq(http_send(g.port, "POST", "/api/gateway/restart", "wrong")[0], 403, "a restart needs the token")
    eq(http_send(g.port, "POST", "/api/gateway/restart", g.token)[1]["ok"], True, "a restart begins")
    eq((g.restarts, status()["running"]), (1, True), "it runs")
    time.sleep(0.3)
    eq(status()["exit_code"], 1, "it ends as told")
    c.close()


@drained
def t_skill_and_mcp_switches(g, tmp):
    auth = {"X-Hermes-Session-Token": g.token}
    g.seed_skill("ops", "notes", "work", "Keeps notes.")
    g.seed_mcp("ops", "git hub")
    eq(json.loads(http_get(g.port, "/api/skills?profile=karga", auth)[1]), [], "another bot's skill is not this one's")
    eq(http_send(g.port, "PUT", "/api/skills/toggle?profile=ops", g.token, {"name": "notes", "enabled": False})[1]["enabled"], False, "off")
    eq(json.loads(http_get(g.port, "/api/skills?profile=ops", auth)[1])[0]["enabled"], False, "and listed so")
    eq(http_send(g.port, "PUT", "/api/mcp/servers/git%20hub/enabled?profile=ops", g.token, {"enabled": False})[0], 200, "a name with a space")
    eq(json.loads(http_get(g.port, "/api/mcp/servers?profile=ops", auth)[1])["servers"][0]["enabled"], False, "off too")
    eq(http_send(g.port, "PUT", "/api/skills/toggle?profile=karga", g.token, {"name": "notes", "enabled": True})[0], 404, "not its skill")


@drained
def t_list_title_history_active(g, tmp):
    c = client(g)
    sid = chat(g, c)
    rows = c.call("session.list", {"scope": "live"})["sessions"]
    eq([r["id"] for r in rows], [sid], "live list")
    eq(c.call("session.list", {"scope": "stored"})["sessions"], [], "an open chat is not in the stored feed")
    check({"id", "title", "started_at", "message_count", "source", "running"} <= set(rows[0]), rows[0])
    eq(c.call("session.title", {"session_id": sid, "title": "Plan"})["title"], "Plan", "title set")
    eq(c.call("session.list", {"scope": "live"})["sessions"][0]["title"], "Plan", "title in the list")
    active = c.call("session.active_list")["sessions"]
    eq([r["id"] for r in active], [sid], "active list")
    eq(active[0]["status"], "idle", "idle status")
    bot_reply(c, sid, "say one")
    eq(c.call("session.history", {"session_id": sid})["messages"][0]["role"], "user", "history")
    eq(c.call("session.list", {"scope": "live"})["sessions"][0]["message_count"], 2, "message_count")
    g.seed_chat("ops", 30)
    g.seed_chat("ops", 10)
    refused(lambda: c.call("session.events.since", {"session_id": g.seed_chat("karga", 2), "last_seen": 0}), 4001, "not_found")
    page1 = c.call("session.list", {"scope": "stored", "profile": "ops", "limit": 1})
    eq((len(page1["sessions"]), page1["scope"], bool(page1["next_cursor"])), (1, "stored", True), "page one")
    page2 = c.call("session.list", {"scope": "stored", "profile": "ops", "limit": 1, "cursor": page1["next_cursor"]})
    eq((len(page2["sessions"]), page2["next_cursor"]), (1, None), "page two")
    refused(lambda: c.call("session.list", {"scope": "stored", "limit": 0}), 4001, "invalid_params")
    refused(lambda: c.call("session.list", {"scope": "live", "cursor": "0"}), 4001, "invalid_params")
    c.call("session.create", {"title": "Bot Chat", "hidden": True})
    check("Bot Chat" not in [r["title"] for r in c.call("session.list")["sessions"]], "a hidden chat is not listed")
    eq([r["title"] for r in c.call("session.list", {"title": "Bot Chat", "include_hidden": True})["sessions"]], ["Bot Chat"], "found by its title")
    c.close()


@drained
def t_replay_then_resume(g, tmp):
    """A phone that lost its socket replays, then resumes: with what the resume sends on, no piece is missing or twice."""
    c = client(g)
    sid = chat(g, c)
    epoch = c.call("session.resume", {"session_id": sid})["replay_epoch"]
    submit(c, sid, "story 12 END")
    text, last = "", 0
    while len(text) < 100:
        p = c.next(sid)["params"]
        text, last = text + p["payload"]["text"] if p["type"] == "message.delta" else text, p["seq"]
    c.close()
    time.sleep(0.5)
    c = client(g)
    replay = c.call("session.events.since", {"session_id": sid, "last_seen": last, "replay_epoch": epoch})
    text += "".join(p["payload"]["text"] for p in replay["events"] if p["type"] == "message.delta")
    time.sleep(0.5)  # pieces go by while this socket is not resumed yet
    c.call("session.resume", {"session_id": sid, "omit_messages": True})
    eq(text + reply_of(c, sid), story_text(12) + "\n\nEND", "the whole reply")
    c.close()


@drained
def t_mutate(g, tmp):
    c = client(g)
    sid = chat(g, c)
    s = c.call("session.resume", {"session_id": sid})
    out = c.call("session.mutate", {"session_id": sid, "request_id": "m1", "expected_revision": s["revision"],
                                    "operation": "rename", "payload": {"title": "Renamed"}})
    check(out["revision"] > s["revision"] and out["title"] == "Renamed", out)
    refused(lambda: c.call("session.mutate", {"session_id": sid, "request_id": "m2", "expected_revision": s["revision"],
                                              "operation": "rename", "payload": {"title": "Again"}}), 4001, "revision_conflict")
    s = c.call("session.resume", {"session_id": sid})
    out = c.call("session.mutate", {"session_id": sid, "request_id": "m3", "expected_revision": s["revision"],
                                    "expected_generation": s["execution_generation"],
                                    "operation": "model", "payload": {"model": "m2", "provider": "p2"}})
    eq((out["applied"]["model"], out["model"]), (True, "m2"), "model applied")
    eq(c.call("session.resume", {"session_id": sid})["info"]["model"], "m2", "model in info")
    refused(lambda: c.call("session.mutate", {"session_id": sid, "request_id": "m4", "expected_revision": 1, "expected_generation": 0,
                                              "operation": "model", "payload": {"model": "m3"}}), 4001, "revision_conflict")
    refused(lambda: c.call("session.mutate", {"session_id": sid, "request_id": "m5", "expected_revision": out["revision"],
                                              "operation": "model", "payload": {"model": "m3"}}), 4001, "invalid_params")
    refused(lambda: c.call("session.mutate", {"session_id": sid, "request_id": "m6", "expected_revision": out["revision"],
                                              "operation": "bogus", "payload": {}}), 4001, "invalid_params")
    # delete: fenced by the revision and the generation, refused while a turn runs or waits, gone once it is done
    s = c.call("session.resume", {"session_id": sid})
    refused(lambda: c.call("session.mutate", {"session_id": sid, "request_id": "d1", "expected_revision": s["revision"],
                                              "operation": "delete", "payload": {}}), 4001, "invalid_params", field="expected_generation")
    refused(lambda: c.call("session.mutate", {"session_id": sid, "request_id": "d2", "expected_revision": s["revision"],
                                              "expected_generation": s["execution_generation"] + 1,
                                              "operation": "delete", "payload": {}}), 4001, "stale_generation")
    submit(c, sid, "story 8 BUSY", sub="del-1")  # a turn of about two seconds
    running = c.call("session.resume", {"session_id": sid})
    refused(lambda: c.call("session.mutate", {"session_id": sid, "request_id": "d3", "expected_revision": running["revision"],
                                              "expected_generation": running["execution_generation"], "operation": "delete", "payload": {}}),
           4001, "session_busy")
    turn_ends(c, sid)
    s = c.call("session.resume", {"session_id": sid})
    deleted = c.call("session.mutate", {"session_id": sid, "request_id": "d4", "expected_revision": s["revision"],
                                        "expected_generation": s["execution_generation"], "operation": "delete", "payload": {}})
    eq((deleted["operation"], deleted["deleted_ids"], deleted["revision"]), ("delete", [sid], s["revision"] + 1), "deleted")
    eq(c.call("session.mutate", {"session_id": sid, "request_id": "d4", "expected_revision": s["revision"],
                                 "expected_generation": s["execution_generation"], "operation": "delete", "payload": {}}),
       deleted, "an exact retry is answered from the receipt")
    refused(lambda: c.call("session.resume", {"session_id": sid}), 4001, "not_found")
    refused(lambda: c.call("session.mutate", {"session_id": sid, "request_id": "d5", "expected_revision": s["revision"],
                                              "expected_generation": s["execution_generation"], "operation": "delete", "payload": {}}),
           4001, "not_found")
    c.close()


@drained
def t_stats_compress_branch(g, tmp):
    """BL-65: the counters by `session.stats` with the figures a scenario sets; the compress write as Hermes commits it (idle
    only, the generation up by one, a receipt for an exact retry, a noop for a short chat, a delay a scenario sets); and
    the branch."""
    c = client(g)
    sid = g.seed_chat("karga", 40)
    c.call("session.resume", {"session_id": sid})
    # nothing sized the chat yet: Hermes' zeros, no length, no source (unknown, never 0 %)
    st = c.call("session.stats", {"session_id": sid})
    eq((st["last_prompt_tokens"], st["context_length"], st["context_source"], st["compression_count"]), (0, None, None, 0), "zeros before a first turn")
    check(st["api_calls"] > 0 and st["model"] == MODEL, st)
    g.usage("karga", sid, 90, compressions=2)
    st = c.call("session.stats", {"session_id": sid})
    eq((st["last_prompt_tokens"], st["context_length"], st["context_source"], st["compression_count"]), (180_000, 200_000, "provider_usage", 2), "the figures set")
    refused(lambda: c.call("session.stats", {"session_id": NO_CHAT}), 4001, "not_found")
    # compress: fenced by the revision and the generation, refused while a turn runs, committed once with a receipt
    s = c.call("session.resume", {"session_id": sid})
    refused(lambda: c.call("session.mutate", {"session_id": sid, "request_id": "c1", "expected_revision": s["revision"],
                                              "operation": "compress", "payload": {}}), 4001, "invalid_params", field="expected_generation")
    refused(lambda: c.call("session.mutate", {"session_id": sid, "request_id": "c2", "expected_revision": s["revision"],
                                              "expected_generation": s["execution_generation"] + 1,
                                              "operation": "compress", "payload": {}}), 4001, "stale_generation")
    refused(lambda: c.call("session.mutate", {"session_id": sid, "request_id": "c3", "expected_revision": s["revision"] + 5,
                                              "expected_generation": s["execution_generation"], "operation": "compress", "payload": {}}),
           4001, "revision_conflict")
    g.lag("session.mutate", 0.6)  # a summary a model writes takes a while: the answer comes late, the write is made at once
    t0 = time.time()
    out = c.call("session.mutate", {"session_id": sid, "request_id": "c4", "expected_revision": s["revision"],
                                    "expected_generation": s["execution_generation"], "operation": "compress", "payload": {}})
    check(time.time() - t0 >= 0.5, f"the answer lagged: {time.time() - t0:.2f}s")
    g.lag("session.mutate", 0)
    eq((out["session_id"], out["operation"], out["target_session_id"], out["previous_target_session_id"]), (sid, "compress", sid, sid), "the receipt")
    eq((out["revision"], out["execution_generation"]), (s["revision"] + 1, s["execution_generation"] + 1), "the fences after it")
    eq(out["message_count"], 5, "a summary row and the last four, word for word")
    eq(out["summary"]["headline"], "Compressed: 40 → 5 messages", "Hermes' headline")
    check(out["summary"]["token_line"].startswith("Approx request size: ~") and out["summary"]["noop"] is False
          and out["summary"]["note"] is None, out["summary"])
    check("before_tokens" not in out and "after_tokens" not in out, "no before/after token numbers beside the summary's words")
    eq(c.call("session.mutate", {"session_id": sid, "request_id": "c4", "expected_revision": s["revision"],
                                 "expected_generation": s["execution_generation"], "operation": "compress", "payload": {}}),
       out, "an exact retry is answered from its receipt")
    rows = c.call("session.resume", {"session_id": sid})["messages"]
    eq((len(rows), rows[0]["role"], rows[0]["display_kind"], rows[0]["_compressed_summary"]), (5, "user", "hidden", True), "the transcript is another one now")
    st = c.call("session.stats", {"session_id": sid})
    check(st["context_source"] == "local_estimate" and st["compression_count"] == 3 and st["last_prompt_tokens"] * 100 < 85 * st["context_length"],
          f"the counters after it: {st['last_prompt_tokens']} of {st['context_length']}")
    usage = c.event("session.usage", sid)["params"]["payload"]
    eq((usage["compression_count"], usage["context_source"]), (3, "local_estimate"), "the viewers hear the compacted size")
    # refused while a turn runs: a chat of its own, with a turn of about two seconds
    busy = g.seed_chat("karga", 40, title="Busy")
    c.call("session.resume", {"session_id": busy})
    submit(c, busy, "story 8 BUSY", sub="cmp-1")
    running = c.call("session.resume", {"session_id": busy})
    refused(lambda: c.call("session.mutate", {"session_id": busy, "request_id": "c5", "expected_revision": running["revision"],
                                              "expected_generation": running["execution_generation"], "operation": "compress", "payload": {}}),
           4001, "session_busy")
    turn_ends(c, busy)
    # a short chat has nothing to compress: a noop, no revision, nothing written
    short = g.seed_chat("karga", 2, title="Short")
    c.call("session.resume", {"session_id": short})
    s = c.call("session.resume", {"session_id": short})
    noop = c.call("session.mutate", {"session_id": short, "request_id": "c6", "expected_revision": s["revision"],
                                     "expected_generation": s["execution_generation"], "operation": "compress", "payload": {}})
    eq((noop["status"], noop["summary"]["noop"], "revision" in noop), ("noop", True, False), "nothing to compress")
    eq(c.call("session.resume", {"session_id": short})["message_count"], 2, "nothing was written")
    # branch: a new chat with the transcript up to the reply's row
    s = c.call("session.resume", {"session_id": sid})
    through = s["messages"][-1]["row_id"]  # the last reply: the four kept rows (the summary's own id is above them)
    refused(lambda: c.call("session.mutate", {"session_id": sid, "request_id": "b1", "expected_revision": s["revision"],
                                              "expected_generation": s["execution_generation"], "operation": "branch",
                                              "payload": {"through_message_id": 999_999}}), 4001, "invalid_params", field="through_message_id")
    out = c.call("session.mutate", {"session_id": sid, "request_id": "b2", "expected_revision": s["revision"],
                                    "expected_generation": s["execution_generation"], "operation": "branch",
                                    "payload": {"through_message_id": through}})
    eq((out["operation"], out["branched_session_id"] != sid, out["copied_messages"], out["revision"], out["execution_generation"]),
       ("branch", True, 4, s["revision"] + 1, s["execution_generation"]), "branched")
    child = c.call("session.resume", {"session_id": out["branched_session_id"]})
    eq((child["message_count"], child["messages"][-1]["row_id"]), (4, through), "the child's transcript")
    c.close()


@drained
def t_settings(g, tmp):
    c = client(g)
    desc = c.call("runtime.describe")
    check("explicit-attachments" in desc["capabilities"], desc)
    eq(set(c.call("model.options")), {"model", "provider", "providers"}, "model.options")
    eq(c.call("config.get", {"key": "reasoning"}), {"key": "reasoning", "value": "medium", "display": "show", "model": MODEL,
                                                   "provider": "karga-fake-provider", "cwd": "", "home": g.hermes.path("karga"),
                                                   "scope": "profile"}, "config.get reasoning, the probe's read")
    eq(c.call("config.get", {"key": "full"})["config"]["approvals"]["mode"], "manual", "config.get full")
    refused(lambda: c.call("config.get", {"key": "nope"}), 4001, "invalid_params")
    eq(c.call("config.set", {"key": "model", "value": "m9"}), {"key": "model", "value": "m9", "scope": "profile"}, "config.set")
    eq(c.call("config.get", {"key": "model"})["value"], "m9", "set then get")
    refused(lambda: c.call("config.set", {"key": "nope", "value": "x"}), 4001, "invalid_params")
    eq(c.call("profiles.describe", {"name": "ops"})["model"], {"default": MODEL, "provider": "karga-fake-provider"}, "profiles.describe")
    refused(lambda: c.call("profiles.describe", {"name": "nobody"}), 4001, "not_found")
    names = [p["name"] for p in c.call("profiles.list")["profiles"]]
    eq(names, ["default", "karga", "ops"], "profiles.list")
    eq(c.call("client.capabilities", {"server_requests": True}), {"server_requests": []}, "client.capabilities")
    c.close()


@drained
def t_approval_clarify(g, tmp):
    c = client(g)
    sid = chat(g, c)
    g.speed(4, 1)  # the approved reply streams slowly: the turn is still running when the answer is repeated
    submit(c, sid, "approve rm -rf /")
    req = c.event("approval.request", sid)["params"]
    gen, pid = req["execution_generation"], req["payload"]["prompt_id"]
    eq((req["payload"]["command"], req["admission_id"] is not None), ("rm -rf /", True), "approval.request")
    check({"once", "deny"} <= set(req["payload"]["choices"]), req["payload"]["choices"])
    outsider = client(g)
    base = {"session_id": sid, "execution_generation": gen, "prompt_id": pid}
    refused(lambda: outsider.call("approval.respond", {**base, "choice": "once"}), 4001, "permission_denied", field="subscription")
    refused(lambda: c.call("approval.respond", {**base, "choice": "once", "approval_id": pid}), 4001, "invalid_params")
    refused(lambda: c.call("approval.respond", {**base, "execution_generation": gen + 1, "choice": "once"}), 4001, "stale_generation")
    stale = refused(lambda: c.call("approval.respond", {**base, "execution_generation": gen + 1, "choice": "once"}), 4001,
                    "stale_generation")
    eq(stale.data, {"reason": "stale_generation"}, "a stale refusal carries its reason alone, as 1.1.0's does")
    refused(lambda: c.call("clarify.respond", {**base, "answer": "yes"}), 4001, "invalid_params")  # the wrong kind
    refused(lambda: c.call("approval.respond", {**base, "choice": "deleted"}), 4001, "invalid_params")  # not a choice
    refused(lambda: c.call("approval.respond", {**base, "choice": "once", "include": [1]}), 4001, "invalid_params")  # no jobs
    refused(lambda: c.call("approval.respond", {**base, "choice": 1}), 4001, "invalid_params")
    eq(c.call("approval.respond", {**base, "prompt_id": "pr-none", "choice": "once"}), {"status": "already_resolved", "prompt_id": "pr-none"},
       "a prompt that is gone is answered, not refused")
    s = c.call("session.resume", {"session_id": sid})
    eq(s["prompts"][0]["prompt_id"], pid, "the snapshot lists the open prompt")
    eq(c.call("approval.respond", {**base, "choice": "once"}), {"status": "resolved", "prompt_id": pid}, "answered")
    eq(c.call("approval.respond", {**base, "choice": "deny"}), {"status": "already_resolved", "prompt_id": pid}, "answered once")
    eq(c.event("approval.settled", sid)["params"]["payload"], {"prompt_id": pid, "execution_generation": gen}, "settled names the prompt")
    g.speed(2000, 1000)
    eq(reply_of(c, sid), "rm -rf /", "the approved command is the reply")
    c.event("message.complete", sid)
    eq(c.call("session.resume", {"session_id": sid})["prompts"], [], "no prompt open")
    g.speed(400, 24)
    refused(lambda: c.call("approval.respond", {**base, "prompt_id": "pr-none", "choice": "once"}), 4001, "stale_generation")  # no turn
    submit(c, sid, "ask Tea or coffee[a/b]")
    req = c.event("clarify.request", sid)["params"]
    eq((req["payload"]["question"], req["payload"]["choices"]), ("Tea or coffee", ["a", "b"]), "clarify.request")
    base = {"session_id": sid, "execution_generation": req["execution_generation"], "prompt_id": req["payload"]["prompt_id"]}
    refused(lambda: c.call("approval.respond", {**base, "choice": "once"}), 4001, "invalid_params")  # the wrong kind
    refused(lambda: c.call("clarify.respond", {**base, "answer": "yes", "include": [1]}), 4001, "invalid_params")
    refused(lambda: c.call("clarify.respond", {**base, "answer": ["a"]}), 4001, "invalid_params")
    eq(c.call("clarify.respond", {**base, "answer": "z, please"})["status"], "resolved", "any text answers a question, not only a choice")
    c.event("clarify.settled", sid)
    eq(reply_of(c, sid), "CHOSE z, please", "the answer is the reply")
    c.event("message.complete", sid)
    submit(c, sid, "ask More?[a/b]")
    req = c.event("clarify.request", sid)["params"]
    c.call("clarify.respond", {"session_id": sid, "execution_generation": req["execution_generation"],
                               "prompt_id": req["payload"]["prompt_id"], "answer": "  "})
    eq(reply_of(c, sid), "SKIPPED", "an empty answer is a skip")
    c.event("message.complete", sid)
    submit(c, sid, "approve never answered")
    req = c.event("approval.request", sid)["params"]
    c.call("session.interrupt", {"session_id": sid, "execution_generation": req["execution_generation"]})
    settled = c.event("approval.settled", sid)["params"]
    eq((settled["payload"]["prompt_id"], "execution_generation" in settled),
       (req["payload"]["prompt_id"], False), "a prompt the turn leaves open is settled without the execution's stamp")
    complete = c.event("message.complete", sid)["params"]["payload"]
    eq(complete["status"], "interrupted", "then the turn completes")
    outsider.close()
    c.close()


@drained
def t_schedule_card(g, tmp):
    """A batched schedule card (`schedule <n>`, Hermes 1.1.0's turn-end card): its `jobs`, and `include` judged as
    `PendingControls._include` judges it; the reply says what was kept."""
    c = client(g)
    sid = chat(g, c)
    submit(c, sid, "schedule 3")
    req = c.event("approval.request", sid)["params"]
    gen, row = req["execution_generation"], req["payload"]
    base = {"session_id": sid, "execution_generation": gen, "prompt_id": row["prompt_id"]}
    eq((row["approval_kind"], [j["index"] for j in row["jobs"]]), ("schedule", [1, 2, 3]), "a batched schedule card")
    check(all(row["description"].count(j["name"]) == 1 for j in row["jobs"]), row["description"])  # each job named once
    refused(lambda: c.call("approval.respond", {**base, "choice": "once"}), 4001, "invalid_params")  # an allow names its jobs
    for include in ([], [4], ["1"], [True], 1, None):
        refused(lambda: c.call("approval.respond", {**base, "choice": "once", "include": include}), 4001, "invalid_params")
    refused(lambda: c.call("approval.respond", {**base, "choice": "deleted", "include": [1]}), 4001, "invalid_params")  # not a choice
    eq(c.call("session.resume", {"session_id": sid})["prompts"][0]["jobs"], row["jobs"], "the snapshot lists the jobs")
    eq(c.call("approval.respond", {**base, "choice": "session", "include": [3, 1, 3]}), {"status": "resolved", "prompt_id": base["prompt_id"]},
       "the kept jobs, each a row's")
    eq(reply_of(c, sid), "SAVED 1,3", "the reply says what was kept, once each and in order")
    c.event("message.complete", sid)
    # A deny takes none, with or without an `include`.
    for said in ({}, {"include": [2]}):
        submit(c, sid, "schedule 2")
        req = c.event("approval.request", sid)["params"]
        eq(c.call("approval.respond", {"session_id": sid, "execution_generation": req["execution_generation"],
                                       "prompt_id": req["payload"]["prompt_id"], "choice": "deny", **said}),
           {"status": "resolved", "prompt_id": req["payload"]["prompt_id"]}, "a deny")
        eq(reply_of(c, sid), "rejected", "nothing kept")
        c.event("message.complete", sid)
    # A lone job is a card without `jobs`, as Hermes' own: an `include` on it is refused, an allow needs none.
    submit(c, sid, "schedule 1")
    req = c.event("approval.request", sid)["params"]
    check("jobs" not in req["payload"], req["payload"])
    base = {"session_id": sid, "execution_generation": req["execution_generation"], "prompt_id": req["payload"]["prompt_id"]}
    refused(lambda: c.call("approval.respond", {**base, "choice": "once", "include": [1]}), 4001, "invalid_params")
    eq(c.call("approval.respond", {**base, "choice": "once"}), {"status": "resolved", "prompt_id": base["prompt_id"]}, "allowed as a command is")
    eq(reply_of(c, sid), "SAVED 1", "its one job")
    c.event("message.complete", sid)
    c.close()


@drained
def t_verbs(g, tmp):
    c = client(g)
    sid = chat(g, c)
    submit(c, sid, "think hmm")
    eq(c.event("reasoning.delta", sid)["params"]["payload"]["text"], "hmm", "reasoning.delta")
    eq(reply_of(c, sid), "hmm", "think replies the same")
    turn_ends(c, sid)
    submit(c, sid, "tool list_files")
    c.event("message.start", sid)
    start = c.event("tool.start", sid)["params"]["payload"]
    eq(start["name"], "list_files", "tool.start")
    eq(c.event("tool.complete", sid)["params"]["payload"]["tool_id"], start["tool_id"], "tool.complete")
    eq(turn_ends(c, sid).get("status"), None, "a tool turn completes normally")
    submit(c, sid, "job 0.5 done!")
    c.event("message.start", sid)
    eq(reply_of(c, sid), "started", "the turn that starts a job says so")
    turn_ends(c, sid)
    eq(c.call("session.resume", {"session_id": sid})["running"], False, "the job's turn ended at once")
    own = c.event("message.start", sid, 3)["params"]
    check(own["admission_id"], own)
    eq(own["payload"]["display_kind"], "internal_notification", "a turn nobody sent says so as it starts")
    eq(reply_of(c, sid), "", "the job's turn streams nothing")
    eq(turn_ends(c, sid)["text"], "done!", "its text comes with its end")
    submit(c, sid, "fail boom")
    payload = turn_ends(c, sid)
    eq((payload.get("status"), payload.get("error")), ("error", "the model failed: boom"), "failed turn")
    rows = c.call("session.resume", {"session_id": sid})["messages"]
    eq(payload.get("failure_reason"), "loop_error", "the failed turn's reason rides the complete")
    eq([(r["content"], r.get("display_metadata")) for r in rows if r.get("display_kind") == "failed_turn"],
       [(FAILED_TURN_NOTICE, None)], "the failed turn's row is Hermes' own boundary row, with no reason on it")
    submit(c, sid, "job not-a-number")
    eq(turn_ends(c, sid)["status"], "error", "a script the bot cannot read ends the turn as failed, never a chat left running")
    eq(c.call("session.resume", {"session_id": sid})["running"], False, "the chat is idle again")
    t0 = time.time()
    submit(c, sid, "after 0.3 say late")
    c.event("message.start", sid)
    c.event("message.delta", sid)
    check(time.time() - t0 >= 0.28, "after <seconds> delays the reply")
    turn_ends(c, sid)
    eq(bot_reply(c, sid, "hello there")[0], "hello there", "anything else is echoed")
    submit(c, sid, "long 3")
    text = reply_of(c, sid)
    turn_ends(c, sid)
    check(text.startswith(PARAGRAPHS[0]) and PARAGRAPHS[2] in text, "long <n> says n paragraphs")
    c.close()


@drained
def t_rows(g, tmp):
    """Stored rows as Hermes 1.1.0 answers them, key by key: `session.resume` the stored row, `session.history` the
    display projection, the transcript page the stored row with `display_content`; a plain prompt, the reply, a
    background turn, a tool call and its result, a failed turn."""
    c = client(g)
    sid = chat(g, c)
    submit(c, sid, "say plain answer", sub="sub-1")
    turn_ends(c, sid)
    g.say("karga", sid, "the job's result")
    c.event("message.start", sid)
    turn_ends(c, sid)
    submit(c, sid, "tool list_files")
    turn_ends(c, sid)
    submit(c, sid, "fail boom")
    turn_ends(c, sid)
    rows = c.call("session.resume", {"session_id": sid})["messages"]
    eq([set(r) for r in rows[:3]], [{"role", "content", "_db_persisted", "row_id", "display_metadata", "timestamp"},
                                     {"role", "content", "_db_persisted", "row_id", "timestamp"},
                                     {"role", "content", "_db_persisted", "row_id", "display_metadata", "timestamp", "display_kind"}],
       "the keys of a prompt's row, a reply's, a background turn's")
    eq([r["row_id"] for r in rows], list(range(1, 10)), "nine rows")
    eq(rows[0], {"role": "user", "content": "say plain answer", "_db_persisted": True, "row_id": 1, "timestamp": rows[0]["timestamp"],
                 "display_metadata": {"submission_id": "sub-1", "presentation": "user"}}, "a plain prompt's row")
    eq(rows[1], {"role": "assistant", "content": "plain answer", "_db_persisted": True, "row_id": 2, "timestamp": rows[1]["timestamp"]},
       "the reply's row")
    eq(rows[2], {"role": "user", "content": "the job's result", "_db_persisted": True, "row_id": 3, "timestamp": rows[2]["timestamp"],
                 "display_kind": "internal_notification", "display_metadata": {"presentation": "notice"}}, "a background turn's row")
    eq(rows[3]["content"], "the job's result", "the background turn's reply")
    eq((rows[5]["tool_calls"][0]["function"], rows[5]["finish_reason"], rows[5]["content"]),
       ({"name": "list_files", "arguments": "{}"}, "tool_calls", ""), "the call's row")
    eq({k: v for k, v in rows[6].items() if k != "timestamp"},
       {"role": "tool", "content": "list_files: ok", "_db_persisted": True, "row_id": 7, "tool_call_id": rows[5]["tool_calls"][0]["id"],
        "tool_name": "list_files"}, "the result's row")
    eq({k: v for k, v in rows[8].items() if k != "timestamp"},
       {"role": "assistant", "content": FAILED_TURN_NOTICE, "_db_persisted": True, "row_id": 9, "display_kind": "failed_turn"},
       "a failed turn's row")
    out = c.call("session.history", {"session_id": sid})
    eq(out["count"], 8, "history counts the rows it shows: the bare call is not one")
    eq([{k: v for k, v in r.items() if k != "timestamp"} for r in out["messages"]],
       [{"role": "user", "text": "say plain answer", "row_id": 1, "display_metadata": {"submission_id": "sub-1", "presentation": "user"}},
        {"role": "assistant", "text": "plain answer", "row_id": 2},
        {"role": "user", "text": "the job's result", "row_id": 3, "display_kind": "internal_notification", "display_metadata": {"presentation": "notice"}},
        {"role": "assistant", "text": "the job's result", "row_id": 4},
        {"role": "user", "text": "tool list_files", "row_id": 5, "display_metadata": rows[4]["display_metadata"]},
        {"role": "tool", "name": "list_files", "context": "{}", "tool_call_id": rows[5]["tool_calls"][0]["id"], "args": {}},
        {"role": "user", "text": "fail boom", "row_id": 8, "display_metadata": rows[7]["display_metadata"]},
        {"role": "assistant", "text": FAILED_TURN_NOTICE, "row_id": 9, "display_kind": "failed_turn"}], "session.history's projection")
    page = json.loads(http_get(g.port, f"/api/sessions/{sid}/messages?token={g.token}")[1])
    eq([(r["role"], r["display_content"]) for r in page["messages"]], [(r["role"], r["content"]) for r in rows], "the transcript page")
    c.close()


@drained
def t_ping_between_fragments(g, tmp):
    """A ping between two fragments of one message: the pong comes, and the message is completed by its last fragment
    only, never by the control frame."""
    c = client(g)
    c.recv()  # gateway.ready
    text = json.dumps({"jsonrpc": "2.0", "id": 7, "method": "ping", "params": {}})
    half = len(text) // 2
    c.send_raw(1, text[:half].encode(), fin=False)
    c.send_raw(9, b"hb")
    c.sock.settimeout(TIMEOUT)
    eq(c.frame(), (10, b"hb"), "the pong")
    c.send_raw(0, text[half:].encode(), fin=True)
    opcode, data = c.frame()
    eq((opcode, json.loads(data).get("id"), json.loads(data).get("result")), (1, 7, {"pong": True}),
       "one answer, to the whole message")
    c.close()


@drained
def t_big_picture(g, tmp):
    """An 8 MiB picture, as a phone's photo arrives: unmasked in well under a second."""
    c = client(g)
    sid = chat(g, c)
    png = b"\x89PNG" + os.urandom(8 * 1024 * 1024 - 4)
    t0 = time.time()
    out = c.call("image.attach_bytes", {"session_id": sid, "content_base64": base64.b64encode(png).decode()})
    took = time.time() - t0
    check(took < 1.0, f"8 MiB attached in {took:.2f}s")
    eq(out["bytes"], len(png), "the whole picture")
    c.close()


@drained
def t_story_speed(g, tmp):
    """`story <n> <last>`: n sentences over about n/4 seconds whatever the general speed, then a last line that says only
    the last word; `speed` changes a running turn's pieces at once."""
    c = client(g)
    sid = chat(g, c)
    g.speed(20000, 1000)
    t0 = time.time()
    submit(c, sid, "story 8 FIN")
    text = reply_of(c, sid, timeout=10)
    took = time.time() - t0
    eq(text, " ".join(STORY) + "\n\nFIN", "eight sentences, then the last line")
    check(1.7 <= took <= 2.9, f"eight sentences took {took:.2f}s, want about 2")
    turn_ends(c, sid)
    submit(c, sid, "story 1 ONE")
    t0 = time.time()
    text = reply_of(c, sid, timeout=10)
    check(0.15 <= time.time() - t0 <= 0.9 and text == STORY[0] + "\n\nONE", f"one sentence took {time.time() - t0:.2f}s")
    turn_ends(c, sid)
    g.speed(20, 1000)  # a piece every 50 ms: the test changes the speed while the turn runs
    submit(c, sid, "say " + "x" * 5000)
    sizes = []
    while True:
        frame = c.recv()
        kind = frame["params"]["type"]
        if kind == "message.delta":
            if len(sizes) == 1:
                g.speed(2000, 40)
            sizes.append(len(frame["params"]["payload"]["text"]))
        elif kind == "message.complete":
            break
    eq((sizes[0], max(sizes[-3:]), sum(sizes)), (1000, 40, 5000), "speed() takes effect on the running turn")
    g.speed(400, 24)
    c.close()


# ───────────────────────────── the control methods ─────────────────────────────


@drained
def t_control(g, tmp):
    c = client(g)
    t0 = time.time()
    sid = g.seed_chat("ops", 5000)
    made = time.time() - t0
    t0 = time.time()
    s = c.call("session.resume", {"session_id": sid, "profile": "ops"})
    served = time.time() - t0
    eq(len(s["messages"]), 5000, "seeded rows served")
    check(made + served < 1.0, f"5000 rows took {made + served:.2f}s to make and serve")
    check({"user", "assistant", "tool"} <= {r["role"] for r in s["messages"]}, "rows of mixed kinds")
    kinds = []
    g.on_frame = lambda kind, frame: kinds.append(kind)
    g.hold("session.title")
    g.hold("sessions.changed")
    c.send_text(json.dumps({"jsonrpc": "2.0", "id": 77, "method": "session.title", "params": {"session_id": sid, "profile": "ops", "title": "Held"}}))
    silence(c)
    g.release("session.title")
    eq(c.recv()["id"], 77, "the held answer came on release")
    g.release("sessions.changed")
    frame = c.recv()
    check(frame.get("method") == "event" and frame["params"]["type"] == "sessions.changed", "the held event came as an event")
    eq(kinds, ["answer:session.title", "event"], "each released frame keeps the kind it was held under")
    g.on_frame = None
    g.lose_answer("session.title")
    c.send_text(json.dumps({"jsonrpc": "2.0", "id": 78, "method": "session.title", "params": {"session_id": sid, "profile": "ops", "title": "Lost"}}))
    c.sock.settimeout(0.5)
    seen = []
    try:
        while True:
            seen.append(c.recv())
    except TimeoutError:
        pass
    eq([f for f in seen if f.get("id") == 78], [], "the lost answer never came")
    eq(c.call("session.resume", {"session_id": sid, "profile": "ops"})["info"]["title"], "Lost", "but the call was carried out")
    g.refuse("session.title", "not_found")
    refused(lambda: c.call("session.title", {"session_id": sid, "profile": "ops", "title": "Nope"}), 4001, "not_found")
    eq(c.call("session.resume", {"session_id": sid, "profile": "ops"})["info"]["title"], "Lost", "a refused call changes nothing")
    eq(len(g.calls("session.title")), 3, "calls(method)")
    eq(g.wait_call("session.title")["title"], "Nope", "wait_call gives the last call's params")
    check(len(g.calls()) > len(g.calls("session.title")), "calls() names every method")
    g.served("ops", False)
    served_profiles = [p["profile_id"] for p in g.hermes.descriptor()["served_profiles"]]
    check(not any(path.endswith("/profiles/ops") for path in served_profiles), served_profiles)
    refused(lambda: c.call("session.resume", {"session_id": sid, "profile": "ops"}), 4001, "profile_mismatch")
    g.served("ops", True)
    c.call("session.resume", {"session_id": sid, "profile": "ops"})
    status, body = http_get(g.hermes.http.server_address[1], "/api/profiles", {"X-Hermes-Gateway-Ticket": g.hermes.ticket("native-http")})
    eq(status, 200, "the profile list")
    eq(sorted(r["name"] for r in json.loads(body)["profiles"]), ["default", "karga", "ops"], "the bots are the profiles")
    c.close()


@drained
def t_drop_restart_say(g, tmp):
    c, c_ops = client(g), client(g)
    sid = chat(g, c)
    ops = chat(g, c_ops, "ops")
    submit(c, sid, "long 400")
    c.event("message.delta", sid)
    g.drop_sockets("karga")
    gone(c)
    c_ops.call("ping")  # a socket of another bot stays
    c2 = client(g)
    s = c2.call("session.resume", {"session_id": sid})
    eq(s["running"], True, "the turn still runs for a new socket")
    c2.event("message.delta", sid)
    port = g.port
    g.restart(0.4)
    gone(c2)
    gone(c_ops)
    eq(g.port, port, "the port stays")
    c3, c4 = client(g), client(g)
    ready = c3.recv()["params"]["payload"]
    check(ready["replay_epoch"], "ready again")
    s3 = c3.call("session.resume", {"session_id": sid})
    eq(s3["running"], False, "what ran is lost")
    eq((s3["pending"][0]["status"], s3["queue_held"]), ("unknown", True), "unknown admission, queue held")
    refused(lambda: submit(c4, sid, "say never"), 4001, "permission_denied", field="subscription")
    c4.close()
    sub = submit(c3, sid, "say after restart", sub="r1")
    eq(sub["status"], "queued", "the queue is held behind the unknown admission")
    unknown = s3["pending"][0]
    c3.call("prompt.resolve_unknown", {"session_id": sid, "admission_id": unknown["admission_id"],
                                       "execution_generation": unknown["execution_generation"]})
    c3.event("message.start", sid)
    eq(reply_of(c3, sid), "after restart", "the held prompt runs once the unknown admission is resolved")
    c3.event("message.complete", sid)
    c3.call("session.resume", {"session_id": ops, "profile": "ops"})
    g.say("ops", ops, "say hi there")
    c3.event("message.start", ops)
    eq(reply_of(c3, ops), "hi there", "say() starts a turn on its own")
    c3.event("message.complete", ops)
    eq(g.prompts_run("ops"), ["say hi there"], "prompts_run(bot): the scripts it ran, once per turn")
    c3.close()


# ───────────────────────────── a real karga-core ─────────────────────────────


def t_karga_core():
    if not KARGA_CORE.exists():
        print("     karga-core not built: skipped (cd karga-core && cargo build --bins)")
        return
    with tempfile.TemporaryDirectory() as tmp:
        g = FakeGateway(tmp).start()
        if SHAPES:
            g.on_frame = SHAPES.check
        home = Path(tmp) / "karga"
        home.mkdir()
        key = os.urandom(32)
        port = free_port()
        cfg = home / "karga.toml"
        cfg.write_text(f'bind = "127.0.0.1:{port}"\nupstream = "ws://127.0.0.1:{g.port}/api/ws"\nprofile = "karga"\n'
                       f'dashboard_token = "{g.token}"\ndevices = ["{ed25519_public(key)}"]\n'
                       f'[push]\nenabled = true\n')  # dry_run by default: the observer starts, nothing is sent anywhere
        env = {**os.environ, "KARGA_CONFIG": str(cfg), "KARGA_HOME": str(home), "HERMES_HOME": str(g.hermes.home)}
        env.pop("KARGA_DASHBOARD_TOKEN", None)
        log = open(home / "karga-core.log", "wb")  # kept out of the tree with the rest of the run's files
        proc = subprocess.Popen([str(KARGA_CORE), "serve"], env=env, stdout=log, stderr=log)
        try:
            until(lambda: http_get(port, "/health")[0] == 200, 15, "karga-core /health", log=home / "karga-core.log")
            health = lambda: json.loads(http_get(port, "/health")[1])  # noqa: E731
            eq(health()["hermes"]["wire"], "canonical", "the wire karga-core heard")
            until(lambda: health()["hermes"]["conformance"] == "ok", 5, "the conformance verdict", log=home / "karga-core.log")
            bots = lambda: {b["name"]: b["served"] for b in health()["profiles"]}  # noqa: E731
            check(bots().get("karga") is True and bots().get("ops") is True, bots())
            g.served("ops", False)
            until(lambda: bots().get("ops") is False, 40, "the roster learns a bot is not served")
            g.served("ops", True)
            check(len(g.calls("model.options")) >= 1, "karga-core's probe reached the fake")
            check(g.calls("session.list"), "karga-core's roster read reached the fake")
            phone = Phone(port, key).connect()
            sid = phone.call("session.create", {"source": "karga"})["session_id"]
            phone.call("session.resume", {"session_id": sid})
            submit(phone, sid, "say through karga")
            eq(reply_of(phone, sid), "through karga", "a prompt through karga-core streams back")
            phone.event("message.complete", sid)
            submit(phone, sid, "approve run it")
            card = phone.asked("approval")
            eq((card["params"]["session_id"], card["params"]["command"]), (sid, "run it"), "the approval as the phone knows it")
            out = phone.call("approval.respond", {"session_id": sid, "request_id": card["params"]["request_id"], "choice": "once"})
            eq(out.get("resolved"), 1, "approval.respond as the phone sends it")
            eq(reply_of(phone, sid), "run it", "the approved text")
            phone.event("message.complete", sid)
            # a batched schedule card: the card names each job once, and the app's answer, which names no job, keeps them all
            submit(phone, sid, "schedule 2")
            card = phone.asked("approval")
            check("jobs" not in card["params"] and card["params"]["description"].count("Job ") == 2, card["params"]["description"])
            out = phone.call("approval.respond", {"session_id": sid, "request_id": card["params"]["request_id"], "choice": "once"})
            eq(out.get("resolved"), 1, "an allow with no `include`, as every installed app sends it")
            eq(reply_of(phone, sid), "SAVED 1,2", "both jobs kept")
            phone.event("message.complete", sid)
            # the second bot: answered by a response frame, which names neither chat nor bot
            ops = phone.call("session.create", {"source": "karga", "profile": "ops"})["session_id"]
            submit(phone, ops, "approve in ops", bot="ops")
            phone.answer(phone.asked("approval"), {"choice": "deny"})
            eq(reply_of(phone, ops), "rejected", "a rejection in the second bot")
            phone.event("message.complete", ops)
            submit(phone, ops, "ask Which[a/b]", bot="ops")
            card = phone.asked("clarify")
            question = card["params"]["questions"][0]
            eq((question["question"], question["choices"]), ("Which", ["a", "b"]), "the question as the phone knows it")
            phone.answer(card, {"answers": {question["qid"]: "b"}})
            eq(reply_of(phone, ops), "CHOSE b", "the question in the second bot answered")
            phone.event("message.complete", ops)
            eq(phone.call("session.resume", {"session_id": sid}).get("open_requests"), [], "nothing is left open")
            submit(phone, sid, "long 400")
            phone.event("message.delta", sid)
            g.drop_sockets()
            try:
                gone(phone)  # karga-core ends the phone's leg with its own socket
            except Fail:
                phone.close()
            phone2 = Phone(port, key).connect()
            s = phone2.call("session.resume", {"session_id": sid})
            eq(s["running"], True, "the turn still runs after the socket was lost")
            phone2.event("message.delta", sid)
            phone2.close()
        finally:
            proc.terminate()
            try:
                proc.wait(5)
            except subprocess.TimeoutExpired:
                proc.kill()
            log.close()
            g.stop()


def tail(path, chars=600):
    """The end of a file as one line, for a failure message."""
    try:
        return " ".join(Path(path).read_text()[-chars:].split())
    except OSError:
        return "<no log>"


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


# ───────────────────────────── ed25519 (RFC 8032, the reference arithmetic) ─────────────────────────────

P = 2**255 - 19
L = 2**252 + 27742317777372353535851937790883648493
D = -121665 * pow(121666, P - 2, P) % P
BY = (4 * pow(5, P - 2, P)) % P


def _xrecover(y):
    """The x of the curve point with this y, the even root as RFC 8032 picks it (the odd one is another point)."""
    xx = (y * y - 1) * pow(D * y * y + 1, P - 2, P)
    x = pow(xx, (P + 3) // 8, P)
    if (x * x - xx) % P:
        x = x * pow(2, (P - 1) // 4, P) % P
    return P - x if x & 1 else x


B = (_xrecover(BY), BY, 1, _xrecover(BY) * BY % P)


def _add(p, q):
    x0, y0, z0, t0 = p
    x1, y1, z1, t1 = q
    a, b = (y0 - x0) * (y1 - x1) % P, (y0 + x0) * (y1 + x1) % P
    c, dd = 2 * t0 * t1 * D % P, 2 * z0 * z1 % P
    e, f, g, h = b - a, dd - c, dd + c, b + a
    return e * f % P, g * h % P, f * g % P, e * h % P


def _mul(p, n):
    q = (0, 1, 1, 0)
    while n:
        if n & 1:
            q = _add(q, p)
        p = _add(p, p)
        n >>= 1
    return q


def _compress(p):
    zinv = pow(p[2], P - 2, P)
    return (p[1] * zinv % P | ((p[0] * zinv % P) & 1) << 255).to_bytes(32, "little")


def _expand(secret):
    h = hashlib.sha512(secret).digest()
    a = int.from_bytes(h[:32], "little") & ((1 << 254) - 8) | (1 << 254)
    return a, h[32:]


RFC_VECTOR = (bytes.fromhex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"), b"",
              "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
              "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155"
              "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b")


def ed25519_public(secret):
    return base64.b64encode(_compress(_mul(B, _expand(secret)[0]))).decode()


def ed25519_sign(secret, msg):
    a, prefix = _expand(secret)
    r = int.from_bytes(hashlib.sha512(prefix + msg).digest(), "little") % L
    public = _compress(_mul(B, a))
    h = int.from_bytes(hashlib.sha512(_compress(_mul(B, r)) + public + msg).digest(), "little") % L
    return base64.b64encode(_compress(_mul(B, r)) + ((r + h * a) % L).to_bytes(32, "little")).decode()


def _decompress(point):
    y = int.from_bytes(point, "little")
    x = _xrecover(y & (1 << 255) - 1)
    if (x & 1) != y >> 255:
        x = P - x
    return (x, y & (1 << 255) - 1, 1, x * (y & (1 << 255) - 1) % P)


def ed25519_verify(public, msg, sig):
    """The verification equation karga-core runs: ``[s]B == R + [h]A``."""
    r, s = sig[:32], int.from_bytes(sig[32:], "little")
    h = int.from_bytes(hashlib.sha512(r + public + msg).digest(), "little") % L
    return _compress(_mul(B, s)) == _compress(_add(_decompress(r), _mul(_decompress(public), h)))


@drained
def t_ed25519_rfc8032(g, tmp):
    """The phone's signatures: RFC 8032's first test vector, then the verification equation for keys of its own (a
    wrong point addition once passed by luck)."""
    secret, msg, public, sig = RFC_VECTOR
    eq(ed25519_public(secret), base64.b64encode(bytes.fromhex(public)).decode(), "public key")
    eq(ed25519_sign(secret, msg), base64.b64encode(bytes.fromhex(sig)).decode(), "signature")
    for _ in range(4):
        key = os.urandom(32)
        public, msg = ed25519_public(key), b"karga-hs1" + os.urandom(32)
        check(ed25519_verify(base64.b64decode(public), msg, base64.b64decode(ed25519_sign(key, msg))), "a signature verifies")
        check(not ed25519_verify(base64.b64decode(public), msg + b"x", base64.b64decode(ed25519_sign(key, msg))), "another message fails")


# ───────────────────────────── the shapes, against Hermes' contract ─────────────────────────────


class Shapes:
    """Checks each frame the fake sends against the declared contract: a method's result, an event's payload."""

    def __init__(self, path):
        doc = json.loads(Path(path).read_text())
        self.schemas = doc["components"]["schemas"]
        self.methods = {m["name"]: m for m in doc["methods"] + doc["x-canonical-methods"]}  # the canonical wire wins
        self.notes = {n["name"]: n["params"][0]["schema"] for n in doc["x-notifications"]}
        self.errors = []

    def check(self, kind, frame):
        try:
            if kind.startswith("answer:"):
                method = kind[7:]
                if "result" in frame and method in self.methods:
                    self.errors += self.match(self.methods[method]["result"]["schema"], frame["result"], method)
                if "error" in frame:
                    check(isinstance(frame["error"]["code"], int), "error code")
                    check(isinstance(frame["error"].get("data", {}).get("reason"), str), "error data.reason")
            else:
                p = frame["params"]
                if p["type"] in self.notes:
                    self.errors += self.match(self.notes[p["type"]], p["payload"], p["type"])
                if p["type"] not in ("gateway.ready", "sessions.changed"):
                    check(isinstance(p.get("session_id"), str) and isinstance(p.get("seq"), int)
                          and isinstance(p.get("replay_epoch"), str), "envelope")
        except (Fail, KeyError, TypeError) as e:
            self.errors.append(f"{kind}: {e}: {json.dumps(frame)[:200]}")

    def match(self, schema, value, path):
        """(errors) of `value` under `schema`: required keys, no unknown key where none is allowed, the types."""
        if "$ref" in schema:
            return self.match(self.schemas[schema["$ref"].split("/")[-1]], value, path)
        if "const" in schema:
            return [] if value == schema["const"] else [f"{path}: const {schema['const']!r}"]
        if "enum" in schema:
            return [] if value in schema["enum"] else [f"{path}: not one of {schema['enum']}"]
        if "anyOf" in schema:
            return [] if any(not self.match(s, value, path) for s in schema["anyOf"]) else [f"{path}: no alternative fits"]
        t = schema.get("type")
        if t == "object":
            if not isinstance(value, dict):
                return [f"{path}: not an object"]
            props, errors = schema.get("properties", {}), []
            errors += [f"{path}: missing {k}" for k in schema.get("required", []) if k not in value]
            if schema.get("additionalProperties") is False:
                errors += [f"{path}: unknown {k}" for k in value if k not in props]
            return errors + [e for k, v in value.items() if k in props for e in self.match(props[k], v, f"{path}.{k}")]
        if t == "array":
            if not isinstance(value, list):
                return [f"{path}: not an array"]
            return [e for i, v in enumerate(value) for e in self.match(schema["items"], v, f"{path}[{i}]")]
        if t == "string" and not isinstance(value, str):
            return [f"{path}: not a string"]
        if t == "integer" and (type(value) is not int):
            return [f"{path}: not an integer"]
        if t == "number" and (type(value) not in (int, float)):
            return [f"{path}: not a number"]
        if t == "boolean" and not isinstance(value, bool):
            return [f"{path}: not a boolean"]
        if t == "null" and value is not None:
            return [f"{path}: not null"]
        return []


# ───────────────────────────── the run ─────────────────────────────


def main():
    global SHAPES
    contract = os.environ.get("HERMES_CONTRACT")
    if contract and Path(contract).is_file():
        SHAPES = Shapes(contract)
    tests = [v for k, v in globals().items() if k.startswith("t_") and callable(v)]  # in the order of this file
    ok = failed = 0
    for t in tests:
        t0 = time.time()
        try:
            t()
            print(f"ok   {t.__name__} ({time.time() - t0:.1f}s)")
            ok += 1
        except (Fail, Refused, EOFError, OSError, KeyError, TypeError, ValueError, IndexError, AttributeError) as e:
            print(f"FAIL {t.__name__}: {type(e).__name__}: {e}")
            failed += 1
    if SHAPES:
        if SHAPES.errors:
            failed += 1
            print(f"FAIL shapes: {len(SHAPES.errors)} fault(s) against the declared shapes:")
            for fault in sorted({re.sub(r"\[\d+\]", "[]", error) for error in SHAPES.errors}):
                print(f"     {fault}")
        else:
            print("ok   shapes against HERMES_CONTRACT")
            ok += 1
    print(f"{ok} passed, {failed} failed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
