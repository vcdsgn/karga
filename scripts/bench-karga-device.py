#!/usr/bin/env python3
"""How fast the Android app is, on one phone, against the fake Hermes with chats of 50, 500 and 5,000 rows.

    python3 scripts/bench-karga-device.py --bind <address>:8924            # prints the table twice
    python3 scripts/bench-karga-device.py --bind <address>:8924 --quick    # one table, no five-minute wait

It drives the side-by-side build and CLEARS ITS DATA, on the rig of scripts/qa-karga-scenarios.py. The times are the
app's own `VxPaint` lines, the bytes are karga-core's count of the phone's connection, the frames are Android's
(`dumpsys gfxinfo`). Nothing else may run on the phone; leave it alone, awake and on power.

One table is trusted only when the second agrees with it. Compare on one phone, and measure the build users get:
`scripts/throwaway-release.sh --side-by-side <apk>` makes it under the side-by-side name, for `--apk`. A debug build is
several times slower.
"""

import argparse
import json
import re
import statistics
import sys
import time
import urllib.request

from karga_rig import BOTS, Rig, arguments, device, installed

SIZES = (50, 500, 5000)
Failed = device.Failed


def painted(phone, event, seconds):
    """The milliseconds of the app's newest `VxPaint` line for [event]; None when the build writes none in time."""
    end = time.time() + seconds
    while time.time() < end:
        lines = re.findall(rf"VxPaint\s*: {event} (\d+)", phone.shell("logcat -d -s VxPaint:I"))
        if lines:
            return int(lines[-1])
        time.sleep(0.5)
    return None


def bytes_down(rig):
    """What karga-core has sent on the phone's connections that are open, by connection."""
    with urllib.request.urlopen(f"http://{rig.bind}/health", timeout=5) as answer:
        return {row["conn"]: row["bytes_down"] for row in json.load(answer)["connections"]}


def settled_bytes(rig, before, seconds=15):
    """The bytes that came since [before], once nothing more comes: of a connection that is new, all of them."""
    last, still = None, 0
    end = time.time() + seconds
    while time.time() < end and still < 3:
        now = sum(count - before.get(conn, 0) for conn, count in bytes_down(rig).items())
        last, still = now, still + 1 if now == last else 0
        time.sleep(1)
    return last


def frames(phone, during):
    """What Android counted while [during] ran: frames, the share it calls janky, and the slowest tenth and hundredth."""
    phone.shell(f"dumpsys gfxinfo {device.PACKAGE} reset")
    during()
    said = phone.shell(f"dumpsys gfxinfo {device.PACKAGE}")

    def number(pattern):
        found = re.search(pattern, said)
        return float(found.group(1)) if found else None

    return {
        "frames": number(r"Total frames rendered: (\d+)"),
        "janky %": number(r"Janky frames: \d+ \(([\d.]+)%\)"),
        "p90 ms": number(r"90th percentile: (\d+)ms"),
        "p99 ms": number(r"99th percentile: (\d+)ms"),
    }


def median(values):
    known = [value for value in values if value is not None]
    return round(statistics.median(known)) if len(known) == len(values) else None


def open_from_drawer(phone, title):
    phone.tap("Menu")
    phone.clear_log()
    phone.tap(title, 20)


def measure(phone, rig, rows, args):
    """One column of the table: the chat of [rows] rows."""
    title, small = f"Chat of {rows}", "Small chat"
    phone.start()
    if phone.find("Search chats"):
        phone.shell("input keyevent KEYCODE_BACK")  # a run cut short left the drawer open
    out = {}
    openings = []
    for _ in range(args.times):
        open_from_drawer(phone, title)
        openings.append(painted(phone, "open", 40))
        phone.wait("Menu", 20)
        open_from_drawer(phone, small)
        painted(phone, "open", 20)
        phone.wait("Menu", 20)
    out["open a chat, ms"] = median(openings)

    open_from_drawer(phone, title)
    painted(phone, "open", 40)
    time.sleep(3)
    composers, transcripts = [], []
    for _ in range(args.times):
        phone.stop()
        phone.clear_log()
        phone.start()
        transcripts.append(painted(phone, "launch", 40))
        composers.append(painted(phone, "composer", 5))
        time.sleep(2)
    out["cold start to the composer, ms"] = median(composers)
    out["cold start to the transcript, ms"] = median(transcripts)

    returns = []
    for _ in range(args.returns):
        before = bytes_down(rig)
        phone.home()
        time.sleep(20 if args.quick else 300)
        phone.clear_log()
        phone.start()
        returns.append(painted(phone, "return", 40))
        out["bytes of that return"] = settled_bytes(rig, before)
    out[f"return after {'20 s' if args.quick else '5 min'}, ms"] = median(returns)
    return out


