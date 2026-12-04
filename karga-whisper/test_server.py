"""karga-whisper server tests (B9). CI-safe: StubTranscriber, no model load.
Run:  karga-whisper/.venv/bin/python -m pytest -q karga-whisper/
Slow model smoke (deselected by default):  -m slow
"""

import asyncio
import json
import logging
import math
import sys
import time
from array import array
from itertools import pairwise
from pathlib import Path
from types import SimpleNamespace
from typing import Any

import pytest
from aiohttp import ClientSession
from aiohttp.test_utils import TestServer

sys.path.insert(0, str(Path(__file__).parent))
import server

CFG = {"host": "127.0.0.1", "port": 0, "token": "test-token-123",
       "model_dir": "ignored"}


def pcm(seconds: float) -> bytes:
    return b"\x00\x00" * int(server.SR * seconds)


# ── pure helpers ────────────────────────────────────────────────────────────

def test_take_windows_boundaries():
    buf = bytearray(pcm(3.7))  # 3.7s → two full 1.5s windows, 0.7s tail
    wins = server.take_windows(buf)
    assert [len(w) for w in wins] == [server.WINDOW_BYTES] * 2
    assert len(buf) == int(server.BYTES_PER_SEC * 0.7)


def test_take_windows_consumes_and_splits():
    buf = bytearray(server.WINDOW_BYTES * 2 + 10)
    wins = server.take_windows(buf)
    assert len(wins) == 2 and len(buf) == 10
    more = server.take_windows(buf)
    assert more == []


def test_stable_partial_dedupes():
    assert server.stable_partial(None, "hello") == "hello"
    assert server.stable_partial("hello", " hello ") is None  # unchanged
    assert server.stable_partial("hello", "") is None  # empty never emitted
    assert server.stable_partial("hello", "hello world") == "hello world"


# ── HTTP behavior via in-process test server ────────────────────────────────

async def start_server(transcriber, cfg=None):
    app = server.build_app({**CFG, **(cfg or {})}, transcriber)
    srv = TestServer(app)
    await srv.start_server()
    return srv


async def ndjson_post(client, url, body: bytes, token: str = CFG["token"],
                        headers: dict | None = None):
    hdrs = {"Authorization": f"Bearer {token}",
            "Content-Type": "application/octet-stream"}
    hdrs.update(headers or {})
    async with client.post(url, data=body, headers=hdrs) as resp:
        text = await resp.text()
        return resp, [json.loads(line) for line in text.splitlines() if line]


@pytest.mark.asyncio
async def test_health_and_engine_name():
    srv = await start_server(server.StubTranscriber())
    async with ClientSession() as client, client.get(f"http://{srv.host}:{srv.port}/health") as resp:
        assert resp.status == 200
        body = await resp.json()
        assert body["ok"] and body["service"] == "karga-whisper"
        assert body["engine"] == "stub"
    await srv.close()


@pytest.mark.asyncio
async def test_auth_reject():
    srv = await start_server(server.StubTranscriber())
    async with ClientSession() as client:
        for token in ("", "wrong", "Bearer wrong"):
            resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                            pcm(0.5), token=token)
            assert resp.status == 401, token
            assert lines == [{"error": "unauthorized"}]
        # missing header entirely
        async with client.post(f"http://{srv.host}:{srv.port}/v1/stt", data=pcm(0.5)) as r:
            assert r.status == 401
    await srv.close()


@pytest.mark.asyncio
async def test_windows_partials_and_final():
    stub = server.StubTranscriber(
        texts=["approve the", "rollout now"],
        full="approve the rollout now tail",  # B10: full-buffer decode
    )
    srv = await start_server(stub, {"partials": "windows"})  # rollback mode
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(4.0))  # 2 windows + 1.0s tail
        assert resp.status == 200
        assert resp.headers["Content-Type"].startswith("application/x-ndjson")
        assert stub.seen_windows and all(len(w) == server.WINDOW_BYTES
                                         for w in stub.seen_windows[:2])
        partials = [ln["partial"] for ln in lines if "partial" in ln]
        finals = [ln["final"] for ln in lines if "final" in ln]
        assert partials == ["approve the", "approve the rollout now"]
        # Final comes from the whole-buffer pass, and it saw ALL the audio.
        assert finals == ["approve the rollout now tail"]
        assert len(stub.seen_full) == 1
        assert len(stub.seen_full[0]) == int(server.SR * 2 * 4.0)
        assert lines[-1] == {"final": "approve the rollout now tail"}
    await srv.close()


@pytest.mark.asyncio
async def test_request_log_line_has_metrics_never_transcript(caplog):
    # B0: exactly one INFO line per request — status, duration, audio
    # seconds — and NEVER the transcript text.
    final_text = "approve the secret rollout now tail"
    stub = server.StubTranscriber(texts=["approve the"], full=final_text)
    srv = await start_server(stub)
    with caplog.at_level(logging.INFO, logger="karga-whisper"):
        async with ClientSession() as client:
            resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                            pcm(2.0))
            assert resp.status == 200
            assert lines[-1] == {"final": final_text}
    await srv.close()
    metrics = [r for r in caplog.records if "status=" in r.getMessage()]
    assert len(metrics) == 1, [r.getMessage() for r in caplog.records]
    msg = metrics[0].getMessage()
    assert "status=ok" in msg
    assert "audio=2.0s" in msg
    assert "dur=" in msg
    assert "secret" not in msg and "approve" not in msg, "transcript must never be logged"


@pytest.mark.asyncio
async def test_aborted_request_logs_aborted_status(caplog):
    # Client disconnect mid-stream → status=aborted line, still no transcript.
    class HeldBodyPastFirstWindow:
        """Like HeldBody, but the first chunk spans a full window so the
        server flushes a partial (readable) before the stream stalls."""

        def __init__(self):
            self.first = True

        def __aiter__(self):
            return self

        async def __anext__(self):
            if self.first:
                self.first = False
                return b"\x00\x00" * int(server.SR * 2.5)  # > one window
            await asyncio.Event().wait()  # never completes → stream stays open

    stub = server.StubTranscriber(texts=["approve the"], full="never reached")
    srv = await start_server(stub)
    with caplog.at_level(logging.INFO, logger="karga-whisper"):
        async with ClientSession() as client:
            resp = await client.post(
                f"http://{srv.host}:{srv.port}/v1/stt",
                data=HeldBodyPastFirstWindow(),
                headers={"Authorization": f"Bearer {CFG['token']}"},
            )
            try:
                await resp.content.read(16)  # the first partial arrived
            finally:
                resp.close()  # hard abort, like the concurrency-cap test
        # srv.close() cancels the in-flight handler — keep it inside the
        # caplog context so the abort line is still captured
        await srv.close()
    statuses = [r.getMessage() for r in caplog.records if "status=" in r.getMessage()]
    assert any("status=aborted" in m for m in statuses), statuses
    assert all("never reached" not in m for m in statuses)


@pytest.mark.asyncio
async def test_stabilization_dedupes_repeated_text():
    # Dedup fires when a window adds nothing (e.g. silence): the running
    # concat is unchanged, so no partial is re-emitted.
    stub = server.StubTranscriber(texts=["hello", "", ""], full="hello")
    srv = await start_server(stub, {"partials": "windows"})
    async with ClientSession() as client:
        _resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(4.6))  # 3 windows + tail
        partials = [ln["partial"] for ln in lines if "partial" in ln]
        assert partials == ["hello"], "empty window must not re-emit a partial"
        assert lines[-1]["final"] == "hello"
    await srv.close()


class HeldBody:
    """Async request body that sends one chunk then never finishes — keeps
    the server-side stream counted as active until the client disconnects."""

    def __init__(self):
        self.first = True

    def __aiter__(self):
        return self

    async def __anext__(self):
        if self.first:
            self.first = False
            return b"\x00\x00" * server.SR  # 1 s of PCM
        await asyncio.Event().wait()  # never completes → stream stays open


@pytest.mark.asyncio
async def test_concurrency_cap_503():
    srv = await start_server(server.StubTranscriber())
    url = f"http://{srv.host}:{srv.port}/v1/stt"
    headers = {"Authorization": f"Bearer {CFG['token']}"}
    async with ClientSession() as client:
        held = [HeldBody() for _ in range(2)]
        procs = [await client.post(url, data=b, headers=headers) for b in held]
        try:
            third = await client.post(url, data=pcm(0.2), headers=headers)
            assert third.status == 503
            assert third.headers.get("Retry-After") is not None
            await third.text()
        finally:
            for p in procs:
                p.close()
    await srv.close()


@pytest.mark.asyncio
async def test_audio_cap_ends_clean_with_final(caplog):
    # ST3-3 contract §4: the cap is never an error. The take ends with a
    # limit line at open, another at warn, and a final of what arrived.
    caplog.set_level(logging.INFO)
    stub = server.StubTranscriber(texts=["cap live"], full="cap final")
    srv = await start_server(stub, {"max_audio_s": 2.0, "limit_warn_s": 1.0})
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        speech(2.1))
        assert resp.status == 200
        assert lines[0] == {"limit": {"at_s": 2.0, "warn_s": 1.0}}
        assert sum(1 for ln in lines if "limit" in ln) == 2  # open + warn
        assert lines[-1] == {"final": "cap final"}
        assert not any("error" in ln for ln in lines)
        assert any("status=limit" in r.message for r in caplog.records)
    await srv.close()


