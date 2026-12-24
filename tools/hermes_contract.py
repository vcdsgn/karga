#!/usr/bin/env python3
"""Karga's use of Hermes' gateway contract, against pinned cuts of that contract.

Hermes declares its gateway wire in ``apps/shared/src/gateway-contract.openrpc.json``: every call's params and result
(``methods``, and from 1.0.0 ``x-canonical-methods`` for the calls the session authority serves), every event's payload
(``x-notifications``) and every request of its own (``x-server-requests``). Karga's Android app is generated from that
document (``karga-client-android/tools/gen_contract.py``, run by ``./gradlew :app:generateContract``), karga-core speaks
it in ``wire.rs``, and the Mac client mirrors it by hand. When Hermes renames or drops a field or a call, a client built
from the old declaration sends a frame Hermes refuses, or cannot read a reply. This tool makes that a failed check
instead of a phone that misbehaves.

    cut       Cut what one Hermes declares, as names only, from its contract document alone (no Hermes interpreter and
              no pydantic: the document is enough). A model declared as a union of object models is cut as one object,
              every variant's fields, a field required only when every variant requires it:

                  python3 tools/hermes_contract.py cut --contract <gateway-contract.openrpc.json> \\
                      --label 1.1.0 --out testdata/contracts/hermes-declared/hermes-1.1.0.json

              For a version that is no longer checked out, read the document from its tag, into a folder outside the
              checkout, and cut that:

                  git -C <checkout> show v0.23.4:apps/shared/src/gateway-contract.openrpc.json > /tmp/hermes-0.23.4.json

    check    CI, with no Hermes on the machine: what Karga uses against every pinned cut under
              ``testdata/contracts/hermes-declared/``. A call is the app's when it names the generated constant or says
              the wire name as a string; a field is used when a source says it as a quoted name, or, for Android, names
              the generated model's property:

                  python3 tools/hermes_contract.py check

    self-test  Proves the check on copies of the cuts in a temporary folder, each fault planted in the newest copy:
              `submission_id` renamed in prompt.submit's canonical params, `pending` in the resume snapshot,
              `prompt_id` in the canonical approval params, a field of an event payload the app reads; a core call
              dropped; a reply field Hermes requires made optional; `admission_id` renamed in the union that
              prompt.submit answers. Each must fail and name the field, and the untouched copy must pass.

                  python3 tools/hermes_contract.py self-test

What a failure means, each line naming the version, the call, the field and the component:

    request    Hermes <version> requires <field> of <call>'s params, and neither the generated params model has it
               nor karga-core's sources say it: the frame is refused on that wire.
    reply      The Kotlin model of <call>'s answer (an event's payload, a server request's), walked through the
               models it holds, requires <field>, and Hermes <version> does not declare it, or declares it optional:
               the answer could not be read as it came.
    gone       <field> of <call> is declared in one pinned version and no longer in the next one of the same wire,
               or is in a generated model and nowhere in the newest version, and it is used: a component's sources
               that are not generated say it as a quoted name, or, for Android, name the generated model's property
               (``.submissionId``, ``submissionId =``). This errs on the side of failing. ``accepted.txt`` silences
               one, with a reason on the line: ``<kind> <component> <version> <call>.<field> # why``, ``*`` for a part.
               An entry that silences nothing is itself a failure.
    call       <call> is declared in an older version and not in the next one, or is not declared in <version> at all,
               and a component still says it. A failure for a call a phone's chat cannot do without
               (``core-methods.txt``); any other is a note.
    stale      The generated files were not cut from the newest pinned version (the hash in their headers).
    version    The lowest pinned version is not the one karga-core names, or README does not name it.
    warn       The Mac's model of a call, read by text, lacks a field Hermes requires or requires one Hermes may leave
               out. A warning: a struct that decodes with its own ``init(from:)`` is lenient by hand, and the text
               cannot be certain.

What a check against an older version means: the app is built from the newest, and a field the older wire requires
or never says is one the app must still send or need not need. The ``reply`` kind is what the lenient read
(``GatewayWire.lenient``) pays for: a field a model requires and an older Hermes leaves out costs that object.

What it cannot see, stated plainly: a refusal Hermes adds by hand before an unchanged declaration, and a required
field the generated params model has but a call site leaves out. Between 0.23.4 and 1.0.0 Hermes removed no declared
call, and every refusal Karga met was enforcement added in front of a declaration that did not move; the calls the
gateway answered "unknown method" are still declared today. No comparison of declarations sees that. What does is the
conformance check karga-core makes of the running gateway (``karga-core/src/wire.rs``) and ``karga doctor``.

The last line is the verdict, ``hermes contract: ok (...)`` or ``hermes contract: FAIL (...)``; the exit code is 1 on
a failure. Python standard library only.
"""
from __future__ import annotations

