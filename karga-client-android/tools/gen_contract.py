#!/usr/bin/env python3
"""Generate kotlinx.serialization models from Hermes's gateway OpenRPC contract.

Reads the machine-generated gateway-contract.openrpc.json (source of truth,
owned by Hermes) and emits Kotlin data classes for the Karga v1 method
subset, the v1 event set, and the server->client requests V must answer —
plus the wire envelope types documented in docs/PROTOCOL.md section Framing.

Two wires (BL-41). The document declares a call twice when Hermes moved it behind the session
authority in 1.0.0: under `methods`, the wire a gateway up to 0.23.4 serves, and under
`x-canonical-methods`, the wire from 1.0.0 on. Karga's installed clients speak the older one;
karga-core translates what it must (`karga-core/src/wire.rs`) and passes every answer on as
Hermes sent it. So one call gets ONE model, under the legacy model's name, that reads both:

  - the union of the two schemas: a field is required only when it is required in both; nested
    object models and lists of them are merged the same way, under the legacy name (cycles are
    guarded); a field whose two types cannot be merged becomes JsonElement, with a warning;
  - params keep the legacy wire exact (requiredness and types): the phone sends those, and
    karga-core makes the canonical frame. A field only the canonical table has is added as
    optional, for the keys the phone sends to a session authority alone (`submission_id`,
    `attachments`, `replay_epoch`);
  - a call only the canonical table has is generated under its own names;
  - an answer declared as a union of object models (`anyOf` of refs: prompt.submit's is the
    admission's status or the reply that a stop phrase ended a voice chat) is one object: every
    variant's fields, a field required only when every variant requires it;
  - a named enum beside an anonymous one (`status`: PromptSubmitStatus beside the words of the
    canonical admission) reads as the named enum: a word it does not know is left out by the
    lenient read, where a wider type would change every typed reader of the field.

For a model the app READS (results, event payloads, server requests; not params), so that a reply
that lacks a list or holds a part the app cannot read costs that part and not the connection:
a required list or map gets an empty default, and a required object whose own fields all have
defaults gets a default instance. A required scalar stays required, unless an older supported
Hermes leaves it out: with `--older <cut.json>` (the pinned cuts of
`testdata/contracts/hermes-declared/`, made by `tools/hermes_contract.py cut`), a field the
document requires and a cut does not is nullable, null for "not said". Nullable lists stay
nullable: null means "not said" there. Params keep exact requiredness.

Design rules:
  - deterministic output: types sorted by name, properties sorted by key,
    no timestamps -> diff-friendly regeneration
  - source identified by sha256 in every file header
  - unknown/union schemas degrade to JsonElement (never fail to compile);
    every fallback is logged to stderr so drift is visible
  - every name of `GatewayMethods`, `GatewayEvents` and `ServerRequestMethods` ends in a comment
    naming the models the call reads and answers with: `tools/hermes_contract.py check` walks
    from there

Usage:
  gen_contract.py <gateway-contract.openrpc.json> --out <dir> [--package pkg] [--older <cut.json> ...]
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path

# ── Karga v1 surface (the v1 method subset) ──

METHODS = [
    "ping",  # PROTOCOL.md calls this "gateway.ping"; the wire method is `ping`
    "client.capabilities",
    "session.create",
    "session.delete",  # D8: delete-all-chats — one stored id per call, 4023 = ACTIVE
    "session.active_list",  # D8 PM live check: idle-loaded chats need close-before-delete
    "session.close",  # D8 PM live check: session.close {session_id: <active-row id>}
    "session.resume",
    "session.most_recent",
    "session.list",
    "session.events.since",
    "session.interrupt",
    "session.steer",
    "session.title",
    "session.status",
    "session.history",
    "session.mutate",  # the canonical wire's rename/pin (K33, K37); by hand in the app
    "prompt.submit",
    "slash.exec",
    "command.dispatch",
    "commands.catalog",
    "complete.slash",
    "approval.respond",
    "request.answer",
    "image.attach_bytes",
    "image.detach",
    "file.attach",
    "config.get",
    "config.set",
    "clarify.lock",
    "model.options",
    "cron.manage",
    "skills.manage",
    "tools.configure",
    "mcp.servers.status",
    "profiles.describe",
    "profiles.configure",
    "session.compress",
    "session.usage",
    "process.stop",
    "runtime.describe",  # canonical only: the client names its attachments itself (BL-12)
]

EVENTS = [
    "message.start",
    "message.delta",
    "message.interim",
    "message.complete",
    "reasoning.delta",
    "reasoning.available",
    "thinking.delta",
    "status.update",
    "session.usage",
    "session.title",
    "session.info",
    "tool.start",
    "tool.generating",
    "tool.complete",
    "tool.output_risk",
    # R2-g2D: the delegate's children relay to the parent chat stream
    "subagent.start",
    "subagent.thinking",
    "subagent.tool",
    "subagent.complete",
    "todo.updated",
    "message.reaction",
    "notification.show",
    "notification.clear",
    "review.summary",
    "background.complete",
    "btw.complete",
    "agent.terminal.output",
    "error",
    "notice",
    "sessions.changed",
    "gateway.ready",
    "request.cancel",
]

SERVER_REQUESTS = [
    "approval",
    "clarify",
    "sudo",
    "secret",
    "vault.code",
    "vault.unlock_prompt",
    "vault.save_login",
]

KOTLIN_KEYWORDS = {
    "as", "break", "class", "continue", "do", "else", "false", "for", "fun",
    "if", "in", "interface", "is", "null", "object", "package", "return",
    "super", "this", "throw", "true", "try", "typealias", "typeof", "val",
    "var", "when", "while", "by", "catch", "constructor", "delegate",
    "dynamic", "field", "file", "finally", "get", "import", "init", "param",
    "property", "receiver", "set", "setparam", "where", "actual",
    "abstract", "annotation", "companion", "const", "crossinline", "data",
    "enum", "expect", "external", "final", "infix", "inline", "inner",
    "internal", "lateinit", "noinline", "open", "operator", "out",
    "override", "private", "protected", "public", "reified", "sealed",
    "suspend", "tailrec", "vararg",
}

PRIMITIVES = {"string": "String", "boolean": "Boolean", "integer": "Long", "number": "Double"}


def ref_name(ref: str) -> str:
    return ref.rsplit("/", 1)[-1]


def pascal(name: str) -> str:
    return "".join(part.capitalize() for part in re.split(r"[^A-Za-z0-9]+", name) if part)


def camel(name: str) -> str:
    parts = pascal(name)
    return parts[0].lower() + parts[1:] if parts else name


def safe_prop(name: str) -> str:
    n = camel(name)
    if n in KOTLIN_KEYWORDS or not re.fullmatch(r"[a-z][A-Za-z0-9]*", n):
        n = n.rstrip("_") + "_"
    return n


def safe_enum_value(value: str) -> str:
    n = re.sub(r"[^A-Za-z0-9]", "_", value).strip("_").upper()
    if not n or n[0].isdigit():
        n = "_" + n
    return n


def is_json_bool_true(value) -> bool:
    """JSON `true` (not a truthy dict/str)."""
    return isinstance(value, bool) and value


def kdoc(description: str | None) -> str:
    if not description:
        return ""
    text = description.replace("\\", "\\\\").replace("*/", "*&#47;")
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    if not lines:
        return ""
    return "/**\n * " + "\n * ".join(lines) + "\n */\n"


class Shape:
    """What a schema is on the wire, after its unions with null are taken apart.

    `kind` is one of model (a $ref to an object), enum, string, integer, number, boolean, array,
    map (an object whose values are typed), open (any object), inline (an object with properties of
    its own), any (nothing said). `ref` names the model or enum, `schema` the schema it was read from,
    `item` the element of an array, `value` the value of a map, `values` an enum's words.
    """

    def __init__(self, kind: str, schema: dict, ref: str | None = None, nullable: bool = False,
                 item: "Shape | None" = None, value: "Shape | None" = None, values: list | None = None):
        self.kind, self.schema, self.ref, self.nullable = kind, schema, ref, nullable
        self.item, self.value, self.values = item, value, values


class Generator:
    def __init__(self, doc: dict, package: str, source_hash: str, older: list[dict] | None = None):
        self.schemas = doc["components"]["schemas"]
        # what older supported Hermes declare (tools/hermes_contract.py cut): model -> field -> required
        self.older = [cut["models"] for cut in older or []]
        self.methods = {m["name"]: m for m in doc.get("methods", [])}
        self.canonical = {m["name"]: m for m in doc.get("x-canonical-methods", [])}
        self.notifs = {n["name"]: n for n in doc.get("x-notifications", [])}
        self.srq = {s["name"]: s for s in doc.get("x-server-requests", [])}
        self.package = package
        self.source_hash = source_hash
        self.emitted: dict[str, str] = {}  # type name -> file body
        self.warnings: list[str] = []
        self.merging: set[str] = set()  # models whose union is being written (cycle guard)
        self.sent: set[str] = set()  # models written for a call's params, exact
        self.defaultable: set[str] = set()  # models whose every field has a default
        self.enum_names: dict[str, dict[str, str]] = {}  # enum -> {wire word: Kotlin name}
        self.reading = False  # emitting what the app reads (lenient defaults), not what it sends
        # call -> role -> model name, for the comment beside each constant
        self.models_of: dict[str, dict[str, str]] = {}
        self.names_of = {id(schema): name for name, schema in self.schemas.items() if isinstance(schema, dict)}
        self.cut_from: dict[str, list[str]] = {}  # model -> the declared models it was cut from, for tools/hermes_contract.py

    # ── schema traversal ────────────────────────────────────────────────

    def shape(self, schema: dict, owner: str, prop: str) -> Shape:
        if "$ref" in schema:
            name = ref_name(schema["$ref"])
            resolved = self.schemas.get(name)
            if resolved is None:
                self.warnings.append(f"{owner}.{prop}: unresolved $ref {name} -> JsonElement")
                return Shape("any", schema, nullable=True)
            if resolved.get("type") == "object" and "enum" not in resolved:
                return Shape("model", resolved, name)
            if "enum" in resolved:
                return Shape("enum", resolved, name, values=resolved["enum"])
            # $ref to a primitive/array schema: inline its mapping
            return self.shape(resolved, owner, prop)

        if "enum" in schema:  # anonymous enum: rare; alone it degrades, beside a named enum it reads as that one
            return Shape("words", schema, nullable=True, values=schema["enum"])

        if "anyOf" in schema:
            variants = schema["anyOf"]
            non_null = [v for v in variants if v.get("type") != "null"]
            nullable = len(non_null) < len(variants)
            if len(non_null) == 1:
                inner = self.shape(non_null[0], owner, prop)
                inner.nullable = inner.nullable or nullable
                return inner
            self.warnings.append(f"{owner}.{prop}: non-trivial anyOf -> JsonElement")
            return Shape("any", schema, nullable=True)

        if "oneOf" in schema or "allOf" in schema:
            self.warnings.append(f"{owner}.{prop}: oneOf/allOf union -> JsonElement")
            return Shape("any", schema, nullable=True)

        stype = schema.get("type")
        if stype == "array":
            item = self.shape(schema.get("items", {}), owner, prop)
            return Shape("array", schema, item=item)
        if stype == "object":
            additional = schema.get("additionalProperties")
            if isinstance(additional, dict):
                return Shape("map", schema, value=self.shape(additional, owner, prop))
            if is_json_bool_true(additional) or not schema.get("properties"):
                return Shape("open", schema)
            return Shape("inline", schema)
        if stype in PRIMITIVES:
            return Shape(stype, schema)
        # untyped (Pydantic `Any`) — e.g. prompt.submit `text`: str | structured
        return Shape("any", schema, nullable=True)

    def kotlin_type(self, schema: dict, owner: str, prop: str) -> str:
        """Map a JSON schema to a Kotlin type name (nullable where the wire may omit/null it)."""
        shape = self.shape(schema, owner, prop)
        ktype = self.render(shape, owner, prop)
        return ktype if not shape.nullable or ktype.endswith("?") else ktype + "?"

    def render(self, shape: Shape, owner: str, prop: str) -> str:
        """The Kotlin type of [shape], emitting the model or enum it names."""
        kind = shape.kind
        if kind == "model":
            self.emit_data_class(shape.ref, shape.schema)
            return shape.ref
        if kind == "enum":
            if all(isinstance(v, str) for v in shape.values):
                self.emit_enum(shape.ref, shape.schema)
                return shape.ref
            self.warnings.append(f"{owner}.{prop}: non-string enum {shape.ref} -> JsonElement")
            return "JsonElement?"
        if kind == "array":
            item = self.render(shape.item, owner, prop)
            if item.endswith("?"):
                return f"List<{item.rstrip('?')}>?"
            return f"List<{item}>"
        if kind == "map":
            vt = self.render(shape.value, owner, prop)
            base = vt.rstrip("?")
            return f"Map<String, {base}>?" if vt.endswith("?") else f"Map<String, {base}>"
        if kind == "words":
            self.warnings.append(f"{owner}.{prop}: anonymous enum -> JsonElement")
            return "JsonElement?"
        if kind == "inline":
            nested = f"{owner}{pascal(prop)}"
            self.emit_data_class(nested, shape.schema)
            return nested
        if kind == "open":
            return "JsonObject"
        if kind in ("string", "integer", "number", "boolean"):
            return PRIMITIVES[kind]
        return "JsonElement?"

    def merge_type(self, a: dict, b: dict, owner: str, prop: str) -> str:
        """One Kotlin type that reads the field on both wires, or JsonElement with a warning."""
        return self.merge_shapes(self.shape(a, owner, prop), self.shape(b, owner, prop), owner, prop)

    def merge_shapes(self, left: Shape, right: Shape, owner: str, prop: str) -> str:
        ktype = self.merge_kinds(left, right, owner, prop)
        if (left.nullable or right.nullable) and not ktype.endswith("?"):
            return ktype + "?"
        return ktype

    def merge_kinds(self, left: Shape, right: Shape, owner: str, prop: str) -> str:
        """The type both shapes fit: the wider of the two where one holds both."""
        kinds = {left.kind, right.kind}
        if kinds & {"any", "words"}:
            if kinds == {"enum", "words"}:
                # the named enum reads the words it knows; one it does not is left out by the lenient read
                named, words = (left, right) if left.kind == "enum" else (right, left)
                unknown = [word for word in words.values if word not in named.values]
                if unknown:
                    self.warnings.append(f"{owner}.{prop}: {named.ref} beside an enum that also says {unknown} -> {named.ref}")
                return self.render(named, owner, prop)
            return "JsonElement?"
        if kinds == {"model"}:
            if left.ref == right.ref:
                return self.render(left, owner, prop)
            self.merge_object(left.ref, left.schema, right.schema, owner, prop)
            return left.ref
        if kinds & {"model", "inline"} and kinds & {"open", "model", "inline"}:
            # a typed object on one wire and a bare one on the other: only the bare one reads both
            self.warnings.append(f"{owner}.{prop}: {left.ref or left.kind} ∪ {right.ref or right.kind} -> JsonObject")
            return "JsonObject"
        if kinds == {"enum"}:
            if left.values == right.values:
                return self.render(left, owner, prop)
            self.warnings.append(f"{owner}.{prop}: {left.ref} ∪ {right.ref} -> String")
            return "String"
        if kinds == {"enum", "string"}:
            # the free string reads every word of the enum
            return "String"
        if kinds == {"string"}:
            return "String"
        if kinds == {"open"}:
            return "JsonObject"
        if kinds == {"integer"}:
            return "Long"
        if kinds in ({"number"}, {"integer", "number"}):
            if kinds != {"number"}:
                self.warnings.append(f"{owner}.{prop}: integer ∪ number -> Double")
            return "Double"
        if kinds == {"boolean"}:
            return "Boolean"
        if kinds == {"array"}:
            item = self.merge_shapes(left.item, right.item, owner, prop)
            element = item.rstrip("?")
            return f"List<{element}>?" if item.endswith("?") else f"List<{element}>"
        if kinds == {"map"}:
            value = self.merge_shapes(left.value, right.value, owner, prop)
            base = value.rstrip("?")
            return f"Map<String, {base}>?" if value.endswith("?") else f"Map<String, {base}>"
        self.warnings.append(f"{owner}.{prop}: {left.kind} ∪ {right.kind} cannot be merged -> JsonElement")
        return "JsonElement?"

    # ── emitters ────────────────────────────────────────────────────────

    def older_leaves_out(self, model: str, field: str) -> bool:
        """Whether a pinned older Hermes declares [model] without requiring [field]: its replies say nothing of it."""
        for models in self.older:
            declared = models.get(model)
            if declared is not None and not (declared.get(field) or [False])[0]:
                return True
        return False

    def default_for(self, schema: dict, ktype: str, required: bool, model: str = "", field: str = "") -> tuple[str, str]:
        """`(type, ` = <default>`)`: the clause or empty string, and the type it leaves."""
        base = ktype.rstrip("?")
        if "default" in schema:
            d = schema["default"]
            if d is None:
                return ktype, " = null"
            if isinstance(d, bool) and base == "Boolean":
                return ktype, f" = {str(d).lower()}"
            if isinstance(d, int) and not isinstance(d, bool) and base == "Long":
                return ktype, f" = {d}L"
            if isinstance(d, (int, float)) and base == "Double":
                return ktype, f" = {float(d)}"
            if isinstance(d, str) and base == "String":
                escaped = d.replace("\\", "\\\\").replace('"', '\\"').replace("$", "\\$")
                return ktype, f' = "{escaped}"'
            if isinstance(d, str) and d in self.enum_names.get(base, {}):
                return ktype, f" = {base}.{self.enum_names[base][d]}"
            return ktype, " = null"
        if not required and ktype.endswith("?"):
            return ktype, " = null"
        if not required and not ktype.endswith("?"):
            # drift armor: an omitted key would fail kotlinx decode without a default
            return ktype + "?", " = null"
        if required and self.reading and not ktype.endswith("?"):
            # a reply that lacks a list, or holds a part the app cannot read, costs that part (BL-41)
            if self.older_leaves_out(model, field):
                return ktype + "?", " = null"
            if base.startswith("List<"):
                return ktype, " = emptyList()"
            if base.startswith("Map<String, ") and base.endswith(">"):
                return ktype, " = emptyMap()"
            if base in self.defaultable:
                return ktype, f" = {base}()"
        return ktype, ""

    def fields_of(self, name: str, schema: dict, merged: dict | None, exact: bool) -> list[str]:
        """The property lines of a model: [schema] alone, or the union with [merged] (the same model on the
        other wire). `exact` keeps [schema]'s requiredness and types (a call's params) and adds the other
        wire's fields as optional; else a field is required only when both wires require it."""
        props = schema.get("properties", {})
        required = set(schema.get("required", []))
        other_props = (merged or {}).get("properties", {})
        other_required = set((merged or {}).get("required", []))
        fields = []
        defaulted = []
        for key in sorted(set(props) | set(other_props)):
            mine = key in props
            theirs = key in other_props
            if mine and theirs and not exact:
                ktype = self.merge_type(props[key], other_props[key], name, key)
                is_required = key in required and key in other_required
                declared = props[key] if "default" in props[key] else other_props[key]
            else:
                # on one wire alone, as that wire says it. Required when this is the only wire (no union), or in a
                # call's params, which keep the legacy wire exact; a field of one wire alone in a union is optional
                declared = props[key] if mine else other_props[key]
                ktype = self.kotlin_type(declared, name, key)
                is_required = mine and key in required and (exact or merged is None)
            ktype, default = self.default_for(declared, ktype, is_required, name, key)
            kname = safe_prop(key)
            serial = f'    @SerialName("{key}")\n' if kname != key else ""
            fields.append(f"{serial}    val {kname}: {ktype}{default},")
            defaulted.append(bool(default))
        return fields, all(defaulted)

    def emit_data_class(self, name: str, schema: dict, merged: dict | None = None, exact: bool = False) -> None:
        if name in self.emitted or name in self.merging:
            return
        self.merging.add(name)
        try:
            fields, defaulted = self.fields_of(name, schema, merged, exact)
        finally:
            self.merging.discard(name)
        beside = (self.names_of.get(id(merged)) or merged.get("_variants") or []) if merged is not None else []
        beside = [beside] if isinstance(beside, str) else beside
        self.cut_from[name] = [name] + beside
        body = "// Models: " + ", ".join(self.cut_from[name]) + "\n"
        body += kdoc(schema.get("description"))
        body += "@Serializable\n"
        open_object = is_json_bool_true(schema.get("additionalProperties")) or (
            merged is not None and is_json_bool_true(merged.get("additionalProperties"))
        )
        if open_object:
            body += "// open object: unknown keys tolerated by GatewayJson\n"
        if not fields:
            # empty params object (e.g. PingParams): data classes need >=1 field
            body += f"class {name}\n"
        else:
            body += f"data class {name}(\n" + "\n".join(fields) + "\n)\n"
            if defaulted:
                self.defaultable.add(name)
        self.emitted[name] = body
        if exact or not self.reading:
            self.sent.add(name)

    def merge_object(self, name: str, legacy: dict, canonical: dict, owner: str, prop: str) -> None:
        """The union of the same model on both wires, under the legacy name (a reply is read with it)."""
        if name in self.emitted or name in self.merging:
            return
        if name in self.sent:
            self.warnings.append(f"{owner}.{prop}: {name} is sent as it is, so its canonical shape is not merged in")
            return
        self.emit_data_class(name, legacy, merged=canonical)

    def emit_enum(self, name: str, schema: dict) -> bool:
        """Returns True when a Kotlin enum was emitted."""
        if name in self.emitted:
            return True
        values = schema["enum"]
        if not all(isinstance(v, str) for v in values):
            return False
        seen: set[str] = set()
        names: dict[str, str] = {}
        lines = []
        for v in values:
            n = safe_enum_value(v)
            while n in seen:
                n += "_"
            seen.add(n)
            names[v] = n
            entry = f'@SerialName("{v}") {n}' if n != v else n
            lines.append(f"    {entry},")
        body = kdoc(schema.get("description")) + "@Serializable\n"
        body += f"enum class {name} {{\n" + "\n".join(lines) + "\n}\n"
        self.emitted[name] = body
        self.enum_names[name] = names
        return True

    # ── subset collection ───────────────────────────────────────────────

    def run(self) -> None:
        # what the phone sends, exact, first: a model it shares with a reply keeps that shape
        self.reading = False
        for m in METHODS:
            self.collect_method(m, params_only=True)
        # then what it reads
        self.reading = True
        for m in METHODS:
            self.collect_method(m)
        for e in EVENTS:
            self.collect_notification(self.notifs.get(e), e)
        for s in SERVER_REQUESTS:
            entry = self.srq.get(s)
            if entry is None:
                self.warnings.append(f"server request {s!r} missing from contract")
                continue
            self.models_of[f"srq:{s}"] = {
                role: self.collect_ref_schema(param.get("schema"), f"srq:{s}.{role}")
                for role, param in self.named_params(entry)
            }
            self.models_of[f"srq:{s}"].setdefault("result", self.collect_result(entry, f"srq:{s}"))

    @staticmethod
    def named_params(entry: dict) -> list[tuple[str, dict]]:
        """`(role, param)` of the entry's named params: a call's `params`, an event's `payload`."""
        return [(p["name"], p) for p in entry.get("params", []) if p.get("name") in ("params", "payload")]

    def collect_result(self, entry: dict, where: str) -> str | None:
        result = entry.get("result", {})
        return self.collect_ref_schema(result.get("schema"), f"{where}.result") if result else None

    def collect_method(self, name: str, params_only: bool = False) -> None:
        legacy, canonical = self.methods.get(name), self.canonical.get(name)
        if legacy is None and canonical is None:
            self.warnings.append(f"method {name!r} missing from contract")
            return
        said: dict[str, str] = {}
        # params: the legacy wire's, exact, with the canonical wire's own fields beside them as optional
        legacy_params = self.legacy_schema(self.params_of(legacy))
        canonical_params = self.legacy_schema(self.params_of(canonical))
        if legacy_params and canonical_params:
            lname, lschema = legacy_params
            cname, cschema = canonical_params
            self.emit_data_class(lname, lschema, merged=cschema, exact=True)
            said["params"] = lname
        elif legacy_params or canonical_params:
            mname, mschema = (legacy_params or canonical_params)
            self.emit_data_class(mname, mschema, exact=legacy_params is not None)
            said["params"] = mname
        if params_only:
            self.models_of.setdefault(name, {}).update(said)
            return
        # the answer: read on both wires, one model under the legacy name
        legacy_result, canonical_result = self.legacy_schema(self.result_of(legacy)), self.legacy_schema(self.result_of(canonical))
        if legacy_result and canonical_result and self.reading:
            lname, lschema = legacy_result
            cname, cschema = canonical_result
            self.merge_object(lname, lschema, cschema, name, "result")
            said["result"] = lname
        elif legacy_result or canonical_result:
            rname, rschema = (legacy_result or canonical_result)
            self.emit_data_class(rname, rschema)
            said["result"] = rname
        self.models_of.setdefault(name, {}).update(said)

    @staticmethod
    def params_of(entry: dict | None) -> dict | None:
        """The schema of a call's one `params` argument."""
        for param in (entry or {}).get("params", []) or []:
            if param.get("name") == "params":
                return param.get("schema")
        return None

    @staticmethod
    def result_of(entry: dict | None) -> dict | None:
        return (entry or {}).get("result", {}).get("schema") if entry and entry.get("result") else None

    def union_of_objects(self, schema: dict) -> dict | None:
        """A union of object models (`anyOf` of refs, with no properties of its own) as one object schema: every
        variant's fields, a field required only when every variant requires it. `_variants` names them, for the
        file's `Models:` line; None when the schema is not such a union."""
        variants = schema.get("anyOf") or schema.get("oneOf") or []
        names = [ref_name(variant["$ref"]) for variant in variants if "$ref" in variant]
        resolved = [self.schemas.get(name) for name in names]
        if not variants or len(names) != len(variants) or schema.get("properties"):
            return None
        if not all(isinstance(model, dict) and model.get("type") == "object" and "enum" not in model for model in resolved):
            return None
        properties: dict = {}
        for model in resolved:
            properties.update(model.get("properties") or {})
        required = [field for field in properties if all(field in (model.get("required") or []) for model in resolved)]
        flat = {"type": "object", "properties": properties, "required": required, "_variants": names}
        if "description" in schema:
            flat["description"] = schema["description"]
        return flat

    def legacy_schema(self, schema: dict | None) -> tuple[str, dict] | None:
        """`(model name, schema)` of a `$ref` to an object model, or to a union of them read as one object; else None."""
        if not schema or "$ref" not in schema:
            return None
        name = ref_name(schema["$ref"])
        resolved = self.schemas.get(name)
        if resolved is None or "enum" in resolved:
            return None
        if resolved.get("type") != "object":
            flat = self.union_of_objects(resolved)
            return (name, flat) if flat else None
        return name, resolved

    def collect_notification(self, entry: dict | None, name: str) -> None:
        if entry is None:
            self.warnings.append(f"event {name!r} missing from contract")
            return
        for role, param in self.named_params(entry):
            self.models_of.setdefault(f"event:{name}", {})[role] = self.collect_ref_schema(param.get("schema"), f"event:{name}")

    def collect_ref_schema(self, schema: dict | None, where: str) -> str | None:
        if not schema:
            return None
        if "$ref" in schema:
            name = ref_name(schema["$ref"])
            resolved = self.schemas.get(name)
            if resolved is None:
                self.warnings.append(f"{where}: unresolved $ref {name}")
            elif resolved.get("type") == "object" and "enum" not in resolved:
                self.emit_data_class(name, resolved)
            elif "enum" in resolved:
                self.emit_enum(name, resolved)
            else:
                self.warnings.append(f"{where}: $ref to non-object schema {name} -> skipped")
            return name
        self.warnings.append(f"{where}: inline schema -> skipped")
        return None