# ── B12: tail partials — whole-prefix decodes on a growing cadence ─────────

@pytest.mark.asyncio
async def test_tail_partials_are_whole_prefix_decodes_on_cadence():
    # Default mode: each partial is a decode of the WHOLE prefix at the
    # cadence tick (2 s, 4 s, ...), plus one stop decode when the tail is
    # stale — never a concatenation of window cuts.
    stub = server.StubTranscriber(
        texts=["approve", "approve the", "approve the rollout"],
        full="approve the rollout now",
    )
    srv = await start_server(stub)
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(4.6))  # ticks 2, 4 + stop 4.6
        assert resp.status == 200
        partials = [ln["partial"] for ln in lines if "partial" in ln]
        assert partials == ["approve", "approve the", "approve the rollout"]
        # the decodes saw increasing WHOLE prefixes, not fixed windows
        lens = [len(w) for w in stub.seen_windows]
        assert lens == [int(server.SR * 2 * t) for t in (2.0, 4.0, 4.6)]
        assert lines[-1] == {"final": "approve the rollout now"}
    await srv.close()


@pytest.mark.asyncio
async def test_tail_stop_decode_skipped_when_fresh():
    # Stopping exactly on a tick: the tail is not stale, no extra decode.
    stub = server.StubTranscriber(texts=["a", "a b"], full="a b")
    srv = await start_server(stub)
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(4.0))  # ticks 2, 4; tail 0
        assert resp.status == 200
        lens = [len(w) for w in stub.seen_windows]
        assert lens == [int(server.SR * 2 * t) for t in (2.0, 4.0)]
        partials = [ln["partial"] for ln in lines if "partial" in ln]
        assert partials == ["a", "a b"]
    await srv.close()


@pytest.mark.asyncio
async def test_tail_dedupes_unchanged_prefix_decode():
    # A re-decode that returns the same text (silence stretch) must not
    # re-emit a partial line.
    stub = server.StubTranscriber(texts=["hello", "hello", "hello"], full="hello")
    srv = await start_server(stub)
    async with ClientSession() as client:
        _resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(4.6))
        partials = [ln["partial"] for ln in lines if "partial" in ln]
        assert partials == ["hello"]
        assert lines[-1]["final"] == "hello"
    await srv.close()


@pytest.mark.asyncio
async def test_tail_cadence_scales_geometrically():
    # Long streams must not decode every 2 s forever: gaps between ticks
    # grow (>= t/6), keeping total decode work bounded.
    stub = server.StubTranscriber(full="x")
    srv = await start_server(stub)
    async with ClientSession() as client:
        resp, _lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(40.0))
        assert resp.status == 200
        lens = [len(w) / (server.SR * 2) for w in stub.seen_windows]  # tick times
        gaps = [round(b - a, 3) for a, b in pairwise(lens)]
        assert all(g >= 2.0 - 1e-6 for g in gaps)
        # monotonic growth among the SCHEDULED ticks (the last entry is the
        # one-time stop decode, which is not on the cadence clock)
        assert all(
            b >= a - 1e-6 for a, b in pairwise(gaps[:-1])
        ), f"cadence must not shrink: {gaps}"
        assert len(lens) <= 15, f"40 s of audio must stay bounded, got {len(lens)} decodes"
        assert lens[-1] == 40.0  # the stop decode covered the tail
    await srv.close()


@pytest.mark.asyncio
async def test_tail_final_falls_back_to_last_partial():
    # no final model, and the internal full decode failing: the final is the
    # last emitted partial (tail mode has no window concat to fall to).
    stub = server.StubTranscriber(texts=["partial one", "partial one two"],
                                  full_raises=True)
    srv = await start_server(stub)
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(2.5))  # tick 2 + stop 2.5
        assert resp.status == 200
        finals = [ln["final"] for ln in lines if "final" in ln]
        assert finals == ["partial one two"]
    await srv.close()


# ── 2026-12-04: one whole-buffer decode at the stop when there is no final model ──────

class _ResidentOnlyStub(server.StubTranscriber):
    """A resident model with no final model configured: the whole-buffer final is the whole-buffer
    decode (WhisperTake.transcribe_full is transcribe_pcm)."""
    full_is_pcm = True


@pytest.mark.asyncio
async def test_tail_stop_decode_is_the_final_when_there_is_no_final_model():
    # 2026-12-04 paced trials: a short take ended with three whole-buffer decodes on the
    # production model — the one in flight, the stop-tail partial, and a final that was the
    # same decode of the same bytes again. The stop decode now is the final; the text is the same.
    stub = _ResidentOnlyStub(texts=["approve the", "approve the rollout"], full="never reached")
    srv = await start_server(stub)
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(2.5))  # tick 2 + stop 2.5
        assert resp.status == 200
        partials = [ln["partial"] for ln in lines if "partial" in ln]
        assert partials == ["approve the", "approve the rollout"]
        assert lines[-1] == {"final": "approve the rollout"}
        assert [len(w) for w in stub.seen_windows] == [int(server.SR * 2 * t) for t in (2.0, 2.5)]
        assert stub.seen_full == [], "the whole buffer is decoded once, not twice"
    await srv.close()


@pytest.mark.asyncio
async def test_a_failed_stop_decode_still_finalises_through_the_whole_buffer():
    # The fallback order stands: a stop decode that raises leaves the final to the whole-buffer
    # decode, as before.
    class _FailingStop(_ResidentOnlyStub):
        def transcribe_pcm(self, pcm):
            if len(pcm) == int(server.SR * 2 * 2.5):  # the stop decode
                raise RuntimeError("stop decode failed")
            return super().transcribe_pcm(pcm)

        def transcribe_full(self, pcm):
            self.seen_full.append(pcm)
            return "the final from the whole-buffer decode"

    stub = _FailingStop(texts=["approve the"])
    srv = await start_server(stub)
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt", pcm(2.5))
        assert resp.status == 200
        partials = [ln["partial"] for ln in lines if "partial" in ln]
        assert partials == ["approve the"]
        assert lines[-1] == {"final": "the final from the whole-buffer decode"}
        assert len(stub.seen_full) == 1
    await srv.close()


@pytest.mark.asyncio
async def test_tail_subwindow_clip_still_shows_a_partial():
    # 1.31 s clip: no 1.5 s window ever completed (the old path showed
    # NOTHING until the final); the tail path's stop decode covers it.
    stub = server.StubTranscriber(texts=["approve the rollout"], full="approve the rollout")
    srv = await start_server(stub)
    async with ClientSession() as client:
        _resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(1.31))
        partials = [ln["partial"] for ln in lines if "partial" in ln]
        assert partials == ["approve the rollout"]
        assert lines[-1]["final"] == "approve the rollout"
    await srv.close()


# ── ST3-1: the 19-second wall — odd prefixes tolerated, failed partials never kill the take ─

async def app_frames(audio: bytes):
    """Stream audio in the app's exact frame size: 20 ms / 320 samples /
    640 bytes, one chunk per write (HttpSttEngine.feed flushes per frame;
    AudioRecordCapture emits 640-byte frames)."""
    for off in range(0, len(audio), 640):
        yield audio[off : off + 640]


class ParityStrictStub(server.StubTranscriber):
    """Models the real WhisperTranscriber's np.frombuffer contract exactly:
    an odd byte count raises (the ST1-01 crash)."""

    def transcribe_pcm(self, pcm: bytes) -> str:
        if len(pcm) % 2:
            raise ValueError("buffer size must be a multiple of element size")
        return super().transcribe_pcm(pcm)


@pytest.mark.asyncio
async def test_take_past_19s_survives_in_app_frames():
    # ST1-01: every cadence tick in 19.0556..25.9367 s slices an ODD byte
    # count (int(tick*32000) = 609777, 711407, 829975) and the real
    # np.frombuffer raised, aborting the request mid-take. A 25 s take in
    # the app's 640-byte frames must now end with a final.
    stub = ParityStrictStub(texts=[f"words {t:g}s" for t in (2, 4, 6, 8, 10, 12, 14, 16.3)],
                            full="the whole take survived")
    srv = await start_server(stub)
    async with ClientSession() as client:
        async with client.post(
            f"http://{srv.host}:{srv.port}/v1/stt", data=app_frames(pcm(25.0)),
            headers={"Authorization": f"Bearer {CFG['token']}",
                     "Content-Type": "application/octet-stream"},
        ) as resp:
            assert resp.status == 200
            lines = [json.loads(line) for line in (await resp.text()).splitlines() if line]
        finals = [ln["final"] for ln in lines if "final" in ln]
        assert finals == ["the whole take survived"]
    await srv.close()