import argparse
import contextlib
import hashlib
import io
import json
import re
import shutil
import sys
import tempfile
from datetime import date
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
PINNED = REPO / "testdata/contracts/hermes-declared"
ANDROID_MODELS = REPO / "karga-client-android/app/src/main/kotlin/com/karga/android/contract/generated"
MAC_MODELS = REPO / "karga-client-macos/KargaKit/Sources/KargaKit/Contract"
README = REPO / "README.md"
LOWEST_IN_CORE = REPO / "karga-core/src/hermes/mod.rs"

# Where each component says a wire name or a field: the sources that are not generated.
SOURCES = {
    "android": [
        REPO / "karga-client-android/app/src/main/java/com/karga/android",
        REPO / "karga-client-android/app/src/main/kotlin/com/karga/android",
    ],
    "macos": [REPO / "karga-client-macos/KargaKit/Sources", REPO / "karga-client-macos/App"],
    "karga-core": [REPO / "karga-core/src"],
}
GENERATED = ANDROID_MODELS
SOURCE_SUFFIXES = {".kt", ".swift", ".rs"}

# The four tables of the cut, and the key of Hermes' document each is cut from.
TABLES = {
    "methods": "methods",
    "canonical_methods": "x-canonical-methods",
    "events": "x-notifications",
    "server_requests": "x-server-requests",
}
ROLES = ("params", "result", "payload")
# A wire name or a field name, as Hermes spells them; nothing longer is a name.
NAME = re.compile(r"[A-Za-z_][A-Za-z0-9_.]{0,79}")


# ── versions ─────────────────────────────────────────────────────────────────

def version_key(label: str) -> tuple[int, ...]:
    """A version by its numbers: `0.23.4+hermes` counts as 0.23.4, and 1.0.10 is later than 1.0.8."""
    return tuple(int(piece) for piece in re.findall(r"\d+", label))


def serves_canonical(label: str) -> bool:
    """From 1.0.0 a gateway serves `x-canonical-methods`; up to 0.23.4 it serves `methods` alone."""
    return version_key(label) >= (1, 0, 0)


# ── cut ──────────────────────────────────────────────────────────────────────

def nested_models(schema, found: set[str]) -> None:
    """The names of the models a field's schema reaches, through unions, lists and maps."""
    if not isinstance(schema, dict):
        return
    if "$ref" in schema:
        found.add(schema["$ref"].rsplit("/", 1)[-1])
    for union in ("anyOf", "oneOf", "allOf"):
        for part in schema.get(union, []) or []:
            nested_models(part, found)
    nested_models(schema.get("items"), found)
    nested_models(schema.get("additionalProperties"), found)


def as_one_object(schema: dict, schemas: dict) -> dict:
    """A union of object models (`anyOf` of refs, with no properties of its own), as one object: every variant's
    fields, a field required only when every variant requires it. Any other schema, as it is."""
    variants = schema.get("anyOf") or schema.get("oneOf") or []
    resolved = [schemas.get(str(variant.get("$ref", "")).rsplit("/", 1)[-1]) for variant in variants if "$ref" in variant]
    if not variants or len(resolved) != len(variants) or schema.get("properties"):
        return schema
    if not all(isinstance(model, dict) and model.get("type") == "object" for model in resolved):
        return schema
    properties: dict = {}
    for model in resolved:
        properties.update(model.get("properties") or {})
    required = [field for field in properties if all(field in (model.get("required") or []) for model in resolved)]
    return {"type": "object", "properties": properties, "required": required}


def cut_document(document: dict, label: str, digest: str) -> dict:
    """What the document declares, as names: each call's models, and each model's fields with whether they are
    required and which model they hold. A union of object models is one object ([as_one_object])."""
    schemas = document.get("components", {}).get("schemas", {})
    cut: dict = {"hermes": {"label": label, "openrpc": digest, "cut": date.today().isoformat()}}
    for table, key in TABLES.items():
        entries = {}
        for entry in document.get(key, []) or []:
            said = {}
            # a payload or a result declared inline (an empty object, a free-form one) has no model to name
            for param in entry.get("params", []) or []:
                role = param.get("name")
                if role in ("params", "payload"):
                    ref = (param.get("schema") or {}).get("$ref", "")
                    if ref:
                        said[role] = ref.rsplit("/", 1)[-1]
            ref = ((entry.get("result") or {}).get("schema") or {}).get("$ref", "")
            if ref:
                said["result"] = ref.rsplit("/", 1)[-1]
            if said:
                entries[entry["name"]] = said
        cut[table] = dict(sorted(entries.items()))
    models = {}
    for name, schema in schemas.items():
        if not isinstance(schema, dict):
            continue
        schema = as_one_object(schema, schemas)
        required = set(schema.get("required", []) or [])
        fields = {}
        for field, declared in (schema.get("properties") or {}).items():
            found: set[str] = set()
            nested_models(declared, found)
            # one nested model, or none: a field with several is a union the clients keep as a raw element
            fields[field] = [field in required, sorted(found)[0] if len(found) == 1 else None]
        models[name] = dict(sorted(fields.items()))
    cut["models"] = dict(sorted(models.items()))
    return cut