def smoothness(phone, rig):
    """The rows that are the same whatever the chat: a long reply that streams, and the drawer's list."""
    phone.start()
    if phone.find("Search chats"):
        phone.shell("input keyevent KEYCODE_BACK")
    phone.tap("New chat")
    phone.wait("Ask anything")
    device.send(phone, "story 80 END-42")
    phone.wait("Stop", 20)
    reply = frames(phone, lambda: time.sleep(12))
    device.settled(phone, r"(^|\n)END-42\s*$", 40)
    phone.tap("Menu")
    phone.wait("Search chats")

    def scroll():
        for _ in range(6):
            phone.shell("input swipe 500 1500 500 500 250; input swipe 500 1500 500 500 250; input swipe 500 500 500 1500 250")

    drawer = frames(phone, scroll)
    phone.shell("input keyevent KEYCODE_BACK")
    return {"while a reply streams": reply, "while the drawer scrolls": drawer}


def again(taken):
    """[taken], and once more when the phone did not answer: a slow link stalls now and then in an hour."""
    for left in (2, 1, 0):
        try:
            return taken()
        except Failed as why:
            if not left:
                raise
            print(f"taken again: {why}", file=sys.stderr, flush=True)
            time.sleep(20)


def table(columns, smooth):
    def cell(value):
        return "-" if value is None else f"{value:,.0f}" if float(value).is_integer() else f"{value:.1f}"

    lines = [f"{'':36}" + "".join(f"{f'{rows:,} rows':>13}" for rows in columns)]
    for name in next(iter(columns.values())):
        lines.append(f"{name:36}" + "".join(f"{cell(column[name]):>13}" for column in columns.values()))
    for name, counted in smooth.items():
        lines.append(f"{name:36}" + "  ".join(f"{key} {cell(value)}" for key, value in counted.items()))
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    arguments(parser)
    parser.add_argument("--quick", action="store_true", help="one table, and a return after 20 s instead of 5 minutes")
    parser.add_argument("--times", type=int, default=5, help="how often each time is taken; the table shows the middle one")
    parser.add_argument("--returns", type=int, default=1, help="how often the return is taken: 5 minutes each, for each of the three chats and both tables")
    args = parser.parse_args()
    phone, rig = device.Phone("bench"), None
    try:
        phone.ready()
        installed(phone, args.apk)
        rig = Rig(args.bind, args.core, args.phone_host)
        now = time.time()
        for rows in SIZES:
            rig.gateway.seed_chat(BOTS[0], rows, title=f"Chat of {rows}", started_at=now - 3600)
        rig.gateway.seed_chat(BOTS[0], 4, title="Small chat", started_at=now - 1800)
        for number in range(60):
            rig.gateway.seed_chat(BOTS[0], 2, title=f"Older chat {number + 1}", started_at=now - 86400 * (2 + number))
        rig.pair(phone)
        model = phone.shell("getprop ro.product.model").strip()
        android = phone.shell("getprop ro.build.version.release").strip()
        build = " ".join(re.findall(r"versionName=\S+|DEBUGGABLE", phone.shell(f"dumpsys package {device.PACKAGE}"))[:2])
        said = [f"{model}, Android {android}, {build}, {time.strftime('%Y-%m-%d')}"]
        for _ in range(1 if args.quick else 2):
            columns = {rows: again(lambda rows=rows: measure(phone, rig, rows, args)) for rows in SIZES}
            said.append(table(columns, again(lambda: smoothness(phone, rig))))
            print("\n\n".join(said[-2:] if len(said) == 2 else said[-1:]), "\n", flush=True)
        phone.note("table.txt", "\n\n".join(said))
    except Failed as why:
        print(f"FAIL: {why}\nevidence: {phone.folder}")
        return 1
    finally:
        if rig:
            rig.close(keep=phone.folder)
    print(f"evidence: {phone.folder}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