@pytest.mark.asyncio
async def test_odd_tick_prefixes_reach_the_decoder_even():
    # The odd tick slices must be truncated to even before decoding, so
    # partials keep flowing PAST the old 19 s wall (not merely survive it):
    # the transcriber itself drops the trailing odd half-sample.
    stub = server.StubTranscriber(texts=["past the wall"], full="x")
    srv = await start_server(stub)
    async with ClientSession() as client:
        resp, _lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(25.0))
        assert resp.status == 200
        lens = [len(w) for w in stub.seen_windows]
        assert all(n % 2 == 0 for n in lens), f"odd buffer reached the decoder: {lens}"
        # decodes happened at/after the first odd tick (19.0556 s -> 609776 B)
        assert any(n >= 609_776 for n in lens), f"no decode past the wall: {lens}"
    await srv.close()


@pytest.mark.asyncio
async def test_odd_total_with_stale_tail_still_finals():
    # ST1 repro case D: 11.0 s + 1 byte, tail 1 s stale -> the stop-tail
    # whole-buffer decode got an odd buffer and (unwrapped) aborted. Today's
    # app always sends even totals; this pins the server against any client.
    stub = ParityStrictStub(texts=["a", "a b", "a b c", "a b c d", "a b c d e"],
                            full="odd total final")
    srv = await start_server(stub)
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(11.0) + b"\x00")
        assert resp.status == 200
        finals = [ln["final"] for ln in lines if "final" in ln]
        assert finals == ["odd total final"]
    await srv.close()


@pytest.mark.asyncio
async def test_failing_partial_decode_never_kills_the_take(caplog):
    # A decoder that starts raising mid-stream (tick 12 s here): every
    # failure is one WARNING and a skipped partial — the final chain still
    # runs and the request ends ok.
    class ExplodingStub(server.StubTranscriber):
        def __init__(self, **kw):
            super().__init__(**kw)
            self.calls = 0

        def transcribe_pcm(self, pcm: bytes) -> str:
            self.calls += 1
            if self.calls >= 6:  # ticks 2..10 fine; 12 s onward raises
                raise RuntimeError("simulated decoder failure")
            return super().transcribe_pcm(pcm)

    stub = ExplodingStub(texts=["fine", "fine", "fine", "fine", "fine"],
                         full="still a final")
    srv = await start_server(stub)
    with caplog.at_level(logging.WARNING, logger="karga-whisper"):
        async with ClientSession() as client:
            resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                            pcm(14.0))
            assert resp.status == 200
            finals = [ln["final"] for ln in lines if "final" in ln]
            assert finals == ["still a final"]
        assert any("partial decode failed" in r.message for r in caplog.records)
    await srv.close()


# ── ST3-2: e2e_verify honours KARGA_WHISPER_CONFIG ────────────────────────────────────

def test_e2e_verify_honours_karga_whisper_config(tmp_path, monkeypatch):
    # e2e_verify hard-coded the repo config, so its token never matched the
    # live server's (~/.config/karga/karga.toml) — every run 401'd. It
    # must honour KARGA_WHISPER_CONFIG with the standalone default as fallback,
    # exactly like server.py's main(). No live call: host_and_token only reads files.
    import importlib

    import e2e_verify

    cfg = tmp_path / "stt.toml"
    cfg.write_text('[whisper]\nenabled = true\ntoken = "e2e-token-9"\nport = 8905\n')
    monkeypatch.setenv("KARGA_WHISPER_CONFIG", str(cfg))
    mod = importlib.reload(e2e_verify)
    try:
        assert cfg == mod.CONFIG
        got_host, got_bearer = mod.host_and_token()
        assert got_bearer == "e2e-token-9"
        assert got_host == "http://127.0.0.1:8905"
    finally:
        monkeypatch.delenv("KARGA_WHISPER_CONFIG", raising=False)
        importlib.reload(e2e_verify)
    assert Path.home() / ".config" / "karga" / "karga-whisper.toml" == e2e_verify.CONFIG


# ── ST3-3: long takes — segments, heartbeat, clean cap, take id ─────────────

def speech(seconds: float) -> bytes:
    """Non-silent PCM: amplitude 0x3000 → RMS 12288, above SILENCE_RMS."""
    return b"\x00\x30" * int(server.SR * seconds)


@pytest.mark.asyncio
async def test_segment_closes_at_pause_and_final_is_joined():
    # Contract §2: an energy pause ≥ 0.7 s closes a segment ≥ 8 s; each
    # segment finals through the finalizer; the final is the joined text.
    stub = server.StubTranscriber(texts=["live"], full="internal")
    seen: list[bytes] = []

    def scripted(audio: bytes) -> str:
        seen.append(audio)
        return f"SEG{len(seen) - 1}"

    finalizer = ScriptedFinalizer(scripted)
    app = server.build_app({**CFG, "segments": True, "fast_grace_s": 1e9},
                           stub, finalizer=finalizer)
    srv = TestServer(app)
    await srv.start_server()
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        speech(8.5) + pcm(0.8) + speech(2.0))
        assert resp.status == 200
        segs = [ln["segment"] for ln in lines if "segment" in ln]
        assert len(segs) == 2
        assert segs[0]["i"] == 0 and segs[1]["i"] == 1
        assert segs[0]["text"] == "SEG0" and segs[1]["text"] == "SEG1"
        # close at the 0.7 s pause mark: 8.5 s speech + 0.7 s of the silence
        assert abs(segs[0]["end_s"] - 9.2) < 0.05
        assert abs(len(seen[0]) - int(9.2 * server.BYTES_PER_SEC)) < server.BYTES_PER_SEC * 0.05
        assert lines[-1] == {"final": "SEG0 SEG1"}
        assert not any("error" in ln for ln in lines)
    await srv.close()


@pytest.mark.asyncio
async def test_segment_forced_close_at_max_without_pause():
    # No pause at all → hard close just past seg_max (dip tolerance 0.3 s).
    stub = server.StubTranscriber(full="INTERNAL")
    srv = await start_server(stub, {"segments": True, "seg_min_s": 2.0,
                                    "seg_max_s": 4.0, "partial_cadence_s": 60,
                                    "fast_grace_s": 1e9})
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        speech(9.0))
        assert resp.status == 200
        segs = [ln["segment"] for ln in lines if "segment" in ln]
        assert len(segs) == 3
        assert 4.0 <= segs[0]["end_s"] <= 4.35  # hard cut at 4.0 + dip
        assert 8.4 <= segs[1]["end_s"] <= 8.75
        assert all(s["text"] == "INTERNAL" for s in segs)
        assert lines[-1]["final"] == "INTERNAL INTERNAL INTERNAL"
    await srv.close()


@pytest.mark.asyncio
async def test_segment_partials_are_cumulative():
    # Contract §1: partial = committed segments + the open segment's live
    # decode — the visible words keep growing across a commit.
    stub = server.StubTranscriber(
        texts=["live one", "live one two", "live three"], full="x")

    def committed(audio: bytes) -> str:
        return "COMMITTED"

    finalizer = ScriptedFinalizer(committed)
    app = server.build_app({**CFG, "segments": True, "seg_min_s": 4.0,
                           "fast_grace_s": 1e9},
                           stub, finalizer=finalizer)
    srv = TestServer(app)
    await srv.start_server()

    async def paced_body():
        # Audio arrives as a client sends it, in real time. The pause after
        # the close is where the commit lands; the next partial falls due
        # only in the speech that follows it.
        yield speech(4.5) + pcm(0.8) + speech(1.2)
        await asyncio.sleep(0.3)
        yield speech(1.8)

    async with ClientSession() as client:
        async with client.post(
            f"http://{srv.host}:{srv.port}/v1/stt", data=paced_body(),
            headers={"Authorization": f"Bearer {CFG['token']}",
                     "Content-Type": "application/octet-stream"},
        ) as resp:
            assert resp.status == 200
            text = await resp.text()
        lines = [json.loads(ln) for ln in text.splitlines() if ln]
        partials = [ln["partial"] for ln in lines if "partial" in ln]
        assert partials == ["live one", "live one two", "COMMITTED live three"]
        assert lines[-1]["final"] == "COMMITTED COMMITTED"
    await srv.close()


@pytest.mark.asyncio
async def test_partial_waits_for_a_running_commit():
    # Contract §1: the visible words keep growing across a commit. When the
    # next partial falls due while that commit is still running, the partial
    # waits for it: none goes out without the committed words.
    stub = server.StubTranscriber(
        texts=["live one", "live one two", "live three"], full="x")

    def slow_commit(audio: bytes) -> str:
        time.sleep(0.5)  # in the executor thread: the slice loop goes on
        return "COMMITTED"

    finalizer = ScriptedFinalizer(slow_commit)
    app = server.build_app({**CFG, "segments": True, "seg_min_s": 4.0,
                           "fast_grace_s": 1e9},
                           stub, finalizer=finalizer)
    srv = TestServer(app)
    await srv.start_server()

    async def paced_body():
        # The close, then more speech than one cadence: the next partial
        # falls due while the commit is still running.
        yield speech(4.5) + pcm(0.8) + speech(2.3)
        await asyncio.sleep(1.2)  # the commit lands in this time
        yield speech(0.5)

    async with ClientSession() as client:
        async with client.post(
            f"http://{srv.host}:{srv.port}/v1/stt", data=paced_body(),
            headers={"Authorization": f"Bearer {CFG['token']}",
                     "Content-Type": "application/octet-stream"},
        ) as resp:
            assert resp.status == 200
            text = await resp.text()
        lines = [json.loads(ln) for ln in text.splitlines() if ln]
    await srv.close()
    partials = [ln["partial"] for ln in lines if "partial" in ln]
    assert partials[:2] == ["live one", "live one two"]
    assert partials[2:] == ["COMMITTED live three"], partials
    # the held partial came out only after the commit's own line
    committed_at = next(i for i, ln in enumerate(lines)
                        if "segment" in ln)
    held_at = next(i for i, ln in enumerate(lines)
                   if ln.get("partial") == "COMMITTED live three")
    assert committed_at < held_at
    assert lines[-1]["final"] == "COMMITTED COMMITTED"


