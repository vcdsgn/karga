"""Karga's opt-in local Hermes adapter. Never starts a gateway or writes SQLite.

The Rust route launches this with argv `[home]` or `[home, intent-json]`:
  home                          -> list Karga chats with their pin state (read-only)
  {"op":"pin", id, request_id, revision, pinned} -> owner-fenced `session.mutate` sidebar write
  {"op":"export", id}           -> Hermes renders the redacted Markdown transcript (K34); the phone writes it
  {"op":"schedule", text}       -> Hermes's own `parse_schedule` verdict (K35); pure, writes nothing
  {"op":"branch", id, request_id} -> K37 authority Branch: resume live, fence on revision+generation, mutate
"""
import asyncio
import json
import sys
from pathlib import Path
from urllib.parse import urlsplit

from cron.jobs import parse_schedule
from hermes_cli.gateway_client import GatewayRPCError, connect_gateway
from hermes_cli.gateway_runtime import discover_gateway_endpoint
from hermes_state import SessionDB
from hermes_state_local_migration import client_label

# K37: the legacy whole-session branch (`session.branch_stored`) is retired; this is the authority path.
BRANCH_OPERATION = "branch"
EXPORT_FORMAT = "md"


LOCAL_PLATFORM = "local"


def is_external_chat(row):
    """A messaging platform's chat (Telegram, WhatsApp, ...): other people's messages, never ours.

    Hermes's own test (gateway/session_local_recovery.py): a row is local when `origin.platform`
    is "local". Keying on the mere PRESENCE of a route is wrong — the authority gives an adopted
    local chat a route too (`agent:main:local:dm:…`, platform "local").
    """
    origin = row.get("origin_json")
    if not origin:
        return False
    try:
        return json.loads(origin).get("platform") != LOCAL_PLATFORM
    except (TypeError, ValueError):
        return True  # an origin we cannot read is not one we will act on


def karga_may_act_on(row):
    """A row this route may act on for Export (the strict rule): Karga's own label, or a client-app row
    Hermes adopts as gui. Pin no longer uses this (K39); see `karga_may_branch`.

    Mirrors the legacy-resume adoption rule rather than inventing one; a routed row is never ours.
    """
    if row.get("source") == "karga":
        return True
    return bool(client_label(row.get("source"))) and not any(row.get(k) for k in ("session_key", "chat_id", "origin_json"))


def karga_may_branch(row):
    """K38 / K39 (V's decisions): ANY local chat is branchable or pinnable, not only Karga's own.

    Why: once the authority resumes a Karga chat it adopts it (karga -> desktop -> gui) and gives it a
    local-DM route, leaving nothing that says it came from Karga; a strict rule would therefore reject
    Karga's own chats after their first open. Branch only ever creates a copy, so it is the one op where
    accepting any local row is the logical trade. An EXTERNAL chat stays excluded: that is a
    messaging platform's chat with other people's messages, and Hermes itself refuses to resume those.
    """
    return bool(row) and not is_external_chat(row)


async def owner_for(home):
    """The live gateway owner for *home*, or None. Never starts one; refuses any other home."""
    discovery = discover_gateway_endpoint(home, timeout=1.5)
    ep = discovery.endpoint
    if (discovery.state != "ready" or ep is None
            or Path(ep.profile_id).resolve() != home
            or (ep.control_home and Path(ep.control_home).resolve() != home)
            or urlsplit(ep.api_origin).hostname not in {"127.0.0.1", "::1"}):
        return None
    return ep


