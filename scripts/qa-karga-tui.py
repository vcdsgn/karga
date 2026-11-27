#!/usr/bin/env python3
"""Exercise read-only preview and private sandbox setup in a real PTY.

QA-only dependencies: pyte and Pillow (not server runtime dependencies).
Run after `cd karga-core && cargo build --bins`:
  python scripts/qa-karga-tui.py --output /tmp/karga-tui-qa
Uses isolated HOME/XDG trees; never invokes production setup or model endpoints.
"""

import argparse
import codecs
import fcntl
import json
import os
import pty
import select
import signal
import struct
import subprocess
import tempfile
import termios
import time
from pathlib import Path

# pi-lens-ignore: reportMissingImports
import pyte
from PIL import Image, ImageDraw, ImageFont


def read_json(path):
    try:
        return json.loads(path.read_text())
    except (OSError, json.JSONDecodeError):
        raise AssertionError("Expected a readable, valid sandbox JSON file") from None


class App:
    def __init__(
        self,
        binary,
        output,
        args=(),
        width=100,
        height=36,
        sandbox=None,
        expected_exit=0,
        live=False,
        env_extra=None,
    ):
        self.live = live
        self.output = output
        self.expected_exit = expected_exit
        self.width, self.height = width, height
        self.master, self.slave = pty.openpty()
        self.before = termios.tcgetattr(self.slave)
        self.set_size(width, height)
        self.screen = pyte.Screen(width, height)
        self.stream = pyte.Stream(self.screen)
        self.decoder = codecs.getincrementaldecoder("utf-8")("replace")
        self.raw = bytearray()
        self.home = tempfile.TemporaryDirectory(prefix="karga-pty-home-")
        env = dict(
            os.environ,
            TERM="xterm-256color",
            HOME=self.home.name,
            XDG_CONFIG_HOME=self.home.name + "/config",
            XDG_STATE_HOME=self.home.name + "/state",
            **(env_extra or {}),
        )
        mode = (
            []
            if live
            else ["--preview"]
            if sandbox is None
            else ["--sandbox", str(sandbox)]
        )
        self.child = subprocess.Popen(
            [str(binary), "setup", *mode, *args],
            env=env,
            stdin=self.slave,
            stdout=self.slave,
            stderr=self.slave,
        )

    def __enter__(self):
        self.pump(0.4)
        return self

    def __exit__(self, kind, value, traceback):
        try:
            if self.child.poll() is None:
                self.child.terminate()
            self.child.wait(timeout=5)
            self.pump(0.1)
            if kind is None:
                assert self.child.returncode == self.expected_exit, (
                    self.child.returncode
                )
                assert self.before == termios.tcgetattr(self.slave), (
                    "terminal not restored"
                )
                written = [
                    q
                    for q in Path(self.home.name).rglob("*")
                    if not str(q).startswith(
                        (
                            self.home.name + "/config",
                            self.home.name + "/state",
                        )
                    )
                ]
                assert not written, "TUI wrote outside its private Karga directories"
                if not self.live:
                    assert not list(Path(self.home.name).rglob("*")), (
                        "TUI wrote outside the explicit sandbox into HOME"
                    )
        finally:
            if self.child.poll() is None:
                self.child.kill()
                self.child.wait()
            os.close(self.master)
            os.close(self.slave)
            self.home.cleanup()

    def set_size(self, width, height):
        fcntl.ioctl(
            self.slave, termios.TIOCSWINSZ, struct.pack("HHHH", height, width, 0, 0)
        )

    def resize(self, width, height):
        self.width, self.height = width, height
        self.screen.resize(height, width)
        self.set_size(width, height)
        self.child.send_signal(signal.SIGWINCH)
        self.pump(0.3)

    def pump(self, seconds=0.15):
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            if select.select([self.master], [], [], 0.025)[0]:
                try:
                    data = os.read(self.master, 65536)
                except OSError:
                    break
                if not data:
                    break
                self.raw.extend(data)
                self.stream.feed(self.decoder.decode(data))

    def send(self, data):
        os.write(self.master, data)
        self.pump()

    def text(self):
        return "\n".join(self.screen.display)

    def expect(self, text):
        assert text in self.text(), (text, self.text())

    def capture(self, name):
        (self.output / (name + ".txt")).write_text(self.text())
        (self.output / (name + ".ansi")).write_bytes(self.raw)
        # Render the actual PTY emulator buffer, not a hand-authored UI image.
        font = ImageFont.truetype("DejaVuSansMono.ttf", 17)
        image = Image.new("RGB", (self.width * 11, self.height * 21), "#151515")
        draw = ImageDraw.Draw(image)
        for y in range(self.height):
            for x in range(self.width):
                cell = self.screen.buffer[y][x]
                color = cell.fg
                if len(color) != 6:
                    color = {"brown": "e5c07b"}.get(color, "f2f2f2")
                draw.text((x * 11, y * 21), cell.data, font=font, fill="#" + color)
        image.save(self.output / (name + ".png"))