@pytest.mark.asyncio
async def test_tick_heartbeat_when_no_lines():
    # Contract §3: ≥ tick_s with no line → {"tick": audio_s}; old clients
    # ignore it but the bytes reset their read timeout.
    stub = server.StubTranscriber(texts=["x"], full="f")
    srv = await start_server(stub, {"segments": True, "tick_s": 0.05,
                                    "partial_cadence_s": 60})

    async def slow_body():
        for _ in range(8):
            yield speech(0.1)
            await asyncio.sleep(0.08)

    async with ClientSession() as client:
        async with client.post(
            f"http://{srv.host}:{srv.port}/v1/stt", data=slow_body(),
            headers={"Authorization": f"Bearer {CFG['token']}",
                     "Content-Type": "application/octet-stream"},
        ) as resp:
            text = await resp.text()
        lines = [json.loads(ln) for ln in text.splitlines() if ln]
        ticks = [ln["tick"] for ln in lines if "tick" in ln]
        assert ticks, f"no heartbeat in: {lines}"
        assert ticks[-1] >= 0.7  # audio seconds at the last tick
    await srv.close()


@pytest.mark.asyncio
async def test_take_id_and_counters_in_journal(caplog):
    # Contract §6: X-Karga-Take lands in the journal line with the new
    # counters; no transcript text (ST1-08/ST3-2 rule holds).
    caplog.set_level(logging.INFO)
    stub = server.StubTranscriber(full="f")
    srv = await start_server(stub)
    async with ClientSession() as client:
        resp, _lines = await ndjson_post(
            client, f"http://{srv.host}:{srv.port}/v1/stt", speech(1.0),
            headers={"X-Karga-Take": "t-42"})
        assert resp.status == 200
        msg = [r.message for r in caplog.records
               if "stt request" in r.message][-1]
        assert "id=t-42" in msg
        assert "id=-" not in msg
        # one stop-tail partial on a 1 s legacy take (B12): the stub's
        # exhausted-text default is non-empty, so the partial always emits
        assert "partials=1" in msg
        assert "segments=0" in msg
        assert "final_ms=" in msg
    await srv.close()


@pytest.mark.asyncio
async def test_segment_final_failure_degrades_not_kills(caplog):
    # A segment final that raises falls back to the internal decode —
    # WARNING, degraded text, the take still ends ok (ST3-1 discipline).
    caplog.set_level(logging.INFO)
    stub = server.StubTranscriber(texts=["a", "b", "c", "d"], full="FB-FULL")
    finalizer = FakeFinalizer(raises=True)
    app = server.build_app({**CFG, "segments": True, "seg_min_s": 8.0,
                           "fast_grace_s": 1e9},
                           stub, finalizer=finalizer)
    srv = TestServer(app)
    await srv.start_server()
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        speech(8.5) + pcm(0.8) + speech(1.0))
        assert resp.status == 200
        segs = [ln["segment"] for ln in lines if "segment" in ln]
        assert [s["text"] for s in segs] == ["FB-FULL", "FB-FULL"]
        assert lines[-1]["final"] == "FB-FULL FB-FULL"
        assert any("final model failed" in r.message for r in caplog.records)
        assert any("status=ok" in r.message for r in caplog.records)
    await srv.close()


def test_config_long_take_knobs(tmp_path):
    cfg = server.load_config(write_cfg(tmp_path, (
        '[whisper]\nenabled = true\ntoken = "t"\n'
        'segments = true\ntick_s = 5.0\nmax_audio_s = 600.0\n'
        'seg_min_s = 6.0\nseg_max_s = 15.0\n'
    )))
    assert cfg["segments"] is True
    assert cfg["tick_s"] == 5.0
    assert cfg["max_audio_s"] == 600.0
    assert cfg["limit_warn_s"] == 540.0  # at - 60 default
    assert cfg["seg_min_s"] == 6.0
    assert cfg["seg_max_s"] == 15.0

    d = server.load_config(write_cfg(tmp_path, '[whisper]\nenabled = true\ntoken = "t"\n'))
    assert d["segments"] is False  # PM enables in the live config (staged)
    assert d["max_audio_s"] == 900.0
    assert d["limit_warn_s"] == 840.0
    assert d["tick_s"] == 10.0
    assert d["seg_min_s"] == 8.0
    assert d["seg_pause_s"] == 0.7
    assert d["seg_max_s"] == 20.0
    assert d["seg_dip_s"] == 0.3
    assert d["silence_rms"] == 300.0
    assert d["seg_speech_min_s"] == 0.3
    assert d["seg_fast_min_s"] == 30.0
    assert d["seg_fast_max_s"] == 60.0
    assert d["fast_grace_s"] == 0.5


# ── ST3-3b-3 (a): all-silent segments are never finalised ───────────────

@pytest.mark.asyncio
async def test_silent_stop_tail_is_never_finalised():
    # PM decision (a): a stop tail with no speech finalises nothing and
    # emits no line — the 3b-2 battery showed isolated silence hallucinates
    # ("Transcription of a voice dictation" on a 0.37 s tail).
    stub = server.StubTranscriber(full="internal")
    seen: list[bytes] = []

    def scripted(audio: bytes) -> str:
        seen.append(audio)
        return f"SEG{len(seen) - 1}"

    finalizer = ScriptedFinalizer(scripted)
    app = server.build_app({**CFG, "segments": True, "fast_grace_s": 1e9},
                           stub, finalizer=finalizer)
    srv = TestServer(app)
    await srv.start_server()
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        speech(8.5) + pcm(1.6))
        assert resp.status == 200
        segs = [ln["segment"] for ln in lines if "segment" in ln]
        assert len(segs) == 1          # the 0.8 s silent tail is NOT a segment
        assert len(seen) == 1          # ...and was never finalised
        assert lines[-1] == {"final": "SEG0"}
        assert not any("error" in ln for ln in lines)
    await srv.close()


@pytest.mark.asyncio
async def test_mid_take_pause_emits_no_silent_segments():
    # A 9.4 s mid-take pause produces an all-silence close candidate every
    # ~8.7 s — none of them may finalise (3b-2: ten hallucinations on the
    # 70 s-pause take). Speech before and after still commits.
    stub = server.StubTranscriber(full="internal")
    seen: list[bytes] = []

    def scripted(audio: bytes) -> str:
        seen.append(audio)
        return f"SEG{len(seen) - 1}"

    finalizer = ScriptedFinalizer(scripted)
    app = server.build_app({**CFG, "segments": True, "fast_grace_s": 1e9},
                           stub, finalizer=finalizer)
    srv = TestServer(app)
    await srv.start_server()
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        speech(8.5) + pcm(9.4) + speech(2.0))
        assert resp.status == 200
        segs = [ln["segment"] for ln in lines if "segment" in ln]
        assert len(segs) == 2          # speech, tail — the silence in between dropped
        assert all(s["text"] for s in segs)
        assert len(seen) == 2
        assert lines[-1]["final"] == "SEG0 SEG1"
    await srv.close()


@pytest.mark.asyncio
async def test_subthreshold_speech_segment_is_dropped():
    # (a) pins the boundary: under 0.3 s of above-floor audio in the whole
    # segment → dropped (floor evidence: edge_silence p99=0, speech p50
    # ≥ 681, silence_rms=300 separates them).
    stub = server.StubTranscriber(full="internal")
    seen: list[bytes] = []

    def scripted(audio: bytes) -> str:
        seen.append(audio)
        return f"SEG{len(seen) - 1}"

    finalizer = ScriptedFinalizer(scripted)
    app = server.build_app({**CFG, "segments": True, "fast_grace_s": 1e9},
                           stub, finalizer=finalizer)
    srv = TestServer(app)
    await srv.start_server()
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(7.7) + speech(0.29) + pcm(0.71))
        assert resp.status == 200
        assert not any("segment" in ln for ln in lines)
        assert seen == []              # never finalised
        assert lines[-1] == {"final": ""}
    await srv.close()


@pytest.mark.asyncio
async def test_suprathreshold_speech_segment_commits():
    # Guard for (a): 0.31 s of speech inside a silence-wrapped close DOES
    # commit — the gate must never drop real words.
    stub = server.StubTranscriber(full="internal")

    def scripted(audio: bytes) -> str:
        return "WORD"

    finalizer = ScriptedFinalizer(scripted)
    app = server.build_app({**CFG, "segments": True, "fast_grace_s": 1e9},
                           stub, finalizer=finalizer)
    srv = TestServer(app)
    await srv.start_server()
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(7.7) + speech(0.31) + pcm(0.71))
        assert resp.status == 200
        segs = [ln["segment"] for ln in lines if "segment" in ln]
        assert len(segs) == 1 and segs[0]["text"] == "WORD"
        assert lines[-1]["final"] == "WORD"
    await srv.close()


