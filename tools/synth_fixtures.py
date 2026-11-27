#!/usr/bin/env python3
"""Rewrite the test fixtures that began as recordings, so the repository holds no personal data.

Two kinds of work, both deterministic and idempotent (running this again changes nothing):

1. Authored content. The app-session transcript and the diff and tool-result samples carry made-up text in
   the places and shapes of the captures they replace: row layout, roles, tool names, result envelopes.
2. Rules, on every fixture in scope:
   - another user's home directory becomes /home/user;
   - a tailnet address becomes 100.64.0.n;
   - session keys, tool-call ids and 32-hex uids become synthetic values of the same shape;
   - the private project's skill names become karga names.
   Synthetic values are numbered by first appearance, so an already-rewritten file maps to itself.

Out of scope on purpose: testdata/contracts (wire fixtures, each made by its own make_fixtures.py; the legacy
X-Vexline-Device header there is a wire fact, not data), the contract samples under
app/src/test/resources/contract, busy_ack_locale.yaml, and fcm_test_key.pem (a throwaway key, see
karga-core/src/fcm.rs).

    python3 tools/synth_fixtures.py           rewrite in place
    python3 tools/synth_fixtures.py --check   exit 1 if anything would change or personal data remains
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
RES = REPO / "karga-client-android/app/src/test/resources"

TRANSCRIPT = REPO / "karga-core/tests/fixtures/st7-app-session-transcript.json"
DIFF_LIVE = RES / "d15/D15-patch-live-frames.json"
DIFF_STORED = RES / "d15/D15-patch-stored-rows.json"
MODEL_OPTIONS = RES / "karga/model-options-v1.json"
MODEL_OPTIONS_N3 = RES / "modelpicker/N3-model-options-live-2026-10-03.json"
COMPRESS_A = REPO / "testdata/fixtures/N13-resume-live-shape-2026-10-08.json"
COMPRESS_B = REPO / "testdata/fixtures/2026-10-09-09d40f-reopen.json"
GATEWAY_FRAMES = REPO / "karga-core/tests/fixtures/N12.4-real-gateway-frames-2026-10-08.json"

AUTHORED = [TRANSCRIPT, DIFF_LIVE, DIFF_STORED] + sorted((RES / "toolmeta").glob("*.json"))
RULED_ONLY = [MODEL_OPTIONS, MODEL_OPTIONS_N3, COMPRESS_A, COMPRESS_B, GATEWAY_FRAMES]

# ── the made-up session ────────────────────────────────────────────────────────

SESSION = "20260101_000001_000001"  # the shape of a Hermes session key; the rules map real ones here too
APK = "karga-demo-release-0a1b2c3d.apk"
APK_PATH = "/home/user/.hermes/cache/documents/" + APK
PROJECT = "~/projects/karga-demo"


def need(condition: bool, message: str) -> None:
    if not condition:
        raise SystemExit("tools/synth_fixtures.py: " + message)


# ── rules ──────────────────────────────────────────────────────────────────────


class Series:
    """Synthetic values numbered by first appearance: one input, one output, stable across runs."""

    def __init__(self, shape) -> None:
        self.shape, self.seen, self.n = shape, {}, 0

    def __call__(self, match: re.Match) -> str:
        value = match.group(0)
        if value not in self.seen:
            self.n += 1
            self.seen[value] = self.shape(self.n)
        return self.seen[value]


RULES = [
    ("session key", re.compile(r"\b2026\d{4}_[0-9]{6}_[0-9a-f]{6}\b"), Series(lambda n: f"20260101_{n:06d}_{n:06x}")),
    ("uid", re.compile(r"\b[0-9a-f]{32}\b"), Series(lambda n: f"{n:032x}")),
    ("tool-call id", re.compile(r"toolu_[A-Za-z0-9]{24}"), Series(lambda n: f"toolu_synthetic{n:015d}")),
    (
        "tailnet address",
        re.compile(r"\b100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d{1,3}\.\d{1,3}\b"),
        Series(lambda n: f"100.64.0.{n}"),
    ),
]
HOME = re.compile(r"/home/(?!user(?![A-Za-z0-9_.-]))[A-Za-z0-9_.-]+")
NAMES = {
    "vexline-orchestration": "karga-orchestration",
    "vexline-development": "karga-development",
    "vexline-client": "karga-client",
    "vexline": "karga",
    "hindsight-ops": "retro-ops",
}
NAME = re.compile(r"(?i)\b(?:vexline(?:-orchestration|-development|-client)?|hindsight-ops)\b")


def rename(match: re.Match) -> str:
    word = match.group(0)
    return NAMES[word.lower()].capitalize() if word[0].isupper() else NAMES[word.lower()]


def apply_rules(text: str) -> str:
    for _, pattern, series in RULES:
        text = pattern.sub(series, text)
    return NAME.sub(rename, HOME.sub("/home/user", text))


# What still looks personal. Values this script writes (100.64.0.n, 20260101_ keys) are allowed.
LEFTOVERS = [
    ("home directory", re.compile(r"/home/(?!user(?![A-Za-z0-9_.-]))[A-Za-z0-9_.-]+"), ()),
    (
        "tailnet address",
        re.compile(r"\b100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d{1,3}\.\d{1,3}\b"),
        ("100.64.0.",),
    ),
    ("session key", re.compile(r"\b2026\d{4}_[0-9]{6}_[0-9a-f]{6}\b"), ("20260101_",)),
    ("private name", re.compile(r"(?i)\bvexline\w*\b|\bhindsight-ops\b"), ()),
    ("e-mail address", re.compile(r"[\w.+-]+@[\w-]+\.(?:com|net|org|io|dev|edu|gov)\b"), ()),
]


def leftovers(text: str) -> list[str]:
    found = []
    for label, pattern, allowed in LEFTOVERS:
        for match in pattern.finditer(text):
            value = match.group(0)
            if any(value.startswith(prefix) for prefix in allowed):
                continue
            found.append(f"{label}: {value}")
            break
    return found


# ── JSON in the file's own formatting ─────────────────────────────────────────


def dump_like(obj, original: str) -> str:
    indented = re.search(r'\n( +)"', original)
    indent = len(indented.group(1)) if indented else None
    escaped = re.search(r"\\u[0-9a-fA-F]{4}", original) is not None
    raw_non_ascii = any(ord(c) > 127 for c in original)
    text = json.dumps(obj, indent=indent, ensure_ascii=escaped and not raw_non_ascii, separators=None if indent is not None else (",", ":"))
    return text + ("\n" if original.endswith("\n") else "")


def edit(path: Path, original: str, change) -> str:
    """Load, change, and write back in the file's own formatting; refuses to reformat a file."""
    try:
        obj = json.loads(original)
    except json.JSONDecodeError as error:
        raise SystemExit(f"tools/synth_fixtures.py: {path} is not JSON: {error}") from None
    need(dump_like(obj, original) == original, f"{path} is not in the formatting this script writes; fix it by hand")
    change(obj)
    return apply_rules(dump_like(obj, original))


