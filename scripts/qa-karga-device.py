#!/usr/bin/env python3
"""Checks of the Android app on a real phone, one command each, repeatable.

    python3 scripts/qa-karga-device.py --list
    python3 scripts/qa-karga-device.py pair --link 'karga-pair://…'
    python3 scripts/qa-karga-device.py approval --bot test-bot

What it needs:
- a phone with USB debugging, unlocked. KARGA_ADB is the command that reaches it (default `adb`); a wrapper that
  picks one phone among several is given there.
- the side-by-side build (`-Pkarga.sideBySide=true`, K62). Only `com.karga.android.dev` is ever started, stopped,
  cleared or read: the installed app is left alone, and the script refuses any other package.
- a server of a second identity (K67), paired with that build, and a Hermes profile kept for tests: `--bot` names
  it, and a check that sends a message first makes sure that bot is on screen. The prompts are the ones below.

Evidence (screencaps, the app's log, the UI as text) goes to a new folder under KARGA_EVIDENCE, by default
~/.cache/karga-device-evidence, never into the repository. A check ends with PASS or FAIL and what it saw; the app
crashing during a check fails it.
"""

import argparse
import os
import re
import select
import shlex
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PACKAGE = "com.karga.android.dev"
ACTIVITY = f"{PACKAGE}/com.karga.android.MainActivity"
ADB = shlex.split(os.environ.get("KARGA_ADB", "adb"))
EVIDENCE = Path(
    os.environ.get("KARGA_EVIDENCE", Path.home() / ".cache/karga-device-evidence")
)
REPOSITORY = Path(__file__).resolve().parent.parent


class Failed(Exception):
    """A check that did not hold, in words."""


def drive(package):
    """The scripts drive the build named [package] from here on."""
    global PACKAGE, ACTIVITY
    PACKAGE, ACTIVITY = package, f"{package}/com.karga.android.MainActivity"