def write_cut(cut: dict, path: Path) -> None:
    """One declaration per line, in a fixed order: the diff of a re-cut shows what moved, and nothing else."""
    lines = ["{", " \"hermes\": " + json.dumps(cut["hermes"], sort_keys=True) + ","]
    tables = sorted(table for table in cut if table != "hermes")
    for table in tables:
        lines.append(f' "{table}": {{')
        lines.append(
            ",\n".join(
                "  " + json.dumps(name) + ": " + json.dumps(cut[table][name], sort_keys=True)
                for name in sorted(cut[table])
            )
        )
        lines.append(" }" + ("," if table != tables[-1] else ""))
    lines.append("}")
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    if json.loads(path.read_text(encoding="utf-8")) != cut:
        raise SystemExit(f"{path} does not read back as what was cut")


def cut(args: argparse.Namespace) -> int:
    try:
        raw = args.contract.read_bytes()
        document = json.loads(raw)
    except (OSError, ValueError) as error:
        raise SystemExit(f"cannot read {args.contract}: {error}")
    digest = hashlib.sha256(raw).hexdigest()
    made = cut_document(document, args.label, digest)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    write_cut(made, args.out)
    print(
        f"cut {args.label} ({digest[:16]}): {sum(len(made[t]) for t in TABLES)} calls, {len(made['models'])} models -> {args.out}"
    )
    return 0


# ── what the components say ─────────────────────────────────────────────────

KOTLIN_CLASS = re.compile(r"^(?:data |enum )class (\w+)\(\n(.*?)^\)", re.M | re.S)
KOTLIN_SERIAL = re.compile(r'@SerialName\("([^"]+)"\)$')
KOTLIN_FIELD = re.compile(r"val (\w+): (.+?)(?: = .+)?$")
KOTLIN_MODELS = re.compile(r"^// Models: (.+)$", re.M)
KOTLIN_CONSTANT = re.compile(r'^\s*const val (\w+) = "([^"]+)"(?: // (.*))?$')
KOTLIN_OBJECT = re.compile(r"^object (\w+) \{")
KOTLIN_HEADER = re.compile(r"^// Source: gateway-contract\.openrpc\.json sha256:([0-9a-f]{16})$", re.M)
KOTLIN_PROPERTY = re.compile(r"\.(\w+)|(?<![\w.])(\w+) = ")
MODEL_NAME = re.compile(r"[A-Z]\w*")
# The objects of the generated Contract.kt: the tables their constants belong to, and the roles each names.
CONSTANT_TABLES = {
    "GatewayMethods": ("canonical_methods", "methods"),
    "GatewayEvents": ("events",),
    "ServerRequestMethods": ("server_requests",),
}
CONSTANT_ROLES = {"GatewayMethods": ("params", "result"), "GatewayEvents": ("payload",), "ServerRequestMethods": ("params", "result")}
CONSTANT_USE = re.compile(r"\b(GatewayMethods|GatewayEvents|ServerRequestMethods)\.(\w+)")
LOWEST_SUPPORTED = re.compile(r'LOWEST_SUPPORTED: &str = "([^"]+)"')
QUOTED = re.compile(r'"([^"\n]*)"')
NAME_ONLY = re.compile(r"[a-z][a-z0-9_]*(?:\.[a-z0-9_]+)*")
LINE_COMMENT = {"kt": "//", "swift": "//", "rs": "//"}
ACCEPTED = re.compile(r"^(request|reply|gone|call|\*)\s+(android|macos|karga-core|\*)\s+(\S+)\s+(\S+?)(?:\s+# .+)?$")


class Finding:
    """One line of the report. [key] is what `accepted.txt` names."""

    def __init__(self, kind: str, component: str, version: str, subject: str, text: str, failure: bool = True):
        self.kind, self.component, self.version, self.subject, self.text, self.failure = kind, component, version, subject, text, failure

    @property
    def key(self) -> tuple:
        return self.kind, self.component, self.version, self.subject

    @property
    def line(self) -> str:
        return f"{self.kind} {self.component} {self.version} {self.subject}: {self.text}"


def read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def sources(component: str) -> list[Path]:
    out = []
    for folder in SOURCES[component]:
        out += [path for path in sorted(folder.rglob("*")) if path.suffix in SOURCE_SUFFIXES and GENERATED not in path.parents]
    return out


def without_comments(path: Path) -> str:
    marker = LINE_COMMENT.get(path.suffix, "#")
    return "\n".join(line.split(marker)[0] for line in read(path).splitlines())


def quoted_names(paths: list[Path]) -> set[str]:
    """Every quoted name in [paths]: a field's or a call's, as Hermes spells it. Comments are not read."""
    names: set[str] = set()
    for path in paths:
        names.update(quoted for quoted in QUOTED.findall(without_comments(path)) if NAME_ONLY.fullmatch(quoted))
    return names


def properties_named(paths: list[Path]) -> set[str]:
    """Every property the sources name, as `x.prop` or `prop = `: the app's use of a generated model's property."""
    named: set[str] = set()
    for path in paths:
        for dotted, assigned in KOTLIN_PROPERTY.findall(read(path)):
            named.update((dotted, assigned))
    return named


