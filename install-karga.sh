#!/usr/bin/env bash
# Builds karga-core (the Karga server) and the setup tool from this checkout and installs them into ~/.local/bin.
# After it finishes, run: karga setup
#
# The checks before the build and the last message are functions, so a test can call them
# (karga-core/tests/installer.rs). Sourcing this file runs nothing.
set -euo pipefail

# True when a command is on PATH.
on_path() {
  command -v "$1" >/dev/null 2>&1
}

# One value of an os-release file (KEY=value, quoted or not). Nothing when the file or the key is absent.
os_release_value() {
  local line value
  [ -r "$1" ] || return 0
  while IFS= read -r line || [ -n "$line" ]; do
    [ "${line%%=*}" = "$2" ] || continue
    value="${line#*=}"
    value="${value#\"}"
    value="${value%\"}"
    printf '%s\n' "$value"
    return 0
  done < "$1"
}

# How to get a C compiler on this distribution: one line for the user, who installs it themselves.
# Read from the system's ID, then from what it says it is like.
c_compiler_hint() {
  local id like
  id="$(os_release_value "$1" ID | tr '[:upper:]' '[:lower:]')"
  like="$(os_release_value "$1" ID_LIKE | tr '[:upper:]' '[:lower:]')"
  case " $id $like " in
    *debian* | *ubuntu*) printf '%-29s%s' 'Debian, Ubuntu, Mint:' 'sudo apt install build-essential' ;;
    *fedora* | *rhel*) printf '%-29s%s' 'Fedora, RHEL, Alma, Rocky:' 'sudo dnf install gcc' ;;
    *suse*) printf '%-29s%s' 'openSUSE:' 'sudo zypper install gcc' ;;
    *arch*) printf '%-29s%s' 'Arch, Manjaro:' 'sudo pacman -S --needed base-devel' ;;
    *) printf '%-29s%s' 'your distribution:' 'its C compiler and build tools' ;;
  esac
}

# What is missing to build, each with how to get it. Returns 1 when anything is, so that nothing is built before it is.
build_tools() {
  local missing=false cargo_home="${CARGA_HOME:-$HOME/.cargo}" rust_missing
  if on_path cargo; then
    :
  elif [ -x "$cargo_home/bin/cargo" ]; then
    missing=true
    echo "Karga needs Rust (cargo) to build, and it is not on PATH."
    echo "Rust is installed at $cargo_home/bin/cargo, but this shell does not have it on PATH."
    echo "Run:  source \"$cargo_home/env\""
    echo "Then run this again."
  else
    missing=true
    echo "Karga needs Rust (cargo) to build, and it was not found."
    echo "Install it from https://rustup.rs, open a new terminal, then run this again."
  fi
  # Rust links with `cc` by name, and one dependency (ring) compiles C.
  if ! on_path cc; then
    rust_missing=$missing
    missing=true
    # the blank line separates the two messages; with Rust found there is nothing to separate (seen on clean containers)
    $rust_missing && echo
    echo "Karga needs a C compiler named cc to build, and it was not found."
    echo "Install your distribution's build tools yourself, then run this again:"
    echo "  $(c_compiler_hint /etc/os-release)"
  fi
  $missing && return 1
  return 0
}

# The path `karga` resolves to on a PATH, or nothing.
first_karga() {
  PATH="$1" command -v karga 2>/dev/null || true
}

# Whether two paths name the same file.
same_file() {
  local a b
  a="$(readlink -f -- "$1" 2>/dev/null)" || return 1
  b="$(readlink -f -- "$2" 2>/dev/null)" || return 1
  [ -n "$a" ] && [ "$a" = "$b" ]
}

# The setup command for the last message: `karga setup` when PATH finds the karga just installed, its full path otherwise.
setup_command() {
  local first
  first="$(first_karga "$2")"
  if [ -n "$first" ] && same_file "$first" "$1/karga"; then
    printf 'karga setup'
  else
    printf '%q setup' "$1/karga"
  fi
}

# Says when another karga is first on PATH, so that `karga` would not run the one just installed.
shadowed_karga() {
  local first
  first="$(first_karga "$2")"
  if [ -n "$first" ] && ! same_file "$first" "$1/karga"; then
    echo "Another karga is first on PATH: $first"
    echo "The one just installed is: $1/karga"
  fi
}

main() {
  local updating=false here bin build_log warnings status
  # `karga update` runs this with --update: it restarts the services itself, so the first-install advice is left out.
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
  # Both checks come before anything is built, and name everything that is missing in one go.
  build_tools || exit 1

  here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
  bin="$HOME/.local/bin"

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
    *) echo "Add $bin to your PATH, for example: export PATH=\"$bin:\$PATH\"" ;;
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

  # `karga` as typed runs what PATH finds. When that is not the karga just installed, the next step names it in full.
  shadowed_karga "$bin" "$PATH"
  echo
  echo "Next, run:  $(setup_command "$bin" "$PATH")   (first time: settings, services, then the phone code)"
  echo "To pair another phone later, run:  karga pair"
echo "To see what Karga can of Hermes at any time, run:  karga doctor"
}

# Run only when executed, so that a test can source the functions above.
if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  main "$@"
fi
