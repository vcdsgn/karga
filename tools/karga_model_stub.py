#!/usr/bin/env python3
"""A scripted OpenAI-compatible model for QA. Loopback only; the standard library only.

Karga's phone flows (a reply, reasoning, tool rows, approvals, questions, secrets) need a model behind Hermes to run
at all, and QA must not spend a provider or send a prompt to one. Point a disposable Hermes at this stub:

    model:
      default: karga-stub
      provider: custom
      base_url: http://127.0.0.1:18411/v1
      api_mode: chat_completions
      api_key: stub

    python3 tools/karga_model_stub.py --port 18411

The reply is chosen by the last user message. Its first word is the instruction; the rest is the argument.

  say <text>          a plain reply
  table               a reply with a Markdown table (flow 28)
  think <text>        reasoning first, then the reply (flows 06 and 10)
  tools               the names of the tools Hermes offered this call
  tool <command>      one `terminal` call with that command (flow 10)
  approve             one `terminal` call Hermes should ask approval for (flow 11)
  sudo                one `sudo` call, which should ask for the password (flow 13)
  ask <q> | <q>[a/b]  a `clarify` call: one question per `|`; `[a/b]` adds choices (flow 12)
  long <n>            n paragraphs, streamed slowly (stop, steer and the busy state: flows 06 and 14)

Anything else is echoed back. Every answer carries a usage block (flow 21).
Only /v1/chat/completions and /v1/models are served.
"""
import argparse
import contextlib
import json
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MODEL = "karga-stub"
LONG_PARAGRAPH = (
    "This is paragraph {n} of a long answer from the scripted model. It exists so that stop, steer and the busy "
    "state can be tried on a phone without a provider. "
)


def last_user_text(messages):
    for message in reversed(messages):
        if message.get("role") != "user":
            continue
        content = message.get("content")
        if isinstance(content, list):
            content = " ".join(part.get("text", "") for part in content if isinstance(part, dict))
        return str(content or "").strip()
    return ""


def results_after_last_user(messages):
    """The tool results that follow the last user message. The scripted call already ran: answer from them, once."""
    results = []
    for message in reversed(messages):
        role = message.get("role")
        if role == "user":
            break
        if role == "tool":
            results.append(str(message.get("content") or ""))
    return list(reversed(results))


def plan_for(instruction):
    """The scripted answer: a dict with a `kind` and what that kind needs."""
    verb, _, argument = instruction.partition(" ")
    argument = argument.strip()
    if verb == "table":
        return {"kind": "text", "text": (
            "| Day | Backups | Size |\n| --- | --- | --- |\n| Mon | 3 | 12 GB |\n| Tue | 4 | 13 GB |\n"
            "| Wed | 3 | 12 GB |\n\nThree days, ten backups, 37 GB in all.")}
    if verb == "think":
        return {"kind": "text", "reasoning": "The user asked for a demonstration. I will keep it short and answer directly.",
                "text": argument or "Here is the answer you asked for."}
    if verb == "tools":
        return {"kind": "tools"}
    if verb == "tool":
        return {"kind": "call", "name": "terminal", "arguments": {"command": argument or "echo karga-stub"}}
    if verb == "approve":
        return {"kind": "call", "name": "terminal", "arguments": {"command": "rm -rf /tmp/karga-stub-approve-me"}}
    if verb == "sudo":
        return {"kind": "call", "name": "terminal", "arguments": {"command": "sudo -k; sudo true"}}
    if verb == "ask":
        questions = []
        for raw in argument.split("|"):
            text = raw.strip()
            if not text:
                continue
            question = {"question": text}
            if "[" in text and text.endswith("]"):
                head, _, tail = text.partition("[")
                choices = [option.strip() for option in tail.rstrip("]").split("/") if option.strip()]
                question = {"question": head.strip()}
                if choices:
                    question["choices"] = choices
            questions.append(question)
        return {"kind": "call", "name": "clarify",
                "arguments": {"questions": questions or [{"question": "Which colour?", "choices": ["Blue", "Green"]}]}}
    if verb == "long":
        try:
            count = int(argument or "12")
        except ValueError:
            count = 12
        return {"kind": "long", "paragraphs": max(1, min(1200, count))}
    if verb == "say":
        return {"kind": "text", "text": argument}
    return {"kind": "text", "text": instruction}