# ── the generated Android models ────────────────────────────────────────────

def kotlin_type(text: str) -> tuple[bool, str | None]:
    """Whether a Kotlin type is nullable, and the model it holds, if any (a list's element, a map's value)."""
    text = text.strip()
    nullable = text.endswith("?")
    bare = text[:-1] if nullable else text
    held = re.sub(r"^(?:List<(.+)>|Map<[^,]+, ?(.+)>)$", r"\1\2", bare).rstrip("?")
    return nullable, held if MODEL_NAME.fullmatch(held) else None


def android_models() -> dict[str, dict]:
    """Each generated model: {fields: {wire name: (required, nullable, property, nested model or None)}, declared: the
    contract models it was cut from, hash}."""
    models: dict[str, dict] = {}
    for path in sorted(ANDROID_MODELS.glob("*.kt")):
        text = read(path)
        header = KOTLIN_HEADER.search(text)
        declared = KOTLIN_MODELS.search(text)
        for match in KOTLIN_CLASS.finditer(text):
            fields = {}
            serial = None
            for line in match.group(2).splitlines():
                stripped = line.strip()
                named = KOTLIN_SERIAL.match(stripped)
                if named:
                    serial = named.group(1)
                    continue
                field = KOTLIN_FIELD.match(stripped)
                if field:
                    nullable, held = kotlin_type(field.group(2))
                    fields[serial or field.group(1)] = (" = " not in stripped, nullable, field.group(1), held)
                    serial = None
            if fields:
                models[match.group(1)] = {
                    "fields": fields,
                    "declared": [name.strip() for name in declared.group(1).split(",")] if declared else [],
                    "hash": header.group(1) if header else "",
                }
    return models


def android_calls() -> dict[tuple[str, str], tuple[str, dict[str, str]]]:
    """Each constant of the generated Contract.kt: (object, constant) -> (wire name, {role: generated model})."""
    calls: dict[tuple[str, str], tuple[str, dict[str, str]]] = {}
    owner = None
    for line in read(ANDROID_MODELS / "Contract.kt").splitlines():
        obj = KOTLIN_OBJECT.match(line)
        if obj:
            owner = obj.group(1)
        constant = KOTLIN_CONSTANT.match(line)
        if not constant or owner not in CONSTANT_TABLES:
            continue
        roles = {}
        models = (constant.group(3) or "").split(" -> ")
        if len(models) == 2:
            roles["params"], roles["result"] = models
        elif models[0]:
            roles[CONSTANT_ROLES[owner][0]] = models[0]
        calls[(owner, constant.group(1))] = (constant.group(2), roles)
    return calls


def android_uses() -> set[tuple[str, str]]:
    """The constants the app's own sources name, as (object, constant)."""
    out: set[tuple[str, str]] = set()
    for path in sources("android"):
        out.update((owner, name) for owner, name in CONSTANT_USE.findall(read(path)))
    return out


# ── the Mac's models, as far as their text says ─────────────────────────────

def swift_models(root: Path) -> dict[str, dict[str, bool]]:
    """The Mac client's models: struct -> {wire field: required}.

    Only a struct that decodes with the synthesized `Codable` is read: one with its own `init(from:)` is lenient by
    hand, and "required" no longer describes the wire. A stored `var`/`let` is required when it is neither optional
    nor given a default; a property with a body is the client's convenience, not a field.
    """
    out: dict[str, dict[str, bool]] = {}
    for path in sorted(root.glob("*.swift")):
        src = read(path)
        for match in re.finditer(r"(?:public\s+)?struct\s+(\w+)[^{;]*\{", src):
            name, index = match.group(1), match.end()
            depth, body = 1, []
            while index < len(src) and depth:
                char = src[index]
                if char == "{":
                    depth += 1
                elif char == "}":
                    depth -= 1
                    if not depth:
                        break
                body.append(char)
                index += 1
            text = "".join(body)
            if "init(from decoder" in text:
                continue
            keys = dict(re.findall(r'case\s+(\w+)\s*=\s*"([^"]+)"', text))
            fields: dict[str, bool] = {}
            for declared in re.finditer(r"^\s*public\s+(?:var|let)\s+(\w+)\s*:\s*([^\n{=]+?)\s*(?:=\s*[^,\n{]+)?\s*$", text, re.M):
                prop, typ = declared.group(1), declared.group(2).strip()
                fields[keys.get(prop, prop)] = not typ.endswith("?")
            if fields:
                out[name] = fields
    return out


# ── the pinned cuts ─────────────────────────────────────────────────────────

