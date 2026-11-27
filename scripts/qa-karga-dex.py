#!/usr/bin/env python3
"""KARGA-JIT-LIMIT-CHECK: fail when a method of the Android app is too big for ART to compile.

ART compiles no method of 16,383 or more code units (UINT16_MAX / 4,
Compiler::IsPathologicalCase in art/compiler/compiler.cc), JIT or AOT. Such a method runs
interpreted every time. On 2026-11-25 the chat route was one (23,384 units), and every draft
keystroke and streamed token re-ran it interpreted.

Run after `assembleDebug`, with the same ANDROID_HOME as the Gradle command (dexdump lives in
the SDK's build-tools):
  python3 scripts/qa-karga-dex.py [APK] [--top N]
Default: every debug APK, the github and the play build (BRIEF K57), under
karga-client-android/app/build/outputs/apk/*/debug/. An explicit path scans that APK alone.
Exit status 1 when any com.karga.android method is at or over the limit in a scanned APK, else 0.
Read-only: extracts each APK's dex files into a temporary directory and runs dexdump on them.
"""

import argparse
import glob
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

LIMIT = 16_383
APP_PREFIX = "Lcom/karga/android/"
DEFAULT_APK_GLOB = os.path.join(
    os.path.dirname(os.path.abspath(__file__)),
    "..",
    "karga-client-android",
    "app",
    "build",
    "outputs",
    "apk",
    "*",
    "debug",
    "*.apk",
)

_HEADER = re.compile(r"^\s+#\d+\s+:\s+\(in (L[^)]+)\)")
_NAME = re.compile(r"^\s+name\s+:\s+'(.*)'\s*$")
_INsns = re.compile(r"^\s+insns size\s+:\s+(\d+) 16-bit code units")


def _is_runnable(path):
    """A regular file we may execute; a malformed or missing path is simply not one."""
    try:
        return os.path.isfile(path) and os.access(path, os.X_OK)
    except (OSError, ValueError):
        return False


def find_dexdump(explicit):
    """--dexdump wins; then the newest build-tools under ANDROID_HOME / ANDROID_SDK_ROOT; then the path."""
    if explicit:
        if not _is_runnable(explicit):
            raise SystemExit(f"qa-karga-dex: --dexdump is not an executable file: {explicit}")
        return explicit
    candidates = []
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        root = os.environ.get(var)
        if root:
            candidates += glob.glob(os.path.join(root, "build-tools", "*", "dexdump"))
    candidates = sorted(set(candidates), key=lambda p: [int(x) if x.isdigit() else x for x in re.split(r"[.-]", p.split(os.sep + "build-tools" + os.sep)[1].split(os.sep)[0])])
    if candidates:
        return candidates[-1]
    found = shutil.which("dexdump")
    if found:
        return found
    raise SystemExit(
        "qa-karga-dex: dexdump not found. Export ANDROID_HOME (as for the Gradle command) or pass --dexdump."
    )


def parse_dexdump(text):
    """Yield (code_units, class_descriptor, method_name) for every method with code."""
    cls = None
    name = None
    for line in text.splitlines():
        m = _HEADER.match(line)
        if m:
            cls, name = m.group(1), None
            continue
        m = _NAME.match(line)
        if m:
            name = m.group(1)
            continue
        m = _INsns.match(line)
        if m and cls is not None and name is not None:
            yield int(m.group(1)), cls, name


def scan(dexdump, dex_files):
    rows = []
    for dex in dex_files:
        proc = subprocess.run([dexdump, dex], capture_output=True)
        if proc.returncode != 0:
            raise SystemExit(
                f"qa-karga-dex: dexdump failed on {dex} (exit {proc.returncode}): "
                + proc.stderr.decode("utf-8", "replace").strip()[:300]
            )
        rows += list(parse_dexdump(proc.stdout.decode("utf-8", "replace")))
    return rows


def default_apks():
    """Every debug APK under app/build/outputs/apk: the github and the play build."""
    return sorted(glob.glob(DEFAULT_APK_GLOB))


def check(apk, dexdump, top):
    """Scan one APK, print its report, and return its exit status."""
    if not os.path.isfile(apk):
        raise SystemExit(f"qa-karga-dex: no APK at {apk}; run assembleDebug first")

    with tempfile.TemporaryDirectory(prefix="qa-karga-dex-") as tmp:
        with zipfile.ZipFile(apk) as archive:
            names = sorted(n for n in archive.namelist() if re.fullmatch(r"classes\d*\.dex", n))
            if not names:
                raise SystemExit(f"qa-karga-dex: no classes*.dex in {apk}")
            archive.extractall(tmp, members=names)
        rows = scan(dexdump, [os.path.join(tmp, n) for n in names])

    app = sorted((r for r in rows if r[1].startswith(APP_PREFIX)), reverse=True)
    if not app:
        raise SystemExit(f"qa-karga-dex: no methods of {APP_PREFIX[1:-1]} found in {apk}")

    print(f"{apk}")
    print(f"{len(rows)} methods with code in {len(names)} dex files; {len(app)} of com.karga.android.")
    print(f"Largest of the app (16-bit code units; ART compiles nothing at {LIMIT:,} or more):")
    for size, cls, name in app[: max(top, 0)]:
        print(f"{size:>9,}  {min(999, (100 * size + LIMIT - 1) // LIMIT):>3}%  {cls[1:-1].replace('/', '.')}.{name}")

    over = [r for r in app if r[0] >= LIMIT]
    others = [r for r in rows if not r[1].startswith(APP_PREFIX) and r[0] >= LIMIT]
    if others:
        size, cls, name = max(others)
        print(f"Outside the app, {len(others)} method(s) are at or over the limit; largest: {cls[1:-1].replace('/', '.')}.{name} ({size:,}). Not a failure.")
    if over:
        print(f"FAIL: {len(over)} method(s) of com.karga.android at or over {LIMIT:,} code units run interpreted:")
        for size, cls, name in over:
            print(f"  {size:>9,}  {cls[1:-1].replace('/', '.')}.{name}")
        return 1
    print(f"OK: no method of com.karga.android is at the {LIMIT:,} limit.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Fail on an Android app method too big for ART to compile.")
    parser.add_argument("apk", nargs="?", help="APK to scan (default: every debug APK, the github and the play build)")
    parser.add_argument("--top", type=int, default=10, help="how many of the app's largest methods to list (default 10)")
    parser.add_argument("--dexdump", help="path to the dexdump binary (default: ANDROID_HOME's newest build-tools)")
    args = parser.parse_args()

    apks = [args.apk] if args.apk else default_apks()
    if not apks:
        raise SystemExit(f"qa-karga-dex: no debug APK under {os.path.dirname(DEFAULT_APK_GLOB)}; run assembleDebug first")
    dexdump = find_dexdump(args.dexdump)
    statuses = [check(apk, dexdump, args.top) for apk in apks]
    return max(statuses)


if __name__ == "__main__":
    sys.exit(main())