# ── ST3-3b-3 (e): one-shot arrival skips partials, keeps finals ───────

@pytest.mark.asyncio
async def test_oneshot_arrival_skips_partials():
    # A retry POST arrives at hundreds× real time — decoding open-segment
    # partials nobody is watching cost 146.9 s on the 10-min retry (3b-2).
    # Fast arrival must skip partials and still commit segments + final.
    stub = server.StubTranscriber(full="internal")

    def scripted(audio: bytes) -> str:
        return "FINAL-TEXT"

    finalizer = ScriptedFinalizer(scripted)
    app = server.build_app({**CFG, "segments": True},  # default grace: fast trips
                           stub, finalizer=finalizer)
    srv = TestServer(app)
    await srv.start_server()
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        speech(45) + pcm(0.8) + speech(20))
        assert resp.status == 200
        assert not any("partial" in ln for ln in lines)   # nobody is watching
        segs = [ln["segment"] for ln in lines if "segment" in ln]
        assert len(segs) == 2                              # 45.8 s + 20 s tail
        assert segs[0]["end_s"] > 40                       # fast-mode min is 30 s
        assert lines[-1]["final"] == "FINAL-TEXT FINAL-TEXT"
    await srv.close()


@pytest.mark.asyncio
async def test_live_rate_stream_keeps_partials():
    # Guard for (e): paced live streaming (~1.25× real time) must NEVER
    # trip the arrival gate — V's words keep flowing.
    stub = server.StubTranscriber(
        texts=["live words"], full="x")

    async def paced(wav: bytes):
        for off in range(0, len(wav), int(0.1 * server.SR) * 2):
            yield wav[off:off + int(0.1 * server.SR) * 2]
            await asyncio.sleep(0.08)

    srv = await start_server(stub, {"segments": True, "seg_min_s": 2.0,
                                    "partial_cadence_s": 2.0})
    async with ClientSession() as client:
        async with client.post(
            f"http://{srv.host}:{srv.port}/v1/stt",
            data=paced(speech(2.5) + pcm(0.8) + speech(1.5)),
            headers={"Authorization": f"Bearer {CFG['token']}",
                     "Content-Type": "application/octet-stream"},
        ) as resp:
            assert resp.status == 200
            lines = [json.loads(ln) for ln in (await resp.text()).splitlines()
                     if ln]
        partials = [ln["partial"] for ln in lines if "partial" in ln]
        assert partials, f"live-rate stream lost its partials: {lines}"
    await srv.close()


def test_chunk_rms_is_pure_and_slice_safe():
    assert server.chunk_rms(pcm(0.02)) == 0.0            # silence
    assert server.chunk_rms(speech(0.02)) == 12288.0     # 0x3000 tone
    assert server.chunk_rms(speech(0.02) + b"\xff") == 12288.0  # odd byte
    assert server.chunk_rms(b"") == 0.0


# ── B12 config knobs ────────────────────────────────────────────────────────

def write_cfg(tmp_path, body: str) -> str:
    path = tmp_path / "stt.toml"
    path.write_text(body)
    return str(path)


def test_config_defaults_are_tail_mode(tmp_path):
    cfg = server.load_config(write_cfg(tmp_path, (
        '[whisper]\nenabled = true\ntoken = "t"\n'
    )))
    assert cfg["partials"] == "tail"
    assert cfg["partial_cadence_s"] == server.PARTIAL_CADENCE_S
    assert cfg["partial_stale_s"] == server.PARTIAL_STALE_S


def test_config_windows_mode_and_knobs(tmp_path):
    cfg = server.load_config(write_cfg(tmp_path, (
        '[whisper]\nenabled = true\ntoken = "t"\n'
        'partials = "windows"\npartial_cadence_s = 3.0\npartial_stale_s = 0.5\n'
    )))
    assert cfg["partials"] == "windows"
    assert cfg["partial_cadence_s"] == 3.0
    assert cfg["partial_stale_s"] == 0.5


def test_config_rejects_bad_partials_mode(tmp_path):
    with pytest.raises(SystemExit):
        server.load_config(write_cfg(tmp_path, (
            '[whisper]\nenabled = true\ntoken = "t"\npartials = "overlap"\n'
        )))


def test_config_rejects_tiny_cadence(tmp_path):
    with pytest.raises(SystemExit):
        server.load_config(write_cfg(tmp_path, (
            '[whisper]\nenabled = true\ntoken = "t"\npartial_cadence_s = 0.1\n'
        )))


# ── B10: finals must not carry chunk-boundary cuts ─────────────────────────

@pytest.mark.asyncio
async def test_final_is_full_buffer_decode_not_concatenated_cuts():
    # Regression for the live E2E evidence: window decodes cut words at
    # boundaries ('can you ch' / 'eck the…'). The final MUST be the clean
    # whole-buffer text; partials MAY contain the cuts (live view).
    cut_texts = ["Hey Karga, can you ch", "eck the Tailnet status", "and tell me"]
    stub = server.StubTranscriber(
        texts=cut_texts,
        full="Hey Karga, can you check the Tailnet status and tell me if it's healthy?",
    )
    srv = await start_server(stub, {"partials": "windows"})
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(5.0))  # 3 windows + tail
        assert resp.status == 200
        partial_text = " ".join(ln["partial"] for ln in lines if "partial" in ln)
        assert "ch" in partial_text  # cuts are allowed to appear live…
        final = lines[-1]
        assert set(final) == {"final"}
        assert final["final"] == (
            "Hey Karga, can you check the Tailnet status and tell me if it's healthy?"
        )
        assert "ch eck" not in final["final"]  # …but never in the final
        assert len(stub.seen_full) == 1
    await srv.close()


@pytest.mark.asyncio
async def test_final_falls_back_to_windows_when_full_decode_fails():
    stub = server.StubTranscriber(
        texts=["alpha beta", "gamma", ""], full_raises=True,
    )  # 3rd scripted text = the 0.5 s tail, decoded empty
    srv = await start_server(stub, {"partials": "windows"})
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(3.5))  # 2 windows + 0.5s tail
        assert resp.status == 200
        finals = [ln["final"] for ln in lines if "final" in ln]
        assert finals == ["alpha beta gamma"], "fallback = window concat + tail"
    await srv.close()


@pytest.mark.asyncio
async def test_empty_stream_final_is_empty_string():
    stub = server.StubTranscriber(full="ignored")
    srv = await start_server(stub)
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt", b"")
        assert resp.status == 200
        # ST3-3 §4: the limit line opens every stream now (additive); the
        # take body itself is still just one empty final.
        assert [ln for ln in lines if "limit" not in ln] == [{"final": ""}]
        assert stub.seen_full == []  # nothing to decode
    await srv.close()


# ── slow: real model checks (deselected by default) ────────────────────────

def slow_samples() -> Path:
    """Directory of real-speech clips for the slow model checks.

    Set KARGA_WHISPER_SAMPLES; the clip is not bundled, so the check is skipped
    when it is absent instead of failing on a missing file.
    """
    import os

    root = Path(os.environ.get("KARGA_WHISPER_SAMPLES") or "")
    if not (root / "short_ping.wav").exists():
        pytest.skip("set KARGA_WHISPER_SAMPLES to a folder containing short_ping.wav")
    return root


def wav_pcm(path: Path) -> bytes:
    """Raw PCM16 16k mono out of a WAV file."""
    import wave

    with wave.open(str(path), "rb") as w:
        assert w.getframerate() == server.SR and w.getnchannels() == 1
        return w.readframes(w.getnframes())


@pytest.mark.slow
@pytest.mark.asyncio
async def test_real_model_smoke():
    samples = slow_samples()
    t = server.WhisperTranscriber(str(Path(__file__).resolve().parent / "models"))
    srv = await start_server(t)
    async with ClientSession() as client:
        resp, lines = await ndjson_post(
            client, f"http://{srv.host}:{srv.port}/v1/stt",
            wav_pcm(samples / "short_ping.wav"))
        assert resp.status == 200
        assert lines and "final" in lines[-1]
        print("HEARD:", lines[-1])
    await srv.close()


@pytest.mark.slow
@pytest.mark.asyncio
async def test_real_model_final_matches_full_buffer_decode():
    """B10 fixture check with the real model: the FINAL line equals the
    model's whole-buffer decode of the same audio (ground truth from B8:
    short_ping.wav → 'Approve the rollout.'), and is free of the cut-word
    fragments that per-window decoding produces on this clip."""
    import wave

    samples = slow_samples()
    t = server.WhisperTranscriber(str(Path(__file__).resolve().parent / "models"))
    srv = await start_server(t)
    try:
        with wave.open(str(samples / "short_ping.wav"), "rb") as w:
            pcm_bytes = w.readframes(w.getnframes())
        async with ClientSession() as client:
            resp, lines = await ndjson_post(
                client, f"http://{srv.host}:{srv.port}/v1/stt", pcm_bytes)
            assert resp.status == 200
            final = lines[-1]["final"]
    finally:
        await srv.close()
    # B10 property: the streamed FINAL equals a direct whole-buffer decode
    # of the same PCM (exact wording varies with the flite voice; the
    # equivalence is what must hold — no window-concat cuts).
    assert final == t.transcribe_full(pcm_bytes), (final,)
    assert "  " not in final and final.strip() == final