def load_cuts(folder: Path) -> list[tuple[str, dict]]:
    """The pinned cuts, oldest first; each must hold names and nothing else."""
    cuts = []
    for path in sorted(folder.glob("hermes-*.json")):
        try:
            cut = json.loads(read(path))
        except ValueError as error:
            raise SystemExit(f"{path} does not parse: {error}")
        problems = cut_problems(cut)
        if problems:
            raise SystemExit("\n".join(f"{path.name}: {problem}" for problem in problems))
        cuts.append((cut["hermes"]["label"], cut))
    if not cuts:
        raise SystemExit(f"no hermes-*.json under {folder}: cut one first (python3 tools/hermes_contract.py cut --help)")
    return sorted(cuts, key=lambda item: version_key(item[0]))


def cut_problems(cut: dict) -> list[str]:
    """What keeps a cut from being names only: the check must never be the reason a recording is committed."""
    problems = []
    said = cut.get("hermes")
    if not isinstance(said, dict) or not said.get("label"):
        problems.append("does not name its version")
    else:
        for key, value in said.items():
            if not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9_.\-]{1,80}", value):
                problems.append(f"hermes.{key} is not a version, a hash or a date")
    models = cut.get("models", {})
    if not isinstance(models, dict):
        return problems + ["no models table"]
    for model, fields in models.items():
        if not NAME.fullmatch(model) or not isinstance(fields, dict):
            problems.append(f"model {model!r} is not a name with a table of fields")
            continue
        for field, declared in fields.items():
            ok = NAME.fullmatch(field) and isinstance(declared, list) and len(declared) == 2
            ok = ok and isinstance(declared[0], bool) and (declared[1] is None or NAME.fullmatch(declared[1]))
            if not ok:
                problems.append(f"{model}.{field} is not [required, nested model]")
    for table in TABLES:
        for name, entry in (cut.get(table) or {}).items():
            if not NAME.fullmatch(name) or not isinstance(entry, dict):
                problems.append(f"{table}.{name} is not a name")
                continue
            for role, model in entry.items():
                if role not in ROLES or not NAME.fullmatch(str(model)) or model not in models:
                    problems.append(f"{table}.{name}.{role} is not a role naming a model of the models table")
    return problems


def declared(cut: dict, table: str, name: str) -> dict | None:
    return (cut.get(table) or {}).get(name)


def fields_of(cut: dict, model: str) -> dict[str, list]:
    return cut["models"].get(model, {})


def effective(cut: dict, tables: tuple[str, ...], name: str) -> tuple[str, dict] | None:
    """The contract a gateway of the cut's version serves for [name]: up to 0.23.4 `methods` alone; from 1.0.0
    `x-canonical-methods` first, then `methods` for every call that is not among the canonical ones."""
    for table in served_tables(cut, tables):
        entry = declared(cut, table, name)
        if entry:
            return table, entry
    return None


def served_tables(cut: dict, tables: tuple[str, ...]) -> tuple[str, ...]:
    canonical = serves_canonical(cut["hermes"]["label"])
    return tuple(table for table in tables if table != "canonical_methods" or canonical)


# ── check ───────────────────────────────────────────────────────────────────