def check_settings(binary, output):
    checks = []
    key = "synthetic-s2-key-A"
    with tempfile.TemporaryDirectory(prefix="karga-s2-pty-store-") as root:
        root = Path(root)
        manifest = root / "config/karga/settings.json"
        draft = root / "state/karga/draft.json"

        def saved():
            return read_json(manifest)

        def edit_dictation(app):
            app.expect("Saved sandbox settings found")
            app.send(b"\x1b[B\r")
            app.expect("What should Karga set up?")
            app.send(b"\r")
            app.expect("Where should Karga send")

        with App(binary, output, sandbox=root) as app:
            app.expect("SANDBOX")
            app.send(b"\r" * 4)
            app.expect("Where should Karga send")
            app.send(b"\t\t")
            app.send(b"\x1b[200~" + key.encode() + b"\x1b[201~")
            assert key not in app.text()
            app.capture("s2-speech-masked")
            app.send(b"\x03")
            app.child.wait(timeout=5)
        assert not manifest.exists()
        assert key not in draft.read_text()
        assert read_json(draft)["speech_key_needed"]
        checks.append(
            "Sandbox Ctrl-C saves whitelisted answers, never a key or settings manifest"
        )

        with App(binary, output, sandbox=root) as app:
            app.expect("Continue where you left off?")
            app.capture("s2-resume")
            with App(binary, output, sandbox=root, expected_exit=1) as second:
                second.child.wait(timeout=5)
                second.pump()
                second.expect("Another setup session")
                assert "\x1b[?1049h" not in second.raw.decode()
            app.send(b"\r")
            app.expect("Re-enter the API key")
            assert "•" not in app.text()
            app.capture("s2-key-reentry")
            app.send(key.encode())
            app.send(b"\r")
            app.expect("Clean up grammar")
            app.send(b"\x1b[B" * 2 + b"\r")
            app.expect("Ready to review")
            app.capture("s2-save-review")
            app.send(b"\r")
            app.child.wait(timeout=5)
        state = saved()
        assert state["settings"]["validation"] == "unverified"
        assert not draft.exists() and key not in manifest.read_text()
        credentials = root / "config/karga" / state["credentials_file"]
        assert read_json(credentials)["speech"] == key
        for path in root.rglob("*"):
            expected = 0o700 if path.is_dir() else 0o600
            assert path.stat().st_mode & 0o777 == expected, path
        checks.append(
            "Separate-process resume, blank key/re-entry, lock refusal and explicit atomic save"
        )

        with App(binary, output, sandbox=root) as app:
            app.expect("Saved sandbox settings found")
            app.capture("s2-existing")
            app.send(b"\x1b[B" * 2 + b"\r")
            app.expect("Which Hermes profile")
            app.send(b"\x1b[B\r")
            app.expect("Ready to review")
            app.send(b"\r")
            app.child.wait(timeout=5)
        changed = saved()
        assert changed["settings"]["profile"] == "work"
        assert changed["settings"]["dictation"] == state["settings"]["dictation"]
        credentials = root / "config/karga" / changed["credentials_file"]
        assert read_json(credentials)["speech"] == key
        checks.append(
            "Profile-only reconfiguration preserves dictation and its key without global Hermes changes"
        )

        original = manifest.read_bytes()
        with App(binary, output, sandbox=root) as app:
            edit_dictation(app)
            app.send(b"\t\tnew-unaccepted-key\x03")
            app.child.wait(timeout=5)
        assert b"new-unaccepted-key" not in draft.read_bytes()
        with App(binary, output, sandbox=root) as app:
            app.expect("Continue where you left off?")
            app.send(b"\x1b[B\r")
            app.expect("Saved sandbox settings found")
            assert not draft.exists() and manifest.read_bytes() == original
            app.send(b"\x1b")
            app.child.wait(timeout=5)
        checks.append(
            "Start over discards only the draft and preserves previously committed settings/keys"
        )

        with App(binary, output, sandbox=root, width=80, height=24) as app:
            edit_dictation(app)
            app.send(b"\x1b[H" + b"\x1b[3~" * 80)
            app.send(b"https://user:synthetic-password@example.test/v1")
            app.send(b"\r\r")
            app.expect("Ready to review")
            app.send(b"\r")
            app.expect("Use HTTPS")
            app.capture("s2-invalid-url")
            assert manifest.read_bytes() == original
            app.child.send_signal(signal.SIGTERM)
            app.child.wait(timeout=5)
        assert "synthetic-password" not in draft.read_text()
        assert read_json(draft)["speech_url"] == ""
        assert manifest.read_bytes() == original
        checks.append(
            "Inline URL rejection, no overwrite, SIGTERM draft sanitization and 80x24 restoration"
        )

        # Cancel a resume without overwriting the saved checkpoint.
        original_draft = draft.read_bytes()
        with App(binary, output, sandbox=root, args=["--ascii", "--no-color"]) as app:
            app.expect("Continue where you left off?")
            app.send(b"\x1b")
            app.child.wait(timeout=5)
        assert draft.read_bytes() == original_draft
        checks.append(
            "Resume-menu cancellation leaves the saved draft unchanged; ASCII/no-color works"
        )
    return checks


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--binary",
        type=Path,
        default=Path(__file__).resolve().parents[1] / "karga-core/target/debug/karga",
    )
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if args.output is None:
        args.output = Path(tempfile.mkdtemp(prefix="karga-tui-qa-"))
    args.output.mkdir(mode=0o700, parents=True, exist_ok=True)
    checks = []
    with App(args.binary, args.output) as app:
        app.expect("PREVIEW")
        app.capture("welcome")
        app.send(b"\r")
        app.expect("What should Karga set up?")
        app.capture("modules")
        # The caret opens on Continue setup. ↑ reaches Notifications, then Dictation;
        # Space flips only the row under the caret.
        app.expect("□ Notifications")
        app.send(b"\x1b[A" * 2)
        app.capture("modules-dictation")
        app.send(b" ")
        app.expect("□ Dictation")
        app.send(b" ")
        app.expect("■ Dictation")
        # Space on Notifications opens the mode picker; Esc leaves it off.
        app.send(b"\x1b[B")
        app.send(b" ")
        app.expect("How should Karga notify you?")
        app.capture("modules-notifications-picker")
        app.send(b"\x1b")
        app.expect("What should Karga set up?")
        app.expect("□ Notifications")
        # Back on Modules the caret is on Continue setup again.
        app.send(b"\r")
        app.expect("Which Hermes profile")
        app.send(b"\x1b[B" * 3)
        app.send(b"\r")
        app.expect("Create the karga profile?")
        app.capture("new-profile")
        app.send(b"\r")
        app.expect("Your phone connects")
        app.send(b"\r")
        app.expect("Where should Karga send")
        app.send(b"\t\t")
        app.send(b"\x1b[200~synthetic-qa-key\x1b[201~")
        assert "synthetic-qa-key" not in app.text()
        app.capture("speech-masked")
        app.resize(60, 20)
        app.expect("API key")
        app.capture("speech-narrow")
        app.send(b"\x1b")
        app.pump(0.2)
        app.expect("Ready to review")
        app.capture("review-narrow")
        app.send(b"\r")
        app.child.wait(timeout=5)
    checks.append(
        "Keyboard, three module rows (caret, toggle, picker), profile, input, paste masking, resize, skip and normal exit"
    )
    with App(args.binary, args.output, ["--scenario", "hermes-auth"]) as app:
        app.expect("Hermes rejected")
        app.capture("recovery")
        app.send(b"\r")
        app.pump(0.5)
        app.expect("Hermes is running")
        app.send(b"\x03")
        app.child.wait(timeout=5)
    checks.append("Fixture error recovery and Ctrl-C restoration")
    with App(args.binary, args.output, ["--ascii", "--no-color"], 80, 24) as app:
        app.expect("karga")
        assert b"38;2;" not in app.raw and b"38:2:" not in app.raw
        app.send(b"\r")
        app.expect("Core bridge")
        app.expect("[ ] Notifications")
        app.expect("up/down to navigate · space to toggle · enter to select")
        app.capture("ascii-no-color")
    checks.append("ASCII, no-color and SIGTERM restoration")
    checks.extend(check_settings(args.binary, args.output))
    checks.append(
        "Each process: terminal attributes restored; no HOME/XDG writes outside explicit sandbox"
    )
    (args.output / "checks.json").write_text(json.dumps(checks, indent=2) + "\n")
    print(json.dumps(checks, indent=2))


if __name__ == "__main__":
    main()