ENVELOPES = '''\
package {package}

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Wire envelopes exactly as documented in docs/PROTOCOL.md, section "Framing".
 * Three frame kinds share one socket:
 *
 *  1. client call     -> [RpcRequest] / [RpcResponse]
 *  2. server event    -> [RpcEvent] (method "event", payload keyed by type)
 *  3. server request  -> [SrqRequest] (string id "srq-<12hex>")
 */

/** Client-to-server call: `{{"jsonrpc":"2.0","id":<int>,"method":"...","params":{{}}}}`. */
@Serializable
data class RpcRequest(
    val jsonrpc: String,
    val id: Long,
    val method: String,
    val params: JsonElement? = null,
)

/** JSON-RPC error object; present in [RpcResponse] exactly when result is absent. */
@Serializable
data class RpcError(
    val code: Int,
    val message: String,
    val data: JsonElement? = null,
)

/**
 * Response frame for both directions: numeric ids answer client calls,
 * "srq-…" string ids answer server requests. [id] stays raw [JsonElement];
 * the contract layer owns comparison.
 */
@Serializable
data class RpcResponse(
    val jsonrpc: String,
    val id: JsonElement,
    val result: JsonElement? = null,
    val error: RpcError? = null,
)

/** params of a `method:"event"` frame: type + session routing + replay watermark. */
@Serializable
data class GatewayEventParams(
    val type: String,
    @SerialName("session_id") val sessionId: String? = null,
    val payload: JsonElement? = null,
    val seq: Long? = null,
)

/** Server-to-client event frame (PROTOCOL.md Framing kind 2). */
@Serializable
data class RpcEvent(
    val jsonrpc: String,
    val method: String,
    val params: GatewayEventParams,
)

/** Server-to-client request (Framing kind 3): the agent asking V something. */
@Serializable
data class SrqRequest(
    val jsonrpc: String,
    val id: String,
    val method: String,
    val params: JsonElement,
)
'''


