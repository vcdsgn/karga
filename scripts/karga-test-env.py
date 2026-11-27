#!/usr/bin/env python3
"""Try the real `karga setup` against a FAKE Hermes, in a throwaway sandbox.

  python3 scripts/karga-test-env.py                 # healthy Hermes with 2 profiles
  python3 scripts/karga-test-env.py --scenario stopped|missing|unsafe

Everything lives in a temporary directory that is deleted afterwards: the fake Hermes,
the fake `hermes` command, and Karga's own settings (HOME is redirected). Your real
Hermes, profiles, credentials and ~/.config are never touched. Needs only Python 3.
Build first:  cd karga-core && cargo build --bins
"""

import argparse
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from fake_hermes import FakeHermes, stub_hermes


def main():
    root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(
        description="Try the real karga setup against a fake Hermes in a throwaway sandbox"
    )
    parser.add_argument(
        "--binary", type=Path, default=root / "karga-core/target/debug/karga"
    )
    parser.add_argument(
        "--scenario", choices=["ready", "stopped", "missing", "unsafe"], default="ready"
    )
    parser.add_argument(
        "--keep", action="store_true", help="keep the temporary directory"
    )
    args = parser.parse_args()
    if not args.binary.exists():
        sys.exit(
            f"Build first: cd karga-core && cargo build --bins ({args.binary} not found)"
        )
    if not sys.stdin.isatty():
        sys.exit("Run this in an interactive terminal.")

    work = Path(tempfile.mkdtemp(prefix="karga-demo-", dir="/tmp"))
    work.chmod(0o700)
    home = work / "home"
    home.mkdir(mode=0o700)
    bin_dir = work / "bin"
    bin_dir.mkdir(mode=0o700)
    log = work / "hermes-commands.log"
    path = f"{bin_dir}:/usr/bin:/bin"
    fake = None
    if args.scenario != "missing":
        stub_hermes(bin_dir)
    else:
        path = "/usr/bin:/bin"
    hermes_home = work / "hermes-home"
    if args.scenario in ("ready", "unsafe"):
        fake = FakeHermes(
            hermes_home, socket_mode=0o666 if args.scenario == "unsafe" else 0o600
        )
    else:
        hermes_home.mkdir(mode=0o700)
    env = dict(
        os.environ,
        HOME=str(home),
        XDG_CONFIG_HOME=str(home / "config"),
        XDG_STATE_HOME=str(home / "state"),
        HERMES_HOME=str(hermes_home),
        PATH=path,
        KARGA_QA_LOG=str(log),
    )
    print(f"Sandbox: {work}  (scenario: {args.scenario})")
    print("Fake Hermes profiles: default, alpha. Your real Hermes is not used.\n")
    try:
        code = subprocess.call([str(args.binary), "setup"], env=env)
        print(f"\nkarga exited with status {code}.")
        print("--- What happened in the sandbox ---")
        if fake:
            print("Hermes control requests seen :", sorted(set(fake.verbs)) or "none")
            print("Profiles now (fake Hermes)   :", ", ".join(fake.names()))
        print("hermes commands run          :")
        print(
            "  " + "\n  ".join(log.read_text().splitlines())
            if log.exists()
            else "  none"
        )
        soul = hermes_home / "profiles/karga/SOUL.md"
        if soul.exists():
            print("karga SOUL.md starts with    :", soul.read_text()[:60] + "…")
        settings = home / "config/karga/settings.json"
        print(
            "saved settings               :",
            settings.read_text() if settings.exists() else "none",
        )
        print(
            "draft saved                  :",
            "yes" if (home / "state/karga/draft.json").exists() else "no",
        )
    finally:
        if fake:
            fake.close()
        if args.keep:
            print(f"\nKept: {work}")
        else:
            shutil.rmtree(work, ignore_errors=True)
            print("\nSandbox deleted.")


if __name__ == "__main__":
    main()
