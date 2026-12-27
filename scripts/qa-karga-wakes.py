#!/usr/bin/env python3
"""Wakes, on a real phone and a second device: what the notices do when the app does not run on the phone.

    KARGA_ADB=<the phone> KARGA_ADB_SECOND=<adb, with -s, of a second device or an emulator> \\
        python3 scripts/qa-karga-wakes.py --bot <test bot> approval|muted|job

Both run the side-by-side build, paired with one server in Instant mode (`karga setup notifications`); a second device is needed
because a turn the phone started itself keeps its connection. Before each part the app is opened once, left, and its
process ended the way Android reclaims one, never by `force-stop`: Android keeps every push from an app stopped that way.
Prompts go to the bot --bot names and to no other. A notice is tapped only when no other app has one of its title.
"""

import argparse
import os
import re
import subprocess
import sys
import time

from karga_rig import device

Failed = device.Failed


def say(*words):
    print(time.strftime("%H:%M:%S"), *words, flush=True)


def unlock(phone):
    phone.shell("cmd statusbar collapse; input keyevent WAKEUP")
    for _ in range(6):
        phone.shell("wm dismiss-keyguard")
        time.sleep(2)
        if "isStatusBarKeyguard=true" not in phone.shell("dumpsys window | grep isStatusBarKeyguard"):
            return
    raise Failed("BLOCKED: the lock screen is up")


def tap_notice(phone, title):
    """The notice [title] of the build under test, by its line of text, which names the test bot: the app in daily use can
    have one of the same title. One whose line is another app's too is not tapped."""
    line = next(notice["text"] for notice in phone.notices() if notice["title"] == title)
    records = re.split(r"(?=NotificationRecord\()", phone.shell("dumpsys notification --noredact").split("mArchive")[0])
    same = [record for record in records if f"android.text=String ({line})" in record]
    if any(f"pkg={device.PACKAGE} " not in record for record in same):
        raise Failed(f"another app has a notice {line!r} too: not tapped")
    unlock(phone)
    phone.shell("cmd statusbar expand-notifications")
    time.sleep(3)
    for _ in range(7):
        if hit := phone.find(line):
            phone.tap(hit)
            return
        phone.shell("input swipe 540 1500 540 900 500")
        time.sleep(1.5)
    raise Failed(f"{line!r} is not in the shade")


def awaited(phone, title, seconds):
    """Until the notice [title] is there. Another one beside it is told, not taken for it."""
    end = time.time() + seconds
    others = set()
    while time.time() < end:
        titles = [notice["title"] for notice in phone.notices()]
        others |= set(titles) - {title}
        if title in titles:
            say(f"the notice {title!r} is there" + (f", beside {sorted(others)}" if others else ""))
            return
        time.sleep(1)
    raise Failed(f"no {title!r} within {seconds} s; there was {sorted(others)}")


def gone(phone, seconds):
    """The app was just left: it holds nothing any more within [seconds], and its process ends."""
    left = time.time()
    while phone.pid():
        if time.time() - left > seconds:
            raise Failed(f"the app still runs {seconds} s after it was left")
        time.sleep(12)
        phone.shell(f"am kill {device.PACKAGE}")  # takes an app that holds nothing in the foreground, and no other
    say(f"the app ended {time.time() - left:.0f} s after it was left")


def asleep(phone):
    """The app runs nowhere, its shade is empty and the screen is off."""
    unlock(phone)
    phone.stop()  # its notices of earlier parts go with it; the start below makes it reachable for pushes again
    phone.start()
    phone.wait(re.compile("^(Menu|Search chats)$"), 60)
    time.sleep(3)
    phone.home()
    gone(phone, 1000)
    if seen := phone.notices():
        raise Failed(f"the shade is not empty before the test: {[notice['title'] for notice in seen]}")
    phone.shell("input keyevent SLEEP")


def second(args, prompt, until):
    """The second device sends [prompt] in a new chat of the test bot, and sees [until]."""
    code = (
        "import argparse, re; from karga_rig import device; p = device.Phone('second-device');"
        f"device.on_test_bot(p, argparse.Namespace(bot={args.bot!r})); device.send(p, {prompt!r}); p.wait(re.compile({until!r}), 120)"
    )
    env = {**os.environ, "KARGA_ADB": args.second}
    done = subprocess.run([sys.executable, "-c", code], cwd=os.path.dirname(os.path.abspath(__file__)), env=env, timeout=400, capture_output=True, text=True)
    if done.returncode:
        raise Failed(f"the second device: {done.stderr.strip().splitlines()[-1]}")
    say("the second device sent it")