def const_name(name: str) -> str:
    return re.sub(r"[^A-Za-z0-9]", "_", name).upper()


def models_comment(said: dict[str, str], roles: tuple[str, ...]) -> str:
    """`// Params -> Result`, `// Payload` or `// -`: the models a constant's call reads, for the contract check."""
    if not said:
        return ""
    return " // " + " -> ".join(said.get(role, "-") for role in roles)


def render_contract(models_of: dict[str, dict[str, str]]) -> str:
    methods = "\n".join(
        f'    const val {const_name(m)} = "{m}"' + models_comment(models_of.get(m, {}), ("params", "result"))
        for m in METHODS
    )
    events = "\n".join(
        f'    const val {const_name(e)} = "{e}"' + models_comment(models_of.get(f"event:{e}", {}), ("payload",))
        for e in EVENTS
    )
    srq = "\n".join(
        f'    const val {const_name(s)} = "{s}"' + models_comment(models_of.get(f"srq:{s}", {}), ("params", "result"))
        for s in SERVER_REQUESTS
    )
    return f'''\
package {{package}}

/** Wire method names of the Karga v1 subset, from the OpenRPC contract; the comment beside each names its models. */
object GatewayMethods {{
{methods}
}}

/** Event `type` values of the Karga v1 subset, from the OpenRPC contract; the comment beside each names its payload. */
object GatewayEvents {{
{events}
}}

/** Server-to-client request methods V must be able to answer; the comment beside each names its models. */
object ServerRequestMethods {{
{srq}
}}
'''