class Handler(BaseHTTPRequestHandler):
    server_version = "karga-model-stub/1.0"

    def log_message(self, format, *args):  # one line per request, on stderr
        sys.stderr.write("karga-model-stub: " + (format % args) + "\n")

    def _json(self, code, obj):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _not_found(self):
        self._json(404, {"error": {"message": "not found", "type": "invalid_request_error"}})

    def do_GET(self):
        if self.path.rstrip("/") not in ("/v1/models", "/models"):
            return self._not_found()
        now = int(time.time())
        self._json(200, {"object": "list", "data": [
            {"id": MODEL, "object": "model", "created": now, "owned_by": "karga-stub"},
            {"id": MODEL + "-lite", "object": "model", "created": now, "owned_by": "karga-stub"},
        ]})

    def do_POST(self):
        if self.path.rstrip("/") not in ("/v1/chat/completions", "/chat/completions"):
            return self._not_found()
        length = int(self.headers.get("Content-Length") or 0)
        try:
            request = json.loads(self.rfile.read(length) or b"{}")
        except ValueError as error:
            return self._json(400, {"error": {"message": f"invalid JSON: {error}", "type": "invalid_request_error"}})
        messages = request.get("messages") or []
        tools = request.get("tools") or []
        instruction = last_user_text(messages)
        results = results_after_last_user(messages)
        if results:
            plan = {"kind": "text", "text": "The tool answered: " + " | ".join(part[:300] for part in results)}
        else:
            plan = plan_for(instruction)
        if plan["kind"] == "tools":
            names = [str((tool.get("function") or {}).get("name") or "?") for tool in tools if isinstance(tool, dict)]
            plan = {"kind": "text", "text": "Tools offered: " + (", ".join(names) or "none")}
        wants_usage = bool((request.get("stream_options") or {}).get("include_usage"))
        usage = {"prompt_tokens": 120 + 8 * len(messages), "completion_tokens": 40,
                 "total_tokens": 160 + 8 * len(messages)}
        call_id = f"chatcmpl-karga{int(time.time() * 1000) % 1_000_000_000}"
        created = int(time.time())
        model = request.get("model") or MODEL
        sys.stderr.write("karga-model-stub: {!r} -> {}{}, stream={}\n".format(
            instruction[:90], plan["kind"], " (after a tool result)" if results else "", bool(request.get("stream"))))
        if request.get("stream"):
            self._stream(plan, model, call_id, created, usage, wants_usage)
        else:
            self._whole(plan, model, call_id, created, usage)

    # ---- a plain JSON answer ----
    def _whole(self, plan, model, call_id, created, usage):
        message: dict = {"role": "assistant", "content": ""}
        finish = "stop"
        if plan["kind"] == "call":
            message["tool_calls"] = [{"id": "call_1", "type": "function",
                                      "function": {"name": plan["name"], "arguments": json.dumps(plan["arguments"])}}]
            finish = "tool_calls"
        else:
            message["content"] = self._text_of(plan)
            if plan.get("reasoning"):
                message["reasoning_content"] = plan["reasoning"]
        self._json(200, {"id": call_id, "object": "chat.completion", "created": created, "model": model,
                         "choices": [{"index": 0, "message": message, "finish_reason": finish}], "usage": usage})

    @staticmethod
    def _text_of(plan):
        if plan["kind"] == "long":
            return "\n\n".join(LONG_PARAGRAPH.format(n=n + 1) for n in range(plan["paragraphs"]))
        return plan.get("text") or ""

    # ---- a streamed answer, in OpenAI's chunk shape ----
    def _stream(self, plan, model, call_id, created, usage, wants_usage):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()

        def chunk(delta, finish=None):
            self.wfile.write(b"data: " + json.dumps({
                "id": call_id, "object": "chat.completion.chunk", "created": created, "model": model,
                "choices": [{"index": 0, "delta": delta, "finish_reason": finish}],
            }).encode("utf-8") + b"\n\n")
            self.wfile.flush()

        def pieces(text, size=6):
            words = text.split(" ")
            for start in range(0, len(words), size):
                yield " ".join(words[start:start + size]) + (" " if start + size < len(words) else "")

        chunk({"role": "assistant", "content": ""})
        finish = "stop"
        if plan["kind"] == "call":
            chunk({"tool_calls": [{"index": 0, "id": "call_1", "type": "function",
                                   "function": {"name": plan["name"], "arguments": ""}}]})
            chunk({"tool_calls": [{"index": 0, "function": {"arguments": json.dumps(plan["arguments"])}}]})
            finish = "tool_calls"
        else:
            if plan.get("reasoning"):
                for line in pieces(plan["reasoning"], 4):
                    chunk({"reasoning_content": line})
                    time.sleep(0.03)
            slow = plan["kind"] == "long"
            paragraphs = ([LONG_PARAGRAPH.format(n=n + 1) for n in range(plan["paragraphs"])] if slow
                          else [self._text_of(plan)])
            for index, paragraph in enumerate(paragraphs):
                if index:
                    chunk({"content": "\n\n"})
                for line in pieces(paragraph):
                    chunk({"content": line})
                    if slow:
                        time.sleep(0.05)
        chunk({}, finish)
        if wants_usage:
            self.wfile.write(b"data: " + json.dumps({"id": call_id, "object": "chat.completion.chunk", "created": created,
                                                     "model": model, "choices": [], "usage": usage}).encode("utf-8") + b"\n\n")
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()


def main():
    parser = argparse.ArgumentParser(description="A scripted OpenAI-compatible model for Karga QA, on loopback.")
    parser.add_argument("--port", type=int, default=18411)
    options = parser.parse_args()
    server = ThreadingHTTPServer(("127.0.0.1", options.port), Handler)  # loopback only: nothing here may leave the machine
    sys.stderr.write(f"karga-model-stub: listening on http://127.0.0.1:{options.port}/v1 as {MODEL}\n")
    with contextlib.suppress(KeyboardInterrupt):
        server.serve_forever()


if __name__ == "__main__":
    main()