# ── finals through a finalizer ──────────────────────────────────────────────

class FakeFinalizer:
    """Records the audio it got; returns scripted output or raises."""

    name = "fake-finalizer"

    def __init__(self, result: str = "", raises: bool = False):
        self.result = result
        self.raises = raises
        self.seen: list[bytes] = []

    def finalize(self, pcm: bytes) -> str:
        if self.raises:
            raise RuntimeError("final model down")
        self.seen.append(pcm)
        return self.result


class ScriptedFinalizer:
    """Answers from a function, standing in for the final model."""

    name = "scripted-finalizer"

    def __init__(self, transcribe):
        self._transcribe = transcribe

    def finalize(self, pcm: bytes) -> str:
        return self._transcribe(pcm)


@pytest.mark.asyncio
async def test_final_routes_through_the_finalizer_and_partials_stay_fw():
    # final == the finalizer's output verbatim; partials still stream from
    # the resident fw-small windows (B12). The finalizer gets exactly the
    # stream's PCM.
    stub = server.StubTranscriber(texts=["win one", "win two"])

    seen: list[bytes] = []

    def scripted(audio: bytes) -> str:
        seen.append(audio)
        return "Polished final."

    finalizer = ScriptedFinalizer(scripted)
    app = server.build_app(CFG, stub, finalizer=finalizer)
    srv = TestServer(app)
    await srv.start_server()
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt",
                                        pcm(3.5))  # 2 windows + tail
        assert resp.status == 200
        partials = [ln["partial"] for ln in lines if "partial" in ln]
        # fw path (B12): tick decode of [0,2s), then the stale-tail stop
        # decode of the whole 3.5 s — whole prefixes, not window concats
        assert partials == ["win one", "win two"]
        assert lines[-1] == {"final": "Polished final."}
        assert stub.seen_full == []  # internal decode NOT used
    await srv.close()

    # the finalizer got exactly the stream's PCM
    assert seen == [pcm(3.5)]


@pytest.mark.asyncio
async def test_finalizer_failure_falls_back_to_internal_b10():
    stub = server.StubTranscriber(texts=["w1"], full="internal full decode")
    fake = FakeFinalizer(raises=True)
    app = server.build_app(CFG, stub, finalizer=fake)
    srv = TestServer(app)
    await srv.start_server()
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt", pcm(1.6))
        assert resp.status == 200
        assert lines[-1] == {"final": "internal full decode"}
        assert len(stub.seen_full) == 1
    await srv.close()


@pytest.mark.asyncio
async def test_an_empty_final_from_the_finalizer_is_final():
    # "" from the finalizer means a guardrail filtered a hallucination, so
    # nothing is typed. That is FINAL, not a fallback trigger.
    stub = server.StubTranscriber(texts=["yeah yeah"], full="Yeah. Yeah. Yeah.")
    fake = FakeFinalizer(result="")
    app = server.build_app(CFG, stub, finalizer=fake)
    srv = TestServer(app)
    await srv.start_server()
    async with ClientSession() as client:
        resp, lines = await ndjson_post(client, f"http://{srv.host}:{srv.port}/v1/stt", pcm(1.6))
        assert resp.status == 200
        assert lines[-1] == {"final": ""}
        assert stub.seen_full == []  # internal decode NOT consulted
    await srv.close()



# ── OpenAI-compatible POST /v1/audio/transcriptions ──────────────────────────

def wav_blob(seconds: float = 1.0, rate: int = 16_000, channels: int = 1, width: int = 2) -> bytes:
    import io
    import wave as wavmod

    buf = io.BytesIO()
    with wavmod.open(buf, "wb") as w:
        w.setnchannels(channels)
        w.setsampwidth(width)
        w.setframerate(rate)
        w.writeframes(b"\x00" * int(rate * seconds * channels * width))
    return buf.getvalue()


async def transcribe_post(srv, blob: bytes | None, *, bearer: str = CFG["token"],
                          fields: dict | None = None) -> tuple[int, Any]:
    import aiohttp

    form = aiohttp.FormData()
    if blob is not None:
        form.add_field("file", blob, filename="clip.wav", content_type="audio/wav")
    for k, v in (fields or {}).items():
        form.add_field(k, v)
    async with ClientSession() as client, client.post(
        f"http://{srv.host}:{srv.port}/v1/audio/transcriptions",
        data=form, headers={"Authorization": f"Bearer {bearer}"},
    ) as resp:
        ctype = resp.headers.get("Content-Type", "")
        body = await resp.json() if ctype.startswith("application/json") else await resp.text()
        return resp.status, body


@pytest.mark.asyncio
async def test_transcriptions_json_returns_whole_buffer_text():
    stub = server.StubTranscriber(full="the backup failed")
    srv = await start_server(stub)
    status, body = await transcribe_post(srv, wav_blob(1.5), fields={"model": "whatever"})
    await srv.close()
    assert status == 200
    assert body == {"text": "the backup failed"}
    assert len(stub.seen_full) == 1 and len(stub.seen_full[0]) == server.SR * 2 * 1.5


@pytest.mark.asyncio
async def test_transcriptions_text_format_is_plain():
    srv = await start_server(server.StubTranscriber(full="plain words"))
    status, body = await transcribe_post(srv, wav_blob(0.5), fields={"response_format": "text"})
    await srv.close()
    assert status == 200 and body == "plain words"


@pytest.mark.asyncio
async def test_transcriptions_requires_bearer_token():
    srv = await start_server(server.StubTranscriber(full="x"))
    status, body = await transcribe_post(srv, wav_blob(0.5), bearer="not-the-token")
    await srv.close()
    assert status == 401
    assert body["error"]["message"] == "unauthorized"


@pytest.mark.asyncio
async def test_transcriptions_rejects_non_16k_mono_wav_without_converting():
    stub = server.StubTranscriber(full="x")
    srv = await start_server(stub)
    for blob in (wav_blob(0.5, rate=44_100), wav_blob(0.5, channels=2), wav_blob(0.5, width=1)):
        status, body = await transcribe_post(srv, blob)
        assert status == 400, body
        assert "16 kHz mono 16-bit" in body["error"]["message"]
    await srv.close()
    assert stub.seen_full == []  # nothing was decoded


@pytest.mark.asyncio
async def test_transcriptions_rejects_bad_fields_and_missing_file():
    srv = await start_server(server.StubTranscriber(full="x"))
    assert (await transcribe_post(srv, None))[0] == 400
    status, body = await transcribe_post(srv, wav_blob(0.5), fields={"language": "xx-klingon"})
    assert status == 400 and "unknown language" in body["error"]["message"]
    # every Whisper language is accepted now, region tags included
    assert (await transcribe_post(srv, wav_blob(0.5), fields={"language": "de"}))[0] == 200
    assert (await transcribe_post(srv, wav_blob(0.5), fields={"language": "tr-TR"}))[0] == 200
    status, body = await transcribe_post(srv, wav_blob(0.5), fields={"response_format": "srt"})
    assert status == 400
    status, body = await transcribe_post(srv, b"not a wav")
    assert status == 400 and "not a readable WAV" in body["error"]["message"]
    await srv.close()


@pytest.mark.asyncio
async def test_transcriptions_caps_audio_length(monkeypatch):
    monkeypatch.setattr(server, "MAX_AUDIO_S", 2.0)
    monkeypatch.setattr(server, "MAX_AUDIO_BYTES", server.BYTES_PER_SEC * 2)
    srv = await start_server(server.StubTranscriber(full="x"))
    status, body = await transcribe_post(srv, wav_blob(3.0))
    await srv.close()
    # 413: the upload itself is over the cap (the handler stops reading early)
    assert status == 413 and "longer than" in body["error"]["message"]


@pytest.mark.asyncio
async def test_transcriptions_engine_failure_is_500_and_content_free(caplog):
    stub = server.StubTranscriber(full_raises=True)
    srv = await start_server(stub)
    with caplog.at_level(logging.WARNING, logger="karga-whisper"):
        status, body = await transcribe_post(srv, wav_blob(0.5))
    await srv.close()
    assert status == 500 and body["error"]["message"] == "transcription failed"
    assert "simulated full-buffer failure" in caplog.text  # the error type is logged, not audio or text


# ── K51: setup chooses the model and thread count ─────────────────────────────


def test_model_and_threads_default_and_validate(tmp_path):
    d = server.load_config(write_cfg(tmp_path, '[whisper]\nenabled = true\ntoken = "t"\n'))
    assert (d["model"], d["cpu_threads"]) == ("small", 8)
    d = server.load_config(write_cfg(
        tmp_path, '[whisper]\nenabled = true\ntoken = "t"\nmodel = "large-v3-turbo"\ncpu_threads = 4\n'))
    assert (d["model"], d["cpu_threads"]) == ("large-v3-turbo", 4)
    for bad in ('model = "../x"', 'model = ""', "cpu_threads = 0", 'cpu_threads = "4"'):
        with pytest.raises(SystemExit):
            server.load_config(write_cfg(tmp_path, f'[whisper]\nenabled = true\ntoken = "t"\n{bad}\n'))