def approval(phone, args):
    """An approval asked while the app does not run wakes it; the notice's tap opens the card, Run runs the command (BL-05), and the app sleeps again within minutes (BL-67)."""
    asleep(phone)
    second(args, device.APPROVAL, "^Run$")
    awaited(phone, "Approval needed", 200)
    tap_notice(phone, "Approval needed")
    phone.wait("Run", 90)
    time.sleep(4)  # the chat is still being joined as its card appears
    phone.tap("Run")
    phone.wait(re.compile("^CHECK-42"), 120)
    device.settled(phone, "^CHECK-42", 120)
    # BL-67: the approval is over, so the app sleeps after its warm minutes, not at the quarter of an hour's ceiling
    phone.home()
    gone(phone, 240)


def muted(phone, args):
    """A reply that ends in a muted bot leaves the shade empty; unmuted, the same brings a notice (BL-15)."""

    def mute(on):
        unlock(phone)
        phone.start()
        phone.wait(re.compile("^(Menu|Search chats)$"), 60)
        if not phone.find("Search chats"):
            phone.tap("Menu")
        time.sleep(2)
        box = phone.wait(f"Switch to {args.bot}", 20)[0]
        x, y = (box[0] + box[2]) // 2, (box[1] + box[3]) // 2
        phone.shell(f"input swipe {x} {y} {x} {y} 900")
        phone.wait("Notifications", 20)
        if bool(phone.find("Muted on this phone")) != on:
            phone.tap("Notifications")
        phone.wait("Muted on this phone" if on else "Approvals, questions and replies", 15)
        phone.shell("input keyevent KEYCODE_BACK; sleep 1; input keyevent KEYCODE_BACK")

    mute(True)
    try:
        asleep(phone)
        second(args, "Reply with MUTED-42 and nothing else", "^MUTED-42")
        end, woke = time.time() + 150, False
        while time.time() < end:
            woke = woke or bool(phone.pid())
            if seen := phone.notices():
                raise Failed(f"a muted bot put {seen[0]['title']!r} in the shade")
            time.sleep(5)
        if not woke:
            raise Failed("no wake reached the phone, so an empty shade proves nothing")
    finally:
        mute(False)
    asleep(phone)
    second(args, "Reply with HEARD-42 and nothing else", "^HEARD-42")
    awaited(phone, "Reply ready", 200)
    tap_notice(phone, "Reply ready")
    phone.wait(re.compile("^HEARD-42"), 60)


def job(phone, args):
    """A scheduled job's notice opens its result, with the app closed and with it in the background on another chat (BL-14)."""

    def cron(*words):
        done = subprocess.run(["hermes", "--profile", args.bot, "cron", *words], capture_output=True, text=True, timeout=400)
        if done.returncode:
            raise Failed(f"hermes cron {words[0]}: {(done.stderr or done.stdout).strip()[-200:]}")
        return done.stdout

    made = cron("create", "every 24h", "Reply with JOB-42 and nothing else", "--name", "karga-check", "--deliver", "bot-chat")
    number = re.search(r"Created job: (\w+)", made)
    if not number:
        raise Failed("Hermes did not name the job it made")
    try:
        for where in ("closed", "in the background"):
            if where == "closed":
                asleep(phone)
            else:
                unlock(phone)
                device.on_test_bot(phone, args)
                device.send(phone, "Reply with ELSE-42 and nothing else")
                device.settled(phone, "^ELSE-42", 90)
                phone.home()
                time.sleep(5)
            cron("run", number.group(1))
            awaited(phone, "Scheduled job finished", 300)
            tap_notice(phone, "Scheduled job finished")
            phone.wait(re.compile("JOB-42"), 90)
            say(f"the app {where}: the tap opened the result")
    finally:
        cron("remove", number.group(1))


PARTS = {"approval": approval, "muted": muted, "job": job}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("part", choices=sorted(PARTS))
    parser.add_argument("--bot", required=True, help="the Hermes profile kept for tests")
    args = parser.parse_args()
    args.second = os.environ.get("KARGA_ADB_SECOND")
    if args.part != "job" and not args.second:
        parser.error("KARGA_ADB_SECOND names the second device")
    phone, failure = device.Phone(f"wake-{args.part}"), None
    try:
        phone.ready()
        PARTS[args.part](phone, args)
    except Failed as why:
        failure = str(why)
    if phone.close():
        failure = failure or "the app crashed (crashes.log)"
    print(f"{'FAIL' if failure else 'PASS'} {args.part}{': ' + failure if failure else ''}\nevidence: {phone.folder}")
    return 1 if failure else 0


if __name__ == "__main__":
    sys.exit(main())
