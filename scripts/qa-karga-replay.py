#!/usr/bin/env python3
"""Stream a synthetic reply into the real chat screen on a device, and say what each frame and each parse cost.

The device-side half is the debug build's `KargaReplayActivity` (`-Pkarga.sideBySide=true`, K62: it sits beside the
installed Karga). This script starts it per scenario, collects its `KargaReplay` report, takes a trace of the app's
main thread while it runs (atrace; no new library on the phone), a screencap of the finished reply and the crash
buffers, and prints one row per run. Run it where adb is:

    python3 scripts/qa-karga-replay.py --serial <serial> --out <dir outside the repo> \
        [--install <app-github-debug.apk>] [--scenarios paragraphs,table,fence] [--orientations portrait,landscape]

Scenarios are `paragraphs` (the control), `table` (a pipe table growing row by row) and `fence` (a code fence that
never closes); `--chars`, `--delta` and `--interval` set the reply's length, the characters per delta and the
milliseconds between two deltas. `--reparse` reads the reports and traces a run left in `--out` again (after a change
to this file) and touches no device. Nothing here reaches a server, and nothing personal is written: the output
holds numbers, traces and screencaps only.
"""

import argparse
import json
import re
import subprocess
import sys
import time
from pathlib import Path

ACTIVITY = "com.karga.android.debug.KargaReplayActivity"
REPORT_TAG = "KargaReplay"
TRACE_CATEGORIES = ["gfx", "view", "sched", "am", "wm"]
# the sections, on the app's main thread, that the reply's own work writes (`replyTrace` in the app) and Compose's
# around it: composition, and the measuring, laying out and drawing of a frame's traversal
OWN = ["KargaReplyParse", "KargaMediaTags", "KargaCodeHighlight", "KargaTableWidths", "KargaTableMinima", "KargaTableRows"]
COMPOSE = ["Recomposer:recompose", "AndroidOwner:measureAndLayout", "AndroidOwner:draw"]
PARSE = OWN[0]
FRAME = "Choreographer#doFrame"


def adb(serial, *args, check=True):
    """`adb -s <serial> …`, its stdout as text; a failed command ends the run (it says which)."""
    cmd = ["adb", "-s", serial, *args]
    run = subprocess.run(cmd, capture_output=True)
    if check and run.returncode != 0:
        raise SystemExit(f"{' '.join(cmd[:4])} … failed:\n{run.stderr.decode(errors='replace')[-600:]}")
    return run.stdout.decode(errors="replace")


def adb_bytes(serial, *args):
    cmd = ["adb", "-s", serial, *args]
    return subprocess.run(cmd, capture_output=True, check=True).stdout


def shell(serial, command):
    """A shell command, or each of `command`'s words quoted for the device's shell."""
    quoted = " ".join("'" + word + "'" for word in command) if isinstance(command, list) else command
    return adb(serial, "shell", quoted).replace("\r", "")


def setting(serial, namespace, name):
    value = shell(serial, f"settings get {namespace} {name}").strip()
    return value if value.isdigit() else None


def read_report(serial, seconds):
    """The activity's one JSON line, or None after `seconds`."""
    deadline = time.time() + seconds
    while time.time() < deadline:
        for line in adb(serial, "logcat", "-d", "-v", "brief", "-s", f"{REPORT_TAG}:I", "*:S").splitlines():
            start = line.find("{")
            if start >= 0:
                try:
                    return json.loads(line[start:])
                except json.JSONDecodeError:
                    continue
        time.sleep(1)
    return None


def stop_trace(serial, remote):
    shell(serial, ["atrace", "--async_stop", "-o", remote])
    # the stop flushes megabytes of kernel buffer; wait for the file to stop growing
    size = -1
    for _ in range(30):
        grown = int(shell(serial, f"stat -c %s {remote}").strip() or 0)
        if grown == size and grown > 0:
            break
        size = grown
        time.sleep(1)


# a ftrace line, as `atrace` prints it: the command and the process id are shown once per thread and the rest of the
# time as `<...>` and `(-----)`, and the process id column is padded, so a thread is known by its tid and a process
# by the id in its own begin marks
TRACE_LINE = re.compile(
    r"^-?(?P<comm>.*?)?-(?P<tid>\d+)\s+\(\s*(?P<tgid>\d+|-----)\s*\)\s+\[\d+\]\s+\S+\s+(?P<ts>\d+\.\d+):\s+tracing_mark_write:\s+(?P<mark>.*)$"
)
BEGIN = re.compile(r"^B\|(\d+)\|(.*)$")