# ── Languages: auto detects once per take, a code fixes it ─────────────────────

class _FakeWhisper:
    """WhisperTranscriber.run without a model: scripted detections, and the language each call was given."""
    name = "fake"
    language = "auto"

    def __init__(self, detections):
        self.detections = list(detections)
        self.asked = []
        self.detects: list[int] = []  # the bytes each detect() was given

    def run(self, pcm, language):
        self.asked.append(language)
        lang, prob = self.detections.pop(0) if language is None else (language, 1.0)
        return "text", lang, prob

    def detect(self, pcm):
        self.detects.append(len(pcm))
        return self.detections.pop(0)


def tone(seconds: float, level: int = 8000) -> bytes:
    """A take's seconds of ±`level` samples: every 20 ms frame has exactly `level` for RMS, so it
    is speech at that level and never silence."""
    return array("h", [level, -level] * int(server.SR * seconds / 2)).tobytes()


def test_auto_locks_the_language_after_a_confident_four_seconds():
    base = _FakeWhisper([("tr", 0.9), ("tr", 0.95), ("de", 0.99)])
    take = server.WhisperTake(base, "auto")
    take.transcribe_pcm(tone(2.0))  # too short to trust
    take.transcribe_pcm(tone(4.0))  # locks tr
    take.transcribe_pcm(tone(5.0))
    take.transcribe_full(tone(5.0))
    assert base.asked == [None, None, "tr", "tr"]


def test_an_early_wrong_guess_does_not_lock_an_english_take():
    # 2026-11-26: English takes opened as Nynorsk at 0.60-0.74 and were decoded as Nynorsk to the end
    base = _FakeWhisper([("nn", 0.74), ("nn", 0.74), ("en", 0.9)])
    take = server.WhisperTake(base, "auto")
    take.transcribe_pcm(tone(2.0))
    take.transcribe_pcm(tone(4.0))  # still unsure: no lock
    assert take.language is None
    take.transcribe_pcm(tone(6.0))  # confident English locks
    assert take.language == "en"


def test_an_unsure_detection_does_not_lock_and_a_fixed_language_never_detects():
    base = _FakeWhisper([("en", 0.4), ("en", 0.5)])
    take = server.WhisperTake(base, "auto")
    for _ in range(2):
        take.transcribe_pcm(tone(3.0))
    assert take.language is None
    fake = _FakeWhisper([])
    fixed = server.WhisperTake(fake, "tr")
    fixed.transcribe_pcm(tone(0.01))
    assert fake.asked == ["tr"]


def test_language_codes_are_normalized_and_checked():
    assert server.normalize_language("auto") == "auto"
    assert server.normalize_language("") == "auto"
    assert server.normalize_language("en-US") == "en"
    assert server.normalize_language("TR") == "tr"
    assert server.normalize_language("klingon") is None
    assert server.normalize_language(3) is None


# ── Final model and vocabulary (2026-11-27, Wispr-Flow-like dictation) ────────────

def test_vocabulary_becomes_a_glossary_prompt_and_nothing_without_one():
    assert server.vocabulary_prompt(["Karga", " Hermes ", ""]) == "Glossary: Karga, Hermes."
    assert server.vocabulary_prompt([]) is None
    assert server.vocabulary_prompt(None) is None


def test_final_model_and_vocabulary_are_read_and_checked(tmp_path):
    d = server.load_config(write_cfg(tmp_path, '[whisper]\nenabled = true\ntoken = "t"\n'))
    assert (d["final_model"], d["final_cpu_threads"], d["vocabulary"]) == (None, 16, [])
    d = server.load_config(write_cfg(
        tmp_path, '[whisper]\nenabled = true\ntoken = "t"\nfinal_model = "large-v3-turbo"\n'
                  'final_cpu_threads = 12\nvocabulary = ["Karga", "Tailscale"]\n'))
    assert (d["final_model"], d["final_cpu_threads"], d["vocabulary"]) == ("large-v3-turbo", 12, ["Karga", "Tailscale"])
    for bad in ('final_model = "../x"', "final_cpu_threads = 0", 'vocabulary = "Karga"', 'vocabulary = [""]'):
        with pytest.raises(SystemExit):
            server.load_config(write_cfg(tmp_path, f'[whisper]\nenabled = true\ntoken = "t"\n{bad}\n'))


def test_the_final_model_detects_the_language_over_the_whole_take():
    base = _FakeWhisper([("en", 0.97)])
    final = server.FinalModelFinalizer(base)
    assert final.finalize(b"\0" * 64000) == "text"
    assert base.asked == [None], "no early guess is forced on the final pass"


def test_the_final_model_reuses_a_language_the_take_locked():
    base = _FakeWhisper([])
    final = server.FinalModelFinalizer(base)
    take = server.WhisperTake(_FakeWhisper([]), "auto")
    take.language = "tr"
    assert server.final_call(final, take, b"\0" * 32000) == "text"
    assert base.asked == ["tr"]


# ── 2026-12-02: far-field takes — the level, the phone's hint, and what a detection may fix ──────

def test_speech_level_is_the_loud_frames_and_zero_on_silence():
    assert server.speech_level(b"") == 0.0
    assert server.speech_level(pcm(3.0)) == 0.0  # digital silence
    assert server.speech_level(tone(3.0, 250)) == 0.0  # a noise floor under SILENCE_RMS
    assert server.speech_level(tone(3.0, 1000)) == 1000.0
    # the pauses do not pull the level down; two loud levels combine as an RMS
    mixed = tone(1.0, 1000) + pcm(2.0) + tone(1.0, 3000)
    assert server.speech_level(mixed) == pytest.approx(math.sqrt((1000.0 ** 2 + 3000.0 ** 2) / 2))
    # judged over the detector's window only, so a 15-minute final costs what a partial does
    assert server.speech_level(tone(30.0, 1000) + tone(60.0, 3000)) == 1000.0
    # an odd trailing byte and a short tail are tolerated
    assert server.speech_level(tone(1.0, 1000) + b"\x01") == 1000.0
    assert server.speech_level(tone(0.5, 1000) + tone(0.013, 3000)) == 1000.0


def test_level_gain_raises_quiet_speech_to_the_target_never_loud_audio_or_silence():
    low = server.LOW_SPEECH_RMS / 32768.0
    target = server.TARGET_SPEECH_RMS
    # silence, a noise floor or very low speech: nothing is raised
    assert server.level_gain(0.0, 0.0) == 1.0
    assert server.level_gain(low * 0.999, 0.1) == 1.0
    # quiet speech reaches the target: the gain is what that takes, and the
    # most it can be is the target over the gate (about 5.8), by construction
    assert server.level_gain(target / 4, 0.1) == pytest.approx(4.0)
    assert server.level_gain(low, 0.1) == pytest.approx(target / low)
    assert server.level_gain(low, 0.1) < 8.0
    # already at the target or louder: a no-op
    assert server.level_gain(target, 0.5) == 1.0
    assert server.level_gain(0.3, 0.99) == 1.0
    # the peak cap holds the gain down, and a take is never attenuated
    assert server.level_gain(target / 4, 0.3) == pytest.approx(server.PEAK_CAP / 0.3)
    assert server.level_gain(target / 4, 0.99) == 1.0
    assert server.level_gain(low, 0.0) == pytest.approx(target / low)  # no peak: the gain stands


def test_normalise_level_raises_a_quiet_take_and_leaves_silence_and_loud_audio_alone():
    np = pytest.importorskip("numpy")

    def run(raw: bytes):
        audio = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
        return audio, server.normalise_level(raw, audio, float(np.abs(audio).max()))

    def rms(audio) -> float:
        return float(np.sqrt((audio.astype(np.float64) ** 2).mean()))

    for untouched in (pcm(1.0), tone(1.0, 250), tone(1.0, 8000)):
        before, after = run(untouched)
        assert after is before, "silence, a noise floor and loud audio reach the model as they came"
    quiet, raised = run(tone(1.0, 1000))
    assert raised is not quiet
    assert rms(raised) == pytest.approx(server.TARGET_SPEECH_RMS, rel=1e-5)
    assert float(np.abs(raised).max()) <= server.PEAK_CAP
    # a quiet take with one loud sample: the cap holds the gain to what that sample allows
    clicked = tone(1.0, 1000)[:-2] + array("h", [16384]).tobytes()
    _, raised = run(clicked)
    assert float(np.abs(raised).max()) == pytest.approx(server.PEAK_CAP, rel=1e-5)
    assert rms(raised) < server.TARGET_SPEECH_RMS


class _Model:
    """faster-whisper's WhisperModel without the weights: what run() and detect() hand it."""

    def __init__(self, language="en", probability=0.9):
        self.language, self.probability = language, probability
        self.decoded: list[tuple[Any, dict]] = []
        self.detected: list[Any] = []

    def transcribe(self, audio, **options):
        self.decoded.append((audio.copy(), options))
        return iter([SimpleNamespace(text=" hello ")]), SimpleNamespace(
            language=self.language, language_probability=self.probability)

    def detect_language(self, audio=None, **_options):
        assert audio is not None, "the server always passes audio="
        self.detected.append(audio.copy())
        return self.language, self.probability, []


