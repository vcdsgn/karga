"""A Karga server for a phone under test: the real karga-core against the fake Hermes (scripts/fake_gateway.py), and
the side-by-side build paired with it. Used by scripts/qa-karga-scenarios.py and scripts/bench-karga-device.py.

Everything lives in a throwaway folder: the server's settings (KARGA_CONFIG, K67), the fake's Hermes home, the logs. No
installed Karga, no Hermes and no service of this machine is read or touched.
"""

import argparse
import contextlib
import importlib.util
import os
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from fake_gateway import FakeGateway  # noqa: E402

spec = importlib.util.spec_from_file_location("qa_device", HERE / "qa-karga-device.py")
if spec is None or spec.loader is None:
    raise SystemExit("cannot load qa-karga-device.py")
device = importlib.util.module_from_spec(spec)
spec.loader.exec_module(device)

BOTS = ("karga", "ops")  # the default bot, and a second one


class Rig:
    """The server's side: the fake Hermes and karga-core. `gateway` is the fake, with its faults."""

    def __init__(self, bind, core, phone_host=None):
        self.bind, self.core = bind, Path(core)
        self.phone_host = phone_host or bind.rsplit(":", 1)[0]
        if not self.core.is_file():
            sys.exit(f"no karga-core at {self.core}: cd karga-core && cargo build --bins")
        self.folder = Path(tempfile.mkdtemp(prefix="karga-rig-"))
        self.gateway = FakeGateway(self.folder / "gateway", bots=BOTS)
        self.frames: list[str] = []  # what the fake sent, a line each, for the evidence of a run that failed
        self.gateway.on_frame = self.sent
        self.gateway.start()
        self.config = self.folder / "karga.toml"
        self.config.write_text(
            f'bind = "{bind}"\nupstream = "ws://127.0.0.1:{self.gateway.port}/api/ws"\nprofile = "{BOTS[0]}"\n'
            'idle_timeout_secs = 300\ndevices = []\n\n[notifications]\nmode = "time"\ninterval_minutes = 15\n\n[push]\nenabled = false\n'
        )
        self.config.chmod(0o600)
        self.process: subprocess.Popen[bytes] | None = None
        self.start_core()

    def sent(self, kind, frame):
        """One frame of the fake's: when, what, and for an event its number and the text of a piece."""
        at = f"{time.strftime('%H:%M:%S')}.{int(time.time() * 1000) % 1000:03d}"
        params = frame.get("params") or {}
        if kind == "event":
            text = (params.get("payload") or {}).get("text")
            said = f"{params.get('type')} seq={params.get('seq')} …{str(params.get('session_id'))[-6:]}" + (f" {text!r:.60}" if text else "")
        else:
            events = (frame.get("result") or {}).get("events")
            said = kind + (f" events={[event['seq'] for event in events]}" if events is not None else " refused" if "error" in frame else "")
        self.frames.append(f"{at} {said}")

    def environment(self):
        return {
            **os.environ,
            "HOME": str(self.folder),
            "KARGA_HOME": str(self.folder),
            "KARGA_CONFIG": str(self.config),
            "KARGA_DASHBOARD_TOKEN": self.gateway.token,
            "HERMES_HOME": str(self.gateway.hermes.home),
        }

    def start_core(self):
        with open(self.folder / "karga-core.log", "ab") as log:
            self.process = subprocess.Popen([str(self.core), "serve"], env=self.environment(), stdout=log, stderr=log)
        end = time.time() + 20
        while time.time() < end:
            with contextlib.suppress(OSError), urllib.request.urlopen(f"http://{self.bind}/health", timeout=2) as answer:
                if answer.status == 200:
                    return
            time.sleep(0.2)
        raise device.Failed(f"karga-core does not answer on {self.bind}: {self.log()[-400:]}")

    def stop_core(self):
        if self.process:
            self.process.terminate()
            try:
                self.process.wait(12)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait()
            self.process = None

    def offer_dictation(self, phone):
        """The server has dictation set up, over a speech API that is never asked: the microphone is on screen, and no
        recording has anywhere to go. The phone reads this as it connects."""
        host, port = self.bind.rsplit(":", 1)
        if self.phone_host != host:
            # the server names the address it is bound to for speech; on an emulator that is the emulator itself, so its
            # port leads here
            phone.raw("reverse", f"tcp:{port}", f"tcp:{port}")
        self.stop_core()
        secret = self.folder / "dictation.secret"
        secret.write_text(secrets.token_hex(32))
        secret.chmod(0o600)
        with open(self.config, "a") as config:
            config.write(f'\n[dictation]\nprovider = "api"\nurl = "https://192.0.2.1/v1"\nmodel = "none"\nsecret_file = "{secret}"\n')
        self.start_core()

    def restart(self, seconds_down=2.0):
        """The whole server goes and comes back: karga-core, and Hermes as a new process."""
        self.stop_core()
        self.gateway.restart(seconds_down)
        self.start_core()

    def log(self):
        """karga-core's own log, without its colours."""
        return re.sub(r"\x1b\[[0-9;]*m", "", (self.folder / "karga-core.log").read_text(errors="replace"))

    def pair(self, phone):
        """The side-by-side build starts from nothing and is paired with this server; its data before is gone."""
        phone.shell(f"pm clear {device.PACKAGE}")
        phone.shell(f"pm grant {device.PACKAGE} android.permission.POST_NOTIFICATIONS 2>/dev/null")  # asked from Android 13 on
        offer = subprocess.Popen(
            [str(self.core), "pair-qr", "--karga", "phone-under-test"], env=self.environment(), stdout=subprocess.PIPE, stderr=subprocess.DEVNULL
        )
        try:
            assert offer.stdout
            link = None
            for line in offer.stdout:
                if found := re.search(rb"karga-pair://\S+", line):
                    link = found.group(0).decode().replace(self.bind, f"{self.phone_host}:{self.bind.rsplit(':', 1)[1]}")
                    break
            if not link:
                raise device.Failed("karga-core printed no pairing link")
            device.pair(phone, argparse.Namespace(link=link))
        finally:
            offer.terminate()
            offer.wait()
        end = time.time() + 40
        while time.time() < end and not phone.find("Menu"):
            for word in ("Start chatting", "Not now", "Continue", "Skip"):
                if hit := phone.find(word):
                    phone.tap(hit)
                    break
            time.sleep(0.5)
        phone.wait("Menu", 5)

    def close(self, keep=None):
        """Ends both. With [keep], a folder, the server's log goes there."""
        self.stop_core()
        self.gateway.stop()
        if keep:
            shutil.copy(self.folder / "karga-core.log", keep / "karga-core.log")
            (keep / "frames.txt").write_text("\n".join(self.frames))
        shutil.rmtree(self.folder, ignore_errors=True)


def arguments(parser):
    """The options every script on this rig shares."""
    parser.add_argument("--bind", default="127.0.0.1:8924", help="where karga-core listens: an address the phone reaches (default: for an emulator)")
    parser.add_argument("--phone-host", help="what the phone calls that address, when it differs: 10.0.2.2 on an emulator")
    parser.add_argument("--core", default=HERE.parent / "karga-core/target/debug/karga-core", help="the karga-core to run")
    parser.add_argument("--apk", help="a build to install first")


def installed(phone, apk):
    """Installs [apk] when one is given: the package it holds must be the side-by-side build's."""
    if apk:
        done = phone.raw("install", "-r", "-d", apk)  # an older build too: its data is cleared anyway
        if b"Success" not in done:
            raise device.Failed(f"the build could not be installed: {done.decode(errors='replace')[-200:]}")
