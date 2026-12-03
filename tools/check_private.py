#!/usr/bin/env python3
"""Fails when a tracked file carries what looks like someone's real network or machine (K78).

Karga is public (K69). A test or a comment copied from a real session can carry the maintainer's own Tailscale
address, tailnet name or home folder, and the secret scan does not see those: they are not secrets. This check
runs on every pull request and every change to main.

Generic rules, the same for everyone:
- a Tailscale address (100.64.0.0/10) outside the documentation block this repository uses (100.64.0.x), except
  the range's own edges, which the tailnet tests need;
- a MagicDNS name (`tailXXXX.ts.net`, `<name>.ts.net`) other than the made-up ones the tests use;
- a home folder (`/home/<name>`, `/Users/<name>`) whose name is not one of the placeholders below.

Personal terms: `--terms FILE` adds one term per line (a name, a machine, an address), matched case-insensitively
as a whole word. The file is the maintainer's own and is kept outside the repository; the terms are never written
here (AGENTS.md, "Build and test").

    python3 tools/check_private.py                       # the generic rules (what CI runs)
    python3 tools/check_private.py --terms ~/.config/karga/private-terms.txt
"""
from __future__ import annotations

import argparse
import ipaddress
import re
import subprocess
import sys
from pathlib import Path

TAILNET = ipaddress.ip_network("100.64.0.0/10")
# the block this repository's examples use, and the range's edges (NetworkMonitorTest)
TAILNET_ALLOWED = [ipaddress.ip_network("100.64.0.0/24"), ipaddress.ip_network("100.127.255.255/32")]
TS_NET_ALLOWED = {"example.ts.net", "alt.ts.net", "machine.tail1234.ts.net", "a.b.ts.net", "box.ts.net"}
HOME_ALLOWED = {"user", "me", "sam", "someone", "test", "u", "v", "x", "you", "..", ".hermes", "runner"}

IPV4 = re.compile(r"(?<![\d.])(\d{1,3}(?:\.\d{1,3}){3})(?![\d.])")
TS_NET = re.compile(r"(?i)\b[a-z0-9-]+(?:\.[a-z0-9-]+)*\.ts\.net\b")
HOME = re.compile(r"(?:/home/|/Users/)([A-Za-z0-9._-]+)")
# this file names the rules themselves
SKIP = {"tools/check_private.py"}


def tracked(root: Path) -> list[str]:
    out = subprocess.run(["git", "ls-files", "-z"], cwd=root, capture_output=True, check=True).stdout
    return [p for p in out.decode().split("\0") if p and p not in SKIP]


def findings(path: str, text: str, terms: list[re.Pattern]) -> list[str]:
    found = []
    for n, line in enumerate(text.splitlines(), 1):
        for m in IPV4.finditer(line):
            try:
                ip = ipaddress.ip_address(m.group(1))
            except ValueError:
                continue
            if ip in TAILNET and not any(ip in net for net in TAILNET_ALLOWED):
                found.append(f"{path}:{n}: a Tailscale address ({m.group(1)}); use 100.64.0.x or 192.0.2.x")
        for m in TS_NET.finditer(line):
            if m.group(0).lower() not in TS_NET_ALLOWED:
                found.append(f"{path}:{n}: a tailnet name ({m.group(0)}); use example.ts.net")
        for m in HOME.finditer(line):
            if m.group(1) not in HOME_ALLOWED:
                found.append(f"{path}:{n}: a home folder ({m.group(0)}); use /home/user")
        for term in terms:
            if term.search(line):
                # the term itself is not repeated: the report may be read where the term must not be
                found.append(f"{path}:{n}: a personal term from the terms file")
    return found


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--terms", type=Path, help="one personal term per line, kept outside the repository")
    args = parser.parse_args()
    root = Path(__file__).resolve().parent.parent
    terms = []
    if args.terms:
        for raw in args.terms.read_text().splitlines():
            t = raw.strip()
            if t and not t.startswith("#"):
                terms.append(re.compile(r"(?i)(?<![\w.-])" + re.escape(t) + r"(?![\w-])"))
    problems = []
    for path in tracked(root):
        try:
            text = (root / path).read_text(encoding="utf-8")
        except (UnicodeDecodeError, IsADirectoryError, FileNotFoundError):
            continue  # binary files and submodules: the secret scan covers those
        problems += findings(path, text, terms)
    for p in problems:
        print(p)
    if problems:
        print(f"{len(problems)} finding(s): personal data must not be in the public repository (K78)")
        return 1
    print("clean: no personal network, machine or home folder in the tracked files")
    return 0


if __name__ == "__main__":
    sys.exit(main())