# ── the app-session transcript ─────────────────────────────────────────────────

ABOUT = (
    "Synthetic app-session transcript with the shape of a real dashboard page (GET /api/sessions/{id}/messages, "
    "30 rows): tool rows with JSON content, reasoning-only assistant rows with empty content, plain assistant rows, "
    "one user row with api_content, three write_file rows with review diffs, and the delivery row whose standalone "
    "MEDIA: line names an APK. Every value is made up by tools/synth_fixtures.py; nothing here was captured."
)

DELIVERY = (  # the assistant row that carries the MEDIA: line
    "A new build is ready to install. It carries the composer changes you asked for and the fix for recordings "
    "that went missing.\n\nMEDIA:" + APK_PATH + "\n\n**Checks:**\n- the file is in the documents cache and its size "
    "matches the build output;\n- the card should appear here and after a reopen;\n- the install is not confirmed "
    "yet: no phone is on adb right now.\n\nIf the card does not show, tell me and I will trace the line from the "
    "reply to the card."
)
USER_ASK = (
    "Okay, this one is good overall. Two problems to fix next.\n\n"
    "1. When a second take starts, the whole field animates again, sentence by sentence. The first sentence is "
    "already confirmed; it should not move. And the word-by-word animation reads as fake: show text the moment it "
    "arrives.\n\n"
    "2. The build came through a chat outside this app again. I want the file inside this app: a card I can tap "
    "to install.\n\n"
    "Plan both, write a brief for each lane, dispatch them, and update the release notes. Then check the build "
    "card: why it did not show, hop by hop, and fix it red-first."
)
BRIEFS = [
    (
        "/home/user/projects/karga-demo/docs/briefs/dictation-instant.md",
        "# Dictation: text is instant, confirmed text never animates again\n"
        "\n"
        "**Scope:** the composer's live text only. Read `docs/notes/composer-motion.md` first.\n"
        "**You own:** the live-text composable and its tests.\n"
        "**Commit:** `dictation: text is instant`.\n"
        "\n"
        "## What to change\n"
        "\n"
        "1. Show exactly the text that has arrived, the moment it arrives: no per-word clock, no fade.\n"
        "2. The confirmed part of a draft keeps its glyphs in place across a second take.\n"
        "3. Tests: a partial is visible on the frame it arrives; the draft is byte-identical across a take.\n"
        "\n"
        "Report: SHA, test counts, what you removed.",
    ),
    (
        "/home/user/projects/karga-demo/docs/briefs/file-delivery.md",
        "# File delivery: a MEDIA line shows as a card in the app\n"
        "\n"
        "**Scope:** the media path from transcript to card. Read `docs/notes/media.md` first.\n"
        "**You own:** the card and its claim path, with tests.\n"
        "**Commit:** `media: the card follows the MEDIA line`.\n"
        "\n"
        "## Probes\n"
        "\n"
        "1. The reply carries a `MEDIA:` line naming a file under `~/.hermes/cache/documents/`.\n"
        "2. The sidecar's `/health` counts challenges, claims and streams.\n"
        "3. The card shows live and after a reopen.\n"
        "\n"
        "## Method\n"
        "\n"
        "Fix it red-first: a JVM test replays the transcript fixture, and the sidecar route is checked against a "
        "mock.\n"
        "Report: SHAs, test counts, the hop that broke.",
    ),
    (
        "/home/user/projects/karga-demo/docs/briefs/partial-cadence.md",
        "# Measure: can partials come faster?\n"
        "\n"
        "**Scope:** measurements only. Read `docs/notes/stt-long-takes.md` first.\n"
        "**You own:** `docs/notes/partial-cadence.md` only.\n"
        "**Commit:** `stt: partial cadence measurements`.\n"
        "\n"
        "## Measure\n"
        "\n"
        "Use the battery fixtures from `bench/stt`, paced at 20 ms per 640-byte frame, with segments on. Test "
        "cadences of 2.0 s, 1.5 s, 1.0 s and 0.7 s. For each, report partial lag p50/p95 and CPU-seconds per "
        "audio-second.\n"
        "\n"
        "Recommend one cadence with the trade-off in one line. Report: SHA and the table.",
    ),
]
CLOSING = (
    "Understood, and both points stand.\n\n"
    "**1. The word-by-word animation is going away.** The server sends new words about every two seconds; the "
    "app then dripped each batch out on its own clock, which is the fake feel. The composer now shows text the "
    "moment it arrives, and the confirmed part of a draft no longer moves when a second take starts. A brief is "
    "with the composer lane.\n\n"
    "**2. The build should come as a card.** I checked the reply: it does carry the line that names the build, "
    "the file is where it says, and the sidecar counters show the phone never asked for it. So the gap is between "
    "the reply and the card. A second brief traces that hop by hop and fixes it red-first.\n\n"
    "Both lanes are dispatched; I'll report their SHAs and test counts when they settle."
)
PROBE = (  # the agent's read-only look at the store, as text for the fixture; {session} is filled in below
    "import sqlite3\n"
    "con=sqlite3.connect(\"file:/home/user/.hermes/state.db?mode=ro\", uri=True)\n"
    "rows=con.execute(\"select id,timestamp,content from messages where session_id=? and content like '%MEDIA:%' "
    "order by id\", ('{session}',)).fetchall()\n"
    "print(len(rows), 'media rows')\n"
    "for i,t,c in rows: print(i, t, c[:120])"
)


