#!/usr/bin/env python3
"""The pinned Hermes gateway contracts of this folder, cut with tools/hermes_contract.py.

Each hermes-<version>.json is what that Hermes declared, as names only: each call's params and result model, each
event's payload model, the server's own requests, and every model's wire fields with whether they are required and
which model they hold. There is no doc text and no data in them, so they are synthetic by construction and safe to
publish. `tools/hermes_contract.py check` compares them with what Karga uses; CI runs that on every change.

This script cuts nothing: a cut needs Hermes' contract document, and Hermes is upstream and read-only here (AGENTS.md,
rule 1). To pin a new version, from the repository root, with the document of that version (the installed checkout's
`apps/shared/src/gateway-contract.openrpc.json`, or `git -C <checkout> show v<version>:apps/shared/src/gateway-contract.openrpc.json`
into a folder outside the checkout):

    python3 tools/hermes_contract.py cut --contract <gateway-contract.openrpc.json> \\
        --label <version> --out testdata/contracts/hermes-declared/hermes-<version>.json

Then regenerate the Android models from the newest document (`./gradlew :app:generateContract`), and raise
`LOWEST_SUPPORTED` in karga-core/src/hermes/mod.rs and README.md together when the lowest pinned version changes.

What this script does is check what is pinned: every file parses, names its version, holds the four tables and the
models the check reads, and holds names and nothing else; the core calls are declared by some pinned Hermes; every
line of accepted.txt is a finding's key with a reason.

Run from the repository root:
    python3 testdata/contracts/hermes-declared/make_fixtures.py
"""

import importlib.util
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
TOOL = HERE.parents[2] / "tools/hermes_contract.py"


def load_tool():
    spec = importlib.util.spec_from_file_location("hermes_contract", TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def main() -> int:
    tool = load_tool()
    files = sorted(HERE.glob("hermes-*.json"))
    if not files:
        print("no pinned cut here: cut one first (see the head of this script)")
        return 1
    problems = []
    for path in files:
        try:
            cut = tool.json.loads(path.read_text(encoding="utf-8"))
        except ValueError as error:
            problems.append(f"{path.name}: not JSON ({error})")
            continue
        problems += [f"{path.name}: {problem}" for problem in tool.cut_problems(cut)]
    core = [
        line.strip()
        for line in (HERE / "core-methods.txt").read_text(encoding="utf-8").splitlines()
        if line.strip() and not line.startswith("#")
    ]
    try:
        cuts = tool.load_cuts(HERE)
        tool.accepted(HERE)
    except SystemExit as error:
        problems.append(str(error))
        cuts = []
    for name in core:
        if not any(tool.declared(cut, table, name) for _, cut in cuts for table in tool.TABLES):
            problems.append(f"core-methods.txt names {name}, which no pinned Hermes declares")
    for problem in problems:
        print(problem)
    if problems:
        return 1
    print(f"clean: {len(files)} pinned cut(s) hold names only; {len(core)} core calls listed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
