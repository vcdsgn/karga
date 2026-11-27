#!/usr/bin/env python3
"""Generate kotlinx.serialization models from Hermes's gateway OpenRPC contract.

Reads the machine-generated gateway-contract.openrpc.json (source of truth,
owned by Hermes) and emits Kotlin data classes for the Karga v1 method
subset, the v1 event set, and the server->client requests V must answer —
plus the wire envelope types documented in docs/PROTOCOL.md section Framing.

Design rules:
  - deterministic output: types sorted by name, properties sorted by key,
    no timestamps -> diff-friendly regeneration
  - source identified by sha256 in every file header
  - unknown/union schemas degrade to JsonElement (never fail to compile);
    every fallback is logged to stderr so drift is visible

Usage:
  gen_contract.py <gateway-contract.openrpc.json> --out <dir> [--package pkg]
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
    "session.title",
    "session.status",
    "prompt.submit",
    "slash.exec",
    "commands.catalog",
    "complete.slash",
    "approval.respond",
    "request.answer",
    "image.attach_bytes",
    "file.attach",
    "config.get",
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


class Generator:
    def __init__(self, doc: dict, package: str, source_hash: str):
        self.schemas = doc["components"]["schemas"]
        self.methods = {m["name"]: m for m in doc.get("methods", [])}
        self.notifs = {n["name"]: n for n in doc.get("x-notifications", [])}
        self.srq = {s["name"]: s for s in doc.get("x-server-requests", [])}
        self.package = package
        self.source_hash = source_hash
        self.emitted: dict[str, str] = {}  # type name -> file body
        self.warnings: list[str] = []

    # ── schema traversal ────────────────────────────────────────────────

    def kotlin_type(self, schema: dict, owner: str, prop: str) -> str:
        """Map a JSON schema to a Kotlin type name (nullable where the wire may omit/null it)."""
        if "$ref" in schema:
            name = ref_name(schema["$ref"])
            resolved = self.schemas.get(name)
            if resolved is None:
                self.warnings.append(f"{owner}.{prop}: unresolved $ref {name} -> JsonElement")
                return "JsonElement?"
            if resolved.get("type") == "object" and "enum" not in resolved:
                self.emit_data_class(name, resolved)
                return name
            if "enum" in resolved:
                if self.emit_enum(name, resolved):
                    return name
                self.warnings.append(f"{name}: non-string enum -> JsonElement")
                return "JsonElement?"
            # $ref to a primitive/array schema: inline its mapping
            return self.kotlin_type(resolved, owner, prop)

        if "enum" in schema:  # anonymous enum: rare; degrade
            self.warnings.append(f"{owner}.{prop}: anonymous enum -> JsonElement")
            return "JsonElement?"

        if "anyOf" in schema:
            variants = schema["anyOf"]
            non_null = [v for v in variants if v.get("type") != "null"]
            nullable = len(non_null) < len(variants)
            if len(non_null) == 1:
                base = self.kotlin_type(non_null[0], owner, prop)
                if not nullable:
                    return base
                return base if base.endswith("?") else base + "?"
            self.warnings.append(f"{owner}.{prop}: non-trivial anyOf -> JsonElement")
            return "JsonElement?"

        if "oneOf" in schema or "allOf" in schema:
            self.warnings.append(f"{owner}.{prop}: oneOf/allOf union -> JsonElement")
            return "JsonElement?"

        stype = schema.get("type")
        if stype == "array":
            item = self.kotlin_type(schema.get("items", {}), owner, prop)
            if item.endswith("?"):
                return f"List<{item.rstrip('?')}>?"
            return f"List<{item}>"
        if stype == "object":
            additional = schema.get("additionalProperties")
            if isinstance(additional, dict):
                vt = self.kotlin_type(additional, owner, prop)
                base = vt.rstrip("?")
                return f"Map<String, {base}>?" if vt.endswith("?") else f"Map<String, {base}>"
            if is_json_bool_true(additional):
                return "JsonObject"  # open object kept raw
            if "properties" in schema:  # inline anonymous object
                nested = f"{owner}{pascal(prop)}"
                self.emit_data_class(nested, schema)
                return nested
            return "JsonObject"
        if stype in PRIMITIVES:
            return PRIMITIVES[stype]
        # untyped (Pydantic `Any`) — e.g. prompt.submit `text`: str | structured
        return "JsonElement?"

    # ── emitters ────────────────────────────────────────────────────────

    def default_for(self, schema: dict, ktype: str, required: bool) -> str:
        """` = <default>` clause or empty string."""
        base = ktype.rstrip("?")
        if "default" in schema:
            d = schema["default"]
            if d is None:
                return " = null"
            if isinstance(d, bool) and base == "Boolean":
                return f" = {str(d).lower()}"
            if isinstance(d, int) and not isinstance(d, bool) and base == "Long":
                return f" = {d}L"
            if isinstance(d, (int, float)) and base == "Double":
                return f" = {float(d)}"
            if isinstance(d, str) and base == "String":
                escaped = d.replace("\\", "\\\\").replace('"', '\\"').replace("$", "\\$")
                return f' = "{escaped}"'
            return " = null"
        if not required and ktype.endswith("?"):
            return " = null"
        return ""

    def emit_data_class(self, name: str, schema: dict) -> None:
        if name in self.emitted:
            return
        props = schema.get("properties", {})
        required = set(schema.get("required", []))
        fields = []
        for key in sorted(props):
            ktype = self.kotlin_type(props[key], name, key)
            is_required = key in required
            default = self.default_for(props[key], ktype, is_required)
            if not is_required and not default and not ktype.endswith("?"):
                # drift armor: an omitted key would fail kotlinx decode without a default
                ktype += "?"
                default = " = null"
            kname = safe_prop(key)
            serial = f'    @SerialName("{key}")\n' if kname != key else ""
            fields.append(f"{serial}    val {kname}: {ktype}{default},")
        body = kdoc(schema.get("description"))
        body += "@Serializable\n"
        if is_json_bool_true(schema.get("additionalProperties")):
            body += "// open object: unknown keys tolerated by GatewayJson\n"
        if not fields:
            # empty params object (e.g. PingParams): data classes need >=1 field
            body += f"class {name}\n"
        else:
            body += f"data class {name}(\n" + "\n".join(fields) + "\n)\n"
        self.emitted[name] = body

    def emit_enum(self, name: str, schema: dict) -> bool:
        """Returns True when a Kotlin enum was emitted."""
        if name in self.emitted:
            return True
        values = schema["enum"]
        if not all(isinstance(v, str) for v in values):
            return False
        seen: set[str] = set()
        lines = []
        for v in values:
            n = safe_enum_value(v)
            while n in seen:
                n += "_"
            seen.add(n)
            entry = f'@SerialName("{v}") {n}' if n != v else n
            lines.append(f"    {entry},")
        body = kdoc(schema.get("description")) + "@Serializable\n"
        body += f"enum class {name} {{\n" + "\n".join(lines) + "\n}\n"
        self.emitted[name] = body
        return True

    # ── subset collection ───────────────────────────────────────────────

    def run(self) -> None:
        for m in METHODS:
            self.collect_method(self.methods.get(m), m, kind="method")
        for e in EVENTS:
            self.collect_notification(self.notifs.get(e), e)
        for s in SERVER_REQUESTS:
            entry = self.srq.get(s)
            if entry is None:
                self.warnings.append(f"server request {s!r} missing from contract")
                continue
            for p in entry.get("params", []):
                self.collect_ref_schema(p.get("schema"), f"srq:{s}.params")
            result = entry.get("result", {})
            if result:
                self.collect_ref_schema(result.get("schema"), f"srq:{s}.result")

    def collect_method(self, entry: dict | None, name: str, kind: str) -> None:
        if entry is None:
            self.warnings.append(f"{kind} {name!r} missing from contract")
            return
        params = entry.get("params", [])
        if not params:
            return
        if len(params) == 1 and params[0].get("name") == "params":
            self.collect_ref_schema(params[0].get("schema"), f"method:{name}.params")
        else:
            self.warnings.append(f"method {name}: multi-param signature -> skipped")
        result = entry.get("result", {})
        if result:
            self.collect_ref_schema(result.get("schema"), f"method:{name}.result")

    def collect_notification(self, entry: dict | None, name: str) -> None:
        if entry is None:
            self.warnings.append(f"event {name!r} missing from contract")
            return
        for p in entry.get("params", []):
            self.collect_ref_schema(p.get("schema"), f"event:{name}")

    def collect_ref_schema(self, schema: dict | None, where: str) -> None:
        if not schema:
            return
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
        else:
            self.warnings.append(f"{where}: inline schema -> skipped")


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


def render_contract() -> str:
    methods = "\n".join(f'    const val {const_name(m)} = "{m}"' for m in METHODS)
    events = "\n".join(f'    const val {const_name(e)} = "{e}"' for e in EVENTS)
    srq = "\n".join(f'    const val {const_name(s)} = "{s}"' for s in SERVER_REQUESTS)
    return f'''\
package {{package}}

/** Wire method names of the Karga v1 subset, from the OpenRPC contract. */
object GatewayMethods {{
{methods}
}}

/** Event `type` values of the Karga v1 subset, from the OpenRPC contract. */
object GatewayEvents {{
{events}
}}

/** Server-to-client request methods V must be able to answer. */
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
    args = ap.parse_args()

    try:
        raw = args.openrpc.read_bytes()
        doc = json.loads(raw)
    except (OSError, json.JSONDecodeError) as exc:
        sys.exit(f"cannot read OpenRPC contract {args.openrpc}: {exc}")

    source_hash = hashlib.sha256(raw).hexdigest()
    gen = Generator(doc, args.package, source_hash)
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
    (args.out / "Contract.kt").write_text(header + render_contract().replace("{package}", args.package))
    written += 2

    print(f"generated {written} files in {args.out} from {args.openrpc.name} ({source_hash[:8]})")
    if gen.warnings:
        print(f"{len(gen.warnings)} schema fallbacks:", file=sys.stderr)
        for w in gen.warnings:
            print(f"  - {w}", file=sys.stderr)


if __name__ == "__main__":
    main()