def review_diff(path: str, text: str) -> str:
    """The inline diff of a newly written file, in the dashboard's colours (as captured)."""
    green, grey = "\x1b[38;2;255;255;255;48;2;24;104;41m", "\x1b[38;2;84;94;107m"
    lines = text.split("\n")
    head = f"  ┊ review diff\n\x1b[38;2;126;184;246ma/projects/{path} → b/projects/{path}\x1b[0m\n"
    body = grey + f"@@ -0,0 +1,{len(lines)} @@\x1b[0m\n"
    body += "".join(green + "+" + line + "\x1b[0m\n" for line in lines)
    return head + body.rstrip("\n")


def tool_output(output: str, **rest) -> str:
    envelope = {"output": output, "exit_code": 0, "error": None}
    envelope.update(rest)
    return json.dumps(envelope, ensure_ascii=False)


def author_transcript(doc) -> None:
    rows = doc["messages"]
    tool = {0: "terminal", 2: "terminal", 4: "terminal", 6: "terminal", 8: "terminal", 12: "terminal", 13: "execute_code",
            14: "terminal", 16: "terminal", 18: "write_file", 19: "write_file", 20: "write_file", 22: "terminal",
            24: "terminal", 25: "terminal", 26: "terminal", 28: "skill_manage"}
    calls = {1: ["terminal"], 3: ["terminal"], 5: ["terminal"], 7: ["terminal"], 11: ["terminal", "execute_code", "terminal"],
             15: ["terminal"], 17: ["write_file"] * 3, 21: ["terminal"], 23: ["terminal"] * 3, 27: ["skill_manage"]}
    for i, name in tool.items():
        need(rows[i]["role"] == "tool" and rows[i]["tool_name"] == name, f"transcript row {i} is not a {name} row")
    for i, names in calls.items():
        got = [call["function"]["name"] for call in rows[i]["tool_calls"]]
        need(got == names, f"transcript row {i} calls {got}, not {names}")
    need([rows[i]["role"] for i in (9, 10, 29)] == ["assistant", "user", "assistant"], "transcript rows 9, 10, 29 moved")

    def args(i: int, call: int, value: dict) -> None:
        rows[i]["tool_calls"][call]["function"]["arguments"] = json.dumps(value, ensure_ascii=False)

    def result(i: int, text: str, **extra) -> None:
        rows[i]["content"] = tool_output(text, **extra)

    doc["_about"], doc["session_id"] = ABOUT, SESSION
    for row in rows:
        row["session_id"] = SESSION

    result(0, "/v1/commands/menu\n/v1/locale/busy-ack\n/v1/locale/stop-notice\n/v1/media\n/v1/media/claim\n"
               "/v1/push/register\n/v1/push/unregister\n/v1/stt\n/v1/stt/config\n"
               "^ app routes not in the running sidecar (expect only /v1/stt)\n"
               "* daemon not running; starting now at tcp:5037\n* daemon started successfully")
    args(1, 0, {"command": "cd " + PROJECT + " && diff <(git grep -ohE '/v1/[A-Za-z0-9_/{}.-]+' 0bca020 -- app/src/main | sed "
                           "'s/^[^:]*://' | sort -u) <(git grep -ohE '/v1/[A-Za-z0-9_/{}.-]+' 0a1b2c3 -- app/src/main "
                           "| sed 's/^[^:]*://' | sort -u)"})
    result(2, "no new routes since the last shipped build (0bca020)", exit_code=-15,
           exit_code_meaning="Command terminated by signal 15: SIGTERM (terminated — kill/timeout or shutdown requested it to stop)")
    args(3, 0, {"command": f"cd {PROJECT} && rg -n -i 'in-app (apk )?install|card install|apk card|media_claims' "
                           "docs/RELEASES.md | tail -5 | cut -c1-260"})
    result(4, "159:| — | R6 in-app file delivery (audit, then the fix). Ask: can a build travel through the app itself?\n"
              "160:| — | D14: nothing collapses by itself; check the card for a delivered build.")
    rows[5]["content"] = "Your phone isn't reachable for a direct install, so I'm sending the build as a card in this chat."
    args(5, 0, {"command": f"N={APK}; mkdir -p ~/.hermes/cache/documents && cp ~/builds/$N ~/.hermes/cache/documents/$N "
                           "&& rm -f ~/.hermes/cache/documents/karga-demo-release-*.apk.old 2>/dev/null; "
                           "ls -la ~/.hermes/cache/documents/"})
    result(6, f"-rw-rw-r-- 1 user user 4201297 Jan  5 09:41 {APK}\nTrue 39027 {APK} 4201297")
    args(7, 0, {"command": f"cd {PROJECT} && git worktree prune && ls ~/builds; python3 - <<'EOF'\n"
                           "p='docs/RELEASES.md'\n"
                           "s=open(p).read().rstrip('\\n')\n"
                           "s+=\"\\n| — | build 0a1b2c3d: delivered as a card |\\n\"\n"
                           "open(p,'w').write(s+\"\\n\")\n"
                           "EOF\n"
                           "git add docs/RELEASES.md && git commit -qm 'docs: note the delivered build'"})
    result(8, "karga-demo-release-0a1b2c3d.apk\nkarga-demo-release-11223344.apk\nkarga-demo-release-55667788.apk\nok")
    rows[9]["content"] = DELIVERY
    rows[10]["api_content"] = USER_ASK
    rows[11]["content"] = ("Taking both points together: the second take re-animating the whole field, the word-by-word "
                           "animation, and the build arriving outside the app. A few quick probes first, so the briefs "
                           "target the real cause.")
    args(11, 0, {"command": f"cd {PROJECT}/app/src/main/java/com/karga/android && rg -n -i "
                            "'typewriter|reveal|charsPerFrame|wordDelay|animateText|visibleChars' --type kotlin . | head -12"})
    args(11, 1, {"code": PROBE.replace("{session}", SESSION)})
    args(11, 2, {"command": "journalctl --user -u karga-core --since 20:40 --no-pager | rg -i 'media|claim|challenge' | "
                            "cut -c1-200 | tail -15; curl -s http://100.64.0.1:8904/health | python3 -c \"import json,sys; "
                            "d=json.load(sys.stdin); print({k:v for k,v in d.items() if 'media' in k})\""})
    result(12, "./ui/karga/composer/LiveText.kt:60:  *  drips each partial out word by word, about 75 ms per word\n"
               "./ui/karga/composer/LiveText.kt:88:     var charsPerFrame = 2\n"
               "./ui/karga/composer/Composer.kt:412:    visibleChars = reveal.visible\n"
               "./ui/karga/composer/Composer.kt:470:        .animateContentSize()")
    # the probe printed one stored row, 120 characters from just before its MEDIA: line, newlines escaped by the print
    at = DELIVERY.index("MEDIA:")
    snippet = DELIVERY[at - 20:at + 100].replace("\n", "\\n")
    rows[13]["content"] = json.dumps(
        {"status": "success",
         "output": "153947 2026-01-05 09:41:28.637052 \"" + snippet + "\" session source ('karga-demo',)\n",
         "exit_code": 0, "tool_calls_made": 0, "duration_seconds": 0.02, "kernel": {"status": "idle"}},
        ensure_ascii=False,
    )
    args(15, 0, {"command": f"cd {PROJECT}/app/src/main/java/com/karga/android && rg -n -i "
                            "'pace|smooth(ing)?Stream|drip|tokensPerFrame|catchUp|typing ?effect' --type kotlin . | head -12"})
    result(16, "ui/karga/composer/Composer.kt:798:                            client.awaitCatchUp()\n"
               "ui/karga/composer/LiveText.kt:120:    val tokensPerFrame = 3\n"
               "ui/karga/composer/Composer.kt:640:                crossfade(targetState = mode)")
    for call, (path, text) in enumerate(BRIEFS):
        args(17, call, {"content": text, "path": path})
        rows[18 + call]["content"] = json.dumps(
            {"bytes_written": len(text.encode()), "dirs_created": True, "verified": True,
             "lint": {"status": "skipped", "message": "No linter for .md files"},
             "resolved_path": path, "files_modified": [path]},
            ensure_ascii=False,
        )
        rows[18 + call]["display_metadata"]["tool_result_metadata"]["inline_diff"] = review_diff(path.split("/projects/")[1], text)
    args(21, 0, {"command": f"cd {PROJECT} && python3 - <<'EOF'\n"
                            "p='docs/RELEASES.md'\n"
                            "s=open(p).read().rstrip('\\n')\n"
                            "s+=\"\\n| — | feedback on 0a1b2c3: instant text, the build as a card |\\n\"\n"
                            "open(p,'w').write(s+\"\\n\")\n"
                            "EOF\n"
                            "git add docs/RELEASES.md && git commit -qm 'docs: note the feedback' && git log --oneline -1",
                  "timeout": 120})
    result(22, "0a1b2c3 docs: note the feedback\n\"type\":\"agent_started\"\n\"type\":\"agent_started\"\n"
               "\"type\":\"agent_started\"\ndispatched", cwd="/home/user/projects/karga-demo")
    for call, lane in enumerate(("dictation", "file delivery", "cadence")):
        args(23, call, {"background": True, "notify": True,
                        "command": f"sleep 20; agent wait lane-{'abc'[call]} --timeout 5400000; echo \"{lane} lane settled\"; "
                                   f"cd {PROJECT} && git log --oneline -4"})
        result(24 + call, "Background process started", session_id=f"proc_{call + 1:012d}", pid=1000000 + call + 1,
               notify_on_complete=True)
    args(27, 0, {"operations": [{"action": "patch", "name": "karga-demo",
                                 "new_string": "- **No fake text animation:** text appears exactly when it arrives, with no "
                                               "timed word drip or fade over bursty data.",
                                 "old_string": "- **Reply animation:** drip words in on a timer."}]})
    rows[28]["content"] = json.dumps({"success": True, "operations_applied": 1,
                                      "results": [{"name": "karga-demo", "action": "patch", "file_path": None, "success": True}]},
                                     ensure_ascii=False)
    rows[29]["content"] = CLOSING


