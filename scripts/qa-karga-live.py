#!/usr/bin/env python3
"""Run real `karga setup` in a PTY against a FAKE Hermes (never the user's Hermes).

The fake provides a private control socket, a loopback HTTP profile list and a stub
`hermes` executable, all under a disposable directory. HOME is disposable too.
Usage after `cd karga-core && cargo build --bins`:
  /tmp/karga-s1-qa-venv/bin/python scripts/qa-karga-live.py --output /tmp/karga-s3-qa
"""

import argparse
import importlib.util
import json
import os
import stat
import sys
import tempfile
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    "qa_tui", Path(__file__).with_name("qa-karga-tui.py")
)
if spec is None or spec.loader is None:
    raise SystemExit("cannot load qa-karga-tui.py")
qa = importlib.util.module_from_spec(spec)
spec.loader.exec_module(qa)

sys.path.insert(0, str(Path(__file__).resolve().parent))

PERSONA_START = "You are Karga, a companion interface"


def main():
    from fake_hermes import FakeHermes, stub_hermes

    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--binary", type=Path, default=Path("karga-core/target/debug/karga")
    )
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    checks = []
    work = Path(tempfile.mkdtemp(prefix="kgqa-", dir="/tmp"))
    os.chmod(work, 0o700)
    bin_dir = work / "bin"
    bin_dir.mkdir(mode=0o700)
    stub_hermes(bin_dir)
    log = work / "hermes.log"
    path_env = f"{bin_dir}:/usr/bin:/bin"

    fake = FakeHermes(work / "hermes-home")
    env = {"HERMES_HOME": str(fake.home), "PATH": path_env, "KARGA_QA_LOG": str(log)}
    with qa.App(args.binary, args.output, live=True, env_extra=env) as app:
        app.pump(1.2)
        app.expect("Hermes is running · 2 profiles")
        screen = app.text()
        assert "fixture" not in screen.lower(), screen
        assert " work" not in screen and "research" not in screen, screen
        app.capture("s3-welcome")
        app.send(b"\r")
        app.send(b"\r")
        app.expect("Which Hermes profile")
        app.expect("alpha")
        app.expect("Create a new profile for Karga")
        assert "research" not in app.text()
        app.capture("s3-profiles")
        assert not log.exists(), "nothing may run before confirmation"
        app.send(b"\x1b[B\x1b[B")
        app.send(b"\r")
        app.expect("Create the karga profile?")
        app.expect("Creates the profile now")
        app.capture("s3-confirm")
        assert not log.exists(), "the confirmation screen must not create anything"
        app.send(b"\r")
        app.pump(1.5)
        app.expect("Your phone connects over Tailscale")
        app.expect("Tailscale is not checked")
        app.capture("s3-created")
        app.send(b"\r")
        app.send(b"\x1b")
        app.expect("Ready to review")
        app.expect("karga")
        app.capture("s3-review")
        app.send(b"\r")
        app.child.wait(timeout=5)
        app.pump(0.2)
        assert "Settings saved (unverified)" in app.text()
        settings = qa.read_json(Path(app.home.name) / "config/karga/settings.json")
        assert settings["settings"]["profile"] == "karga", settings
        assert settings["settings"]["create_profile"] is False
    lines = log.read_text().splitlines()
    assert lines == [
        "--profile default profile create karga --clone-from default --no-alias --help",
        "--profile default profile create karga --clone-from default --no-alias",
    ], lines
    soul = fake.home / "profiles/karga/SOUL.md"
    assert soul.read_text().startswith(PERSONA_START)
    assert stat.S_IMODE(soul.stat().st_mode) == 0o600
    assert set(fake.verbs) <= {"identify", "session-ticket"}, fake.verbs
    assert set(fake.http_paths) == {"/api/profiles"}
    assert not (fake.home / "active_profile").exists()
    checks.append(
        "Real discovery: actual profile list, no fixture names, nothing run before confirmation"
    )
    checks.append(
        "Confirmed creation: exact clone-default/no-alias argv, persona 0600, no active-profile change, settings saved"
    )
    checks.append(
        "Hermes saw only identify/session-ticket control verbs and GET /api/profiles"
    )

    # Existing karga is reused, not offered for creation.
    with qa.App(
        args.binary, args.output, live=True, env_extra=env, sandbox=None
    ) as app:
        app.pump(1.0)
        app.expect("Hermes is running · 3 profiles")
        app.send(b"\r")
        app.send(b"\r")
        app.expect("Which Hermes profile")
        app.expect("karga")
        assert "Create a new profile for Karga" not in app.text()
        app.capture("s3-existing-karga")
        app.send(b"\x03")
        app.child.wait(timeout=5)
    checks.append("Existing karga profile listed for reuse; creation not offered")

    # Failure states.
    empty = work / "none"
    empty.mkdir(mode=0o700)
    missing = {
        "HERMES_HOME": str(empty),
        "PATH": "/usr/bin:/bin",
        "KARGA_QA_LOG": str(log),
    }
    with qa.App(args.binary, args.output, live=True, env_extra=missing) as app:
        app.pump(1.2)
        app.expect("Hermes not found")
        app.capture("s3-missing")
        app.send(b"\x03")
        app.child.wait(timeout=5)
    stopped = dict(missing, PATH=path_env)
    with qa.App(args.binary, args.output, live=True, env_extra=stopped) as app:
        app.pump(1.2)
        app.expect("Hermes isn't running")
        app.send(b"\x03")
        app.child.wait(timeout=5)
    unsafe = FakeHermes(work / "unsafe-home", socket_mode=0o666)
    with qa.App(
        args.binary,
        args.output,
        live=True,
        env_extra=dict(env, HERMES_HOME=str(unsafe.home)),
    ) as app:
        app.pump(1.2)
        app.expect("Hermes rejected the connection")
        app.expect("unsafe")
        app.capture("s3-unsafe")
        app.send(b"\x03")
        app.child.wait(timeout=5)
    assert unsafe.verbs == [], "an unsafe socket must never be spoken to"
    checks.append(
        "Missing, stopped and unsafe-socket states; unsafe socket never contacted"
    )
    fake.close()
    unsafe.close()
    (args.output / "live-checks.json").write_text(json.dumps(checks, indent=2) + "\n")
    print(json.dumps(checks, indent=2))


if __name__ == "__main__":
    main()
