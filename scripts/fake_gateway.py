#!/usr/bin/env python3
"""A fake Hermes gateway for the device suite and the speed benchmark: Hermes 1.1.0's canonical wire on loopback, with
a scripted bot behind every chat and no model, no real Hermes and no network. Standard library only (Python 3.11+).

    from fake_gateway import FakeGateway                       # scripts/ on sys.path
    gateway = FakeGateway(folder, bots=("karga", "ops"))       # a hermes home with those profiles under folder
    gateway.start()                                           # ws://127.0.0.1:<gateway.port>/api/ws?token=<gateway.token>
    chat = gateway.seed_chat("ops", 5000)                     # 5000 synthetic rows
    ...
    gateway.stop()

As a program: `python3 scripts/fake_gateway.py --serve <folder>` starts one, prints the config and the environment
karga-core needs, and runs until Ctrl-C; `--self-test` runs scripts/fake_gateway_selftest.py.

One loopback port serves the dashboard's socket (`/api/ws`, RFC 6455 by hand), the HTTP routes karga-core asks of the
dashboard (`/api/memory`, `/api/sessions/{id}/messages`, `/api/files/download|stream`), and through `FakeHermes`
(scripts/fake_hermes.py) the control socket and the profile list karga-core's roster reads. Every chat belongs to one
bot; a frame's `profile` names it, as in Hermes, and the first bot given is the home of a frame that names none.

The wire is the canonical one (`hermes-gateway-v1`, `session_authority: true`): the 7-call conformance probe karga-core
makes answers as Hermes does; refusals are `4001` with a `reason` in `error.data`; unknown keys are `invalid_params` with
`fields`; events go to the sockets that resumed the chat, stamped `seq`/`replay_epoch`/`execution_generation`; a submit is
idempotent by `submission_id`, queued FIFO behind a running turn, and its receipt lists in `pending`.

The bot is scripted: the last user message's first line says what the turn does (`plan`). Faults are the control methods
at the end of `FakeGateway`, thread-safe, called from the test: `refuse`, `lose_answer`, `hold`/`release`, `drop_sockets`,
`restart`, `served`, `speed`, `usage` (a chat's context figures for `session.stats`), `lag` (an answer's delay), and the
observations `calls`, `wait_call`, `prompts_run`.

Rows are as Hermes 1.1.0 stores them (`Session.row`) and projects them for `session.history` (`Session.project`): a plain
prompt's row carries `display_metadata.submission_id`, a background turn's `display_kind: "internal_notification"`, a failed
turn ends in the fixed `failed_turn` row, whose reason rides `message.complete` and never the row.
"""

import argparse
import base64
import hashlib
import json
import os
import secrets
import socket
import sys
import threading
import time
from collections import deque
from collections.abc import Callable
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlsplit

sys.path.insert(0, str(Path(__file__).resolve().parent))
from fake_hermes import FakeHermes  # noqa: E402

MODEL, PROVIDER = "karga-fake-model", "karga-fake-provider"
PROTOCOL = "hermes-gateway-v1"
NO_CHAT = "local-" + "0" * 64  # never minted: karga-core's own "no chat" sentinel
RING_MAX = 512  # events kept per chat for session.events.since, Hermes' own bound
PAGE_MAX = 200
USAGE = {"model": MODEL, "input": 120, "output": 40, "prompt": 120, "completion": 40, "total": 160, "calls": 1}
CONTEXT_LENGTH = 200_000  # every fake chat's context window: the figures a scenario sets are a share of it
COMPRESS_KEPT = 4  # a compress keeps the last four rows word for word (Hermes' `keep_last` of two exchanges)
COMPRESS_MIN_ROWS = 4  # fewer rows have nothing to compress: a noop, no receipt (`session_mutation_compress.py`)
PICS = {b"\x89PNG": "image/png", b"\xff\xd8\xff": "image/jpeg", b"GIF8": "image/gif", b"RIFF": "image/webp", b"BM": "image/bmp"}
FAILED_TURN_NOTICE = "Your request was not processed. Send it again if you still want me to carry it out."  # agent/turn_failure_copy.py
STORY = [  # `story <n> <last>`: n sentences of a made-up report, cycled
    "The harbour bridge closed for inspection at six and opened again before noon.",
    "A tram derailed on line 4; nobody was hurt and the service resumed by four.",
    "The library extended its weekend hours for the rest of the winter.",
    "Rain moved in from the west and stayed through the evening.",
    "The council approved the bike lane on Market Street after a short debate.",
    "Two new cafés opened near the station, both with outdoor seating.",
    "The ferry ran late all morning because of the fog on the bay.",
    "A power cut hit the old town for about an hour on Tuesday night.",
]
STORY_PIECES_PER_SECOND = 16  # a story streams four pieces per sentence-second, whatever the general speed

# The keys each method takes (tui_gateway/contracts): any other key is `invalid_params`, as is a missing REQUIRED one.
KEYS = {
    "ping": set(), "runtime.describe": set(),
    "client.capabilities": {"server_requests", "desktop_local", "client", "device"},
    "model.options": {"picker_usage", "session_id", "explicit_only", "include_unconfigured", "refresh"},
    "config.get": {"key", "cwd", "session_id"},
    "config.set": {"session_id", "key", "value", "confirm_expensive_model", "scope"},
    "profiles.list": {"include_sessions"},
    "profiles.describe": {"name"},
    "mcp.servers.status": {"profile"},
    "cron.manage": {"action", "continuity", "deliver", "include_disabled", "name", "profile", "prompt", "repeat", "schedule"},
    "session.create": {"request_id", "source", "cwd", "row_cwd", "project_id", "model", "provider", "base_url", "api_key", "toolsets",
                       "reasoning", "max_turns", "ignore_rules", "yolo", "safe_mode", "ignore_user_config", "skills", "checkpoints",
                       "accept_hooks", "pass_session_id", "editor", "title", "hidden", "follow_profile_config", "service_tier",
                       "cwd_explicit", "run_budget", "verbose", "client_env", "client", "cols"},
    "session.resume": {"session_id", "title", "latest", "workspace", "source", "editor", "api_key", "defer_history",
                       "omit_messages", "cols", "display_projection"},
    "session.list": {"scope", "limit", "title", "include_hidden", "workspace", "picker", "query", "cursor"},
    "session.events.since": {"session_id", "last_sequence", "last_seen", "replay_epoch"},
    "session.interrupt": {"session_id", "execution_generation", "hold_queue"},
    "session.steer": {"session_id", "execution_generation", "text", "voice_aside", "attachments"},
    "prompt.submit": {"session_id", "text", "submission_id", "input_id", "queued", "interrupt_admission_id", "attachments", "finite",
                      "unattended", "hermes_launched", "surface", "voice_context", "interrupted", "voice_turn", "voice_aside",
                      "display_kind", "title_preview", "reply_to", "turn_author", "api_text", "goal_resume", "model_override",
                      "clarify_batch", "observe_computer"},
    "prompt.resolve_unknown": {"session_id", "admission_id", "execution_generation"},
    "prompt.resume_queue": {"session_id"},
    "session.mutate": {"session_id", "request_id", "expected_revision", "operation", "payload", "expected_generation"},
    "session.history": {"session_id"}, "session.title": {"session_id", "title", "voice_chat"},
    "session.active_list": {"current_session_id"}, "session.stats": {"session_id"},
    "image.attach_bytes": {"session_id", "content_base64", "data", "filename", "ext"},
    "image.detach": {"session_id", "path"},
    "file.attach": {"session_id", "path", "data_url", "name", "staged_upload"},
    "approval.respond": {"session_id", "execution_generation", "prompt_id", "choice", "include"},
    "clarify.respond": {"session_id", "execution_generation", "prompt_id", "answer"},
}
REQUIRED = {"config.get": {"key"}, "config.set": {"key"}, "session.resume": {"session_id"}, "session.events.since": {"session_id"},
            "session.interrupt": {"session_id", "execution_generation"}, "session.steer": {"session_id", "execution_generation", "text"},
            "prompt.submit": {"session_id", "text"}, "prompt.resolve_unknown": {"session_id", "admission_id", "execution_generation"},
            "session.mutate": {"session_id", "request_id", "expected_revision", "operation", "payload"},
            "session.history": {"session_id"}, "session.title": {"session_id"}, "image.attach_bytes": {"session_id"},
            "session.stats": {"session_id"},
            "image.detach": {"session_id", "path"}, "file.attach": {"session_id"},
            "approval.respond": {"session_id", "execution_generation", "prompt_id", "choice"},
            "clarify.respond": {"session_id", "execution_generation", "prompt_id", "answer"}}

def mint():
    """A session id as Hermes mints one: `local-` and 64 hex digits."""
    return "local-" + secrets.token_hex(32)