# ── the diff samples (D15) and the tool-result samples ────────────────────────

LEDGER = "/home/user/.hermes/cache/scratch/release-ledger.md"
DIFF_OLD = "| row | status: queued for the tool-card check, waiting on the gate |"
DIFF_NEW = "| row | status: landed 0a1b2c3 after the gate, 1474 tests, 0 failures, delivered to the phone |"
RED = "\x1b[38;2;255;255;255;48;2;123;40;28m"
GREEN = "\x1b[38;2;255;255;255;48;2;24;104;41m"
GREY = "\x1b[38;2;84;94;107m"


def author_diff_live(doc) -> None:
    doc["_about"] = ("Synthetic dashboard WS frames of one patch call, in the shape of a probe turn: types, names, args, "
                     "context and order as captured, every value made up by tools/synth_fixtures.py.")
    payloads = [frame["frame"]["params"]["payload"] for frame in doc["frames"] if frame["frame"]["params"]["type"] in ("tool.start", "tool.complete")]
    need(len(payloads) == 2 and all(p["name"] == "patch" for p in payloads), "diff frames: expected a patch start and complete")
    for payload in payloads:
        payload["context"] = LEDGER
        payload["args"] = {"new_string": DIFF_NEW, "old_string": DIFF_OLD, "path": LEDGER}
    payloads[1]["inline_diff"] = (
        f"  ┊ review diff\n\x1b[38;2;126;184;246ma//{LEDGER} → b//{LEDGER}\x1b[0m\n"
        f"{GREY}@@ -1,3 +1,3 @@\x1b[0m\n{GREY} # probe\x1b[0m\n"
        f"{RED}-{DIFF_OLD}\x1b[0m\n{GREEN}+{DIFF_NEW}\x1b[0m\n{GREY} | tail | unchanged |\x1b[0m"
    )
    payloads[1]["result"] = {
        "diff": f"--- a//{LEDGER}\n+++ b//{LEDGER}\n@@ -1,3 +1,3 @@\n # probe\n-{DIFF_OLD}\n+{DIFF_NEW}\n | tail | unchanged |\n",
        "files_modified": [LEDGER],
        "lint": payloads[1]["result"]["lint"],
        "resolved_path": LEDGER,
        "success": payloads[1]["result"]["success"],
    }