async def main():
    home = Path(sys.argv[1]).resolve(strict=True)
    try:
        intent = json.loads(sys.argv[2]) if len(sys.argv) > 2 else {}
    except (TypeError, ValueError):
        return {"status": "rejected"}
    if not isinstance(intent, dict):
        return {"status": "rejected"}
    op = intent.get("op")
    # No argv[2] at all is the list call; an explicit intent must name a known op.
    if len(sys.argv) > 2 and op not in ("pin", "export", "schedule", "branch"):
        return {"status": "rejected"}
    listing = len(sys.argv) == 2

    # The schedule parse needs no owner: it is a pure function of the installed Hermes checkout.
    # It runs before the owner check on purpose, so an unparsable schedule is told apart from
    # "no live owner" — the review screen disables Save for the former and reports the latter.
    if op == "schedule":
        text = intent.get("text")
        if not isinstance(text, str) or not text.strip() or len(text) > 200:
            return {"status": "rejected"}
        try:
            parsed = parse_schedule(text)
        except Exception as exc:  # the parser raises on anything it cannot read; that IS the verdict
            return {"status": "ok", "parsed": False, "reason": str(exc)[:200]}
        return {"status": "ok", "parsed": True, "kind": parsed.get("kind"),
                "schedule": {k: parsed[k] for k in ("minutes", "expr", "run_at") if parsed.get(k) is not None}}

    owner = await owner_for(home)
    if owner is None:
        return {"status": "unavailable"}

    if listing:
        db = SessionDB(db_path=home / "state.db", read_only=True)
        try:
            # K38 (V's decision): the phone sees every LOCAL chat, not only rows still labelled
            # "karga". Why this is forced: the authority Branch resumes the parent live, which adopts
            # it (karga -> desktop -> gui, with a local-DM route), and the child is born `gui` — a
            # strict label filter made both vanish from Karga's own list right after a successful
            # branch (found on the device). Listing what the phone may already branch is consistent;
            # an EXTERNAL chat (a messaging platform's) stays out, as for every op.
            rows = db.list_sessions_rich(sources=["karga", "desktop", "gui"], limit=50, compact_rows=True,
                                         include_pinned=True, order_by_last_active=True)
            return {"status": "ok", "sessions": [
                {"id": row["id"], "title": row.get("title") or row.get("preview") or "",
                 "started_at": row["started_at"], "pinned": bool(row["pinned"]),
                 "revision": row["runtime_revision"]} for row in rows if karga_may_branch(row)
            ]}
        finally:
            db.close()

    # Which rows this route may touch, by op. Branch and Pin accept any local chat (K38, K39): both are
    # cheap, reversible and act on what the user is looking at, so refusing a chat Hermes has adopted
    # would only block Karga's own chats after their first open. Export keeps the strict rule: it hands
    # out a transcript, so it stays limited to chats Karga created. An external chat is never ours.
    may_act = karga_may_act_on if op == "export" else karga_may_branch
    db = SessionDB(db_path=home / "state.db", read_only=True)
    try:
        row = db.get_session(intent["id"])
        if not may_act(row):
            return {"status": "rejected"}
    finally:
        db.close()

    try:
        async with connect_gateway(endpoint=owner) as client:
            if op == "branch":
                # K37: a stored-only parent is `session_read_only` by design, so it is made live first.
                # The resume reply carries BOTH fence values; if either is missing we refuse, never guess.
                live = await client.rpc("session.resume", session_id=intent["id"], defer_history=True, omit_messages=True)
                revision, generation = live.get("revision"), live.get("execution_generation")
                if type(revision) is not int or type(generation) is not int:
                    return {"status": "rejected", "reason": "fence_unavailable"}
                # A retry must be EXACT to replay Hermes's receipt (an exact retry returns the same
                # child; any other fence is `admission_conflict`). The bridge keeps the fence it saw
                # for this request_id and hands it back, so a resend repeats the identical write
                # instead of re-reading a fence the first attempt has already advanced.
                retained = intent.get("fence")
                if isinstance(retained, dict):
                    if type(retained.get("revision")) is not int or type(retained.get("generation")) is not int:
                        return {"status": "rejected", "reason": "fence_unavailable"}
                    revision, generation = retained["revision"], retained["generation"]
                receipt = await client.rpc("session.mutate", session_id=intent["id"], request_id=intent["request_id"],
                                           expected_revision=revision, operation=BRANCH_OPERATION,
                                           payload={}, expected_generation=generation)
                child = receipt.get("branched_session_id") or receipt.get("session_id")
                if (receipt.get("operation") != BRANCH_OPERATION or not isinstance(child, str)
                        or not child or child == intent["id"]):
                    return {"status": "unconfirmed"}
                # the fence this write used, for the bridge to retain with the request_id
                return {"status": "ok", "child_id": child, "fence": {"revision": revision, "generation": generation}}
            if op == "export":
                # K34: redaction is mandatory and server-side; the phone never assembles the transcript.
                rendered = await client.rpc("session.export", session_id=intent["id"],
                                             format=EXPORT_FORMAT, redact=True)
                content, filename = rendered.get("content"), rendered.get("filename")
                if (rendered.get("format") != EXPORT_FORMAT or not isinstance(content, str)
                        or not isinstance(filename, str) or not filename):
                    return {"status": "unconfirmed"}
                return {"status": "ok", "filename": filename, "content": content}
            receipt = await client.rpc("session.mutate", session_id=intent["id"],
                request_id=intent["request_id"], expected_revision=intent["revision"],
                operation="sidebar", payload={"pinned": intent["pinned"]})
    except GatewayRPCError:
        return {"status": "rejected"}

    revision = receipt.get("revision")
    if (receipt.get("session_id") != intent["id"] or receipt.get("operation") != "sidebar"
            or type(revision) is not int or revision <= intent["revision"]):
        return {"status": "unconfirmed"}
    return {"status": "ok", "revision": revision}


try:
    result = asyncio.run(main())
except Exception:
    # A list that fails is "unavailable"; an intent that fails is never reported as a success.
    result = {"status": "unavailable" if len(sys.argv) == 2 else "unconfirmed"}
print(json.dumps(result), flush=True)