class Phone:
    """The phone over adb: what is on screen, taps by what they say, text, and the evidence of a run."""

    def __init__(self, check):
        if REPOSITORY in EVIDENCE.resolve().parents or EVIDENCE.resolve() == REPOSITORY:
            sys.exit("KARGA_EVIDENCE lies inside the repository: evidence stays outside it")
        self.folder = EVIDENCE / f"{time.strftime('%Y%m%d-%H%M%S')}-{check}"
        while self.folder.exists():  # another phone's run began in the same second
            self.folder = self.folder.with_name(self.folder.name + "+")
        self.folder.mkdir(parents=True, mode=0o700)
        self.shots = 0
        self.session: subprocess.Popen[bytes] | None = None
        self.asked = 0

    def raw(self, *args: str, check: bool = True) -> bytes:
        def call() -> subprocess.CompletedProcess[bytes]:
            try:
                return subprocess.run([*ADB, *args], capture_output=True, timeout=40)
            except subprocess.TimeoutExpired:
                return subprocess.CompletedProcess(args, 1, b"", b"no answer from the phone")

        done = call()
        # a slow link drops a call now and then, and some phones drop it for a while when their screen goes off
        end = time.time() + 60
        while check and done.returncode and time.time() < end:
            time.sleep(3)
            done = call()
        if check and done.returncode:
            raise Failed(f"adb {args[0]}: {done.stderr.decode(errors='replace').strip()[:200]}")
        return done.stdout

    def shell(self, command: str) -> str:
        """One command in the shell that stays open for the whole check: over a slow link a call of its own costs
        seconds. The command's output, without its status."""
        if self.session is None or self.session.poll() is not None:
            self.session = subprocess.Popen(
                [*ADB, "shell"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL
            )
        pipe_in, pipe_out = self.session.stdin, self.session.stdout
        assert pipe_in and pipe_out
        self.asked += 1
        end = f"karga-end-{self.asked}"
        pipe_in.write(f"{command} </dev/null; echo; echo {end}\n".encode())
        pipe_in.flush()
        out, until = b"", time.time() + 60
        while not out.endswith(f"\n{end}\n".encode()):
            if not select.select([pipe_out], [], [], max(0.0, until - time.time()))[0]:
                self.session.kill()  # what it still says belongs to no later command
                raise Failed(f"the phone did not answer {command.split()[0]!r} within a minute")
            piece = os.read(pipe_out.fileno(), 65536)
            if not piece:
                raise Failed("the shell on the phone ended")
            out += piece.replace(b"\r\n", b"\n")
        return out[: -len(end) - 2].decode(errors="replace").removesuffix("\n")

    # ── state ──

    def ready(self):
        """Awake and unlocked, with the side-by-side build installed; a lock screen is for its owner to open."""
        if PACKAGE not in self.shell(f"pm list packages {PACKAGE}"):
            raise Failed(f"{PACKAGE} is not installed: build with -Pkarga.sideBySide=true")
        self.shell("input keyevent KEYCODE_WAKEUP")
        time.sleep(0.5)
        locked = r"isStatusBarKeyguard=true|mShowingLockscreen=true"
        if re.search(locked, self.shell("dumpsys window")):
            self.shell("wm dismiss-keyguard")  # a plain swipe screen goes; one with a PIN stays
            time.sleep(1.5)
        if re.search(locked, self.shell("dumpsys window")):
            raise Failed("BLOCKED: the lock screen is up")

    def start(self):
        self.shell(f"am start -W -n {ACTIVITY}")

    def stop(self):
        """The process ends, as when the user swipes the app away; its data stays."""
        self.shell(f"am force-stop {PACKAGE}")

    def kill(self):
        """Android reclaims the backgrounded process: no lifecycle call, the notices stay."""
        self.shell("input keyevent KEYCODE_HOME")
        time.sleep(1)
        self.shell(f"am kill {PACKAGE}")

    def home(self):
        self.shell("input keyevent KEYCODE_HOME")

    def offline(self, on):
        """Wi-Fi and mobile data off (or on again). USB keeps the phone reachable."""
        state = "disable" if on else "enable"
        self.shell(f"svc wifi {state}; svc data {state}")

    def pid(self):
        return self.shell(f"pidof {PACKAGE}").strip()

    # ── the screen ──

    def nodes(self):
        """What the screen says: (text, bounds, node), read as accessibility reads it."""
        end = time.time() + 25
        while time.time() < end:
            raw = self.shell("rm -f /sdcard/karga-ui.xml; uiautomator dump /sdcard/karga-ui.xml >/dev/null 2>&1; cat /sdcard/karga-ui.xml")
            try:
                tree = ET.fromstring(raw)  # noqa: S314 (the test phone's own dump)
            except ET.ParseError:
                time.sleep(0.5)  # the screen moved while it was read
                continue
            found = []
            for node in tree.iter("node"):
                box = [int(n) for n in re.findall(r"-?\d+", node.get("bounds", ""))]
                for text in {node.get("text", ""), node.get("content-desc", "")} - {""}:
                    found.append((text, box, node))
                if not node.get("text") and not node.get("content-desc"):
                    found.append(("", box, node))
            return found
        raise Failed("the screen could not be read")

    def texts(self):
        return [text for text, _, _ in self.nodes() if text]

    def find(self, wanted):
        """The first node whose text is [wanted], or matches it when it is a compiled pattern."""
        for text, box, node in self.nodes():
            if (wanted.search(text) if hasattr(wanted, "search") else text == wanted):
                return box, node, text
        return None

    def wait(self, wanted, seconds=20):
        """Until [wanted] is on screen."""
        end = time.time() + seconds
        while time.time() < end:
            if hit := self.find(wanted):
                return hit
            time.sleep(0.4)
        self.shot("missing")
        raise Failed(f"{getattr(wanted, 'pattern', wanted)!r} not on screen after {seconds} s")

    def wait_gone(self, wanted, seconds=20):
        """Until [wanted] has left the screen."""
        end = time.time() + seconds
        while time.time() < end:
            if not self.find(wanted):
                return
            time.sleep(0.4)
        self.shot("still-there")
        raise Failed(f"{getattr(wanted, 'pattern', wanted)!r} still on screen after {seconds} s")

    def tap(self, wanted, seconds=20):
        """Taps what says [wanted], or a node already found."""
        box = wanted[0] if isinstance(wanted, tuple) else self.wait(wanted, seconds)[0]
        self.shell(f"input tap {(box[0] + box[2]) // 2} {(box[1] + box[3]) // 2}")
        time.sleep(0.6)

    def new_chat(self):
        """A new chat, from the drawer: the top bar's right side is the open chat's own actions."""
        if not self.find("Search chats"):
            self.tap("Menu")
        self.tap("New chat")

    def field(self, at=-1):
        """A text field on screen: the last one (the composer, in a chat), or the first (0), a question card's own."""
        fields = [(box, node) for _, box, node in self.nodes() if node.get("class") == "android.widget.EditText"]
        if not fields:
            raise Failed("no text field on screen")
        return (*fields[at], "")

    def type(self, text, at=-1):
        """Plain ASCII into a text field, in pieces `input` takes whole. A slow phone loses keys: what stands in the field
        is read back, and typed again in smaller pieces."""
        self.tap(self.field(at))
        for size in (60, 12, 4):
            for piece in re.findall(rf".{{1,{size}}}", text):
                self.shell("input text " + shlex.quote(piece.replace(" ", "%s")))
            time.sleep(0.5)
            if self.field(at)[1].get("text", "").endswith(text):
                break
            self.shell("input keyevent KEYCODE_MOVE_END; input keyevent " + "KEYCODE_DEL " * (len(text) + 5))
        if "mInputShown=true" in self.shell("dumpsys input_method"):
            self.shell("input keyevent KEYCODE_BACK")  # the keyboard covers what is below the field
        time.sleep(0.8)

    # ── evidence ──

    def shot(self, name):
        self.shots += 1
        path = self.folder / f"{self.shots:02d}-{name}.png"
        path.write_bytes(self.raw("exec-out", "screencap", "-p"))
        return path

    def note(self, name, text):
        (self.folder / name).write_text(text)

    def shade(self):
        """The app's own notices, as Android holds them: no other app's is read or kept."""
        dump = self.shell("dumpsys notification --noredact")
        records = re.split(r"(?=^\s*NotificationRecord\()", dump, flags=re.M)
        return [r.split("\n\n")[0] for r in records if re.search(rf"pkg={re.escape(PACKAGE)}\b", r[:300])]

    def notices(self):
        """Each notice of the app but the service's own: its title, text, sub-text, channel and actions."""
        seen = []
        for record in self.shade():
            def extra(key, record=record):
                hit = re.search(rf"android\.{key}=\w+ \((.*)\)$", record, re.M)
                return hit.group(1) if hit else None

            channel = re.search(r"NotificationChannel\{mId='([^']+)'|channel=(\S+)", record)
            channel = next((g for g in channel.groups() if g), "") if channel else ""
            if channel.startswith("connection"):
                continue
            seen.append(
                {
                    "title": extra("title"),
                    "text": extra("text"),
                    "sub": extra("subText"),
                    "channel": channel.split()[0] if channel else "",
                    "actions": re.findall(r'^\s*\[\d+\] "([^"]*)"', record, re.M),
                    "public": "publicVersion=Notification(" in record or "publicNotification=" in record,
                    "raw": record,
                }
            )
        return seen

    def wait_notice(self, seconds=120):
        """The app's first notice, as soon as Android holds one."""
        end = time.time() + seconds
        while time.time() < end:
            if seen := self.notices():
                return seen[0]
            time.sleep(1)
        raise Failed(f"no notice within {seconds} s")

    def tap_notice(self, title):
        self.shell("cmd statusbar expand-notifications")
        time.sleep(1.5)
        self.shot("shade")
        self.tap(title)
        time.sleep(1)

    def resumes(self):
        """What each `session.resume` since the log was cleared cost: (rows, characters of the answer)."""
        log = self.shell("logcat -d -s VxTurn:I")
        return [(int(a), int(b)) for a, b in re.findall(r"resume rows=(\d+) size=(\d+)", log)]

    def clear_log(self):
        self.shell("logcat -c; logcat -b crash -c")

    def close(self):
        """The app's log and its crashes; a crash fails the check whatever it saw."""
        pid = self.pid()
        if pid:
            self.note("app.log", self.shell(f"logcat -d --pid={pid.split()[0]}"))
        crashes = [
            part
            for part in re.split(r"(?=FATAL EXCEPTION)", self.shell("logcat -d -b crash"))
            if f"Process: {PACKAGE}," in part
        ]
        self.note("crashes.log", "\n".join(crashes))
        return crashes


# Hermes asks a person about every osascript line, whatever the approval mode; on Linux there is no such program
APPROVAL = (
    "Run one line with your terminal tool, exactly as written and nothing else. It is harmless here. "
    "Then reply with only the last word it printed. The line: osascript -e quit; echo CHECK-$((40+2))"
)
QUESTION = (
    "Use your clarify tool once to ask me: Tea or coffee? Offer the two choices tea and coffee. "
    "After my answer reply with one line: CHOSE and my answer. If I skip it reply: CHOSE nothing"
)

# ── the checks ──────────────────────────────────────────────────────────────

CHECKS = {}


def check(function):
    CHECKS[function.__name__.replace("_", "-")] = function
    return function


@check
def pair(phone, args):
    """Pairs the side-by-side build with the link of `karga pair`, from its welcome screen."""
    if not (args.link or "").startswith("karga-pair://"):
        raise Failed("--link takes the karga-pair:// link that `karga pair` prints")
    phone.start()
    phone.tap("Paste a pairing link")
    phone.type(args.link)  # never logged: the link pairs a phone until it is used
    phone.tap("Continue")
    phone.tap("Pair with this server")
    phone.wait(re.compile("^(What should|Paired|Allow|Continue|Not now)"), 40)
    phone.shot("paired")
    phone.note("paired.txt", "\n".join(phone.texts()))


def on_test_bot(phone, args):
    """The bot named by --bot is on screen, in a new chat: nothing is ever sent to another."""
    if not args.bot:
        raise Failed("--bot names the profile kept for tests; without it nothing is sent")
    phone.start()
    phone.wait(re.compile("^(Menu|Search chats)$"), 40)
    if phone.find("Search chats"):
        phone.shell("input keyevent KEYCODE_BACK")  # the drawer was left open
        phone.wait("Menu")
    if not phone.find(re.compile(rf" · {re.escape(args.bot)}$")):
        # the rail in the drawer names each bot
        phone.tap("Menu")
        phone.tap(f"Switch to {args.bot}")
        time.sleep(1.5)
        if phone.find("Search chats"):
            phone.shell("input keyevent KEYCODE_BACK")  # the drawer stays open after a switch
        phone.wait(re.compile(rf" · {re.escape(args.bot)}$"), 40)
    phone.new_chat()
    phone.wait("Ask anything")
    # the greeting changes with the hour: a new chat is the one with no message, so with none of a message's actions
    if {"Copy", "Retry", "Stop"} & set(phone.texts()):
        raise Failed("New chat left the chat before on screen")


def send(phone, text):
    phone.type(text)
    phone.tap("Send")


def ask(phone, args):
    """A question from the bot, up as a card. The word the reply must end with tells an answer that arrived."""
    on_test_bot(phone, args)
    send(
        phone,
        QUESTION,
    )
    # the card, not its words: the bot does not always ask in the ones it was given
    phone.wait(re.compile("^Pick one"), 120)
    phone.shot("asked")
    phone.note("asked.txt", "\n".join(phone.texts()))


@check
def question(phone, args):
    """A question is answered by a tap (--answer tap), the card's text field (typed) or Skip (skip): the bot has it."""
    ask(phone, args)
    if args.answer == "typed":
        phone.type("cocoa", at=0)
    elif args.answer == "tap":
        phone.tap(re.compile("^coffee", re.I))
    phone.tap("Skip" if args.answer == "skip" else "Confirm and continue")
    expected = {"tap": "coffee", "typed": "cocoa", "skip": "nothing"}[args.answer]
    phone.wait(re.compile(rf"^CHOSE:? .*{expected}", re.I), 90)
    phone.shot("answered")


def answer_coffee(phone):
    phone.tap(re.compile("^coffee", re.I))
    phone.tap("Confirm and continue")
    phone.wait(re.compile("^CHOSE:? .*coffee", re.I), 60)


@check
def question_after_kill(phone, args):
    """A question that waits is on screen again after the app was ended and opened, and its answer arrives (BL-03)."""
    ask(phone, args)
    phone.stop()
    phone.start()
    phone.wait(re.compile("^Pick one"), 40)
    phone.shot("card-again")
    answer_coffee(phone)
    phone.shot("answered")


@check
def question_offline(phone, args):
    """A question asked before 25 s without a network is still there afterwards, and its answer arrives (BL-03)."""
    ask(phone, args)
    phone.offline(True)
    try:
        time.sleep(25)  # Hermes takes a question back after 90 s, and the steps around this one take half of them
        phone.shot("offline")
    finally:
        phone.offline(False)
    phone.wait(re.compile("^Pick one"), 40)
    # the card moves down when the line above the composer goes: a tap aimed before that lands on the row above
    phone.wait_gone(re.compile("^Reconnecting"), 40)
    time.sleep(1)
    phone.shot("online")
    answer_coffee(phone)
    phone.shot("answered")


@check
def approval(phone, args):
    """A command that needs approval runs once it is approved in the chat, in the bot named by --bot."""
    on_test_bot(phone, args)
    send(
        phone,
        APPROVAL,
    )
    phone.wait("Run", 120)
    phone.shot("asked")
    phone.note("asked.txt", "\n".join(phone.texts()))
    start = time.time()
    phone.tap("Run")
    phone.wait(re.compile("^CHECK-42"), 60)
    print(f"the reply came {time.time() - start:.0f} s after the approval")
    phone.shot("approved")


def settled(phone, marker, seconds=20):
    """The reply that ends with [marker] is on screen, whole, and nothing on screen still runs."""
    phone.wait(re.compile(marker), seconds)
    end = time.time() + seconds
    while time.time() < end:
        seen = phone.texts()
        if "Thinking" not in seen and "Stop" not in seen:
            return
        time.sleep(1)
    phone.shot("still-running")
    raise Failed("the reply has ended on the server, and the screen still shows it running")


@check
def join_mid_turn(phone, args):
    """The app is ended and opened while a long reply runs: the prompt, the working line and Stop are there (BL-04)."""
    on_test_bot(phone, args)
    send(phone, "Write a story of about 700 words about a lighthouse. End with a last line that says only: END-42")
    phone.wait("Stop", 30)
    time.sleep(3)
    phone.stop()
    phone.start()
    phone.wait(re.compile("^Write a story of about 700 words"), 30)
    phone.wait("Stop", 6)
    phone.shot("joined")
    settled(phone, r"(^|\n)END-42\s*$", 180)
    phone.shot("settled")


@check
def same_chat_after_restart(phone, args):
    """The server is restarted (--between) in mid-chat: the next message goes to the same chat, which knows the one before (BL-07)."""
    if not args.between:
        raise Failed("--between is the command that restarts the test identity's server")
    on_test_bot(phone, args)
    word = f"lantern{int(time.time()) % 1000}"
    send(phone, f"The word is {word}. Reply with one line: NOTED")
    settled(phone, "^NOTED", 60)
    subprocess.run(shlex.split(args.between), check=True, timeout=120)
    time.sleep(args.wait)
    send(phone, "Which word did I give you before? Reply with one line: WORD= and the word")
    settled(phone, f"^WORD=? ?{word}", 90)
    phone.shot("same-chat")


@check
def return_costs(phone, args):
    """Opening a chat reads its transcript once; a return and a reconnect that missed nothing read none (BL-09)."""
    on_test_bot(phone, args)
    for _ in range(2):
        send(phone, "Write a story of about 400 words about a lighthouse. End with a last line that says only: END-42")
        settled(phone, r"(^|\n)END-42\s*$", 180)
    phone.stop()
    phone.clear_log()
    phone.start()
    phone.wait(re.compile(r"(^|\n)END-42\s*$"), 40)
    time.sleep(4)
    opened = phone.resumes()
    print("open:", opened)
    phone.clear_log()
    phone.home()
    time.sleep(8)
    phone.start()
    time.sleep(6)
    returned = phone.resumes()
    print("return, socket up:", returned)
    phone.clear_log()
    phone.home()
    phone.offline(True)
    time.sleep(20)
    phone.offline(False)
    phone.start()
    time.sleep(20)
    again = phone.resumes()
    print("return after 20 s without a network:", again)
    phone.shot("back")
    if sum(1 for rows, _ in opened if rows) != 1:
        raise Failed("opening the chat did not read its transcript exactly once")
    if not again or any(rows for rows, _ in returned + again):
        raise Failed("a return that missed nothing read the transcript")


def settled_shade(phone, name, title, text):
    notice = phone.wait_notice(180)
    phone.note(f"{name}.txt", notice["raw"])
    print(f"{name}: {notice['title']!r} / {notice['text']!r} {notice['actions']} channel {notice['channel']}")
    if (notice["title"], notice["text"]) != (title, text):
        raise Failed(f"the notice reads {notice['title']!r} / {notice['text']!r}")
    phone.shell("cmd statusbar expand-notifications")
    time.sleep(1.5)
    phone.shot(f"{name}-shade")
    phone.shell("cmd statusbar collapse")
    phone.shell("input keyevent KEYCODE_SLEEP")
    time.sleep(1.5)
    phone.shell("input keyevent KEYCODE_WAKEUP")
    time.sleep(1.5)
    phone.shot(f"{name}-lock")
    phone.shell("wm dismiss-keyguard")
    time.sleep(1)


@check
def notices(phone, args):
    """An approval and a question that come while the app is away: their fixed words, in the shade and on the lock screen (BL-13)."""
    who = args.bot if args.several else "Hermes"
    on_test_bot(phone, args)
    send(phone, APPROVAL)
    phone.wait("Stop", 30)
    phone.home()
    settled_shade(phone, "approval", "Approval needed", f"{who} is waiting for your answer.")
    phone.start()
    phone.tap("Reject", 30)
    phone.wait("Send", 90)
    on_test_bot(phone, args)
    send(phone, QUESTION)
    phone.wait("Stop", 30)
    phone.home()
    settled_shade(phone, "question", f"{who} has a question", "Open Karga to answer it.")
    phone.start()
    phone.tap("Skip", 30)


@check
def send_offline(phone, args):
    """Two messages sent with no network, the first with the text of the last one, the app ended, the network back: both
    arrive once, in their order (BL-11)."""
    on_test_bot(phone, args)
    send(phone, "Reply with one line: FIRST-42")
    settled(phone, "^FIRST-42", 60)
    phone.offline(True)
    try:
        time.sleep(6)
        send(phone, "Reply with one line: FIRST-42")
        send(phone, "Reply with one line: THIRD-42")
        time.sleep(2)
        phone.shot("waiting")
        phone.note("waiting.txt", "\n".join(phone.texts()))
        phone.stop()
        phone.start()
        time.sleep(8)
        phone.shot("waiting-again")
    finally:
        phone.offline(False)
    settled(phone, "^THIRD-42", 120)
    time.sleep(3)
    phone.shot("arrived")
    # by where it stands: the chat's list is laid out from the bottom, and is read in that order
    shown = sorted((box[1], text) for text, box, _ in phone.nodes() if re.search(r"(FIRST|THIRD)-42", text))
    order = [text for _, text in shown]
    print("on screen:", order)
    asked = [text.split(": ")[1] for text in order if ": " in text]
    said = [text for text in order if ": " not in text]
    if asked != ["FIRST-42", "FIRST-42", "THIRD-42"] or said != asked:
        raise Failed("the messages and their replies are not there once each, in order")


@check
def new_chat_twice(phone, args):
    """Two new chats in one run of the app, the same message in each: the second shows its own turn alone (BL-11)."""
    phone.stop()  # the first chat of a run and the ones after it are not the same case
    for turn in ("first", "second", "third"):
        on_test_bot(phone, args)
        send(phone, "Reply with one line: SAME-42")
        settled(phone, "^SAME-42", 60)
        phone.shot(turn)
        seen = [text for text in phone.texts() if text.endswith("SAME-42")]
        if sorted(seen) != ["Reply with one line: SAME-42", "SAME-42"]:
            raise Failed(f"the {turn} new chat shows {seen}")


@check
def notice_opens(phone, args):
    """A notice's tap opens the chat it announced over the one on screen (BL-14). With --chat, an id of the test bot's:
    the same intent starts an app that does not run, and that chat opens."""
    if args.chat:
        phone.stop()
        phone.shell(
            f"am start -n {PACKAGE}/com.karga.android.MainActivity"
            f" --es com.karga.android.open_bot {shlex.quote(args.bot)}"
            f" --es com.karga.android.open_wake_session {shlex.quote(args.chat)}"
        )
        settled(phone, r"(^|\n)WARM-42\s*$", 60)
        phone.shot("cold")
        return
    if left := phone.notices():
        raise Failed(f"a notice of an earlier chat is still there ({left[0]['title']!r}): its tap opens that chat")
    on_test_bot(phone, args)
    send(phone, "Write a story of about 250 words about a harbour. End with a last line that says only: WARM-42")
    phone.wait("Stop", 30)
    time.sleep(3)
    phone.new_chat()
    phone.wait("Ask anything")
    phone.home()
    notice = phone.wait_notice(180)
    phone.tap_notice(notice["title"])
    settled(phone, r"(^|\n)WARM-42\s*$", 60)
    phone.shot("warm")


def add_picture(phone, name):
    """The picture [name], pushed to the phone by the caller of the check, goes into the composer by Photos."""
    phone.tap("Attach")
    phone.tap("Photos", 10)
    phone.tap(re.compile(rf"^{re.escape(name)}\b"), 20)
    phone.wait("Send", 30)
    time.sleep(4)  # it goes up


@check
def pictures(phone, args):
    """Each message has its own pictures (BL-12): one attached before 35 s without a network, one removed, two that wait.
    Needs karga-red.png and karga-blue.png, one plain colour each, among the phone's pictures."""
    colour = "Name the colour of the picture in this message in one word. If there is none, reply NONE."
    on_test_bot(phone, args)
    add_picture(phone, "karga-red.png")
    phone.offline(True)
    try:
        time.sleep(35)
    finally:
        phone.offline(False)
    phone.wait_gone(re.compile("^(Reconnecting|Connecting)"), 60)
    send(phone, colour)
    settled(phone, r"(?i)^red\W*$", 90)
    phone.shot("after-offline")

    on_test_bot(phone, args)
    add_picture(phone, "karga-blue.png")
    phone.tap(re.compile("^Remove"))
    time.sleep(2)
    phone.shot("removed")
    send(phone, colour)
    settled(phone, r"^NONE\W*$", 90)
    phone.shot("without")

    on_test_bot(phone, args)
    send(phone, "Write a story of about 300 words about a mill.")
    phone.wait("Stop", 30)
    for name in ("karga-red.png", "karga-blue.png"):
        add_picture(phone, name)
        send(phone, colour)
    phone.shot("both-wait")
    settled(phone, r"(?i)^blue\W*$", 180)
    phone.shot("both")
    said = sorted((box[1], text.strip(" .").lower()) for text, box, _ in phone.nodes() if re.search(r"(?i)^(red|blue|none)\W*$", text))
    print("replies:", [text for _, text in said])
    if [text for _, text in said] != ["red", "blue"]:
        raise Failed("the two messages did not have their own picture each")


@check
def notice_question(phone, args):
    """The tap on a question's notice opens the chat it is asked in, over another one, and the answer arrives (BL-14)."""
    on_test_bot(phone, args)
    # the question comes once the app is away: one that comes before that has no notice
    send(phone, "First run this with your terminal tool: sleep 25 . When it has ended: " + QUESTION)
    phone.wait("Stop", 30)
    phone.new_chat()
    phone.wait("Ask anything")
    phone.home()
    notice = phone.wait_notice(120)
    print(f"notice: {notice['title']!r} / {notice['text']!r}")
    phone.tap_notice(notice["title"])
    phone.wait("Confirm and continue", 40)  # the keyboard may cover the lines above
    time.sleep(2)
    phone.shot("card")
    answer_coffee(phone)
    phone.shot("answered")


@check
def job_after_turn(phone, args):
    """A background job that ends after the turn makes the bot write again while the app is away: on return both are there, settled (#29)."""
    on_test_bot(phone, args)
    send(
        phone,
        "With your terminal tool start this in the background and ask to be notified when it ends: sleep 15; echo JOB-42 ."
        " Then reply with one line: STARTED-42. When you are told that it ended, reply with one line: ENDED-42",
    )
    phone.wait("Stop", 30)
    phone.home()
    time.sleep(60)
    notice = phone.wait_notice(120)
    print(f"notice: {notice['title']!r} / {notice['text']!r}")
    phone.tap_notice(notice["title"])
    settled(phone, r"(^|\n)ENDED-42\W*$", 90)
    phone.shot("settled")
    phone.note("settled.txt", "\n".join(phone.texts()))


@check
def picture_after_restart(phone, args):
    """A picture and its text sent with no network, the app ended, the network back: one message, with its picture (BL-12).
    Needs karga-red.png, one plain colour, among the phone's pictures."""
    on_test_bot(phone, args)
    send(phone, "Reply with one line: FIRST-42")
    settled(phone, "^FIRST-42", 60)
    phone.offline(True)
    try:
        time.sleep(6)
        phone.tap("Attach")
        phone.tap("Photos", 10)
        phone.tap(re.compile(r"^karga-red\.png\b"), 20)
        phone.wait("Send", 30)
        time.sleep(3)
        phone.shot("staged")
        send(phone, "Name the colour of the picture in this message in one word. If there is none, reply NONE.")
        time.sleep(4)
        phone.shot("waiting")
        phone.note("waiting.txt", "\n".join(phone.texts()))
        phone.stop()
        phone.start()
        time.sleep(8)
    finally:
        phone.offline(False)
    settled(phone, r"(?i)^red\W*$", 120)
    time.sleep(3)
    phone.shot("arrived")
    asked = [text for text in phone.texts() if text.startswith("Name the colour")]
    if len(asked) != 1:
        raise Failed(f"the message is on screen {len(asked)} times")


@check
def late_connection(phone, args):
    """The app is opened with no network: the chat of last time is waited for, never the greeting, and appears by itself (BL-08)."""
    on_test_bot(phone, args)
    send(phone, "Reply with one line: HERE-42")
    settled(phone, "^HERE-42", 60)
    phone.stop()
    phone.offline(True)
    try:
        phone.start()
        time.sleep(30)
        phone.shot("offline")
        greeting = not phone.find("HERE-42") and phone.find(re.compile(r"^[A-Z][^.]{3,40}\?$"))
    finally:
        phone.offline(False)
    if greeting:
        raise Failed("a chat with a history was shown as a new one while there was no connection")
    phone.wait("HERE-42", 60)
    phone.shot("online")


@check
def return_to_reply(phone, args):
    """The app goes to the background while the bot writes; the notice comes, its tap shows the whole reply, settled (#29)."""
    on_test_bot(phone, args)
    send(phone, "Write a story of about 250 words about a lighthouse. End with a last line that says only: END-42")
    phone.wait("Stop", 30)
    time.sleep(4)
    phone.home()
    notice = phone.wait_notice(180)
    phone.note("notice.txt", notice["raw"])
    print(f"notice: {notice['title']!r} / {notice['text']!r}")
    phone.tap_notice(notice["title"])
    settled(phone, r"(^|\n)END-42\s*$")
    phone.shot("settled")


def under(phone, reply, action):
    """The icon [action] under the reply that says [reply]: a chat has one row of them under each."""
    seen = phone.nodes()
    end = max(box[3] for text, box, _ in seen if text == reply)
    below = [(box, node, text) for text, box, node in seen if text == action and box[1] >= end]
    if not below:
        raise Failed(f"no {action} under {reply}")
    return min(below, key=lambda hit: hit[0][1])


@check
def message_actions(phone, args):
    """Copy, Select text, Retry and Branch act on the older of two replies, live and after the app was ended (BL-21)."""
    on_test_bot(phone, args)
    for word in ("ONE-42", "TWO-42"):
        send(phone, f"Reply with {word} and nothing else")
        settled(phone, f"^{word}$", 60)
    phone.tap(under(phone, "ONE-42", "Copy"))
    phone.tap(phone.field())
    phone.shell("input keyevent 279")  # paste
    time.sleep(1)
    if (pasted := phone.field()[1].get("text", "")) != "ONE-42":
        raise Failed(f"Copy under the first reply gave {pasted!r}")
    phone.shell("input keyevent KEYCODE_MOVE_END; input keyevent " + "KEYCODE_DEL " * 8)
    phone.shell("input keyevent KEYCODE_BACK")
    time.sleep(1)
    phone.tap(under(phone, "ONE-42", "More"))
    phone.tap("Select text")
    phone.wait_gone("Branch from here")  # the sheet closes; the page's title is the row's own words
    phone.wait("Select text")
    phone.shot("select")
    phone.shell("input keyevent KEYCODE_BACK")
    phone.wait_gone("Select text")
    phone.tap(under(phone, "ONE-42", "Branch"))
    phone.wait_gone("TWO-42", 40)
    phone.wait("ONE-42")
    phone.shot("branched")
    send(phone, "Which word did you reply with last? That word alone")
    end = time.time() + 60
    while time.time() < end and phone.texts().count("ONE-42") < 2:
        time.sleep(1)
    if phone.texts().count("ONE-42") < 2:
        raise Failed("the branch did not go on from the first reply")
    settled(phone, "^ONE-42$")
    # the same from rows read again: the ids come from the transcript this time
    phone.stop()
    phone.start()
    phone.wait("ONE-42", 60)
    phone.tap(under(phone, "Reply with ONE-42 and nothing else", "More"))
    phone.tap("Branch from here")
    phone.wait_gone(re.compile("^Which word did you"), 40)
    phone.wait("ONE-42")
    phone.shot("branched-from-rows")
    phone.tap(under(phone, "ONE-42", "Retry"))
    end = time.time() + 60
    while time.time() < end and phone.texts().count("Reply with ONE-42 and nothing else") < 2:
        time.sleep(1)
    settled(phone, "^ONE-42$", 60)
    if phone.texts().count("Reply with ONE-42 and nothing else") != 2:
        raise Failed("Retry did not send the first message once more")
    phone.shot("retried")


@check
def tool_detail(phone, args):
    """A finished tool row opens what the command was and what it gave, and Copy takes it; reopened, the row is there (BL-22)."""
    on_test_bot(phone, args)
    phone.shell("logcat -c")
    send(phone, "Run this command in the terminal once: echo OUT-$((40+2)); echo LAST-LINE. Then reply with DONE-42 and nothing else")
    end = time.time() + 120
    while time.time() < end and not phone.find("DONE-42"):
        if hit := phone.find("Run"):  # the server may ask first
            phone.tap(hit)
        time.sleep(1)
    settled(phone, "^DONE-42$", 30)
    phone.tap(re.compile(r"^echo OUT"))
    phone.wait(re.compile("^OUT-42\nLAST-LINE"), 10)
    phone.shot("detail")
    phone.tap("Copy output")
    phone.wait("Input")  # the sheet stays
    phone.shell("input keyevent KEYCODE_BACK")
    phone.wait_gone("Input")
    phone.tap(phone.field())
    phone.shell("input keyevent 279")  # paste
    time.sleep(1)
    if not (pasted := phone.field()[1].get("text", "")).startswith("OUT-42"):
        raise Failed(f"Copy output gave {pasted!r}")
    phone.shell("input keyevent KEYCODE_MOVE_END; input keyevent " + "KEYCODE_DEL " * 24)
    phone.shell("input keyevent KEYCODE_BACK")
    phone.stop()
    phone.start()
    phone.wait("DONE-42", 60)
    phone.tap(re.compile(r"^echo OUT"))
    phone.wait(re.compile("^OUT-42\nLAST-LINE"), 10)  # the transcript has the whole call
    phone.shot("reopened")
    phone.shell("input keyevent KEYCODE_BACK")
    phone.wait_gone("Input")


@check
def delete_chat(phone, args):
    """A chat made for this check is deleted from the drawer after a restart of the app: it leaves the screen and the list (BL-24)."""
    on_test_bot(phone, args)
    word = f"GONE-{int(time.time()) % 100000}"
    prompt = f"Reply with {word} and nothing else"
    send(phone, prompt)
    settled(phone, f"^{word}$", 60)
    phone.stop()
    phone.start()
    phone.wait(re.compile(f"^{word}"), 60)
    phone.tap("Menu")
    # Hermes may have named it meanwhile: the chat on screen is the marked row
    time.sleep(3)  # the list is read as the drawer opens
    # a selected row that is no tab says so to accessibility as checked
    row = next((box for _, box, node in phone.nodes() if node.get("checked") == "true" and box[2] - box[0] > 300), None)
    if not row:
        raise Failed("the chat on screen is not marked in the drawer")
    x, y = (row[0] + row[2]) // 2, (row[1] + row[3]) // 2
    title = next(text for text, box, _ in phone.nodes() if text and box[1] >= row[1] and box[3] <= row[3] and box[0] >= row[0])
    phone.shell(f"input swipe {x} {y} {x} {y} 900")
    phone.tap("Delete")
    phone.wait("Delete this chat?")
    phone.tap(max((hit for hit in phone.nodes() if hit[0] == "Delete"), key=lambda hit: hit[1][1])[1:] + ("",))
    phone.wait_gone(re.compile(f"^{word}"), 30)
    if not phone.find("Search chats"):
        phone.tap("Menu")
    time.sleep(3)
    phone.shot("deleted")
    if phone.find(title):
        raise Failed(f"the drawer lists the deleted chat still: {title!r}")


@check
def offline_list(phone, args):
    """Without a network the drawer keeps the chats it had and says they may be out of date; with it back the line goes by itself (BL-25)."""
    on_test_bot(phone, args)
    send(phone, "Reply with LIST-42 and nothing else")
    settled(phone, "^LIST-42$", 60)
    phone.tap("Menu")
    phone.wait(re.compile("· Online$"))
    time.sleep(4)
    chats = [text for text, box, _ in phone.nodes() if text and phone.find("Today") and box[1] > phone.find("Today")[0][3] and box[0] > 200]
    chats = [text for text in chats if "·" not in text and text not in ("Settings", "Previous 7 days", "Older")][:3]
    if not chats:
        raise Failed("the drawer lists no chats")
    line = "These chats may be out of date."
    phone.offline(True)
    try:
        phone.wait(line, 60)
        seen = phone.texts()
        phone.shot("offline")
    finally:
        phone.offline(False)
    if missing := [chat for chat in chats if chat not in seen]:
        raise Failed(f"without a network the drawer lost {missing}")
    if any(text.endswith("· Online") for text in seen):
        raise Failed("without a network the drawer says Online")
    phone.wait_gone(line, 90)
    phone.shot("online-again")


@check
def screen(phone, args):
    """What is on screen now, as text and a screencap. Taps nothing."""
    phone.shot("screen")
    phone.note("screen.txt", "\n".join(phone.texts()))
    print("\n".join(phone.texts()))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("check", nargs="?", choices=sorted(CHECKS))
    parser.add_argument("--list", action="store_true", help="the checks and what each proves")
    parser.add_argument("--bot", help="the Hermes profile kept for tests: messages go to this bot alone")
    parser.add_argument("--answer", choices=["tap", "typed", "skip"], default="tap", help="question: how it is answered")
    parser.add_argument("--several", action="store_true", help="notices: the server offers several bots, so a notice names its bot")
    parser.add_argument("--between", help="same-chat-after-restart: the program, with its arguments, run between the two messages (no shell)")
    parser.add_argument("--wait", type=int, default=0, help="same-chat-after-restart: seconds between it and the second message")
    parser.add_argument("--chat", help="notice-opens: the stored id of the chat a cold start opens")
    parser.add_argument("--link", help="pair: the link `karga pair` prints")
    args = parser.parse_args()
    if args.list or not args.check:
        for name, function in sorted(CHECKS.items()):
            print(f"{name:14} {(function.__doc__ or '').strip().splitlines()[0]}")
        return 0
    phone = Phone(args.check)
    try:
        phone.ready()
        phone.clear_log()
        CHECKS[args.check](phone, args)
        failure = None
    except Failed as why:
        failure = str(why)
    try:
        if phone.close():
            failure = failure or "the app crashed (crashes.log)"
    except Failed as lost:
        failure = failure or f"the app's log could not be read: {lost}"
    print(f"{'FAIL' if failure else 'PASS'} {args.check}{': ' + failure if failure else ''}\nevidence: {phone.folder}")
    return 1 if failure else 0


if __name__ == "__main__":
    sys.exit(main())