RELEASES = "/home/user/projects/karga-demo/docs/RELEASES.md"
STORED_CONTEXT = "| 0a1b2c3 | build 3: delivered as a card, install not yet confirmed |"
STORED_ADDED = "| — | D14: nothing collapses by itself; check the card for a delivered build |"


def author_diff_stored(doc) -> None:
    doc["session_key"] = "karga-demo"
    tool_rows = [row for row in doc["messages"] if row["role"] == "tool"]
    need(len(tool_rows) == 1 and tool_rows[0]["name"] == "patch", "stored rows: expected one patch tool row")
    row = tool_rows[0]
    row["context"] = RELEASES
    row["args"] = {"new_string": STORED_CONTEXT + "\n" + STORED_ADDED, "old_string": STORED_CONTEXT, "path": RELEASES}
    row["content"] = json.dumps(
        {"success": True,
         "diff": f"--- a//{RELEASES}\n+++ b//{RELEASES}\n@@ -12,3 +12,4 @@\n"
                 " | 0bca020 | build 1: routes 9/9 in the running sidecar, no restart |\n"
                 " | — | D13: the card list keeps its order after a reopen |\n"
                 f" {STORED_CONTEXT}\n+{STORED_ADDED}",
         "files_modified": [RELEASES],
         "lint": {"status": "skipped", "message": "No linter for .md files"},
         "_warning": f"{RELEASES} was last read with offset/limit pagination (partial view). Read the remaining pages, or use "
                    "patch, before overwriting it.",
         "resolved_path": RELEASES},
        ensure_ascii=False,
    )


