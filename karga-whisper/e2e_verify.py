"""B9 end-to-end verification: stream fixtures to the live karga-whisper.

Verifies the phone-path contract (HttpSttEngine behavior): chunked
octet-stream POST -> ndjson partials -> one final; auth; latency.

Run:  karga-whisper/.venv/bin/python karga-whisper/e2e_verify.py
Config: KARGA_WHISPER_CONFIG (same env var server.py honours); defaults to the
~/.config/karga/karga-whisper.toml. Point it at the live config (~/.config/karga/
karga.toml) to verify the running service.
"""
import asyncio
import json
import os
import sys
import time
import tomllib
import wave
from pathlib import Path

from aiohttp import ClientSession  # type: ignore[import]  # venv-only dep

sys.path.insert(0, str(Path(__file__).parent))
import server

CONFIG = Path(os.environ.get("KARGA_WHISPER_CONFIG") or Path.home() / ".config" / "karga" / "karga-whisper.toml")
SAMPLES = Path(os.environ.get("KARGA_WHISPER_SAMPLES") or Path(__file__).resolve().parent / "fixtures")
CHUNK = 8000  # 0.25 s of PCM16 mono 16k
CHUNK_DELAY_S = 0.0  # 0 = blast as fast as the socket allows


def host_and_token() -> tuple[str, str]:
    try:
        with open(CONFIG, "rb") as f:
            cfg = tomllib.load(f)
    except (OSError, tomllib.TOMLDecodeError) as e:
        raise SystemExit(f"cannot read config {CONFIG}: {e}") from e
    bind = cfg.get("bind", "127.0.0.1:8905")
    ip = bind.rsplit(":", 1)[0]
    return f"http://{ip}:{cfg["whisper"]['port']}", cfg["whisper"]["token"]


def wav_pcm(path: Path) -> bytes:
    with wave.open(str(path), "rb") as w:
        assert w.getframerate() == server.SR and w.getnchannels() == 1
        return w.readframes(w.getnframes())


async def run_case(session: ClientSession, host: str, token: str, name: str, pcm: bytes,
                   expect_keywords: list[str] | None = None) -> None:
    t0 = time.perf_counter()
    first_line_at: float | None = None
    partials: list[str] = []
    final: str | None = None

    async def gen():
        for i in range(0, len(pcm), CHUNK):
            yield pcm[i:i + CHUNK]
            if CHUNK_DELAY_S:
                await asyncio.sleep(CHUNK_DELAY_S)

    async with session.post(
        f"{host}/v1/stt",
        data=gen(),
        headers={"Authorization": f"Bearer {token}",
                 "Content-Type": "application/octet-stream"},
    ) as resp:
        if resp.status != 200:
            body = await resp.text()
            raise RuntimeError(f"{name}: HTTP {resp.status} {body[:200]}")
        async for raw in resp.content:
            try:
                line = json.loads(raw)
            except json.JSONDecodeError as e:
                raise RuntimeError(f"{name}: non-JSON stream line") from e
            if first_line_at is None:
                first_line_at = time.perf_counter() - t0
            if "partial" in line:
                partials.append(line["partial"])
            if "final" in line:
                final = line["final"]
                break
    elapsed = time.perf_counter() - t0
    dur = len(pcm) / (server.SR * 2)
    print(f"\n=== {name} ({dur:.1f}s audio)")
    print(f"  first ndjson line after {first_line_at:.2f}s")
    print(f"  partials: {len(partials)}")
    for p in partials[:3]:
        print(f"    {p!r}")
    print(f"  final after {elapsed:.2f}s (tail {elapsed - dur:.2f}s after audio end)")
    print(f"  FINAL: {final!r}")
    if expect_keywords:
        words = (final or "").lower()
        missing = [k for k in expect_keywords if k.lower() not in words]
        if missing:
            raise RuntimeError(f"{name}: keywords missing from final: {missing}")


async def main() -> int:
    host, token = host_and_token()
    async with ClientSession() as session:
        async with session.get(f"{host}/health", headers={"Authorization": f"Bearer {token}"}) as r:
            health = await r.json()
            print("health:", health)
            if not (health.get("ok") and health.get("service") == "karga-whisper"):
                raise RuntimeError(f"bad health: {health}")
        async with session.post(f"{host}/v1/stt", data=b"x",
                                headers={"Authorization": "Bearer nope"}) as r:
            print("bad token ->", r.status)
            if r.status != 401:
                raise RuntimeError(f"expected 401, got {r.status}")

        await run_case(session, host, token, "jfk (11.0s, streamed)",
                       wav_pcm(SAMPLES / "jfk_16k.wav"),
                       expect_keywords=["americans", "country"])
        # Extra clips are optional: any 16 kHz mono WAV dropped in KARGA_WHISPER_SAMPLES.
        for extra in sorted(SAMPLES.glob("*.wav")):
            if extra.name == "jfk_16k.wav":
                continue
            await run_case(session, host, token, f"{extra.stem} (extra clip)", wav_pcm(extra))
    print("\nE2E OK")
    return 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