def mask(data, key):
    """RFC 6455 masking and unmasking, the same xor either way: the 4-byte key repeated to the payload's length and xored
    as one integer, so a picture of several megabytes takes milliseconds (a loop per byte takes seconds)."""
    n = len(data)
    if not n:
        return data
    return (int.from_bytes(data, "little") ^ int.from_bytes((key * (n // 4 + 1))[:n], "little")).to_bytes(n, "little")


def now():
    return time.time()


class Refusal(Exception):
    """A call Hermes refuses: `4001` (or -32601) with the reason in `error.data`, as `_refusal_data` writes it."""

    def __init__(self, reason, message=None, field=None, detail=None, code=4001, **data):
        """Hermes raises `AuthorityRefusal(reason)`, a `ValueError` whose text is the reason: so `error.message` is the
        reason itself, never prose (karga-core's drift check compares it with what it recorded). Only an unknown method
        has a text of its own, JSON-RPC's own verdict."""
        super().__init__(reason)
        self.code, self.message = code, message or reason
        self.data = {"reason": reason, **data}
        if field:
            self.data["field"] = field
        if detail:
            self.data["detail"] = detail

    def json(self):
        return {"code": self.code, "message": self.message, "data": self.data}


def stamp(frame_params):
    return {"jsonrpc": "2.0", "method": "event", "params": frame_params}


# ───────────────────────────── the socket ─────────────────────────────


class Socket:
    """One accepted WebSocket (RFC 6455 by hand): the handshake, the frames in, the frames out; one thread reads it."""

    GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    def __init__(self, handler, gateway):
        self.h, self.g = handler, gateway
        self.lock, self.open = threading.Lock(), True
        self.subs, self.chats = {}, set()  # session_id -> subscription_id; the chats resumed on this socket
        self.cursors = {}  # session_id -> (replay epoch, seq) a replay on this socket reached: its resume goes on from there
        self.staged: dict[str, list[str]] = {}  # session_id -> the pictures kept on this connection for the next plain submit
        self.explicit = False  # runtime.describe came on this socket: its pictures are not staged for a plain submit
        self.home = gateway.home

    def handshake(self):
        """True once upgraded; else the HTTP refusal is written and the caller returns."""
        url = urlsplit(self.h.path)
        if url.path != "/api/ws":
            return self.refuse(404, "not found")
        if parse_qs(url.query).get("token", [""])[0] != self.g.token:
            return self.refuse(403, "token required")
        key = self.h.headers.get("Sec-WebSocket-Key", "")
        if not key or "websocket" not in self.h.headers.get("Upgrade", "").lower():
            return self.refuse(400, "websocket handshake expected")
        accept = base64.b64encode(hashlib.sha1((key + self.GUID).encode()).digest()).decode()
        self.h.wfile.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                            f"Sec-WebSocket-Accept: {accept}\r\n\r\n").encode())
        return True

    def refuse(self, status, text):
        body = text.encode()
        self.h.wfile.write(f"HTTP/1.1 {status} {text}\r\nContent-Length: {len(body)}\r\nConnection: close\r\n\r\n".encode() + body)
        self.h.close_connection = True
        return False

    def _frame(self):
        """(fin, opcode, payload) of the next frame; client frames are unmasked."""
        head = self.h.rfile.read(2)
        if len(head) < 2:
            raise EOFError
        length = head[1] & 0x7F
        if length == 126:
            length = int.from_bytes(self.h.rfile.read(2), "big")
        elif length == 127:
            length = int.from_bytes(self.h.rfile.read(8), "big")
        data = b""
        if head[1] & 0x80:  # every client frame is masked: the mask, then the payload
            key = self.h.rfile.read(4)
            data = self.h.rfile.read(length) if length else b""
            data = mask(data, key)
        elif length:
            data = self.h.rfile.read(length)
        return bool(head[0] & 0x80), head[0] & 0x0F, data

    def frames(self):
        """Yields each text message (fragments joined); answers pings, ends on a close frame or EOF. A control frame never
        completes a message, whatever its fin bit says."""
        parts, kind = [], None
        while self.open:
            try:
                fin, opcode, data = self._frame()
            except (OSError, ValueError, EOFError):
                return
            if opcode == 8:  # close
                self._write(8, data[:2])
                return
            if opcode == 9:
                self._write(10, data)
                continue
            if opcode == 10:
                continue
            if opcode in (1, 2):
                parts, kind = [data], opcode
            elif opcode == 0 and parts:
                parts.append(data)
            if fin and parts and kind:
                yield b"".join(parts).decode("utf-8", "replace")
                parts, kind = [], None

    def _write(self, opcode, data):
        n = len(data)
        head = bytes([0x80 | opcode]) + (bytes([n]) if n < 126 else bytes([126]) + n.to_bytes(2, "big") if n < 65536
                                         else bytes([127]) + n.to_bytes(8, "big"))
        with self.lock:
            if self.open:
                self.h.wfile.write(head + data)

    def send(self, frame):
        self._write(1, json.dumps(frame, separators=(",", ":")).encode())

    def drop(self):
        """Off the air at once, as a cut cable: no close frame."""
        self.open = False
        try:
            self.h.connection.shutdown(2)
        except OSError:
            pass
        self.h.connection.close()


# ───────────────────────────── one chat ─────────────────────────────


class Session:
    """One chat of one bot: its rows, its event ring, its admissions, its prompts and who is resumed on it."""

    def __init__(self, bot, sid=None, title="", started_at=None, source="local"):
        self.bot, self.id, self.title, self.source = bot, sid or mint(), title, source
        self.started_at = self.last_active = started_at if started_at is not None else now()
        self.rows, self.ring = [], deque(maxlen=RING_MAX)
        self.epoch, self.seq, self.generation, self.revision = secrets.token_hex(16), 0, 0, 1
        self.queue, self.admissions, self.prompts, self.subs = [], {}, {}, {}  # subs: Socket -> subscription_id
        self.running = self.turn = self.model = None
        self.held = self.archived = False
        self.hidden = False
        self.closed = False  # by its last viewer, or by a restart: until then only the live feed lists it
        self.next_row = 1
        self.context = None  # what `session.stats` says of the chat's context (`FakeGateway.usage`); None: nothing sized it yet

    def row(self, role, content="", **extra):
        """A stored row in the key order of `ConversationMessage.as_openai_message`: `role`, `content`, the born-durable
        marker, `row_id`, then what is set on it. Filed at the end; returns it. `session.resume` answers these as they are."""
        r = {"role": role, "content": content, "_db_persisted": True, "row_id": self.next_row, **extra, "timestamp": now()}
        self.next_row += 1
        self.rows.append(r)
        return r

    def project(self):
        """The rows as `session.history` answers them (`_history_to_messages`): the text in `text`, a tool row labelled
        from its call with an 80-character `context` and its `args`; a bare tool-call row is not shown."""
        calls, out = {}, []
        for r in self.rows:
            if r.get("display_kind") == "hidden":
                continue
            if r.get("tool_calls"):
                calls.update({c["id"]: (c["function"]["name"], c["function"]["arguments"]) for c in r["tool_calls"]})
            if r["role"] == "tool":
                args = calls.get(r.get("tool_call_id"), (None, None))[1]
                try:
                    parsed = json.loads(args) if args else None
                except ValueError:
                    parsed = None
                out.append({"role": "tool", "name": calls.get(r.get("tool_call_id"), (None,))[0] or r.get("tool_name") or "tool",
                            "context": (args or "")[:80], **{k: r[k] for k in ("tool_call_id", "timestamp") if r.get(k) is not None},
                            **({"args": parsed} if parsed is not None else {})})
            elif r["role"] == "assistant" and not str(r["content"]).strip() and not r.get("reasoning"):
                continue
            else:
                out.append({"role": r["role"], "text": r["content"],
                            **{k: r[k] for k in ("timestamp", "row_id", "display_kind", "display_metadata", "reasoning")
                               if r.get(k) is not None}})
        return out

    def user_row(self, a):
        """The prompt's own row: a person's words carry their submission id (`submission_turn_scope`) and say they are
        a person's; a turn nobody sent, as a finished background job's, is an internal notice (`session_rules/display_kinds.py`)."""
        if a["automation"]:
            return self.row("user", a["text"], display_kind="internal_notification", display_metadata={"presentation": "notice"})
        metadata = {"submission_id": a["input_id"], "presentation": "user"} if a["input_id"] else {"presentation": "user"}
        return self.row("user", a["text"], display_metadata=metadata)

    def receipt(self, a):
        """The admission as Hermes' `AdmissionStatus`: the submit's answer, and a row of `pending`."""
        return {"admission_id": a["admission_id"], "ref": {"profile_id": self.bot.path, "session_id": self.id},
                "sequence": a["sequence"], "status": a["status"], "outcome": a["outcome"],
                "authority_epoch": self.bot.g.epoch, "execution_generation": a["execution_generation"],
                "cancelled_input_ids": a["cancelled_input_ids"], "terminal_input_ids": a["terminal_input_ids"]}

    def pending(self, a):
        return {**self.receipt(a), "input_id": a["input_id"], "text": a["text"], "steering": False,
                "automation": a["automation"], "display_kind": a["display_kind"]}  # display_kind: only a client's `hidden`

    def info(self):
        return {"desktop_protocol": PROTOCOL, "source": self.source, "model": self.model or MODEL, "provider": PROVIDER,
                "lazy": False, "profile_id": self.bot.path, "profile_name": self.bot.name, "cwd": "",
                "title": self.title or None, "archived": self.archived, "started_at": self.started_at,
                "last_active_at": self.last_active, "approval_mode": "manual", "fast": False, "yolo": False}

    def snapshot(self, sock, omit=False):
        """The `CanonicalSnapshot` for this socket, keyed as `session_controls.resume` answers it: the stored rows, the
        running admission first of `pending`, `queue_held`, and the three fields a resume always carries."""
        s = self
        s.closed = False
        with s.bot.g.lock:
            epoch, reached = sock.cursors.pop(s.id, (None, 0))
            if sock not in s.subs:
                s.subs[sock] = secrets.token_hex(8)
                sock.chats.add(s.id)
                for p in [p for p in s.ring if epoch == s.epoch and p["seq"] > reached]:  # what came since the replay
                    s.bot.g.deliver(sock, p["type"], stamp(p))
            out = {"session_id": s.id, "stored_session_id": s.id, "messages": [] if omit else [dict(r) for r in s.rows],
                   "message_count": len(s.rows), "todo_state": None, "running": s.running is not None,
                   "authority_epoch": s.bot.g.epoch, "replay_epoch": s.epoch, "last_sequence": s.seq,
                   "subscription_id": s.subs[sock], "revision": s.revision, "execution_generation": s.generation,
                   "pending": [s.pending(a) for a in ([s.running] if s.running else []) + s.queue],
                   "queue_held": s.held, "prompts": [dict(p["row"]) for p in s.prompts.values()],
                   "info": s.info(), "pending_connection": None, "open_requests": []}
            if omit:
                out["messages_omitted"] = True
            return out

    def publish(self, kind, payload, execution=True, admission=None):
        """One event of this chat to the sockets resumed on it, stamped as Hermes stamps its frames: the claim's
        execution (`admission`, else the running one) on the turn's frames."""
        s = self
        params = {"type": kind, "session_id": s.id, "payload": payload}
        claim = admission or (s.running if execution else None)
        with s.bot.g.lock:
            if claim is not None:
                params = {"execution_generation": claim["execution_generation"], "authority_epoch": s.bot.g.epoch,
                          "admission_id": claim["admission_id"], **params}
            s.seq += 1
            params.update(replay_epoch=s.epoch, seq=s.seq)
            s.ring.append(params)
            viewers = list(s.subs)
            swallow = s.bot.g.faults["swallow"]
            if swallow.get(kind, (0, 0))[1]:  # after so many of the kind, so many more reach nobody and are in no replay
                wait, left = swallow[kind]
                swallow[kind] = (wait - 1, left) if wait else (0, left - 1)
                if not wait:
                    s.ring.pop()
                    return stamp(params)
        frame = stamp(params)
        for sock in viewers:
            s.bot.g.deliver(sock, kind, frame)
        return frame

    def info_event(self):
        """`session.info`: what a viewer needs after the queue or the turn changed."""
        s = self
        return s.publish("session.info", {"stored_session_id": s.id, "pending": [s.pending(a) for a in s.queue],
                                          "authority_epoch": s.bot.g.epoch, "queue_held": s.held,
                                          "desktop_protocol": PROTOCOL, "running": s.running is not None,
                                          "execution_generation": s.generation, "revision": s.revision}, execution=False)

    def since(self, last_sequence, replay_epoch):
        """`session.events.since`: the ring after the cursor, or nothing and `truncated` when the cursor cannot be trusted."""
        with self.bot.g.lock:
            latest = self.seq
            oldest = self.ring[0]["seq"] if self.ring else latest + 1
            missing = replay_epoch != self.epoch or last_sequence > latest or last_sequence + 1 < oldest
            events = [] if missing else [dict(p) for p in self.ring if p["seq"] > last_sequence]
            return {"events": events, "latest_seq": latest, "last_sequence": latest, "epoch": self.epoch,
                    "replay_epoch": self.epoch, "truncated": missing, "snapshot_required": missing, "count": len(events)}

    def list_row(self):
        return {"session_id": self.id, "id": self.id, "title": self.title, "source": self.source, "started_at": self.started_at,
                "message_count": len(self.rows), "running": self.running is not None, "model": self.model or MODEL,
                "preview": (str(self.rows[-1]["content"]) if self.rows else "")[:120],
                "last_active_at": self.last_active, "last_reply": self._last_reply()}

    def _last_reply(self):
        for r in reversed(self.rows):
            if r["role"] == "assistant" and r["content"] and r.get("display_kind") != "failed_turn":
                return str(r["content"])[:160]
        return None

    def active_row(self, current):
        last = self.rows[-1] if self.rows else {}
        return {"current": self.id == current, "id": self.id, "session_key": f"{self.bot.name}:{self.id}", "title": self.title,
                "model": self.model or MODEL, "preview": (str(last["content"]) if last else "")[:120], "started_at": self.started_at,
                "last_active": self.last_active, "message_count": len(self.rows),
                "status": "working" if self.running is not None else "idle"}

    def admit(self, text, submission_id=None, attachments=(), automation=False, display_kind=None):
        """A new admission at the end of the queue (or the same one again for the same submission id); starts the drain.
        `display_kind` is a client's own (`hidden`); a background turn's kind is on its row, not on the pending entry."""
        g = self.bot.g
        with g.lock:
            for a in self.admissions.values():
                if a["input_id"] and a["input_id"] == submission_id:
                    return self.receipt(a), False
            a = {"admission_id": "adm-" + secrets.token_hex(8), "sequence": g.next_sequence(), "status": "queued", "outcome": None,
                 "execution_generation": None, "input_id": submission_id, "text": text, "automation": automation,
                 "display_kind": display_kind, "attachments": [dict(x) for x in attachments],
                 "cancelled_input_ids": [], "terminal_input_ids": [], "user_row_id": None}
            self.admissions[a["admission_id"]] = a
            self.queue.append(a)
            self.held, self.revision = False, self.revision + 1  # a new prompt lets the parked queue go
        self.drain()
        if self.running is not a:
            self.info_event()  # queued behind a turn: the turn publishes its own info when it starts
        with g.lock:
            return self.receipt(a), True

    def drain(self):
        """Starts the head of the queue when the chat is idle and not held."""
        g = self.bot.g
        with g.lock:
            if self.running is not None or self.held or not self.queue:
                return
            a = self.queue[0]
            if a["status"] == "unknown":
                return
            self.queue.pop(0)
            self.generation += 1
            a.update(status="started", execution_generation=self.generation)
            g.ran.append((self.bot.name, a["text"]))
            a["user_row_id"] = self.user_row(a)["row_id"]
            self.running = a
            self.turn = Turn(self, a)
            self.turn.thread.start()

    def ask(self, kind, fields):
        """An approval or a question the turn waits on; answered by approval.respond / clarify.respond."""
        s = self
        with s.bot.g.lock:
            p = {"prompt_id": "pr-" + secrets.token_hex(8), "execution_generation": s.generation, "kind": kind,
                 "event": threading.Event(), "answer": None}
            p["row"] = {"kind": kind, "prompt_id": p["prompt_id"], "execution_generation": s.generation, **fields}
            s.prompts[p["prompt_id"]] = p
            s.revision += 1
        s.publish(kind + ".request", dict(p["row"]))
        return p

    def settle(self, p, answer):
        """The answer to a prompt: its `settled` event, then the waiting turn goes on."""
        with self.bot.g.lock:
            self.prompts.pop(p["prompt_id"], None)
            p["answer"] = answer
            self.revision += 1
        self.publish(p["kind"] + ".settled", {"prompt_id": p["prompt_id"], "execution_generation": p["execution_generation"]})
        p["event"].set()

    def finish(self, status=None, error=None):
        """Ends the running turn: `message.complete`, the receipt terminal, `session.info`, then the next admission."""
        s, a, g = self, self.running, self.bot.g
        if a is None:
            return
        with g.lock:  # settled first: a viewer that resumes on the heel of the complete sees the turn over
            payload = {"text": s.turn.spoke if s.turn else "", "usage": USAGE}
            if status:
                payload["status"] = status
                if error:
                    payload.update(error=error, failure_reason="loop_error")
            else:
                payload["persisted_turn"] = {"row_ids": [r["row_id"] for r in s.rows[a["user_row_id"] - 1:]],
                                             "complete": True, "user_row_id": a["user_row_id"],
                                             "final_assistant_row_id": s.rows[-1]["row_id"] if len(s.rows) > a["user_row_id"] - 1 else None,
                                             "submission_id": a["input_id"]}
            a["status"], a["outcome"] = "terminal", "interrupted" if status == "interrupted" else "error" if status else "completed"
            a["terminal_input_ids"] = [a["input_id"]] if a["input_id"] else []
            s.running = s.turn = None
            s.revision += 1
            s.last_active = now()
            # A prompt the turn leaves open is settled with it (`snapshot` publishes what is no longer active). It is a
            # broadcast without the execution's stamp: the claim is over.
            settled = [(p["kind"] + ".settled", {"prompt_id": p["prompt_id"], "execution_generation": p["execution_generation"]})
                       for p in s.prompts.values()]
            s.prompts = {}
        s.publish("message.complete", payload, admission=a)
        if not s.title:  # Hermes has its model name a chat after the first turn; here the prompt's first words do
            s.title = " ".join(a["text"].split()[:6])
            s.publish("session.title", {"session_id": s.id, "title": s.title}, execution=False)
        for kind, payload_ in settled:
            s.publish(kind, payload_, execution=False)
        s.info_event()
        g.changed(s.bot)
        s.drain()

    def restart(self):
        """A new owner process: what ran is `unknown` and heads the queue, held until resolved; a new replay epoch, an
        empty ring, no subscriptions and no prompts. Stored chats stay."""
        s = self
        if s.turn:
            s.turn.stop.set()
        for p in s.prompts.values():
            p["event"].set()
        if s.running is not None:
            s.running.update(status="unknown", outcome=None)
            s.queue.insert(0, s.running)
            s.held = True
        s.turn = s.running = None
        s.epoch, s.seq, s.prompts, s.subs = secrets.token_hex(16), 0, {}, {}
        s.ring.clear()
        s.closed = True


# ───────────────────────────── the scripted bot ─────────────────────────────


VERBS = {"say", "whole", "think", "long", "story", "tool", "approve", "ask", "schedule", "job", "picture", "fail", "compacted"}


def plan(text):
    """The steps of a turn as the bot reads the prompt: a list of `(delay, verb, argument)`.

    The first line decides, after an optional `after <seconds>`: `say <text>`, `whole <text>`, `think <text>`, `long <n paragraphs>`,
    `story <n> <last>`, `tool <name>`, `approve <command>`, `ask <question>[a/b]`, `schedule <n jobs>`, `job <seconds> <text>`,
    `picture`, `fail <reason>`, `compacted <seconds> <text>`; any other line is echoed back.
    """
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    first, delay = lines[0] if lines else "", 0.0
    if first.startswith("after "):
        _, secs, rest = first.split(" ", 2) if first.count(" ") >= 2 else (first, first[6:], "")
        try:
            delay = float(secs)
        except ValueError:
            delay = 0.0
        first = rest or (lines[1] if len(lines) > 1 else "")
    verb, _, arg = first.partition(" ")
    return [(delay, verb, arg.strip())] if verb in VERBS else [(delay, "echo", first)]


PARAGRAPHS = [
    "The quick brown fox jumps over the lazy dog while the kettle hums on the stove; outside, a tram rings its bell and the "
    "street fills with the sound of the morning.",
    "A table of the first five stops:\n\n| Stop | Line | Minutes |\n| --- | --- | --- |\n| Central | 4 | 0 |\n| Market | 4 | 3 |\n"
    "| Harbour | 4 | 7 |\n| Museum | 4 | 11 |\n| Park | 4 | 15 |\n\nThe last one is a twelve minute walk from here.",
    "```python\ndef fib(n):\n    a, b = 0, 1\n    for _ in range(n):\n        a, b = b, a + b\n    return a\n```\n\n"
    "It is O(n) and needs two variables of state.",
    "To sum up: the change is small, the risk is contained to one module, and the tests cover both paths. Nothing else in "
    "the tree is touched, and the configuration keeps its shape.",
]


def story_text(n):
    """The n sentences `story <n> <last>` says before its last line."""
    return " ".join(STORY[i % len(STORY)] for i in range(n))


class Done(Exception):
    """The turn is over before the plan's end (a failed turn, a background job)."""


class Turn:
    """One running turn of the scripted bot on a thread of its own: `stop` is the interrupt."""

    def __init__(self, session, admission):
        self.s, self.a = session, admission
        self.stop, self.spoke = threading.Event(), ""
        self.thread = threading.Thread(target=self.run, daemon=True, name=f"turn-{admission['admission_id']}")

    def run(self):
        s = self.s
        s.publish("message.start", {"turn_id": self.a["admission_id"],
                                    **({"display_kind": "internal_notification"} if self.a["automation"] else {})})
        s.info_event()
        status = None
        try:
            for delay, verb, arg in plan(self.a["text"]):
                if (delay and self.stop.wait(delay)) or self.stop.is_set():
                    break
                getattr(self, verb if hasattr(self, verb) else "echo")(arg)
                if self.stop.is_set():
                    break
        except Done:
            return
        except Exception as e:  # a script the bot cannot run (a verb's argument it cannot read): the turn ends as a
            s.row("assistant", FAILED_TURN_NOTICE, display_kind="failed_turn")  # failed one, never a chat left running
            if s.turn is self:
                s.finish("error", f"the script could not run: {e!r}")
            return
        finally:
            if self.stop.is_set():
                status = "interrupted"
        if s.turn is self:
            s.finish(status)

    def stream(self, text, kind="message.delta", until=None, size=None):
        """Text in pieces at the gateway's speed, read at each piece so `speed` takes effect at once; with `until`
        (a monotonic deadline) the pieces spread evenly over the time left, cut to `size` when given. What went out
        before a stop is returned."""
        g, sent, i = self.s.bot.g, "", 0
        while i < len(text) and not self.stop.is_set():
            piece = text[i:i + max(1, size or g.chars_per_piece)]
            placed = {"turn_id": self.a["admission_id"], "segment": 0, "offset": i} if kind == "message.delta" else {}
            self.s.publish(kind, {"text": piece, **placed})
            sent += piece
            i += len(piece)
            if i >= len(text):
                break
            left = (len(text) - i + len(piece) - 1) // len(piece)
            pause = (until - time.monotonic()) / left if until is not None else 1 / max(g.pieces_per_second, 0.001)
            time.sleep(max(0.0, pause))
        return sent

    def say(self, text, until=None, size=None):
        sent = self.stream(text, until=until, size=size)
        if sent:
            self.s.row("assistant", sent)
            self.spoke = sent

    echo = say

    def whole(self, text):
        """The reply as one final send: no piece of it, the text in `message.complete` alone, as Hermes sends a turn it
        started on its own."""
        self.s.row("assistant", text)
        self.spoke = text

    def think(self, text):
        """A reasoning piece, then the same text as the reply; one row carries both."""
        thought = self.stream(text, "reasoning.delta")
        sent = self.stream(text)
        if sent or thought:
            self.s.row("assistant", sent, reasoning=thought or None)
        self.spoke = sent

    def long(self, arg):
        n = max(1, int(arg))
        self.say("\n\n".join(PARAGRAPHS[i % len(PARAGRAPHS)] for i in range(n)))

    def story(self, arg):
        """`story <n> <last>`: n sentences in pieces of their own size, n/4 seconds in all whatever the general speed,
        then a last line that says only `<last>`."""
        count, _, last = arg.partition(" ")
        n = max(1, int(count))
        text = story_text(n) + "\n\n" + last
        self.say(text, until=time.monotonic() + n / 4, size=max(1, round(len(text) / (n * STORY_PIECES_PER_SECOND / 4))))

    def tool(self, name):
        s, tid = self.s, "tool-" + secrets.token_hex(4)
        s.publish("tool.start", {"tool_id": tid, "name": name, "args": {}})
        s.publish("tool.generating", {"name": name})
        if self.stop.wait(0.05):
            return
        result = f"{name}: ok"
        s.publish("tool.complete", {"tool_id": tid, "name": name, "result": result, "duration_s": 0.05})
        s.row("assistant", "", tool_calls=[{"id": tid, "type": "function", "function": {"name": name, "arguments": "{}"}}],
              finish_reason="tool_calls")
        s.row("tool", result, tool_call_id=tid, tool_name=name)

    def approve(self, command):
        p = self.s.ask("approval", {"command": command, "description": "", "choices": ["once", "deny", "session", "always"]})
        p["event"].wait()
        if not self.stop.is_set():
            self.say("rejected" if p["answer"] == "deny" else command)

    def ask(self, arg):
        question, _, options = arg.partition("[")
        choices = [c.strip() for c in options.rstrip("]").split("/") if c.strip()] if "[" in arg else []
        p = self.s.ask("clarify", {"question": question.strip(), "choices": choices, "multi_select": False})
        p["event"].wait()
        if not self.stop.is_set():
            self.say("SKIPPED" if not p["answer"].strip() else f"CHOSE {p['answer']}")  # an empty answer is a skip

    def schedule(self, arg):
        """`schedule <n>`: the card of n proposed jobs, as Hermes' turn-end card (`tools/cronjob_turn_proposals.py`, `_ask`):
        the description names each job and, for more than one, `jobs` lists them (`approval_kind: schedule`); a lone job is
        a card without `jobs`, as there. The reply says what was kept (`SAVED 1,2`), or `rejected`."""
        n = max(1, int(arg))
        jobs = [{"index": i, "name": f"Job {i}", "summary": f"\"Job {i}\" (daily 09:00): do thing {i}"} for i in range(1, n + 1)]
        description = (f"Schedule {jobs[0]['summary']}\nYou asked for it in this chat." if n == 1 else
                       "\n".join([f"Schedule these {n} jobs:", *(f"{j['index']}. {j['summary']}" for j in jobs),
                                  "You asked for it in this chat."]))
        fields = {"command": f"<cronjob_manage> (schedule \"{jobs[0]['name']}\")", "description": description,
                  "choices": ["once", "deny", "session", "always"], "approval_kind": "schedule", "why": "You asked for it in this chat."}
        if n > 1:
            fields["jobs"] = jobs
        p = self.s.ask("approval", fields)
        p["event"].wait()
        if not self.stop.is_set():
            kept = p["include"] if p.get("include") is not None else list(range(1, n + 1))
            self.say("rejected" if p["answer"] == "deny" else "SAVED " + ",".join(str(i) for i in kept))

    def job(self, arg):
        """The turn ends at once with `started`; `seconds` later the bot starts a turn of its own with the text, in one
        final send."""
        secs, _, text = arg.partition(" ")
        wait = max(0.0, float(secs))
        self.say("started")
        bot, sid = self.s.bot, self.s.id
        threading.Timer(wait, lambda: bot.g.say(bot.name, sid, "whole " + text)).start()
        self.s.finish()
        raise Done()

    def compacted(self, arg):
        """A tool, then the compaction Hermes does by itself in a long turn (`agent/context_compressor.py`): one summary row
        stands for everything before it, the turn's own prompt too. After the seconds the reply, which no prompt precedes. Such
        a turn is long: what a viewer missed has left the ring by its end, so a replay is cut and the rows are what is left."""
        seconds, _, text = arg.partition(" ")
        self.tool("read_file")
        with self.s.bot.g.lock:
            self.s.rows = [self.s.row("user", "[CONTEXT COMPACTION \u2014 REFERENCE ONLY] Earlier turns were compacted.", _compressed_summary=True)]
        if not self.stop.wait(float(seconds)):
            self.say(text)
            with self.s.bot.g.lock:
                self.s.ring.clear()

    def picture(self, _):
        g = self.s.bot.g
        hashes = [hashlib.sha256(g.files[a["path"]]).hexdigest()[:8] for a in self.a["attachments"] if a["path"] in g.files]
        self.say(f"{len(hashes)} picture{'' if len(hashes) == 1 else 's'}: {', '.join(hashes)}" if hashes else "No pictures.")

    def fail(self, reason):
        """The turn ends in Hermes' own boundary row; why is in `message.complete`, never in the row."""
        error = f"the model failed: {reason}"
        self.s.row("assistant", FAILED_TURN_NOTICE, display_kind="failed_turn")
        self.s.finish("error", error)
        raise Done()


# ───────────────────────────── one bot ─────────────────────────────


def include_of(row, params, choice):
    """The jobs an allow of a batched schedule card keeps, as Hermes 1.1.0's `PendingControls._include` judges it
    (`gateway/session_pending_controls.py`): None for a card without `jobs`, and for a deny, which takes none; else the
    sorted indices, each one a row's. A card that lists jobs is refused without `include` on an allow (never read as
    "every job"), and so is an `include` on a card that lists none, or one that is not a non-empty list of its rows."""
    jobs = row.get("jobs")
    if "include" not in params:
        if jobs and choice != "deny":
            raise Refusal("invalid_params")
        return None
    indices = {job["index"] for job in jobs or ()}
    include = params["include"]
    if (not indices or not isinstance(include, list) or not include
            or any(type(i) is not int or i not in indices for i in include)):
        raise Refusal("invalid_params")
    return sorted(set(include))


CREATE_SOURCES = ["cli", "tui", "gui", "acp", "tool", "oneshot"]


def sniff(data):
    """The image type the bytes say they are, by magic number as Hermes sniffs it."""
    for magic, mime in PICS.items():
        if data.startswith(magic):
            return mime
    return None


class Bot:
    """One profile the gateway serves: its chats and its settings; `served` is what the roster reads. One method per
    RPC (`m_<method with dots as underscores>`), each `(socket, params)` with `profile` already routed."""

    def __init__(self, gateway, name):
        self.g, self.name = gateway, name
        self.path = str(gateway.hermes.path(name))
        self.sessions, self.served = {}, True
        self.jobs = {}  # by id, as `cron.manage` lists them
        self.skills, self.mcp = {}, {}  # by name, as the dashboard lists them
        self.toolsets = []
        self.config = {"model": MODEL, "reasoning": "medium", "approvals.mode": "manual", "approval_mode": "manual",
                       "fast": False, "yolo": False, "busy": False, "verbose": False, "show_reasoning": True,
                       "service_tier": None, "daybreak": False, "skin": "default", "theme": "auto"}
        self.creates = {}  # request_id -> session id: a retried create is the same chat
        self.deletes = {}  # (session id, request id) -> the answer: an exact retry of a delete is answered from its receipt
        self.compresses = {}  # (session id, request id) -> the answer: an exact retry of a compress is answered from its receipt

    def chat(self, sid):
        s = self.sessions.get(sid)
        if s is None:
            if sid in self.g.index:
                raise Refusal("profile_mismatch", field="profile", detail="the chat belongs to another profile")
            raise Refusal("not_found")
        return s

    def handle(self, s):
        return {"ref": {"profile_id": self.path, "session_id": s.id}, "instance_id": self.g.instance,
                "authority_epoch": self.g.epoch, "revision": s.revision, "execution_generation": s.generation,
                "execution_state": "running" if s.running is not None
                else "unknown" if any(a["status"] == "unknown" for a in s.queue) else "idle"}

    def live(self):
        """The chats the live feed lists: running, or not closed. A phone never closes the chat it leaves, and the
        stored feed leaves an open one out (`stored_picker_sessions`, `closed_and_unviewed`; karga #30)."""
        return [s for s in self.sessions.values() if s.running is not None or not s.closed]

    # the gateway's own
    def m_ping(self, sock, p):
        return {"pong": True}

    def m_client_capabilities(self, sock, p):
        return {"server_requests": p.get("server_requests") if isinstance(p.get("server_requests"), list) else []}

    def m_runtime_describe(self, sock, p):
        sock.explicit = True
        return {"instance_id": self.g.instance, "profile_id": self.path, "authority_epoch": self.g.epoch,
                "capabilities": ["explicit-attachments", "prompt-submission-ids", "session-authority-v1"],
                "session_create": {"sources": CREATE_SOURCES, "parameters": []}, "skin": None}

    def m_model_options(self, sock, p):
        return {"model": self.config["model"], "provider": PROVIDER, "providers": [self.provider_row()]}

    def provider_row(self):
        return {"slug": PROVIDER, "name": "Karga fake provider", "models": [MODEL, MODEL + "-mini"], "is_current": True}

    def m_config_get(self, sock, p):
        """Hermes's readers: a fixed set of keys, any other `invalid_params`."""
        key = p["key"]
        if key == "full":
            return {"key": key, "config": {"display": {"show_reasoning": self.config["show_reasoning"]},
                                           "approvals": {"mode": self.config["approvals.mode"]}}}
        if key == "profile":
            return {"key": key, "home": self.path, "display": self.path}
        if key == "project":
            return {"key": key, "cwd": "", "branch": None}
        if key not in self.config:
            raise Refusal("invalid_params", field="key")
        out = {"key": key, "value": self.config[key], "model": self.config["model"], "provider": PROVIDER,
               "cwd": "", "home": self.path, "scope": "profile"}
        if key == "reasoning":
            out["display"] = "show" if self.config["show_reasoning"] else "hide"
        return out

    def m_config_set(self, sock, p):
        key, value = p["key"], p.get("value")
        if key not in self.config:
            raise Refusal("invalid_params", field="key")
        if value is not None and not isinstance(value, (str, bool)):
            raise Refusal("invalid_params", field="value")
        scope = "profile"
        with self.g.lock:
            if key == "model" and p.get("session_id"):  # the older wire's model switch, per chat
                self.chat(p["session_id"]).model = value
                scope = "session"
            else:
                self.config[key] = value
        return {"key": key, "value": value, "scope": scope}

    def m_profiles_describe(self, sock, p):
        bot = self.g.bots.get(p.get("name") or self.name)
        if bot is None:
            raise Refusal("not_found")
        return {"name": bot.name, "model": {"default": bot.config["model"], "provider": PROVIDER}, "description": "",
                "soul": "", "skills": [], "toolsets": list(bot.toolsets), "toolsets_pinned": False, "mcp_servers": []}

    def m_mcp_servers_status(self, sock, p):
        return {"checked_at": now(), "servers": [{"name": s["name"], "transport": s["transport"], "tools": 3, "connected": s["connected"] and s["enabled"],
                             "disabled": not s["enabled"], "needs_auth": False} for s in self.mcp.values()]}

    def m_cron_manage(self, sock, p):
        """Hermes' `cronjob` tool behind the RPC: a refusal is an answer with `success` false, not an error."""
        action, ref = p.get("action", "list"), p.get("name")
        if action == "list":
            rows = [j for j in self.jobs.values() if j["enabled"] or p.get("include_disabled")]
            return {"success": True, "count": len(rows), "jobs": [dict(j) for j in rows]}
        if action == "add":
            job = self.g.seed_job(self.name, ref, p.get("schedule", ""), prompt=p.get("prompt", ""), deliver=p.get("deliver", "local"))
            return {"success": True, "job_id": job, "name": ref, "schedule": p.get("schedule", ""), "deliver": p.get("deliver", "local")}
        job = self.jobs.get(ref) or next((j for j in self.jobs.values() if j["name"] == ref), None)
        if job is None:
            return {"success": False, "error": f"Job '{ref}' not found."}
        if action == "remove":
            del self.jobs[job["job_id"]]
            return {"success": True, "message": f"Cron job '{job['name']}' removed."}
        held = action == "pause"
        job.update(enabled=not held, state="paused" if held else "scheduled", paused_at="2026-01-02T08:00:00+00:00" if held else None)
        return {"success": True, "job": dict(job)}

    def m_profiles_list(self, sock, p):
        rows = [{"name": b.name, "path": b.path, "is_default": b.name == "default",
                 "model": b.config["model"], "provider": PROVIDER} for b in self.g.bots.values()]
        return {"profiles": rows, "bot_mode_protocol": True, "install_id": self.g.instance}

    # chats
    def m_session_create(self, sock, p):
        rid = p.get("request_id")
        with self.g.lock:
            s = self.sessions.get(self.creates.get(rid)) if rid else None
            if s is None:
                s = Session(self, title=p.get("title") or "", source=p.get("source") or "local", started_at=now())
                if p.get("model"):
                    s.model = p["model"]
                s.hidden = bool(p.get("hidden"))
                self.sessions[s.id] = s
                self.g.index[s.id] = s
                if rid:
                    self.creates[rid] = s.id
        out = s.snapshot(sock)  # created here: this socket is resumed on it
        self.g.changed(self)
        return out

    def m_session_resume(self, sock, p):
        s = self.chat(p["session_id"])
        if p.get("title"):
            s.title = p["title"]
        out = s.snapshot(sock, omit=bool(p.get("omit_messages")))
        self.g.changed(self)
        return out

    def m_session_list(self, sock, p):
        scope, limit = p.get("scope", "live"), p.get("limit", PAGE_MAX)
        if scope not in ("live", "stored"):
            raise Refusal("invalid_params", field="scope")
        if type(limit) is not int or not 1 <= limit <= PAGE_MAX:
            raise Refusal("invalid_params", field="limit")
        if (p.get("query") or p.get("cursor")) and scope != "stored":
            raise Refusal("invalid_params", field="query" if p.get("query") else "cursor")
        if "title" in p:  # a lookup by exact title, over every chat, answered as the stored feed is
            if "scope" in p or p.get("workspace") or p.get("picker"):
                raise Refusal("invalid_params")
            with self.g.lock:
                rows = [s.list_row() for s in self.sessions.values() if s.title == p["title"]]
            return {"sessions": rows[:1], "scope": "stored"}
        with self.g.lock:
            rows = [s.list_row() for s in self.sessions.values()
                    if (s.running is not None or not s.closed) == (scope == "live") and (p.get("include_hidden") or not s.hidden)]
            if p.get("query"):
                rows = [r for r in rows if p["query"].lower() in r["title"].lower() or p["query"] in r["id"]]
            rows.sort(key=lambda r: -(r["started_at"] if scope == "live" else r["last_active_at"]))
            offset = int(p["cursor"]) if p.get("cursor") else 0
            if offset < 0 or (p.get("cursor") and not p["cursor"].isdigit()):
                raise Refusal("invalid_params", field="cursor")
            page, end = rows[offset:offset + limit], offset + limit
        return {"sessions": page, "scope": scope, "next_cursor": str(end) if scope == "stored" and end < len(rows) else None}

    def m_session_active_list(self, sock, p):
        with self.g.lock:
            return {"sessions": [s.active_row(p.get("current_session_id")) for s in self.live()]}

    def m_session_history(self, sock, p):
        s = self.chat(p["session_id"])
        with self.g.lock:
            rows = s.project()
            return {"messages": rows, "count": len(rows)}

    def m_session_title(self, sock, p):
        s = self.chat(p["session_id"])
        if "title" in p:
            if not isinstance(p["title"], str):
                raise Refusal("invalid_params", field="title")
            with self.g.lock:
                s.title, s.revision = p["title"], s.revision + 1
            self.g.changed(self)
        return {"title": s.title, "pending": False, "session_key": f"{self.name}:{s.id}"}

    def m_session_stats(self, sock, p):
        """Hermes 1.1.0's `session.stats` (`gateway/session_usage.py`, `usage_stats`): the frozen dict. The context figures are
        the chat's own (`FakeGateway.usage`); a chat nothing sized yet answers Hermes' zeros with no length and no source."""
        s = self.chat(p["session_id"])
        with self.g.lock:
            rows = list(s.rows)
            c = s.context or {}
        calls = sum(1 for r in rows if r["role"] == "assistant" and str(r["content"]).strip())
        prompt = sum(len(str(r["content"])) // 4 for r in rows if r["role"] == "user")
        completion = sum(len(str(r["content"])) // 4 for r in rows if r["role"] == "assistant")
        used = int(c.get("last_prompt_tokens") or 0)
        return {"input_tokens": prompt, "output_tokens": completion, "cache_read_tokens": 0, "cache_write_tokens": 0,
                "prompt_tokens": prompt, "completion_tokens": completion, "total_tokens": prompt + completion,
                "reasoning_tokens": 0, "api_calls": calls, "last_prompt_tokens": used, "context_tokens": used,
                "context_length": c.get("context_length"), "config_context_length": None,
                "context_source": c.get("context_source"), "compression_count": int(c.get("compression_count") or 0),
                "avg_latency_s": None, "tokens_per_s": None, "last_turn_tokens": 0, "rate_limit": None,
                "active_subagents": 0, "model": s.model or MODEL, "provider": PROVIDER, "fallback_model": None}

    def m_session_events_since(self, sock, p):
        """No subscription is asked for: a phone replays before it resumes. A chat that is not loaded has no ring."""
        s = self.chat(p["session_id"])
        if s.closed:
            raise Refusal("not_found")
        with self.g.lock:
            replay = s.since(p.get("last_sequence", p.get("last_seen", 0)), p.get("replay_epoch"))
            if not replay["truncated"]:
                sock.cursors[s.id] = (s.epoch, s.seq)
        return replay

    def m_session_interrupt(self, sock, p):
        s = self.chat(p["session_id"])
        with self.g.lock:
            if p["execution_generation"] != s.generation:
                raise Refusal("stale_generation")
            if p.get("hold_queue"):
                s.held = True
                s.revision += 1
            if s.turn:
                s.turn.stop.set()
                for prompt in s.prompts.values():
                    prompt["event"].set()
            return self.handle(s)

    def m_session_steer(self, sock, p):
        s = self.chat(p["session_id"])
        with self.g.lock:
            if p["execution_generation"] != s.generation:
                raise Refusal("stale_generation")
            running = s.turn is not None
        return {"status": "queued" if running else "rejected", "text": p["text"],
                "execution_generation": p["execution_generation"], "authority_epoch": self.g.epoch,
                **({} if running else {"delivered": False})}

    def m_session_mutate(self, sock, p):
        op0 = p["operation"] if isinstance(p, dict) else None
        receipts = {"delete": self.deletes, "compress": self.compresses}.get(op0, {})
        if (p["session_id"], p.get("request_id")) in receipts:  # an exact retry is answered from its receipt
            with self.g.lock:
                return dict(receipts[(p["session_id"], p.get("request_id"))])
        s = self.chat(p["session_id"])
        op, payload = p["operation"], p["payload"]
        if not isinstance(payload, dict):
            raise Refusal("invalid_params", field="payload")
        if op in ("delete", "compress", "branch") and "expected_generation" not in p:  # before the fences, as `mutate` orders it
            raise Refusal("invalid_params", field="expected_generation")
        with self.g.lock:
            if p["expected_revision"] != s.revision:  # the fresh fences ride on it, for one retry without a re-read
                raise Refusal("revision_conflict", revision=s.revision, execution_generation=s.generation,
                              field="expected_revision")
            if op in ("delete", "compress", "branch"):
                # `persistence/sqlite/authority/_mutation.py` and `_runtime_retirement.py`: the generation, then idle
                # (a turn that runs or waits is `session_busy`); the chat's viewers are told, and it is gone
                if p["expected_generation"] != s.generation:
                    raise Refusal("stale_generation", revision=s.revision, execution_generation=s.generation)
                if s.running is not None or any(a["status"] in ("queued", "started", "unknown") for a in s.queue):
                    raise Refusal("session_busy")
            if op == "compress":
                return self.compress(s, p)
            if op == "branch":
                return self.branch(s, p)
            if op == "delete":
                out = {"session_id": s.id, "revision": s.revision + 1, "execution_generation": s.generation,
                       "operation": "delete", "deleted_ids": [s.id]}
                self.deletes[(s.id, p.get("request_id"))] = dict(out)
                s.publish("session.updated", {"operation": "delete", "deleted_ids": [s.id]}, execution=False)
                for viewer in list(s.subs):
                    viewer.chats.discard(s.id)
                    s.subs.pop(viewer, None)
                self.sessions.pop(s.id, None)
                self.g.index.pop(s.id, None)
                self.g.changed(self)
                return out
            if op == "rename":
                if not isinstance(payload.get("title"), str):
                    raise Refusal("invalid_params", field="title")
                s.title = payload["title"]
            elif op == "model":
                if "expected_generation" not in p:
                    raise Refusal("invalid_params", field="expected_generation")
                if p["expected_generation"] != s.generation:
                    raise Refusal("stale_generation", revision=s.revision, execution_generation=s.generation)
                if not isinstance(payload.get("model"), str):
                    raise Refusal("invalid_params", field="model")
                s.model = payload["model"]
            elif op == "archive":
                s.archived = True
            else:
                raise Refusal("invalid_params", field="operation")
            s.revision += 1
            out = {"session_id": s.id, "operation": op, "revision": s.revision}
            if op == "rename":
                out["title"] = s.title
            if op == "model":
                out.update(applied={"model": True}, model=s.model)
        self.g.changed(self)
        return out

    def compress(self, s, p):
        """`session.mutate` operation compress as Hermes 1.1.0 commits it (`session_mutations.py`, `session_mutation_compress.py`,
        `_mutation_publish.py`): idle only (checked by the caller), in place: the older rows give way to one hidden summary
        row, the last `COMPRESS_KEPT` stay word for word, the generation goes up by one and the revision with it, and the
        viewers hear the compacted size (`publish_compacted_context`). The answer carries no before/after token numbers, only
        the summary's words. A chat of fewer than `COMPRESS_MIN_ROWS` rows has nothing to compress: a noop, no receipt, no
        revision. Under `g.lock`."""
        if len(s.rows) < COMPRESS_MIN_ROWS:
            tokens = sum(len(str(r["content"])) // 4 for r in s.rows)
            return {"session_id": s.id, "operation": "compress", "status": "noop",
                    "summary": {"headline": f"No changes from compression: {len(s.rows)} messages",
                                "token_line": f"Approx request size: ~{tokens:,} tokens (unchanged)", "note": None, "noop": True,
                                "aborted": False, "blocked_by_data_policy": False, "refused_would_grow": False, "fallback_used": False}}
        head, kept = s.rows[:-COMPRESS_KEPT], s.rows[-COMPRESS_KEPT:]
        before, after = len(s.rows), len(kept) + 1
        before_tokens = sum(len(str(r["content"])) // 4 for r in s.rows)
        after_tokens = before_tokens // 5  # a summary is about a fifth of what it replaces
        summary = s.row("user", f"Summary of the {len(head)} earlier messages of this chat.", display_kind="hidden", _compressed_summary=True)
        s.rows = [summary] + kept
        s.generation, s.revision = s.generation + 1, s.revision + 1
        c = s.context or {}
        s.context = {**c, "last_prompt_tokens": after_tokens, "context_length": c.get("context_length") or CONTEXT_LENGTH,
                     "context_source": "local_estimate", "compression_count": int(c.get("compression_count") or 0) + 1}
        out = {"session_id": s.id, "operation": "compress", "revision": s.revision, "execution_generation": s.generation,
               "target_session_id": s.id, "previous_target_session_id": s.id, "message_count": len(s.rows),
               "summary": {"headline": f"Compressed: {before} → {after} messages",
                           "token_line": f"Approx request size: ~{before_tokens:,} → ~{after_tokens:,} tokens", "note": None,
                           "noop": False, "aborted": False, "blocked_by_data_policy": False, "refused_would_grow": False,
                           "fallback_used": False}}
        self.compresses[(s.id, p.get("request_id"))] = dict(out)
        s.publish("session.usage", {"prompt_cache_warm_until": 0.0, "compression_count": s.context["compression_count"],
                                    "last_prompt_tokens": after_tokens, "context_tokens": after_tokens,
                                    "context_source": "local_estimate", "context_length": s.context["context_length"]}, execution=False)
        self.g.changed(self)
        return out

    def branch(self, s, p):
        """`session.mutate` operation branch (`ReplyBranchRpc`'s write): a new chat with the transcript up to the reply's row
        `through_message_id` (`_branch_boundary`); the parent's revision moves, its generation does not. Under `g.lock`."""
        through = p["payload"].get("through_message_id")
        rows = [r for r in s.rows if isinstance(through, int) and r["row_id"] <= through]
        if not rows or rows[-1]["row_id"] != through:
            raise Refusal("invalid_params", field="through_message_id")
        child = Session(self, title=s.title, source=s.source, started_at=s.started_at)
        child.rows = [dict(r) for r in rows]
        child.next_row = through + 1
        child.closed = True
        self.sessions[child.id] = child
        self.g.index[child.id] = child
        s.revision += 1
        self.g.changed(self)
        return {"session_id": s.id, "operation": "branch", "revision": s.revision, "execution_generation": s.generation,
                "branched_session_id": child.id, "copied_messages": len(rows)}

    # prompts
    def m_prompt_submit(self, sock, p):
        self.g.require_sub(sock, p["session_id"])
        s = self.chat(p["session_id"])
        sub = p.get("submission_id") or p.get("input_id")
        if not sub or not isinstance(sub, str):
            raise Refusal("invalid_params", field="submission_id")
        if not isinstance(p["text"], str):
            raise Refusal("invalid_params", field="text")
        attachments = p.get("attachments")
        if attachments is not None:
            if not isinstance(attachments, list) or not attachments:
                raise Refusal("invalid_params", field="attachments")
            for a in attachments:
                if not isinstance(a, dict) or set(a) != {"path", "mime"} or a["path"] not in self.g.files:
                    raise Refusal("invalid_params", field="attachments", detail="a path the gateway no longer has")
        else:
            with self.g.lock:
                attachments = [] if sock.explicit else [{"path": x, "mime": self.g.mimes[x]} for x in sock.staged.pop(s.id, [])]
        return s.admit(p["text"], sub, attachments)[0]

    def m_prompt_resolve_unknown(self, sock, p):
        s = self.chat(p["session_id"])
        with self.g.lock:
            a = next((a for a in s.queue if a["admission_id"] == p["admission_id"]), None)
            if a is None:
                raise Refusal("not_found")
            if p["execution_generation"] != s.generation:
                raise Refusal("stale_generation")
            s.queue.remove(a)
            a.update(status="terminal", outcome="unknown", terminal_input_ids=[a["input_id"]] if a["input_id"] else [])
            s.held, s.revision = False, s.revision + 1
            out = s.receipt(a)
        s.info_event()
        s.drain()
        return out

    def m_prompt_resume_queue(self, sock, p):
        s = self.chat(p["session_id"])
        with self.g.lock:
            s.held, s.revision = False, s.revision + 1
            out = self.handle(s)
        s.info_event()
        s.drain()
        return out

    # attachments
    def m_image_attach_bytes(self, sock, p):
        s = self.chat(p["session_id"])
        try:
            raw = base64.b64decode(p.get("content_base64") or p.get("data") or "", validate=True)
        except (ValueError, TypeError):
            raise Refusal("invalid_params", field="content_base64") from None
        mime = sniff(raw)
        if mime is None:
            raise Refusal("invalid_params", field="content_base64", detail="not an image the gateway knows")
        path = f"attachments/{secrets.token_hex(8)}.{mime.split('/')[1]}"
        with self.g.lock:
            self.g.files[path], self.g.mimes[path] = raw, mime
            staged = sock.staged.setdefault(s.id, [])
            if not sock.explicit:
                staged.append(path)
            count = len(staged)
        return {"attached": True, "path": path, "mime": mime, "name": p.get("filename") or Path(path).name,
                "bytes": len(raw), "count": count}

    def m_image_detach(self, sock, p):
        s = self.chat(p["session_id"])
        with self.g.lock:
            staged = sock.staged.setdefault(s.id, [])
            if p["path"] in staged:
                staged.remove(p["path"])
            self.g.files.pop(p["path"], None)
            self.g.mimes.pop(p["path"], None)
            return {"detached": True, "count": len(staged)}

    def m_file_attach(self, sock, p):
        self.chat(p["session_id"])
        data_url = p.get("data_url")
        if not isinstance(data_url, str) or ";base64," not in data_url:
            raise Refusal("invalid_params", field="data_url")
        header, b64 = data_url.split(";base64,", 1)
        try:
            raw = base64.b64decode(b64, validate=True)
        except ValueError:
            raise Refusal("invalid_params", field="data_url") from None
        name = p.get("name") or "file"
        path = f"attachments/{name}"
        with self.g.lock:
            self.g.files[path] = raw
            self.g.mimes[path] = header[5:].split(";")[0] or "application/octet-stream"
        return {"attached": True, "name": name, "path": path, "ref_path": path, "ref_text": f"@file:{path}", "uploaded": True}

    # prompts the bot asks
    def m_approval_respond(self, sock, p):
        return self.respond(sock, p, "approval")

    def m_clarify_respond(self, sock, p):
        return self.respond(sock, p, "clarify")

    def respond(self, sock, p, kind):
        """The answer to a running turn's prompt, checked as `SessionAuthority.respond` then `PendingControls.respond`
        check it: the chat, the subscription, a running turn of that generation, the prompt id; then a prompt that is
        gone is `already_resolved`, never a refusal. An approval takes one of its choices, and a card that lists `jobs`
        takes `include` on an allow, as `include_of` judges it; a question takes any text, and empty is a skip."""
        s = self.chat(p["session_id"])
        self.g.require_sub(sock, s.id)
        gen, pid = p["execution_generation"], p["prompt_id"]
        answer = p.get("choice") if kind == "approval" else p.get("answer")
        with self.g.lock:
            if type(gen) is not int or s.running is None or gen != s.generation:
                raise Refusal("stale_generation")
            if not isinstance(pid, str) or not pid:
                raise Refusal("invalid_params")
            for prompt in list(s.prompts.values()):  # as the snapshot does: a prompt of another generation is settled
                if prompt["execution_generation"] != s.generation:
                    s.settle(prompt, None)
            prompt = s.prompts.get(pid)
            if prompt is None:
                return {"status": "already_resolved", "prompt_id": pid}
            if prompt["kind"] != kind or not isinstance(answer, str):
                raise Refusal("invalid_params")
            if kind == "approval":
                if answer not in prompt["row"]["choices"]:
                    raise Refusal("invalid_params")
                prompt["include"] = include_of(prompt["row"], p, answer)
        s.settle(prompt, answer)
        return {"status": "resolved", "prompt_id": pid}


# ───────────────────────────── the gateway ─────────────────────────────


class FakeGateway:
    """The fake gateway. `start()` binds the port; the control methods below are thread-safe."""

    def __init__(self, folder, bots=("karga", "ops"), port=0, token=None, pieces_per_second=400, chars_per_piece=24):
        self.folder = Path(folder)
        self.folder.mkdir(mode=0o700, parents=True, exist_ok=True)  # karga-core refuses a control socket others could reach
        self.home = bots[0]
        self.hermes = FakeHermes(self.folder / "hermes-home", profiles=[b for b in bots if b != "default"])
        self.job_count = 0
        self.restarts, self.restart_began, self.restart_seconds, self.restart_exit = 0, None, 4.0, 0  # `POST /api/gateway/restart`
        self.bots = {name: Bot(self, name) for name in dict.fromkeys(("default", *bots))}
        self.port, self.token = port, token or secrets.token_hex(16)
        self.pieces_per_second, self.chars_per_piece = pieces_per_second, chars_per_piece
        self.lock = threading.RLock()
        self.sockets, self.index, self.log, self.waiters, self.ran = [], {}, deque(maxlen=10000), {}, []
        self.faults = {"refuse": {}, "lose": {}, "swallow": {}}
        self.held = {}
        self.lags = {}  # method -> seconds: its answers go out that long after they are made
        self.files, self.mimes = {}, {}
        self.epoch, self.instance, self.replay_epoch = 1, secrets.token_hex(8), secrets.token_hex(16)
        self.changes, self.sequences = 0, 0
        self.on_frame: Callable[[str, dict], None] | None = None  # a test's hook: fn(kind, frame) for every frame sent; kind is "event" or "answer:<method>"
        self.http: ThreadingHTTPServer | None = None

    def start(self):
        self.http = ThreadingHTTPServer(("127.0.0.1", self.port), lambda req, addr, srv: Handler(req, addr, srv, self))
        self.port = self.http.server_address[1]
        threading.Thread(target=self.http.serve_forever, daemon=True, name="fake-gateway-http").start()
        return self

    def stop(self):
        self.drop_sockets()
        if self.http:
            self.http.shutdown()
            self.http.server_close()
            self.http = None
        self.hermes.close()

    @property
    def url(self):
        return f"ws://127.0.0.1:{self.port}/api/ws?token={self.token}"

    # ── the wire ──
    def serve(self, sock):
        """The reading loop of one socket, on its own thread: `gateway.ready`, then its frames until the socket ends."""
        with self.lock:
            self.sockets.append(sock)
        try:
            sock.send(stamp({"type": "gateway.ready", "payload": {
                "skin": {}, "change_events": True, "replay_epoch": self.replay_epoch, "heartbeat": True,
                "session_authority": True, "resumed_handshake": False}}))
            for text in sock.frames():
                try:
                    frame = json.loads(text)
                except ValueError:
                    sock.send({"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "parse error",
                                                                      "data": {"reason": "parse_error"}}})
                    continue
                if isinstance(frame, dict) and isinstance(frame.get("method"), str):
                    self.handle(sock, frame)
        except OSError:
            pass
        finally:
            with self.lock:
                if sock in self.sockets:
                    self.sockets.remove(sock)
                for s in self.index.values():
                    s.subs.pop(sock, None)
                sock.chats.clear()
            sock.drop()

    def handle(self, sock, frame):
        method, params = frame["method"], frame.get("params") or {}
        with self.lock:
            self.log.append((method, dict(params) if isinstance(params, dict) else {}))
            waiters = self.waiters.pop(method, [])
        for ev in waiters:
            ev.set()
        answer = self.answer(sock, method, params if isinstance(params, dict) else {})
        if answer is not None:
            self.reply(sock, method, {"jsonrpc": "2.0", "id": frame.get("id"), **answer})

    def answer(self, sock, method, params):
        try:
            with self.lock:
                refusal = self.faults["refuse"].get(method)
                if refusal:
                    refusal[1] -= 1
                    if refusal[1] <= 0:
                        del self.faults["refuse"][method]
            if refusal:
                raise refusal[0]
            bot = self.route(sock, method, params)
            self.check_keys(method, params)
            fn = getattr(bot, "m_" + method.replace(".", "_"), None)
            if fn is None:
                raise Refusal("unknown_method", f"unknown method: {method} — not available on this Hermes backend", code=-32601)
            return {"result": fn(sock, params)}
        except Refusal as r:
            return {"error": r.json()}

    def route(self, sock, method, params):
        """The bot a frame is for: its `profile`, else the socket's home; a profile the gateway does not serve is refused."""
        name = params.pop("profile", None)
        if method == "runtime.describe" and name is not None:
            raise Refusal("invalid_params", field="profile")  # the gateway's own: no bot on it
        bot = self.bots.get(name or sock.home)
        if bot is None or not bot.served:
            raise Refusal("profile_mismatch", field="profile", detail="profile is not served by this gateway")
        return bot

    @staticmethod
    def check_keys(method, params):
        if method not in KEYS:
            return
        unknown = sorted(set(params) - KEYS[method])
        missing = sorted(REQUIRED.get(method, set()) - set(params))
        if unknown or missing:
            raise Refusal("invalid_params", fields=unknown + missing)

    def reply(self, sock, method, frame):
        """An answer out, unless the method's answer is lost or held; a lagging method's goes out after its delay."""
        with self.lock:
            if self.faults["lose"].get(method):
                self.faults["lose"][method] -= 1
                return
            if method in self.held:
                self.held[method].append((sock, "answer:" + method, frame))
                return
            lag = self.lags.get(method, 0.0)
        if lag > 0:
            threading.Timer(lag, self.send, (sock, "answer:" + method, frame)).start()
            return
        self.send(sock, "answer:" + method, frame)

    def deliver(self, sock, kind, frame):
        with self.lock:
            if kind in self.held:
                self.held[kind].append((sock, "event", frame))
                return
        self.send(sock, "event", frame)

    def send(self, sock, kind, frame):
        try:
            sock.send(frame)
        except OSError:
            sock.open = False
            return
        if self.on_frame:
            self.on_frame(kind, frame)

    def require_sub(self, sock, sid):
        """The chat was resumed on this socket, as Hermes' `submission()` checks before it looks the chat up."""
        if sid not in sock.chats:
            raise Refusal("permission_denied", field="subscription", detail="resume required")

    def next_sequence(self):
        self.sequences += 1
        return self.sequences

    def changed(self, bot):
        """`sessions.changed` to every socket: a chat was created, retitled, resumed, closed or finished."""
        with self.lock:
            self.changes += 1
            frame = stamp({"type": "sessions.changed", "payload": {"profile": bot.path, "seq": self.changes}})
            for sock in list(self.sockets):
                self.deliver(sock, "sessions.changed", frame)

    # ── what a run asks of it ──
    def seed_skill(self, bot, name, category, description, enabled=True):
        self.bots[bot].skills[name] = {"name": name, "category": category, "description": description, "enabled": enabled}

    def seed_mcp(self, bot, name, enabled=True, connected=True):
        self.bots[bot].mcp[name] = {"name": name, "transport": "stdio", "enabled": enabled, "connected": connected}

    def seed_job(self, bot, name, schedule, prompt="Say how it went.", deliver="bot-chat", **fields):
        """A scheduled job of `bot`, as `cron.manage` lists it: its id. It never runs."""
        with self.lock:
            self.job_count += 1
            job = f"{self.job_count:012x}"
            self.bots[bot].jobs[job] = {
                "job_id": job, "name": name, "schedule": schedule, "prompt_preview": prompt, "deliver": deliver, "enabled": True,
                "state": "scheduled", "paused_at": None, "next_run_at": None, "last_run_at": None, "last_status": None, **fields}
        return job

    def seed_chat(self, bot, rows, title=None, id=None, started_at=1_700_000_000.0):
        """A stored chat of `bot` with `rows` synthetic rows of mixed kinds, the same every time: its session id."""
        s = Session(self.bots[bot], sid=id, title=title or f"Seeded chat of {rows} rows", started_at=started_at)
        for r in synthetic_rows(rows):
            s.row(r.pop("role"), r.pop("content"), **r)
        for i, r in enumerate(s.rows):
            r["timestamp"] = started_at + i * 37
        s.closed = True
        with self.lock:
            self.bots[bot].sessions[s.id] = s
            self.index[s.id] = s
        return s.id

    def say(self, bot, chat, script):
        """The bot starts a turn on its own in `chat`, as a finished background job does, running `script`."""
        s = self.bots[bot].chat(chat)
        s.admit(script, "say-" + secrets.token_hex(8), automation=True)

    def drop_sockets(self, bot=None):
        """Every socket off the air at once (no close frame), or only those resumed on a chat of `bot`."""
        with self.lock:
            socks = list(self.sockets) if bot is None else [
                s for s in self.sockets if any(s in c.subs for c in self.bots[bot].sessions.values())]
        for s in socks:
            s.drop()

    def restart(self, seconds_down=0.0):
        """As a new owner process: sockets gone, what ran is `unknown` and the queue held until it is resolved, prompts
        gone, new epochs and instance; stored chats stay. The port stays; the gateway is down for `seconds_down`."""
        self.drop_sockets()
        if self.http:
            self.http.shutdown()
            self.http.server_close()
        with self.lock:
            for s in self.index.values():
                s.restart()
            self.epoch, self.instance, self.replay_epoch = self.epoch + 1, secrets.token_hex(8), secrets.token_hex(16)
            self.sequences = 0
            self.sockets = []
        time.sleep(seconds_down)
        self.start()

    def served(self, bot, served):
        """Whether the gateway serves `bot`: the roster reads it in the profile list; its frames are `profile_mismatch`."""
        with self.lock:
            self.bots[bot].served = served
        self.hermes.served(bot, served)
        self.changed(self.bots[bot])

    def refuse(self, method, reason="not_found", times=1, code=4001, **said):
        """The next `times` calls of `method` are refused with `reason` and not carried out; `said` is more of Hermes' data
        (`field="subscription", detail="resume required"`)."""
        with self.lock:
            self.faults["refuse"][method] = [Refusal(reason, code=code, **said), times]

    def swallow(self, kind, after, times):
        """After `after` more events of this kind, `times` of them reach no socket and no replay: a hole in a reply whose rows are whole."""
        with self.lock:
            self.faults["swallow"][kind] = (after, times)

    def lose_answer(self, method, times=1):
        """The next `times` calls of `method` are carried out; their answers never arrive."""
        with self.lock:
            self.faults["lose"][method] = self.faults["lose"].get(method, 0) + times

    def hold(self, method):
        """Answers of `method` (and events of that type) wait until `release`."""
        with self.lock:
            self.held[method] = self.held.get(method, [])

    def usage(self, bot, chat, percent, compressions=0, source="provider_usage", length=CONTEXT_LENGTH):
        """What `session.stats` says of the chat's context from now on: `percent` of a window of `length` tokens, and how many
        compactions the chat had. Until a scenario sets it a chat answers Hermes' zeros: unknown, not 0 %."""
        s = self.bots[bot].chat(chat)
        with self.lock:
            s.context = {"last_prompt_tokens": int(length * percent / 100), "context_length": length,
                         "context_source": source, "compression_count": compressions}

    def lag(self, method, seconds):
        """From now on each answer of `method` goes out `seconds` after the call is carried out: a write whose result takes a
        while, as a summary a model writes (the operation itself is done at once; `hold` keeps an answer until released)."""
        with self.lock:
            if seconds:
                self.lags[method] = float(seconds)
            else:
                self.lags.pop(method, None)

    def speed(self, pieces_per_second, chars_per_piece):
        """How fast a turn streams from now on: pieces a second, characters a piece; a running turn takes it at once."""
        with self.lock:
            self.pieces_per_second, self.chars_per_piece = float(pieces_per_second), max(1, int(chars_per_piece))

    def release(self, method):
        """The answers and events held for `method` go out now, each still an answer or an event as it was held."""
        with self.lock:
            pending = self.held.pop(method, [])
        for sock, kind, frame in pending:
            self.send(sock, kind, frame)

    def calls(self, method=None):
        """Every call the gateway got, in arrival order, as `(method, params)`; only `method`'s when named."""
        with self.lock:
            return [(m, dict(p)) for m, p in self.log if method is None or m == method]

    def wait_call(self, method, timeout=5.0):
        """The params of the last call of `method`, waiting for one to arrive; TimeoutError when none does."""
        with self.lock:
            hits = [dict(p) for m, p in self.log if m == method]
            if hits:
                return hits[-1]
            ev = threading.Event()
            self.waiters.setdefault(method, []).append(ev)
        if not ev.wait(timeout):
            raise TimeoutError(f"no {method} call within {timeout}s")
        return self.wait_call(method)

    def prompts_run(self, bot=None):
        """The prompts the bot really ran, once per turn, in order."""
        with self.lock:
            return [text for name, text in self.ran if bot is None or name == bot]


def synthetic_rows(n):
    """`n` transcript rows of mixed kinds: short and long prose, code, a table, tool calls, reasoning."""
    prompts = ["What is the capital of Australia?", "Summarise the plan in three lines.", "Write a Fibonacci function.",
               "Which tram goes to the harbour?", "List the files in the notes folder.", "Is the build green?"]
    rows = []
    for i in range(n):
        kind, turn = i % 8, i // 8
        _text, extra = "", {}
        if kind == 0:
            role, content = "user", f"Question {turn + 1}: {prompts[turn % len(prompts)]}"
            extra = {"display_metadata": {"submission_id": f"seeded-{i}", "presentation": "user"}}
        elif 1 <= kind <= 4:
            role, content, extra = "assistant", PARAGRAPHS[kind - 1] + f" (answer {turn + 1})", {}
        elif kind == 5:
            role, content, extra = "assistant", "Let me check the files first.", {
                "reasoning": f"A listing answers this in one call ({turn + 1}).",
                "tool_calls": [{"id": f"call-{i}", "type": "function", "function": {"name": "list_files", "arguments": "{}"}}],
                "finish_reason": "tool_calls"}
        elif kind == 6:
            role, content, extra = "tool", "notes.md\nplan.txt\nideas.txt", {"tool_call_id": f"call-{i - 1}", "tool_name": "list_files"}
        else:
            role, content, extra = "assistant", f"Done: three files, as listed above (turn {turn + 1}).", {}
        rows.append({"role": role, "content": content, **extra})
    return rows


# ───────────────────────────── the HTTP side ─────────────────────────────


class Handler(BaseHTTPRequestHandler):
    """The dashboard's HTTP routes karga-core asks of it; `/api/ws` is the socket."""

    def __init__(self, request, client_address, server, gateway):
        self.gateway = gateway
        super().__init__(request, client_address, server)

    def log_message(self, *args):
        pass

    def do_GET(self):
        g, url = self.gateway, urlsplit(self.path)
        if url.path == "/api/ws":
            sock = Socket(self, g)
            if sock.handshake():
                g.serve(sock)
            return
        query = parse_qs(url.query)
        if not self.authorized(query):
            return self.plain(403, {"error": "token required"})
        if url.path == "/api/memory":
            return self.plain(200, {"active": {"provider": PROVIDER, "model": MODEL},
                                    "providers": [{"id": PROVIDER, "label": "Karga fake provider"}],
                                    "builtin_files": {"memory": 1, "user": 0}})
        if url.path == "/api/actions/gateway-restart/status":  # a restart takes a moment, then ends as `restart_exit` says
            began = g.restart_began
            running = began is not None and time.time() - began < g.restart_seconds
            return self.plain(200, {"name": "gateway-restart", "running": running, "pid": 4242 if began else None, "lines": [],
                                    "exit_code": None if running or began is None else g.restart_exit})
        if url.path == "/api/cron/delivery-targets":
            return self.plain(200, {"targets": [
                {"id": "local", "name": "Local (save only)", "home_target_set": True, "home_env_var": None},
                {"id": "telegram", "name": "Telegram", "home_target_set": True, "home_env_var": "TELEGRAM_HOME_CHANNEL"},
                {"id": "discord", "name": "Discord", "home_target_set": False, "home_env_var": "DISCORD_HOME_CHANNEL"}]})
        if url.path in ("/api/skills", "/api/mcp/servers"):
            bot = g.bots.get(query.get("profile", [""])[0])
            if bot is None:
                return self.plain(404, {"detail": "no profile"})
            return self.plain(200, list(bot.skills.values()) if url.path == "/api/skills" else {"servers": list(bot.mcp.values())})
        if url.path == "/api/cron/jobs":
            bot = g.bots.get(query.get("profile", [""])[0])
            return self.plain(200, [dict(j, id=j["job_id"]) for j in bot.jobs.values()]) if bot else self.plain(404, {"detail": "no profile"})
        if url.path in ("/api/files/download", "/api/files/stream"):
            return self.file(query.get("path", [""])[0])
        parts = url.path.split("/")  # /api/sessions/{id}/messages
        with g.lock:
            s = g.index.get(parts[3]) if len(parts) == 5 and parts[1:3] == ["api", "sessions"] and parts[4] == "messages" else None
            rows = [dict(r, display_content=r["content"]) if isinstance(r["content"], str) else dict(r) for r in s.rows] if s else None
        if rows is None:
            return self.plain(404, {"error": "session not found"})
        offset, limit = int(query.get("offset", [0])[0]), int(query.get("limit", [200])[0])
        return self.plain(200, {"messages": rows[offset:offset + limit]})

    def do_POST(self):
        g, url = self.gateway, urlsplit(self.path)
        if not self.authorized(parse_qs(url.query)):
            return self.plain(403, {"error": "token required"})
        if url.path != "/api/gateway/restart":
            return self.plain(404, {"error": "no route"})
        g.restarts += 1
        g.restart_began = time.time()
        return self.plain(200, {"ok": True, "pid": 4242, "name": "gateway-restart"})

    def do_PUT(self):
        """A job's own fields, as the dashboard's `PUT /api/cron/jobs/{id}` takes them."""
        g, url = self.gateway, urlsplit(self.path)
        query, body = parse_qs(url.query), json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
        if not self.authorized(query):
            return self.plain(403, {"error": "token required"})
        bot = g.bots.get(query.get("profile", [""])[0])
        parts = [unquote(p) for p in url.path.split("/")]
        if bot and (url.path == "/api/skills/toggle" or parts[1:4] == ["api", "mcp", "servers"]):  # one switch of the bot's
            skill = url.path == "/api/skills/toggle"
            row = (bot.skills if skill else bot.mcp).get(body.get("name") if skill else parts[4])
            if row is None:
                return self.plain(404, {"detail": "not found"})
            row["enabled"] = bool(body["enabled"])
            return self.plain(200, {"ok": True, "name": row["name"], "enabled": row["enabled"]})
        job = bot.jobs.get(url.path.rpartition("/")[2]) if bot and url.path.startswith("/api/cron/jobs/") else None
        if job is None:
            return self.plain(404, {"detail": "Job not found"})
        job.update(body.get("updates", {}))
        return self.plain(200, dict(job, id=job["job_id"]))

    def authorized(self, query):
        return self.headers.get("X-Hermes-Session-Token") == self.gateway.token or query.get("token", [""])[0] == self.gateway.token

    def plain(self, status, body):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def file(self, path):
        """A file of the fake's own folder; a `Range` gets `206`, as the dashboard serves one."""
        root, target = self.gateway.folder.resolve(), (self.gateway.folder / unquote(path)).resolve()
        if not target.is_relative_to(root) or not target.is_file():
            return self.plain(404, {"error": "file not found"})
        data = target.read_bytes()
        start, end, status, headers = 0, len(data) - 1, 200, {}
        spec = self.headers.get("Range", "")
        if spec.startswith("bytes="):  # bytes=<first>-<last>, with either end left out
            first, _, last = spec[6:].partition("-")
            start = int(first) if first else max(0, len(data) - int(last))
            end = min(int(last), len(data) - 1) if first and last else len(data) - 1
            if start > end:
                return self.plain(416, {"error": "range not satisfiable"})
            status, headers = 206, {"Content-Range": f"bytes {start}-{end}/{len(data)}"}
        self.send_response(status)
        self.send_header("Content-Type", "text/plain" if target.suffix in (".txt", ".md") else "application/octet-stream")
        self.send_header("Content-Length", str(end - start + 1))
        self.send_header("Accept-Ranges", "bytes")
        for k, v in headers.items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data[start:end + 1])


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def serve(folder, port=0, bots=("karga", "ops")):
    """`--serve`: one gateway under `folder`, its karga-core config written and printed, until Ctrl-C."""
    g = FakeGateway(folder, bots=bots, port=port).start()
    folder = g.folder.resolve()
    core_port = free_port()
    config = (f'# karga-core against the fake gateway (scripts/fake_gateway.py --serve); ports of this run only\n'
              f'bind = "127.0.0.1:{core_port}"\nupstream = "ws://127.0.0.1:{g.port}/api/ws"\nprofile = "{g.home}"\n'
              f'dashboard_token = "{g.token}"\n')
    (folder / "karga.toml").write_text(config)
    (folder / "karga-home").mkdir(exist_ok=True)
    home = f"KARGA_HOME={folder}/karga-home HERMES_HOME={g.hermes.home}"
    print(f"fake gateway: {g.url}\nkarga-core: {home} KARGA_CONFIG={folder}/karga.toml <karga-core> serve\n"
          f"pairing:   {home} <karga> pair")
    print(config)
    try:
        while True:
            time.sleep(1)
    except KeyboardInterrupt:
        g.stop()


def main(argv=None):
    parser = argparse.ArgumentParser(description="A fake Hermes gateway on the canonical wire, on loopback.")
    parser.add_argument("--self-test", action="store_true", help="run scripts/fake_gateway_selftest.py")
    parser.add_argument("--serve", metavar="FOLDER", help="start one gateway under FOLDER and print what karga-core needs")
    parser.add_argument("--port", type=int, default=0, help="the port to serve on (default: a free one)")
    args = parser.parse_args(argv)
    if args.self_test:
        os.execv(sys.executable, [sys.executable, str(Path(__file__).with_name("fake_gateway_selftest.py"))])
    if args.serve:
        serve(args.serve, port=args.port)
    parser.error("--self-test or --serve FOLDER")


if __name__ == "__main__":
    main()
