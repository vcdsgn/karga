#!/usr/bin/env python3
"""Paced trials for karga-whisper (performance plan, P1: "run paced quality/latency trials").

Audio goes in at recording speed, in 20 ms frames like the phone's, through the real
server.py — one process per mode (tail mode without and with segmentation) — with the
production model and thread count unless told otherwise. Per stream, on the client's clock:

  - the first useful partial (the first non-empty text): when it arrived and how far behind
    the audio it was;
  - EOF -> final: the phone's wait after its last frame;
  - the last partial before the stop: how much of the audio the visible text covered;
  - the final against the reference: WER and exact match;
  - the server's own log line (final_ms, partials), by take id;

and per mode the server process's peak RSS.

Material is public and reproducible (the repository keeps no recordings, K64): the JFK
fixture — whole, cut into its sentences with pauses, repeated, attenuated to -20/-30/-40 dBFS —
generated silence and a noise floor under the server's silence line, and FLEURS clips fetched
by scripts/fleurs_fetch.py (kept outside the tree; the folder is given with --fleurs).
Language variants: fixed (?language=), auto, auto with the phone's hint.

The mode order alternates per pass, after a warm-up. Nothing is asserted: the run prints its
table and writes JSON to bench/results/paced/<tag>.json.

Usage:
  karga-whisper/.venv/bin/python karga-whisper/bench/scripts/paced_trials.py \
      [--model large-v3-turbo] [--threads 8] [--passes 3] [--modes tail,segmented] \
      [--fleurs ~/.cache/karga-bench/fleurs] [--tag NAME] [--only short,full] [--final-model NAME]
"""
from __future__ import annotations

import argparse
import asyncio
import json
import os
import platform
import re
import secrets
import shlex
import socket
import statistics
import subprocess
import sys
import tempfile
import time
import unicodedata
import wave
from pathlib import Path

import numpy as np
from aiohttp import ClientSession

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
FIXTURE = ROOT / "fixtures" / "jfk_16k.wav"
RESULTS = ROOT / "bench" / "results" / "paced"
MODEL_DIR = ROOT / "bench" / "models"
SR, BYTES_PER_SEC = 16_000, 32_000
FRAME, FRAME_S = 640, 0.02  # the phone sends 20 ms frames
JFK_REF = ("And so, my fellow Americans: ask not what your country can do for you — "
           "ask what you can do for your country.")
LOG_LINE = re.compile(r"stt request status=(\S+) id=(\S+) audio=(\S+)s dur=(\S+)s "
                      r"partials=(\d+) segments=(\d+) final_ms=(\d+)")


def num(text: str, cast, default=None):
    """A number from a log field, or the default when it does not parse: a line is never worth a crash."""
    try:
        return cast(text)
    except (TypeError, ValueError):
        return default


# ── Material ────────────────────────────────────────────────────────────────

def wav_pcm(path: Path) -> bytes:
    with wave.open(str(path), "rb") as w:
        if (w.getframerate(), w.getnchannels(), w.getsampwidth()) != (SR, 1, 2):
            raise SystemExit(f"{path.name}: need 16 kHz mono PCM16")
        return w.readframes(w.getnframes())


def fleurs_pcm(path: Path) -> bytes:
    """A FLEURS clip in the server's format, by ffmpeg (the server rejects other formats; it never converts)."""
    try:
        return subprocess.check_output(
            ["ffmpeg", "-v", "error", "-i", str(path), "-f", "s16le", "-ac", "1", "-ar", str(SR), "-"])
    except (OSError, subprocess.CalledProcessError) as e:
        sys.exit(f"cannot decode {path.name} with ffmpeg: {e}")


def silence(seconds: float) -> bytes:
    return bytes(int(seconds * SR) * 2)


def noise(seconds: float, rms: float, seed: int = 7) -> bytes:
    rng = np.random.default_rng(seed)
    x = rng.standard_normal(int(seconds * SR)) * rms
    return np.clip(np.rint(x), -32768, 32767).astype(np.int16).tobytes()