TOOLMETA = {
    "terminal-success.json": {"command": "systemctl --user is-active karga-core"},
    "write-file-diff.json": {"path": "docs/RELEASES.md",
                             "inline_diff": "docs/RELEASES.md\n-status: dispatched\n+status: landed 0a1b2c3\n+gate 890/0"},
    "memory.json": {"content": "Karga push: content-free doorbell"},
    "todo-updated.json": {"todos": [{"content": "Write the release notes", "status": "completed"},
                                    {"content": "Run the test suite", "status": "completed"},
                                    {"content": "Update the screenshots", "status": "in_progress"},
                                    {"content": "Draft the announcement", "status": "pending"}]},
    "unknown-tool.json": {"query": "PROJECT-123 ticket"},
}


def author_toolmeta(name: str, doc) -> None:
    for field, value in TOOLMETA.get(name, {}).items():
        if field in doc:
            doc[field] = value
        elif field in doc.get("args", {}):
            doc["args"][field] = value
        else:
            raise SystemExit(f"tools/synth_fixtures.py: {name} has no {field}")


def rewrite(path: Path, original: str) -> str:
    if path == TRANSCRIPT:
        return edit(path, original, author_transcript)
    if path == DIFF_LIVE:
        return edit(path, original, author_diff_live)
    if path == DIFF_STORED:
        return edit(path, original, author_diff_stored)
    if path.parent.name == "toolmeta":
        return edit(path, original, lambda doc: author_toolmeta(path.name, doc))
    return apply_rules(original)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="report instead of writing; exit 1 unless clean")
    options = parser.parse_args()
    stale, personal = [], []
    for path in AUTHORED + RULED_ONLY:
        try:
            original = path.read_text(encoding="utf-8")
        except OSError as error:
            raise SystemExit(f"tools/synth_fixtures.py: cannot read {path}: {error}") from None
        rewritten = rewrite(path, original)
        if rewritten != original:
            stale.append(path)
            if not options.check:
                path.write_text(rewritten, encoding="utf-8")
        personal += [f"{path.relative_to(REPO)}: {found}" for found in leftovers(rewritten)]
    for path in stale:
        print(f"{'would rewrite' if options.check else 'rewrote'} {path.relative_to(REPO)}")
    for line in personal:
        print("personal data left: " + line)
    total = len(AUTHORED) + len(RULED_ONLY)
    if not options.check:
        print(f"{len(stale)} file(s) rewritten, {total - len(stale)} unchanged")
        return 0
    if stale or personal:
        print(f"not clean: {len(stale)} file(s) to rewrite, {len(personal)} finding(s)")
        return 1
    print(f"clean: {total} fixture(s) are synthetic and nothing personal remains")
    return 0


if __name__ == "__main__":
    sys.exit(main())