def _transcriber(model) -> server.WhisperTranscriber:
    t = server.WhisperTranscriber.__new__(server.WhisperTranscriber)
    t.name, t.language, t.prompt, t._model = "fake", "auto", None, model
    return t


def test_each_decode_hands_the_model_audio_at_the_target_level():
    np = pytest.importorskip("numpy")
    model = _Model(language="tr", probability=0.6)
    t = _transcriber(model)
    raw = tone(1.0, 1000)
    assert t.run(raw, "en") == ("hello", "tr", 0.6)
    audio, options = model.decoded[-1]
    assert float(np.sqrt((audio.astype(np.float64) ** 2).mean())) == pytest.approx(server.TARGET_SPEECH_RMS, rel=1e-5)
    assert options["language"] == "en" and options["vad_filter"] is False and options["beam_size"] == 1
    # the detector is given the same raised audio, in one pass of its own
    assert t.detect(raw) == ("tr", 0.6)
    assert float(np.sqrt((model.detected[-1].astype(np.float64) ** 2).mean())) == pytest.approx(
        server.TARGET_SPEECH_RMS, rel=1e-5)
    # loud audio reaches the model as it came
    t.run(tone(1.0, 8000), None)
    assert float(np.sqrt((model.decoded[-1][0].astype(np.float64) ** 2).mean())) == pytest.approx(
        8000 / 32768.0, rel=1e-5)
    # an odd trailing byte is dropped before the model sees it
    t.run(tone(1.0, 8000) + b"\x01", "en")
    assert model.decoded[-1][0].shape == (server.SR,)


def test_an_unsure_detection_with_a_hint_decodes_in_the_hint_and_never_locks():
    base = _FakeWhisper([("nn", 0.7)] * 2)
    take = server.WhisperTake(base, "auto", hint="en")
    assert (take.language, take.hint) == (None, "en")
    assert take.transcribe_pcm(tone(6.0)) == "text"
    take.transcribe_pcm(tone(8.0))
    assert base.detects == [len(tone(6.0)), len(tone(8.0))]  # detected first, every time: nothing is fixed
    assert base.asked == ["en", "en"]  # and decoded in the hint, never in its own guess
    assert take.language is None


def test_a_confident_detection_wins_over_the_hint_and_locks_the_take():
    base = _FakeWhisper([("tr", 0.9)])
    take = server.WhisperTake(base, "auto", hint="en")
    take.transcribe_pcm(tone(4.0))
    assert base.asked == ["tr"] and take.language == "tr"
    take.transcribe_pcm(tone(6.0))
    assert base.asked == ["tr", "tr"] and len(base.detects) == 1  # locked: no more detection passes


def test_a_short_hinted_take_spends_no_detection_pass():
    # 2026-12-04 paced trials: under the lock length no detection can be trusted, so the hint
    # decided already; the detection pass was 1.3 s a decode on the production model, on every
    # decode of a short take. The text is the hint's, as before.
    base = _FakeWhisper([("tr", 0.99)])
    take = server.WhisperTake(base, "auto", hint="en")
    assert take.transcribe_pcm(tone(3.9)) == "text"
    assert (base.detects, base.asked, take.language) == ([], ["en"], None)
    # long enough to be trusted: the detection runs and may lock, as before
    take.transcribe_pcm(tone(4.0))
    assert base.detects == [len(tone(4.0))] and base.asked == ["en", "tr"] and take.language == "tr"
    # without a hint a short take still detects: the detector's guess is all there is
    base = _FakeWhisper([("tr", 0.99)])
    assert server.WhisperTake(base, "auto").transcribe_pcm(tone(2.0)) == "text"
    assert base.asked == [None]


def test_a_confident_detection_on_very_quiet_speech_locks_nothing_with_or_without_a_hint(monkeypatch):
    # (c): a very quiet take is a low-SNR take, and 2026-11-26's wrong languages came at 0.85-0.96.
    # With a hint the decode goes to the hint; without one the detector's own guess is all there
    # is, but it still fixes nothing: the next decode detects again.
    for hint, asked in ((None, [None, None]), ("en", ["en", "en"])):
        base = _FakeWhisper([("nn", 0.95)] * 2)
        take = server.WhisperTake(base, "auto", hint)
        take.transcribe_pcm(tone(6.0, 200))
        take.transcribe_pcm(tone(8.0, 200))
        assert take.language is None, hint
        assert base.asked == asked
    # digital silence and a noise floor are not a language either, however confident
    for quiet in (pcm(5.0), tone(5.0, 290)):
        base = _FakeWhisper([("nn", 0.99)])
        take = server.WhisperTake(base, "auto")
        take.transcribe_pcm(quiet)
        assert take.language is None
    # the level is measured once the detector's window is complete, not again on every decode
    measured = []
    original = server.speech_level
    monkeypatch.setattr(server, "speech_level", lambda pcm: (measured.append(len(pcm)), original(pcm))[1])
    base = _FakeWhisper([("tr", 0.9)] * 4)
    take = server.WhisperTake(base, "auto", hint="en")
    for seconds in (30.0, 40.0, 50.0):
        take.transcribe_pcm(tone(seconds, 200))
    assert measured == [len(tone(30.0))]
    assert take.language is None and base.asked == ["en"] * 3


def test_the_final_model_follows_the_hint_unless_its_own_detection_is_trusted():
    base = _FakeWhisper([("nn", 0.7)])
    take = server.WhisperTake(_FakeWhisper([]), "auto", hint="en")
    assert server.final_call(server.FinalModelFinalizer(base), take, tone(5.0)) == "text"
    assert base.asked == ["en"] and base.detects == [len(tone(5.0))]
    # a confident detection is heard even on a take shorter than the partials' minimum...
    sure = _FakeWhisper([("tr", 0.9)])
    assert server.FinalModelFinalizer(sure).finalize(tone(2.0), None, "en") == "text"
    assert sure.asked == ["tr"]
    # ...but not on very quiet speech
    quiet = _FakeWhisper([("tr", 0.9)])
    server.FinalModelFinalizer(quiet).finalize(tone(5.0, 200), None, "en")
    assert quiet.asked == ["en"]
    # a locked take is decoded in its language with no detection, hint or not
    locked = server.WhisperTake(_FakeWhisper([]), "auto", hint="en")
    locked.language = "tr"
    plain = _FakeWhisper([])
    server.final_call(server.FinalModelFinalizer(plain), locked, tone(5.0))
    assert plain.asked == ["tr"] and plain.detects == []
    # and without a hint the final keeps detecting for itself, whatever its confidence
    bare = _FakeWhisper([("nn", 0.6)])
    assert server.FinalModelFinalizer(bare).finalize(tone(5.0)) == "text"
    assert bare.asked == [None] and bare.detects == []


class _TakeBackend(_FakeWhisper):
    """The fake as the app meets it: a backend whose takes are the server's own."""

    def __init__(self, detections):
        super().__init__(detections)
        self.takes: list[server.WhisperTake] = []

    def for_take(self, language=None, hint=None):
        take = server.WhisperTake(self, language or "auto", hint)
        self.takes.append(take)
        return take


@pytest.mark.asyncio
async def test_the_language_hint_reaches_the_take_and_an_unsure_take_decodes_in_it():
    backend = _TakeBackend([("nn", 0.7)] * 8)
    srv = await start_server(backend)
    async with ClientSession() as client:
        url = f"http://{srv.host}:{srv.port}/v1/stt"
        resp, lines = await ndjson_post(client, url + "?language=auto&language_hint=EN-us", tone(4.2))
        assert resp.status == 200 and lines[-1] == {"final": "text"}
    await srv.close()
    (take,) = backend.takes
    assert (take.hint, take.language) == ("en", None)
    # every decode decoded in the hint, never in its own unsure guess: the 2 s partial spends no
    # detection pass (too short to trust one), the 4 s partial and the stop tail detect first, and
    # the stop tail's decode is the final (2026-12-04)
    assert len(backend.detects) == 2 and backend.asked == ["en"] * 3


@pytest.mark.asyncio
async def test_a_fixed_language_ignores_the_hint_and_an_unknown_hint_is_dropped():
    backend = _TakeBackend([("nn", 0.6)] * 8)
    srv = await start_server(backend)
    async with ClientSession() as client:
        url = f"http://{srv.host}:{srv.port}/v1/stt"
        resp, _ = await ndjson_post(client, url + "?language=tr&language_hint=en", tone(1.0))
        assert resp.status == 200
        resp, _ = await ndjson_post(client, url + "?language_hint=klingon", tone(1.0))
        assert resp.status == 200
    await srv.close()
    fixed, unknown = backend.takes
    assert (fixed.language, fixed.hint) == ("tr", None)
    # one decode each: a 1 s take has no partial tick, and its stop decode is the final
    assert backend.asked == ["tr", None] and backend.detects == []
    assert (unknown.language, unknown.hint) == (None, None)