def parse_trace(text, pid=None):
    """Time inside each named section on the app's main thread, between the reply's first and last parse.

    The main thread is the thread whose tid is the process's id (the process id comes from `pid`, or from the first
    begin mark of the reply's parse, which only that thread writes). A frame's parse comes first and its traversal
    after, so a section counts when it began between those two parses of the whole run, not of the moment."""
    marks, stack, closed = [], [], []
    tid = pid
    for line in text.splitlines():
        if "tracing_mark_write" not in line:
            continue
        found = TRACE_LINE.match(line)
        if not found:
            continue
        mark = found["mark"]
        begin = BEGIN.match(mark)
        if tid is None:
            if not begin or begin[2] != PARSE:
                continue
            tid = int(found["tid"])
        if int(found["tid"]) != tid:
            continue
        at = float(found["ts"])
        if begin:
            stack.append([begin[2], at, 0.0])
            if begin[2] == PARSE:
                marks.append(at)
        elif mark == "E" or mark.startswith("E|"):
            if not stack:
                continue
            name, started, child = stack.pop()
            if stack:
                stack[-1][2] += at - started
            closed.append((started, name, max(at - started, 0.0), child))
    if len(marks) < 2:
        return None
    sections, frames = {}, []
    for started, name, took, child in closed:
        if not marks[0] <= started <= marks[-1]:
            continue
        total, count, longest = sections.get(name, (0.0, 0, 0.0))
        sections[name] = (total + took, count + 1, max(longest, took))
        if name == FRAME:
            frames.append((took, child))
    if len(frames) < 2:
        return None
    named = {name: values for name, values in sections.items() if name != FRAME}
    own = [took - child for took, child in frames]
    return {
        "frames": len(frames),
        "frameMs": ms([took for took, _ in frames]),
        "otherMs": ms(own),
        "sections": {name: {"totalMs": round(total * 1000, 1), "count": count, "maxMs": round(longest * 1000, 2)}
                     for name, (total, count, longest) in sorted(named.items(), key=lambda item: -item[1][0])
                     if total * 1000 >= 0.5},
    }