def imports_for(body: str) -> str:
    imports = []
    if "@SerialName(" in body:
        imports.append("kotlinx.serialization.SerialName")
    if "@Serializable" in body:
        imports.append("kotlinx.serialization.Serializable")
    for sym in ("JsonElement", "JsonObject"):
        if re.search(rf"\b{sym}\b", body):
            imports.append(f"kotlinx.serialization.json.{sym}")
    return ("import " + "\nimport ".join(dict.fromkeys(imports)) + "\n\n") if imports else ""


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("openrpc", type=Path)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--package", default="com.karga.android.contract.generated")
    ap.add_argument("--older", type=Path, action="append", default=[],
                    help="a cut of an older supported Hermes (tools/hermes_contract.py cut); repeatable")
    args = ap.parse_args()

    try:
        raw = args.openrpc.read_bytes()
        doc = json.loads(raw)
    except (OSError, json.JSONDecodeError) as exc:
        sys.exit(f"cannot read OpenRPC contract {args.openrpc}: {exc}")

    source_hash = hashlib.sha256(raw).hexdigest()
    older = []
    for path in args.older:
        try:
            cut = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            sys.exit(f"cannot read the pinned cut {path}: {exc}")
        # the cut of this very document is not an older Hermes
        if cut["hermes"]["openrpc"] != source_hash:
            older.append(cut)
    gen = Generator(doc, args.package, source_hash, older)
    gen.run()

    args.out.mkdir(parents=True, exist_ok=True)
    header = (
        "// GENERATED by android/tools/gen_contract.py — DO NOT EDIT.\n"
        f"// Source: {args.openrpc.name} sha256:{source_hash[:16]}\n"
        "// Regenerate: ./gradlew :app:generateContract  (see android/README.md)\n\n"
    )

    # wipe stale generated .kt files only
    for old in args.out.glob("*.kt"):
        old.unlink()

    written = 0
    for name in sorted(gen.emitted):
        body = gen.emitted[name]
        text = header + f"package {args.package}\n\n" + imports_for(body) + body
        (args.out / f"{name}.kt").write_text(text)
        written += 1

    (args.out / "Envelopes.kt").write_text(header + ENVELOPES.format(package=args.package))
    (args.out / "Contract.kt").write_text(header + render_contract(gen.models_of).replace("{package}", args.package))
    written += 2

    print(f"generated {written} files in {args.out} from {args.openrpc.name} ({source_hash[:8]})")
    if gen.warnings:
        print(f"{len(gen.warnings)} schema fallbacks:", file=sys.stderr)
        for w in gen.warnings:
            print(f"  - {w}", file=sys.stderr)


if __name__ == "__main__":
    main()