def attenuate(pcm: bytes, db: float) -> bytes:
    x = np.frombuffer(pcm, np.int16).astype(np.float64) * 10 ** (db / 20)
    return np.clip(np.rint(x), -32768, 32767).astype(np.int16).tobytes()


def cut(pcm: bytes, a: float, b: float) -> bytes:
    return pcm[int(a * BYTES_PER_SEC):int(b * BYTES_PER_SEC)]


def join(*parts: bytes) -> bytes:
    return b"".join(parts)


def quietest(pcm: bytes, a: float, b: float) -> float:
    """The center of the quietest 100 ms between a and b seconds: a sentence boundary."""
    x = np.frombuffer(cut(pcm, a, b), np.int16).astype(np.float64)
    win = int(0.1 * SR)
    energy = np.convolve(x * x, np.ones(win) / win, mode="valid")
    return a + (int(energy.argmin()) + win // 2) / SR


def sentences(pcm: bytes) -> list[bytes]:
    """The JFK fixture's three sentences (its speech starts at 0.22 s; the boundaries are its quietest points)."""
    b1, b2 = quietest(pcm, 2.3, 3.3), quietest(pcm, 6.0, 7.2)
    return [cut(pcm, 0.22, b1), cut(pcm, b1, b2), cut(pcm, b2, 99.0)]


def material(fleurs: Path | None) -> list[dict]:
    jfk = wav_pcm(FIXTURE)
    s = sentences(jfk)
    refs = ["And so, my fellow Americans:", "ask not what your country can do for you —",
            "ask what you can do for your country."]
    out = [
        {"name": "short", "group": "short", "lang": "en", "pcm": s[0], "ref": refs[0]},
        {"name": "full", "group": "medium", "lang": "en", "pcm": jfk, "ref": JFK_REF},
        {"name": "long", "group": "long", "lang": "en",
         "pcm": join(*[x for _ in range(3) for x in (s[0], s[1], s[2], silence(0.35))]),
         "ref": " ".join([JFK_REF] * 3)},
        {"name": "pauses", "group": "pauses", "lang": "en",
         "pcm": join(s[0], silence(2.5), s[1], silence(3.0), s[2], silence(2.0)),
         "ref": " ".join(refs)},
        {"name": "quiet20", "group": "quiet", "lang": "en", "pcm": attenuate(jfk, -20), "ref": JFK_REF},
        {"name": "quiet30", "group": "quiet", "lang": "en", "pcm": attenuate(jfk, -30), "ref": JFK_REF},
        {"name": "quiet40", "group": "quiet", "lang": "en", "pcm": attenuate(jfk, -40), "ref": JFK_REF},
        {"name": "silence5", "group": "silence", "lang": "en", "pcm": silence(5.0), "ref": ""},
        {"name": "floor5", "group": "silence", "lang": "en", "pcm": noise(5.0, 120), "ref": ""},
    ]
    if fleurs:
        manifest = fleurs / "manifest.json"
        if not manifest.is_file():
            sys.exit(f"no {manifest.name} in {fleurs}: run scripts/fleurs_fetch.py <folder> 3 first "
                     "(the clips stay outside the tree, K64)")
        try:
            with open(manifest, encoding="utf-8") as f:
                clips = json.load(f)
        except (OSError, ValueError) as e:
            sys.exit(f"cannot read {manifest}: {e}")
        for i, it in enumerate(clips):
            # the clip's language folder and name, inside the folder given: the manifest never picks a path
            clip = fleurs / Path(it["path"]).parent.name / Path(it["path"]).name
            out.append({"name": f"fleurs-{it['lang']}-{i % 3 + 1}", "group": f"fleurs-{it['lang']}",
                        "lang": str(it["lang"])[:2], "pcm": fleurs_pcm(clip), "ref": str(it["ref"])})
    return out


VARIANTS = {"fixed": "{lang}", "auto": None, "hint": "{lang}"}  # name -> ?language_hint template


def query(variant: str, lang: str) -> str:
    if variant == "fixed":
        return f"?language={lang}"
    if variant == "hint":
        return f"?language=auto&language_hint={lang}"
    return "?language=auto"


def variants_for(m: dict) -> list[str]:
    return ["auto", "hint"] if m["group"] == "silence" else ["fixed", "auto", "hint"]


# ── Scoring ─────────────────────────────────────────────────────────────────

def norm(text: str, lang: str) -> list[str]:
    text = unicodedata.normalize("NFKC", text)
    if lang == "tr":
        text = text.replace("İ", "i").replace("I", "ı")
    text = text.lower()
    text = "".join(" " if unicodedata.category(c).startswith(("P", "S")) else c for c in text)
    return text.split()


def wer(ref: str, hyp: str, lang: str) -> tuple[int, int]:
    r, h = norm(ref, lang), norm(hyp, lang)
    if not r:
        return (1 if h else 0), 1
    d = list(range(len(h) + 1))
    for i, rw in enumerate(r, 1):
        prev, d[0] = d[0], i
        for j, hw in enumerate(h, 1):
            prev, d[j] = d[j], min(d[j] + 1, d[j - 1] + 1, prev + (rw != hw))
    return d[len(h)], len(r)


# ── Servers ─────────────────────────────────────────────────────────────────

class Server:
    def __init__(self, mode: str, args, tmp: Path):
        self.mode = mode
        self.token = secrets.token_urlsafe(24)
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            self.port = s.getsockname()[1]
        self.url = f"http://127.0.0.1:{self.port}"
        cfg = tmp / f"whisper-{mode}.toml"
        cfg.write_text(
            f'bind = "127.0.0.1:{self.port}"\n\n[whisper]\nenabled = true\ntoken = "{self.token}"\n'
            f'port = {self.port}\nmodel_dir = "{MODEL_DIR}"\nmodel = "{args.model}"\n'
            f"cpu_threads = {args.threads}\nlanguage = \"auto\"\npartials = \"tail\"\n"
            f"segments = {'true' if mode == 'segmented' else 'false'}\n"
            + (f'final_model = "{args.final_model}"\n' if args.final_model else ""))
        self.log_path = tmp / f"whisper-{mode}.log"
        env = dict(os.environ, KARGA_WHISPER_CONFIG=str(cfg), PYTHONUNBUFFERED="1")
        # the shell owns the log file: the server's stderr for the whole run
        self.proc = subprocess.Popen(
            ["sh", "-c", f'exec "{sys.executable}" "{ROOT / "server.py"}" >> {shlex.quote(str(self.log_path))} 2>&1'],
            cwd=ROOT, env=env)

    async def ready(self, session: ClientSession) -> None:
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline:
            if self.proc.poll() is not None:
                raise SystemExit(f"{self.mode}: server exited with {self.proc.returncode}")
            try:
                async with session.get(f"{self.url}/health") as r:
                    if r.status == 200:
                        body = await r.json()
                        print(f"  {self.mode}: {body}", flush=True)
                        return
            except OSError:
                pass
            await asyncio.sleep(0.5)
        raise SystemExit(f"{self.mode}: not ready after 180 s")

    def peak_rss_kib(self) -> int:
        try:
            with open(f"/proc/{self.proc.pid}/status", encoding="utf-8") as f:
                for line in f:
                    if line.startswith("VmHWM:"):
                        return num(line.split()[1], int, 0)
        except OSError:
            return 0  # the process is gone: no peak to report
        return 0

    def log_lines(self) -> dict[str, dict]:
        out = {}
        try:
            with open(self.log_path, encoding="utf-8", errors="replace") as f:
                lines = f.readlines()
        except OSError:
            return out  # no log, no server-side numbers; the client's own timings stand
        for line in lines:
            m = LOG_LINE.search(line)
            if m:
                out[m.group(2)] = {"status": m.group(1), "audio_s": num(m.group(3), float),
                                   "dur_s": num(m.group(4), float), "partials": num(m.group(5), int, 0),
                                   "segments": num(m.group(6), int, 0), "final_ms": num(m.group(7), int)}
        return out

    def stop(self) -> None:
        self.proc.terminate()
        try:
            self.proc.wait(10)
        except subprocess.TimeoutExpired:
            self.proc.kill()


# ── One stream ──────────────────────────────────────────────────────────────

async def stream(session: ClientSession, server: Server, take: str, pcm: bytes, q: str,
                 paced: bool = True) -> dict:
    state = {"sent": 0, "eof": None, "start": None}
    frames = [pcm[i:i + FRAME] for i in range(0, len(pcm), FRAME)]

    async def body():
        state["start"] = time.monotonic()
        for k, chunk in enumerate(frames):
            if paced:
                delay = state["start"] + k * FRAME_S - time.monotonic()
                if delay > 0:
                    await asyncio.sleep(delay)
            state["sent"] += len(chunk)
            yield chunk
        state["eof"] = time.monotonic()

    lines: list[dict] = []
    status = None
    async with session.post(f"{server.url}/v1/stt{q}", data=body(),
                            headers={"Authorization": f"Bearer {server.token}",
                                     "Content-Type": "application/octet-stream",
                                     "X-Karga-Take": take}) as resp:
        status = resp.status
        if status != 200:
            text = await resp.text()
            return {"status": status, "error": text[:200], "lines": lines}
        async for raw in resp.content:
            now = time.monotonic()
            try:
                obj = json.loads(raw)
            except json.JSONDecodeError:
                obj = {"undecodable": raw[:80].decode("utf-8", "replace")}
            lines.append({"at_ms": round((now - state["start"]) * 1000, 1),
                          "audio_s": round(state["sent"] / BYTES_PER_SEC, 3), **obj})
    return {"status": status, "lines": lines,
            "eof_ms": round((state["eof"] - state["start"]) * 1000, 1) if state["eof"] else None}


def first_useful(lines: list[dict]) -> dict | None:
    for ln in lines:
        if ln.get("partial", "").strip():
            return {"at_ms": ln["at_ms"], "audio_s": ln["audio_s"],
                    "behind_ms": round(ln["at_ms"] - ln["audio_s"] * 1000, 1), "text": ln["partial"]}
    return None


def summarize(rec: dict) -> None:
    lines = rec["lines"]
    final_at = next((ln["at_ms"] for ln in lines if "final" in ln), None)
    rec["final"] = next((ln["final"] for ln in lines if "final" in ln), None)
    rec["eof_to_final_ms"] = (round(final_at - rec["eof_ms"], 1)
                              if final_at is not None and rec["eof_ms"] is not None else None)
    rec["first"] = first_useful(lines)
    pre = [ln for ln in lines if "partial" in ln and rec["eof_ms"] and ln["at_ms"] < rec["eof_ms"]]
    rec["pre_stop"] = ({"audio_s": pre[-1]["audio_s"], "text": pre[-1]["partial"]} if pre else None)
    rec["partials"] = sum(1 for ln in lines if "partial" in ln)
    rec["segments"] = [{"end_s": ln["segment"]["end_s"], "text": ln["segment"]["text"],
                        "at_ms": ln["at_ms"]} for ln in lines if "segment" in ln]
    rec["ticks"] = sum(1 for ln in lines if "tick" in ln)
    rec["errors"] = [ln["error"] for ln in lines if "error" in ln]
    if rec["final"] is not None:
        e, n = wer(rec["ref"], rec["final"], rec["lang"])
        rec["wer_errors"], rec["wer_words"] = e, n
        rec["exact"] = norm(rec["ref"], rec["lang"]) == norm(rec["final"], rec["lang"])
    rec["false_text"] = bool(rec["group"] == "silence" and (rec["final"] or "").strip())


# ── The run ─────────────────────────────────────────────────────────────────

def med(values: list) -> float | None:
    values = [v for v in values if v is not None]
    return round(statistics.median(values), 1) if values else None


def table(records: list[dict], modes: list[str]) -> None:
    groups = sorted({r["group"] for r in records}, key=lambda g: ["short", "medium", "long", "pauses", "quiet",
                                                                   "silence", "fleurs-en", "fleurs-tr", "fleurs-de"].index(g))
    print("\nmode       group       n   first partial   behind   EOF→final ms   pre-stop covered   WER%   exact")
    for mode in modes:
        for g in groups:
            rs = [r for r in records if r["mode"] == mode and r["group"] == g and r.get("final") is not None]
            if not rs:
                continue
            first = med([r["first"]["at_ms"] if r["first"] else None for r in rs])
            behind = med([r["first"]["behind_ms"] if r["first"] else None for r in rs])
            eof = med([r["eof_to_final_ms"] for r in rs])
            covered = med([r["pre_stop"]["audio_s"] / r["audio_s"] if r["pre_stop"] else 0.0 for r in rs])
            errs = sum(r["wer_errors"] for r in rs)
            words = sum(r["wer_words"] for r in rs)
            exact = sum(1 for r in rs if r["exact"])
            if g == "silence":
                print(f"{mode:10}  {g:11} {len(rs):>3}   "
                      f"{'false text in ' + str(sum(r['false_text'] for r in rs)) + ' of ' + str(len(rs)):>48}")
                continue
            print(f"{mode:10}  {g:11} {len(rs):>3}   "
                  f"{(str(first) + ' ms') if first is not None else 'none':>13}  "
                  f"{(str(behind) + ' ms') if behind is not None else '-':>6}  {eof!s:>12}   "
                  f"{covered*100 if covered is not None else 0:15.0f}%   {100*errs/max(words,1):5.1f}   "
                  f"{exact}/{len(rs)}")
    print("\nWER% by language and variant (all modes):")
    for mode in modes:
        for lang in ("en", "tr", "de"):
            row = []
            for v in ("fixed", "auto", "hint"):
                rs = [r for r in records if r["mode"] == mode and r["lang"] == lang and r["variant"] == v
                      and r["group"] != "silence" and r.get("final") is not None]
                if rs:
                    row.append(f"{v} {100*sum(r['wer_errors'] for r in rs)/max(sum(r['wer_words'] for r in rs),1):5.1f} "
                               f"(exact {sum(r['exact'] for r in rs)}/{len(rs)})")
            print(f"  {mode:10} {lang}: " + "   ".join(row))


async def run(args) -> tuple[list[dict], dict[str, int]]:
    """The trials: every stream in every pass. Returns the records and each server's peak RSS."""
    modes = args.modes.split(",")
    mats = material(Path(args.fleurs).expanduser() if args.fleurs else None)
    if args.only:
        keep = tuple(args.only.split(","))
        mats = [m for m in mats if m["name"].startswith(keep)]
    if args.quick:
        mats = [m for m in mats if m["name"] in ("short", "full", "silence5", "fleurs-de-1")]
    items = [(m, v) for m in mats for v in variants_for(m)]
    print(f"{args.model} int8, {args.threads} threads; modes {modes}; {len(items)} streams per pass, "
          f"{args.passes} passes; {sum(m['pcm'].__len__() for m, _ in items)/BYTES_PER_SEC:.0f} s of audio per pass "
          f"and mode", flush=True)
    records: list[dict] = []
    with tempfile.TemporaryDirectory(prefix="karga-paced-") as tmp:
        servers = {}
        async with ClientSession() as session:
            try:
                for mode in modes:
                    servers[mode] = Server(mode, args, Path(tmp))
                for mode in modes:  # load in parallel: the warm-up is what is timed, not the start
                    await servers[mode].ready(session)
                for mode in modes:
                    print(f"warm-up {mode}", flush=True)
                    r = await stream(session, servers[mode], f"warm-{mode}-1", mats[0]["pcm"], "?language=auto", paced=False)
                    if r["status"] != 200:
                        raise SystemExit(f"warm-up failed: {r}")
                    r = await stream(session, servers[mode], f"warm-{mode}-2", mats[0]["pcm"], "?language=auto")
                for p in range(args.passes):
                    order = modes if p % 2 == 0 else modes[::-1]
                    print(f"pass {p + 1}/{args.passes} (order {', '.join(order)})", flush=True)
                    for i, (m, v) in enumerate(items):
                        for mode in order:
                            take = f"{args.tag}-{mode}-p{p}-{i:03d}"
                            rec = {"mode": mode, "pass": p, "material": m["name"], "group": m["group"],
                                   "lang": m["lang"], "variant": v, "ref": m["ref"],
                                   "audio_s": round(len(m["pcm"]) / BYTES_PER_SEC, 2)}
                            r = await stream(session, servers[mode], take, m["pcm"], query(v, m["lang"]))
                            rec.update(r)
                            rec["take"] = take
                            if r["status"] == 200:
                                summarize(rec)
                            records.append(rec)
                            f = rec.get("first")
                            print(f"  {mode:9} {m['name']:14} {v:5}  first "
                                  f"{(str(f['at_ms']) + ' ms') if f else 'none':>9}  EOF→final "
                                  f"{str(rec.get('eof_to_final_ms')) + ' ms':>9}  partials {rec.get('partials', 0):>2}"
                                  f"  WER {100*rec.get('wer_errors', 0)/max(rec.get('wer_words', 1), 1):5.1f}"
                                  f"  {'EXACT' if rec.get('exact') else ''}", flush=True)
                own = {mode: servers[mode].log_lines() for mode in modes}  # the servers' lines, by take id
                for rec in records:
                    rec["server"] = own[rec["mode"]].get(rec["take"])
                peaks = {mode: servers[mode].peak_rss_kib() for mode in modes}
            finally:
                for s in servers.values():
                    s.stop()
    table(records, modes)
    return records, peaks


def cpu_name() -> str:
    cpu = platform.processor() or "?"
    try:
        with open("/proc/cpuinfo", encoding="utf-8") as f:
            return next((line.split(":", 1)[1].strip() for line in f if line.startswith("model name")), cpu)
    except OSError:
        return cpu  # not Linux: the platform's own description


def write_report(args, records: list[dict], peaks: dict[str, int]) -> Path:
    out = {"model": args.model, "compute": "int8", "threads": args.threads,
           "modes": args.modes.split(","), "final_model": args.final_model, "passes": args.passes,
           "cpu": cpu_name(), "cores": os.cpu_count(), "kernel": platform.release(),
           "server_peak_rss_kib": peaks,
           "material": "the JFK fixture (public), derived in code; FLEURS test clips (public) via "
                       "scripts/fleurs_fetch.py; generated silence and noise",
           "records": records}
    RESULTS.mkdir(parents=True, exist_ok=True)
    path = RESULTS / f"{args.tag}.json"
    try:
        with open(path, "w", encoding="utf-8") as f:
            json.dump(out, f, ensure_ascii=False, indent=1)
    except OSError as e:
        sys.exit(f"cannot write {path}: {e}")
    return path


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--model", default="large-v3-turbo", help="the production model by default")
    ap.add_argument("--threads", type=int, default=8)
    ap.add_argument("--final-model", default=None, help="[whisper].final_model, when one is configured")
    ap.add_argument("--passes", type=int, default=3)
    ap.add_argument("--modes", default="tail,segmented", help="tail | segmented | windows")
    ap.add_argument("--fleurs", default=None, help="the folder scripts/fleurs_fetch.py filled")
    ap.add_argument("--tag", default=time.strftime("paced-%Y%m%d-%H%M"))
    ap.add_argument("--only", default=None, help="material name prefixes to keep")
    ap.add_argument("--quick", action="store_true", help="one short subset, to try the harness")
    args = ap.parse_args()
    records, peaks = asyncio.run(run(args))
    path = write_report(args, records, peaks)
    print(f"\nwrote {path.relative_to(ROOT) if path.is_relative_to(ROOT) else path}; "
          f"server peak RSS KiB {peaks}")


if __name__ == "__main__":
    main()
