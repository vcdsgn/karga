"""Fake same-user Hermes native gateway for tests and the demo. Standard library only.

Provides a private control socket, a loopback HTTP profile list and a stub `hermes`
executable, all under a directory the caller owns. It never touches a real Hermes.
"""

import contextlib
import json
import os
import secrets
import socket
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path


def start_time(pid):
    return int(Path(f"/proc/{pid}/stat").read_bytes().rsplit(b")", 1)[1].split()[19])


class FakeHermes:
    """`profiles` are the profiles created beside `default`; `unserved` names the gateway does not serve (the roster
    lists them as not running). Both default to the demo's one profile."""

    def __init__(self, root, socket_mode=0o600, profiles=("alpha",), unserved=()):
        self.home = Path(root)
        self.home.mkdir(mode=0o700, exist_ok=True)
        (self.home / "profiles").mkdir(mode=0o700, exist_ok=True)
        for name in profiles:
            (self.home / "profiles" / name).mkdir(mode=0o700, exist_ok=True)
        self.unserved = set(unserved)
        self.verbs, self.tickets, self.http_paths = [], {}, []
        self.lock = threading.Lock()
        fake = self
        http_state = fake

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                pass

            def do_GET(self):
                ticket = self.headers.get("X-Hermes-Gateway-Ticket", "")
                with http_state.lock:
                    grant = http_state.tickets.pop(ticket, None)
                    http_state.http_paths.append(self.path)
                if (
                    not grant
                    or grant[1] != "native-http"
                    or self.path != "/api/profiles"
                ):
                    self.send_response(403)
                    self.end_headers()
                    return
                body = json.dumps({"profiles": http_state.rows()}).encode()
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        self.http = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=self.http.serve_forever, daemon=True).start()
        self.sock_path = self.home / "gateway.sock"
        self.server = socket.socket(socket.AF_UNIX)
        self.server.bind(str(self.sock_path))
        os.chmod(self.sock_path, socket_mode)
        self.server.listen(8)
        threading.Thread(target=self.serve, daemon=True).start()

    def names(self):
        return ["default"] + sorted(p.name for p in (self.home / "profiles").iterdir())

    def path(self, name):
        return str(self.home if name == "default" else self.home / "profiles" / name)

    def served(self, name, served):
        """Whether the gateway serves `name`: what karga-core's roster reads in the descriptor."""
        with self.lock:
            self.unserved.discard(name)
            if not served:
                self.unserved.add(name)

    def ticket(self, purpose, profile=None):
        """A ticket for the profile list, as `identify` hands one out; the test's HTTP GET presents it."""
        ticket = secrets.token_hex(16)
        with self.lock:
            self.tickets[ticket] = (profile or self.path("default"), purpose)
        return ticket

    def rows(self):
        return [{"name": n, "path": self.path(n)} for n in self.names()]

    def descriptor(self):
        pid = os.getpid()
        return {
            "protocol": 1,
            "runtime_protocol": 1,
            "kind": "hermes-gateway",
            "pid": pid,
            "start_time": start_time(pid),
            "hermes_home": str(self.home),
            "instance_id": "qa-instance",
            "authority_epoch": 1,
            "state": "ready",
            "api_origin": f"http://127.0.0.1:{self.http.server_address[1]}",
            "supervisor": "none",
            "capabilities": ["session-authority-v1"],
            "served_profiles": [
                {"home": self.path(n), "profile_id": self.path(n)}
                for n in self.names()
                if n not in self.unserved
            ],
        }

    def serve(self):
        while True:
            try:
                conn, _ = self.server.accept()
            except OSError:
                return
            threading.Thread(target=self.handle, args=(conn,), daemon=True).start()

    def handle(self, conn):
        with conn:
            data = b""
            while b"\n" not in data:
                chunk = conn.recv(4096)
                if not chunk:
                    return
                data += chunk
            try:
                request = json.loads(data.split(b"\n")[0])
            except ValueError:
                return
            with self.lock:
                self.verbs.append(request["verb"])
            if request["verb"] == "identify":
                result = self.descriptor()
            else:
                params = request["params"]
                assert (
                    params["scope"] == "profile" and params["restart_wait"] == "refuse"
                )
                ticket = secrets.token_hex(16)
                with self.lock:
                    self.tickets[ticket] = (params["profile_id"], params["purpose"])
                result = {
                    "ticket": ticket,
                    "runtime_protocol": 1,
                    "instance_id": "qa-instance",
                    "profile_id": params["profile_id"],
                    "expires_in_seconds": 30,
                }
            with contextlib.suppress(OSError):  # who asked has gone meanwhile
                conn.sendall(
                    json.dumps(
                        {"ok": True, "protocol": 1, "id": 1, "result": result}
                    ).encode()
                    + b"\n"
                )

    def close(self):
        self.http.shutdown()
        self.server.close()


def stub_hermes(bin_dir):
    exe = bin_dir / "hermes"
    exe.write_text(
        '#!/bin/sh\necho "$@" >> "$KARGA_QA_LOG"\n'
        'case "$*" in *--help*) echo "usage --clone-from --no-alias"; exit 0;; esac\n'
        'mkdir -p "$HERMES_HOME/profiles/karga" || exit 1\n'
        'chmod 700 "$HERMES_HOME/profiles" "$HERMES_HOME/profiles/karga"\n'
        'printf inherited > "$HERMES_HOME/profiles/karga/SOUL.md"\n'
        'chmod 600 "$HERMES_HOME/profiles/karga/SOUL.md"\n'
    )
    exe.chmod(0o700)