def ms(seconds):
    if not seconds:
        return {}
    ordered = sorted(seconds)
    return {
        "p50": round(ordered[len(ordered) // 2] * 1000, 2),
        "p95": round(ordered[min(len(ordered) - 1, int(len(ordered) * 0.95))] * 1000, 2),
        "max": round(ordered[-1] * 1000, 2),
        "sum": round(sum(ordered) * 1000, 1),
    }


def run(serial, package, out, scenario, orientation, options, index):
    base = out / f"{orientation}-{scenario}-{index}"
    shell(serial, f"am force-stop {package}")
    adb(serial, "logcat", "-c", "-b", "all")
    remote = f"/data/local/tmp/karga-replay-{index}.txt"
    traced = options.trace
    if traced:
        shell(serial, ["atrace", "--async_start", "-b", "16384", "-a", package, *TRACE_CATEGORIES])
    started = time.time()
    shell(
        serial,
        ["am", "start", "-n", f"{package}/{ACTIVITY}", "--es", "scenario", scenario, "--ei", "chars", str(options.chars),
         "--ei", "delta", str(options.delta), "--ei", "interval_ms", str(options.interval)],
    )
    report = read_report(serial, options.timeout)
    pid = shell(serial, f"pidof {package}").strip()
    if traced:
        stop_trace(serial, remote)
        adb(serial, "pull", remote, str(base) + ".atrace.txt")
        shell(serial, f"rm -f {remote}")
    base.with_suffix(".png").write_bytes(adb_bytes(serial, "exec-out", "screencap -p"))
    crashes = [line for line in adb(serial, "logcat", "-d", "-b", "crash").splitlines() if package in line]
    row = {"orientation": orientation, "scenario": scenario, "report": report, "crashLines": len(crashes)}
    if report is None:
        return row
    base.with_suffix(".json").write_text(json.dumps(report, indent=1))
    if traced and pid.isdigit() and base.with_suffix(".atrace.txt").exists():
        row["trace"] = parse_trace(base.with_suffix(".atrace.txt").read_text(errors="replace"), int(pid) if pid.isdigit() else None)
    row["seconds"] = round(time.time() - started, 1)
    return row


def table(rows):
    head = f"{'run':26} {'frames':>6} {'miss>16':>7} {'miss>33':>7} {'p50':>6} {'p95':>6} {'max':>6} {'layout':>7} {'draw':>7} {'parse/d':>7} {'alloc':>6} {'late':>4}"
    print(head)
    for row in rows:
        report = row["report"]
        if report is None:
            print(f"{row['orientation']}-{row['scenario']}-{row.get('index', ''):}".ljust(26), "no report")
            continue
        frames = report["frames"]
        parse = report["parse"]["fresh"]
        alloc = report["allocBytes"] / 1e6
        print(
            f"{row['orientation']}-{row['scenario']}-{row.get('index', '')}".ljust(26),
            f"{frames.get('count', 0):>6} {frames.get('over16', 0):>7} {frames.get('over33', 0):>7}",
            f"{frames.get('totalMs', {}).get('p50Ms', 0):>6.1f} {frames.get('totalMs', {}).get('p95Ms', 0):>6.1f} {frames.get('totalMs', {}).get('maxMs', 0):>6.1f}",
            f"{frames.get('sumLayoutMs', 0):>7.0f} {frames.get('sumDrawMs', 0):>7.0f} {parse.get('p50Ms', 0):>7.2f} {alloc:>6.0f} {report.get('lateDeltas', 0):>4}",
        )
    print("columns: frame count, frames over 16.7 / 33 ms, frame ms p50/p95/max, layout ms, draw ms, fresh parse ms p50 per delta, MB allocated, late deltas")


def trace_table(rows):
    print("\ntrace, inside the frames of the streaming window (ms, main thread):")
    for row in rows:
        trace = row.get("trace")
        if not trace:
            continue
        sections = trace["sections"]
        parts = [f"{row['orientation']}-{row['scenario']}-{row.get('index', '')}: {trace['frames']} frames, doFrame {trace['frameMs']['sum']}"]
        for name in [*COMPOSE, *OWN]:
            if name in sections:
                parts.append(f"{name} {sections[name]['totalMs']} ({sections[name]['count']}x, max {sections[name]['maxMs']})")
        print("  " + " · ".join(parts))
    print("  (doFrame: the main thread's time in all frames of the window; Recomposer:recompose is composition, of which the reply's own\n"
          "   sections are part; AndroidOwner:measureAndLayout and AndroidOwner:draw are Compose's layout and drawing of the frame)")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--package", default="com.karga.android.dev")
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--install", type=Path)
    parser.add_argument("--scenarios", default="paragraphs,table,fence")
    parser.add_argument("--orientations", default="portrait,landscape")
    parser.add_argument("--chars", type=int, default=16384)
    parser.add_argument("--delta", type=int, default=64)
    parser.add_argument("--interval", type=int, default=50)
    parser.add_argument("--passes", type=int, default=1)
    parser.add_argument("--timeout", type=int, default=180, help="seconds to wait for one report")
    parser.add_argument("--no-trace", dest="trace", action="store_false")
    parser.add_argument("--reparse", action="store_true", help="read the reports and traces already in --out; touch no device")
    args = parser.parse_args()

    out = args.out
    if args.reparse:
        rows = []
        for saved in sorted(out.glob("*.json")):
            if saved.name == "results.json":
                continue
            try:
                report = json.loads(saved.read_text())
            except (OSError, ValueError) as error:
                raise SystemExit(f"{saved} is not a replay report: {error}") from error
            row = {"report": report}
            row["orientation"], row["scenario"], index = saved.stem.rsplit("-", 2)
            row["index"] = int(index)
            trace = saved.with_suffix(".atrace.txt")
            if trace.exists():
                row["trace"] = parse_trace(trace.read_text(errors="replace"))
            rows.append(row)
        table(rows)
        trace_table(rows)
        (out / "results.json").write_text(json.dumps(rows, indent=1))
        return
    out.mkdir(parents=True, exist_ok=True)
    if args.install:
        print(adb(args.serial, "install", "-r", str(args.install)).strip().splitlines()[-1])
    print(f"device: {shell(args.serial, 'getprop ro.product.model').strip()} (sdk {shell(args.serial, 'getprop ro.build.version.sdk').strip()}), "
          f"{args.delta} chars every {args.interval} ms, {args.chars} chars, {args.passes} pass(es)")
    # the device settings the run changes, to put back: rotation, and the screen that must stay on and awake
    saved = {
        ("system", "accelerometer_rotation"): setting(args.serial, "system", "accelerometer_rotation"),
        ("system", "user_rotation"): setting(args.serial, "system", "user_rotation"),
        ("system", "screen_off_timeout"): setting(args.serial, "system", "screen_off_timeout"),
        ("global", "stay_on_while_plugged_in"): setting(args.serial, "global", "stay_on_while_plugged_in"),
    }
    rows = []
    try:
        shell(args.serial, "settings put system accelerometer_rotation 0")
        shell(args.serial, "settings put system screen_off_timeout 1800000")
        shell(args.serial, "svc power stayon usb")
        for orientation in args.orientations.split(","):
            shell(args.serial, f"settings put system user_rotation {1 if orientation == 'landscape' else 0}")
            time.sleep(1.5)
            for scenario in args.scenarios.split(","):
                for index in range(args.passes):
                    rows.append(run(args.serial, args.package, out, scenario, orientation, args, index) | {"index": index})
    finally:
        for (namespace, name), value in saved.items():
            if value is not None:
                shell(args.serial, f"settings put {namespace} {name} {value}")
        shell(args.serial, f"am force-stop {args.package}")
    table(rows)
    trace_table(rows)
    (out / "results.json").write_text(json.dumps(rows, indent=1))
    print(f"written to {out}")
    if any(row["report"] is None or row["crashLines"] for row in rows):
        sys.exit(1)


if __name__ == "__main__":
    main()