def accepted(folder: Path) -> dict[tuple, str]:
    """`accepted.txt`: a finding's key with `*` for a part, a reason after `#`."""
    rules: dict[tuple, str] = {}
    path = folder / "accepted.txt"
    if not path.exists():
        return rules
    for number, line in enumerate(read(path).splitlines(), 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        match = ACCEPTED.match(line)
        if not match or "#" not in line:
            raise SystemExit(f"{path}:{number}: not `<kind> <component> <version> <subject> # reason`")
        kind, component, version, subject = match.groups()
        rules[(kind, component, version, subject.rstrip())] = line.split("#", 1)[1].strip()
    return rules


def rule_for(rules: dict[tuple, str], finding: Finding) -> tuple | None:
    """The rule that silences [finding], if one does: `*` for a part, and a subject may stand for those under it."""
    subject = finding.subject
    while True:
        for kind in (finding.kind, "*"):
            for component in (finding.component, "*"):
                for version in (finding.version, "*"):
                    if (kind, component, version, subject) in rules:
                        return kind, component, version, subject
        if not re.search(r"[.#]", subject):
            return None
        subject = re.sub(r"[.#][^.#]*$", "", subject)


class Report:
    """The findings, each once; a failure, a note or a warning, and whether `accepted.txt` silences it."""

    def __init__(self, rules: dict[tuple, str]):
        self.rules = rules
        self.findings: list[Finding] = []
        self.silenced: dict[tuple, tuple] = {}

    def add(self, kind: str, component: str, version: str, subject: str, text: str, failure: bool = True) -> None:
        finding = Finding(kind, component, version, subject, text, failure)
        key = finding.key
        if any(f.key == key for f in self.findings):
            return
        rule = rule_for(self.rules, finding)
        if rule:
            self.silenced.setdefault(rule, key)
            return
        self.findings.append(finding)

    @property
    def failures(self) -> list[Finding]:
        return [f for f in self.findings if f.failure]

    @property
    def others(self) -> list[Finding]:
        return sorted((f for f in self.findings if not f.failure), key=lambda f: (f.kind, f.component, f.version, f.subject))

    def unused_rules(self) -> list[tuple]:
        return [rule for rule in self.rules if rule not in self.silenced]


def check(args: argparse.Namespace) -> int:
    cuts = load_cuts(args.pinned)
    labels = [label for label, _ in cuts]
    newest_label, newest = cuts[-1]
    lowest_label = cuts[0][0]
    core = [line.strip() for line in read(args.pinned / "core-methods.txt").splitlines() if line.strip() and not line.startswith("#")]
    for name in core:
        if not any(declared(cut, table, name) for _, cut in cuts for table in TABLES):
            raise SystemExit(f"core-methods.txt names {name}, which no pinned Hermes declares")
    report = Report(accepted(args.pinned))
    add = report.add
    models = android_models()
    calls = android_calls()
    uses = android_uses()
    own = sources("android")
    said = {component: quoted_names(sources(component)) for component in SOURCES}
    properties = properties_named(own)
    mac = swift_models(MAC_MODELS)

    def used(component: str, model: str, field: str) -> bool:
        """Whether a component uses a declared field: it says the wire name, or, for Android, the generated property."""
        if field in said[component]:
            return True
        if component != "android":
            return False
        generated = [name for name, info in models.items() if model in info["declared"]]
        return any(field in models[name]["fields"] and models[name]["fields"][field][2] in properties for name in generated)

    # stale: the generated files come from the newest pinned document
    newest_hash = newest["hermes"]["openrpc"][:16]
    for header in sorted({info["hash"] for info in models.values()} - {newest_hash}):
        add("stale", "android", newest_label, "generated", f"generated models were cut from {header or 'an unnamed document'}, not {newest_hash} ({newest_label}): run ./gradlew :app:generateContract with HERMES_CONTRACT pointing at that document")
    # version: one constant, watched
    named = LOWEST_SUPPORTED.search(read(LOWEST_IN_CORE))
    if not named:
        add("version", "karga-core", lowest_label, "LOWEST_SUPPORTED", f"{LOWEST_IN_CORE.relative_to(REPO)} does not name LOWEST_SUPPORTED")
    elif named.group(1) != lowest_label:
        add("version", "karga-core", lowest_label, "LOWEST_SUPPORTED", f"karga-core names {named.group(1)} as the lowest supported Hermes, and the lowest pinned cut is {lowest_label}")
    elif lowest_label not in read(README):
        add("version", "android", lowest_label, "README", f"README.md does not name {lowest_label} as the lowest supported Hermes")

    # each version: what the app sends and reads, against the contract that Hermes serves. A call is the app's when
    # it names the constant or says the wire name as a string (the calls made by hand: session.mutate, cron.manage)
    for label, cut in cuts:
        for (owner, constant), (wire, roles) in sorted(calls.items()):
            if (owner, constant) not in uses and wire not in said["android"]:
                continue
            table, entry = effective(cut, CONSTANT_TABLES[owner], wire) or (None, None)
            if entry is None:
                add("call", "android", label, wire, f"Hermes {label} does not declare {wire}, which android still calls", wire in core)
                continue
            subject = f"{wire}.{table}"
            for role in CONSTANT_ROLES[owner]:
                if role in entry and role in roles:
                    if role == "params":
                        check_request(cut, entry[role], models, roles[role], subject, label, said["karga-core"], add)
                    else:
                        check_reply(cut, entry[role], models, roles[role], subject, label, add)
        # the Mac's models, by name: warnings, where the text cannot be certain. A model it sends is asked for what
        # Hermes requires and it lacks; one it reads, for what it requires and Hermes may leave out.
        for name, fields in sorted(mac.items()):
            if name not in cut["models"]:
                continue
            declared_fields = fields_of(cut, name)
            for field, required in fields.items():
                if not name.endswith("Params") and required and not (declared_fields.get(field) or [False])[0]:
                    how = "does not declare" if field not in declared_fields else "declares optional"
                    add("warn", "macos", label, f"{name}.{field}", f"the Mac's {name} requires {field}, and Hermes {label} {how} it", False)
            if name.endswith("Params"):
                for field, (is_required, _) in declared_fields.items():
                    if is_required and field not in fields:
                        add("warn", "macos", label, f"{name}.{field}", f"the Mac's {name} has no {field}, and Hermes {label} requires it of the params", False)

    # between two cuts of the same wire: what moved, and who still uses it
    for (older_label, older), (newer_label, newer) in zip(cuts, cuts[1:]):
        versions = f"{older_label}>{newer_label}"
        for table in TABLES:
            for wire in sorted(set(older.get(table) or {}) - set(newer.get(table) or {})):
                for component in SOURCES:
                    if wire in said[component]:
                        add("call", component, versions, wire, f"{wire} is declared in Hermes {older_label} and not in {newer_label}, and {component} still says it", wire in core and component != "macos")
            for wire in sorted(set(older.get(table) or {}) & set(newer.get(table) or {})):
                for role in ROLES:
                    before, after = older[table][wire].get(role), newer[table][wire].get(role)
                    if before and after:
                        check_gone(older, newer, before, after, f"{wire}.{role}", versions, used, add)

    # a generated model's field that the newest version declares nowhere, which the app uses
    for name, info in sorted(models.items()):
        declared_names = [declared for declared in info["declared"] if declared in newest["models"]]
        if not declared_names:
            continue
        anywhere = set().union(*(fields_of(newest, declared) for declared in declared_names))
        for field in sorted(set(info["fields"]) - anywhere):
            if used("android", info["declared"][0], field):
                add("gone", "android", newest_label, f"{name}.{field}", f"{field} of the generated {name} is in no model the newest Hermes declares ({', '.join(declared_names)}), and the app uses it")

    # a core call the newest Hermes no longer declares, said by a component
    for component in SOURCES:
        for wire in sorted(name for name in said[component] if name in core):
            if not any(declared(newest, table, wire) for table in TABLES):
                add("call", component, newest_label, wire, f"{wire} is a call a phone's chat cannot do without, Hermes {newest_label} does not declare it, and {component} still says it", component != "macos")

    unused = report.unused_rules()
    for finding in sorted(report.failures, key=lambda f: (f.kind, f.component, f.version, f.subject)):
        print(f"FAIL {finding.line}")
    for kind, component, version, subject in unused:
        print(f"FAIL accepted {component} {version} {subject}: accepted.txt silences a {kind} finding that does not arise")
    for finding in report.others:
        print(finding.line if finding.kind == "warn" else f"note {finding.line}")
    for rule in report.silenced:
        print(f"accepted {' '.join(rule)}: {report.rules[rule]}")
    notes = sum(1 for f in report.others if f.kind != "warn")
    warnings = sum(1 for f in report.others if f.kind == "warn")
    failures = len(report.failures) + len(unused)
    counted = f"{len(cuts)} cuts {', '.join(labels)}; {len(models)} generated models; {len(mac)} Mac models"
    if failures:
        print(f"hermes contract: FAIL ({failures} failure(s), {notes} note(s), {warnings} warning(s); {counted})")
        return 1
    print(f"hermes contract: ok ({notes} note(s), {warnings} warning(s); {counted})")
    return 0


def check_request(cut: dict, model: str, models: dict, kotlin_model: str, subject: str, label: str, core_says: set[str], add) -> None:
    """(a) Every field Hermes requires of the params, the generated model has or karga-core says, and the same within
    the objects it holds."""
    seen = set()
    pending = [(model, kotlin_model, subject)]
    while pending:
        declared_model, kotlin_name, at = pending.pop()
        if (declared_model, kotlin_name) in seen:
            continue
        seen.add((declared_model, kotlin_name))
        kotlin = models.get(kotlin_name, {}).get("fields", {})
        for field, (required, nested) in fields_of(cut, declared_model).items():
            if not required:
                continue
            if field not in kotlin and field not in core_says:
                add("request", "android", label, at, f"Hermes {label} requires {field} of {at} ({declared_model}), and neither the generated params model nor karga-core says it")
            elif nested and field in kotlin and kotlin[field][3]:
                pending.append((nested, kotlin[field][3], f"{at}.{field}"))


def check_reply(cut: dict, model: str, models: dict, kotlin_model: str, subject: str, label: str, add) -> None:
    """(b) Every field the Kotlin model requires, Hermes declares and requires too, and the same within the objects it
    holds; an object under a field that Hermes does not declare never comes from it, and is not walked."""
    seen = set()
    pending = [(model, kotlin_model, subject)]
    while pending:
        declared_model, kotlin_name, at = pending.pop()
        if (declared_model, kotlin_name) in seen:
            continue
        seen.add((declared_model, kotlin_name))
        declared_fields = fields_of(cut, declared_model)
        for field, (required, _nullable, _property, nested) in models.get(kotlin_name, {}).get("fields", {}).items():
            if required and not (declared_fields.get(field) or [False])[0]:
                how = "does not declare" if field not in declared_fields else "declares optional"
                add("reply", "android", label, f"{at}.{field}", f"the Kotlin model {kotlin_name} requires {field}, and Hermes {label} {how} it")
            if nested and field in declared_fields:
                pending.append((declared_fields[field][1] or nested, nested, f"{at}.{field}"))


def check_gone(older: dict, newer: dict, before: str, after: str, subject: str, versions: str, used, add) -> None:
    """(c) Fields one version declares and the next one does not, as far as a component uses them."""
    older_label, newer_label = versions.split(">")
    seen = set()
    pending = [(before, after, subject)]
    while pending:
        old_model, new_model, at = pending.pop()
        if (old_model, new_model) in seen:
            continue
        seen.add((old_model, new_model))
        old_fields, new_fields = fields_of(older, old_model), fields_of(newer, new_model)
        for field, (_, nested) in old_fields.items():
            if field not in new_fields:
                for component in SOURCES:
                    if used(component, old_model, field):
                        add("gone", component, versions, f"{at}.{field}", f"{at}.{field} ({old_model}) is declared in Hermes {older_label} and not in {newer_label}, and {component} uses it", component != "macos")
            elif nested and (new_fields[field] or [False, None])[1]:
                pending.append((nested, new_fields[field][1], f"{at}.{field}"))


# ── self-test ───────────────────────────────────────────────────────────────

def by_version(folder: Path) -> list[Path]:
    return sorted(folder.glob("hermes-*.json"), key=lambda path: version_key(json.loads(read(path))["hermes"]["label"]))


def model_of(cut: dict, wire: str, table: str, role: str) -> str:
    entry = declared(cut, table, wire)
    if not entry or role not in entry:
        raise KeyError(f"{wire}.{role}")
    return entry[role]


def renamed(cut: dict, wire: str, table: str, role: str, field: str, as_: str) -> None:
    """Hermes renames [field] of [wire]'s [role], where [table] declares it."""
    fields = cut["models"][model_of(cut, wire, table, role)]
    assert field in fields, (wire, role, field)
    fields[as_] = fields.pop(field)
    cut["models"][model_of(cut, wire, table, role)] = dict(sorted(fields.items()))


def optional_from_now(cut: dict, wire: str, table: str, role: str, *path: str) -> None:
    """Hermes declares optional a field of [wire]'s [role], under [path] of nested models, that it required."""
    model = model_of(cut, wire, table, role)
    for field in path[:-1]:
        model = cut["models"][model][field][1]
    field = path[-1]
    assert cut["models"][model][field][0], (wire, role, path)
    cut["models"][model][field] = [False, cut["models"][model][field][1]]


def dropped(cut: dict, wire: str) -> None:
    """Hermes no longer declares [wire]."""
    for table in TABLES:
        cut[table].pop(wire, None)


def run_check(folder: Path, output: io.StringIO) -> int:
    with contextlib.redirect_stdout(output):
        return check(argparse.Namespace(pinned=folder))


def self_test(args: argparse.Namespace) -> int:
    """Each planted fault must fail the check and be named, and the untouched copy must pass."""
    faults = [
        ("submission", renamed, ("prompt.submit", "canonical_methods", "params", "submission_id", "submission_key")),
        ("pending", renamed, ("session.resume", "canonical_methods", "result", "pending", "admissions")),
        ("prompt_id", renamed, ("approval.respond", "canonical_methods", "params", "prompt_id", "prompt_key")),
        ("message.delta", renamed, ("message.delta", "events", "payload", "text", "pieces")),
        ("session.events.since", dropped, ("session.events.since",)),
        ("session.list", optional_from_now, ("session.list", "canonical_methods", "result", "sessions", "id")),
        # a union result (CanonicalSubmitResult is AdmissionStatus or the voice-stop reply) is cut as one object
        ("prompt.submit.result.admission_id", renamed, ("prompt.submit", "canonical_methods", "result", "admission_id", "admission_key")),
    ]
    missed = 0
    with tempfile.TemporaryDirectory() as temporary:
        folder = Path(temporary) / "hermes-declared"
        shutil.copytree(args.pinned, folder)
        newest = by_version(folder)[-1]
        untouched = io.StringIO()
        if run_check(folder, untouched) != 0:
            print(f"self-test FAIL: the untouched copy does not pass:\n{untouched.getvalue()}")
            missed += 1
        for named, plant, with_args in faults:
            original = read(newest)
            cut = json.loads(original)
            plant(cut, *with_args)
            write_cut(cut, newest)
            output = io.StringIO()
            run_check(folder, output)
            newest.write_text(original, encoding="utf-8")
            lines = [line for line in output.getvalue().splitlines() if line.startswith("FAIL ") and named in line]
            if lines:
                print(f"self-test ok: {named} -> {lines[0]}")
            else:
                print(f"self-test FAIL: {named} is planted and no failure names it:\n{output.getvalue()}")
                missed += 1
    print("self-test: every planted fault is a failed check" if not missed else f"self-test: {missed} planted fault(s) not caught")
    return 1 if missed else 0


def main() -> int:
    parser = argparse.ArgumentParser(description=(__doc__ or "").splitlines()[0])
    commands = parser.add_subparsers(dest="command", required=True)
    cutter = commands.add_parser("cut", help="cut what one Hermes declares, as names only")
    cutter.add_argument("--contract", type=Path, required=True, help="Hermes' gateway-contract.openrpc.json")
    cutter.add_argument("--label", required=True, help="the version, as a person writes it")
    cutter.add_argument("--out", type=Path, required=True)
    cutter.set_defaults(run=cut)
    checker = commands.add_parser("check", help="what Karga uses against every pinned cut")
    checker.add_argument("--pinned", type=Path, default=PINNED, help="the folder of the pinned cuts")
    checker.set_defaults(run=check)
    tester = commands.add_parser("self-test", help="prove the check on copies of the cuts")
    tester.add_argument("--pinned", type=Path, default=PINNED)
    tester.set_defaults(run=self_test)
    args = parser.parse_args()
    return args.run(args)


if __name__ == "__main__":
    sys.exit(main())
