#!/usr/bin/env bash
# Builds karga-core (the Karga server) and the setup tool from this checkout and installs them into ~/.local/bin.
# After it finishes, run: karga setup
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
bin="$HOME/.local/bin"
# `karga update` runs this with --update: it restarts the services itself, so the first-install advice is left out.
updating=false
[ "${1:-}" = "--update" ] && updating=true

# A second identity (K67) never installs programs: it runs from its checkout with `karga run`.
# This script is for a clone that is only ever updated, so the two never replace each other's programs.
if [ -n "${KARGA_HOME:-}" ]; then
  echo "KARGA_HOME is set, so this is a second identity: it never installs programs. Run it with: karga run"
  exit 1
fi

if [ "$(uname -s)" != "Linux" ]; then
  echo "Karga runs on Linux for now. macOS support is planned; it is not available yet."
  exit 1
fi
if ! command -v systemctl >/dev/null 2>&1 || ! systemctl --user show-environment >/dev/null 2>&1; then
  echo "Karga needs systemd user services, and they are not available in this session. Log in to a session with systemd, then run this again."
  exit 1
fi

if ! command -v cargo >/dev/null 2>&1; then
  echo "Rust (cargo) is needed to build Karga. Install it from https://rustup.rs, open a new terminal, and run this again."
  exit 1
fi

echo "Building karga and karga-core (a few minutes the first time)…"
# The compiler's output goes to a file. It is shown in full when the build fails, so a real error
# is never hidden. When the build succeeds, warnings in Karga's own code are summed up in one line
# with the file's path: they are not errors, and they used to read like ones.
build_log="$(mktemp "${TMPDIR:-/tmp}/karga-build.XXXXXX")"
if (cd "$here/karga-core" && cargo build --release --quiet --bin karga --bin karga-core) > "$build_log" 2>&1; then
  warnings="$(grep '^warning:' "$build_log" | grep -c -v ' generated [0-9]* warning' || true)"
  if [ "$warnings" -gt 0 ]; then
    echo "Built. The compiler also raised $warnings warning(s) in Karga's own code. None is an error."
    echo "The full compiler output is in: $build_log"
  else
    rm -f "$build_log"
  fi
else
  status=$?
  echo "The build did not finish (exit $status)." >&2
  if [ -s "$build_log" ]; then
    echo "This is what the compiler said (also kept in $build_log):" >&2
    cat "$build_log" >&2
  else
    echo "The compiler left no output; the log $build_log is empty." >&2
  fi
  exit "$status"
fi

mkdir -p "$bin"
install -m 755 "$here/karga-core/target/release/karga" "$bin/karga"
install -m 755 "$here/karga-core/target/release/karga-core" "$bin/karga-core"
echo "Installed: $bin/karga and $bin/karga-core"

case ":$PATH:" in
  *":$bin:"*) ;;
  *) echo "Add $bin to your PATH, for example: export PATH=\"\$HOME/.local/bin:\$PATH\"" ;;
esac

if $updating; then
  exit 0
fi

if ! command -v hermes >/dev/null 2>&1; then
  echo "Hermes was not found on PATH. Install Hermes first: karga setup needs it."
fi

if ! command -v tailscale >/dev/null 2>&1; then
  echo "Tailscale was not found. karga setup will ask for the address your phone can reach this computer at."
fi

echo
echo "Next, run:  karga setup   (first time: settings, services, then the phone code)"
echo "To pair another phone later, run:  karga pair"
