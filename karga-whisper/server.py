#!/usr/bin/env python3
"""karga-whisper — resident streaming STT server (B8 recommendation, B9 contract).

Topology decision (karga-core stays a bridge): faster-whisper is a
Python/CTranslate2 stack; embedding it in karga-core would mean FFI +
Python deps inside the bridge binary. Instead this is a small resident
process, tailnet-bound, token-authed, and the phone talks to it directly —
karga-core stays the pure agnostic WS bridge and is NOT in this data
path. Port 8905 (8902/8903/8904/9119 are taken).

HTTP contract:
  POST /v1/stt
    Authorization: Bearer <token from config.toml [whisper].token>
    Content-Type: application/octet-stream (chunked)
    Body: raw PCM16 mono 16 kHz
    Reply: application/x-ndjson — one JSON object per line:
      {"partial": "..."}   rolling transcript (only when it changed)
      {"final": "..."}     once, when the audio stream ends
      {"error": "..."}     then the request terminates
  GET /health
    {"ok": true, "service": "karga-whisper", "streams": <active>}

  Query string (both optional): ?language=auto|<code> fixes or detects the
  language (the configured one otherwise); ?language_hint=<code> is the
  phone's locale, used under "auto" when the detector is unsure.

Behavior (B12): partials decode the WHOLE prefix so far on a growing
cadence (default 2 s, then >= t/6 — bounded total work for long streams),
so the visible text converges toward the final text instead of being a
concatenation of context-free window cuts; one extra decode fires at stop
when the tail is stale (2026-12-04: with no final model configured, that
decode is the final — the same bytes are not decoded twice). Windows mode
(the B8/B9 path: fixed 1.5 s windows,
concatenated) stays as [whisper].partials="windows" for rollback. On stream
end the ENTIRE buffer goes through the finals chain (B10: cuts are
acceptable live, never in the final). Streams are capped
(default 2) with 503 + Retry-After; audio past 5 minutes is rejected with
an error line.

Auth model: a long random bearer token in config.toml (0600 file) — the
ed25519 challenge path exists to keep keys out of the WS bridge's memory;
for a local STT endpoint a per-service token is the simpler, equivalent
trust boundary on a tailnet-only bind. Tradeoff documented in the README.
"""

from __future__ import annotations

import asyncio
import hmac
import io
import json
import logging
import math
import os
import re
import sys
import time
import tomllib
import wave
from array import array
from pathlib import Path
from typing import TYPE_CHECKING, Protocol

from aiohttp import BodyPartReader, web

if TYPE_CHECKING:  # faster-whisper returns np arrays; the import stays out of the server's own paths
    import numpy as np

log = logging.getLogger("karga-whisper")

SR = 16_000
BYTES_PER_SEC = SR * 2  # PCM16 mono
WINDOW_S = 1.5
WINDOW_BYTES = int(BYTES_PER_SEC * WINDOW_S)
# ST3-3 long takes (docs/contracts/stt-long-takes.md): the cap ends CLEANLY
# with a final; segmentation bounds per-decode cost for any take length.
MAX_AUDIO_S = 900
MAX_AUDIO_BYTES = BYTES_PER_SEC * MAX_AUDIO_S

# Segmentation (contract §2) — close at a >=0.7 s energy pause once the open
# segment is >= 8 s; force-close at 20 s (at a >=0.3 s dip, hard at +0.3 s).
# Staged rollout: [whisper].segments defaults OFF; the PM enables it live.
SEGMENTS = False
SEGMENT_MIN_S = 8.0
SEGMENT_PAUSE_S = 0.7
SEGMENT_MAX_S = 20.0
SEGMENT_DIP_S = 0.3
SEGMENT_SPEECH_MIN_S = 0.3
# (a) ST3-3b-3: a segment with less above-floor audio than this is never
# finalised and emits no line — isolated silence hallucinates (3b-2
# battery). Floor evidence: edge_silence p99 = 0, briefs' speech p50
# ≥ 681 with 57–82 % of slices above the floor; silence_rms = 300
# separates them (edge_noise, p50 1671, deliberately counts as speech).
SEG_FAST_MIN_S = 30.0
SEG_FAST_MAX_S = 60.0
# (e) ST3-3b-3: audio arriving far above real time is a retry upload —
# nobody is watching. Skip open-segment partial decodes and widen the
# segment bounds so a 10-min retry lands in the ≤ 60 s budget (3b-2
# measured 146.9 s, dominated by 260 partial decodes).
FAST_RATE = 1.5
FAST_GRACE_S = 0.5  # start-up grace so paced 20 ms frames never trip
SILENCE_RMS = 300.0  # int16 RMS under this = silence (~-40 dBFS)
TICK_S = 10.0        # heartbeat when no line for this long (contract §3)
MAX_STREAMS = 2
DEFAULT_PORT = 8905

# B12 partial mode: "tail" (default) decodes the whole prefix on a cadence;
# "windows" is the B8/B9 rollback path.
PARTIALS = "tail"
PARTIAL_CADENCE_S = 2.0   # min seconds between tail decodes
PARTIAL_STALE_S = 0.1     # stop-time re-decode when the tail is staler
DEFAULT_MODEL = "small"
# "auto" detects per recording; a code ("en", "tr", …) fixes it. Whisper's own code list.
DEFAULT_LANGUAGE = "auto"
# 2026-11-26: at 2 s / 0.6, English takes locked as Norwegian Nynorsk (p 0.60-0.74), French, Swedish and Turkish,
# and the whole take was then decoded in that language. The same takes' English reached 0.85-0.96 by 4 s. Until a
# take locks, each decode (and the final one, over all the audio) detects again.
LANGUAGE_LOCK_S = 4.0   # seconds of audio before a detected language is trusted for the take
LANGUAGE_LOCK_P = 0.8   # and the detector's confidence it needs
# 2026-12-02: a very quiet take is a low-SNR take, and low-SNR audio detects the wrong language
# with confidence. A detection is never trusted to lock a take whose speech level is under this
# (int16 RMS of the frames that are not silence; ~-37 dBFS).
LOW_SPEECH_RMS = 450.0
# Each decode's audio is raised to this speech RMS first (a linear gain, capped): a phone's
# VOICE_RECOGNITION source has no gain of its own, so far-field speech can arrive very quiet
# (the app pre-gains it in software since K75; a client from before that, or another client,
# does not). Whisper's log-mel is normalised to each window's maximum, so the gain changes
# little for the model itself; it is what the detector, the VAD and a raw-level client are
# given. Already-loud audio is left exactly as it is, and so is silence and a noise floor:
# nothing is raised.
TARGET_SPEECH_RMS = 0.08   # -22 dBFS
PEAK_CAP = 0.95           # a raised sample never passes -0.4 dBFS
LEVEL_SAMPLES = int(SR * 0.02)  # the level is measured over 20 ms frames
# The detector hears the first 30 s window, so that is the span the level is judged over: the
# same answer for a partial and for a 15-minute final, and a bounded cost.
LEVEL_SECONDS = 30.0
DEFAULT_CPU_THREADS = 8


# ── Transcription backends ──────────────────────────────────────────────────

class WhisperBackend(Protocol):
    """What a take or a finalizer needs from a transcriber: a name for its log line, one
    decode, and the language over the detector's own window. WhisperTranscriber provides it
    with a resident model; the tests with a script."""

    name: str

    def run(self, pcm: bytes, language: str | None) -> tuple[str, str, float]: ...

    def detect(self, pcm: bytes) -> tuple[str, float]: ...


class WhisperTranscriber:
    """Resident faster-whisper, int8 on the CPU (B8). The model and thread count
    come from `[whisper]` (`karga setup` writes them, K51); `small` with 8
    threads stays the default for hand-written configs."""

    def __init__(self, model_dir: str, model: str = DEFAULT_MODEL,
                 cpu_threads: int = DEFAULT_CPU_THREADS, language: str = DEFAULT_LANGUAGE,
                 vocabulary: list[str] | None = None):
        import numpy as np  # noqa: F401 — faster-whisper returns np arrays
        from faster_whisper import WhisperModel

        self.name = f"faster-whisper/{model}-int8"
        self.language = language
        self.prompt = vocabulary_prompt(vocabulary)
        self._model = WhisperModel(
            model, device="cpu", compute_type="int8", cpu_threads=cpu_threads,
            download_root=model_dir,
        )

    def transcribe_pcm(self, pcm: bytes, language: str | None = None) -> str:
        return self.run(pcm, language)[0]

    def _audio(self, pcm: bytes) -> np.ndarray:
        import numpy as np

        # ST3-1: an odd trailing byte (a fractional cadence-tick slice or an
        # odd client chunk boundary) is half a sample — drop it instead of
        # raising out of np.frombuffer (the ST1-01 19-second wall).
        if len(pcm) % 2:
            pcm = pcm[:-1]
        audio = np.frombuffer(pcm, dtype=np.int16).astype(np.float32) / 32768.0
        peak = float(np.abs(audio).max()) if audio.size else 0.0
        return normalise_level(pcm, audio, peak)

    def detect(self, pcm: bytes) -> tuple[str, float]:
        """The language and its probability over the detector's own window (the first 30 s):
        one encoder pass and no decode, the same answer `transcribe` would detect by itself."""
        language, probability, _ = self._model.detect_language(audio=self._audio(pcm))
        return language, float(probability)

    def run(self, pcm: bytes, language: str | None) -> tuple[str, str, float]:
        """One decode. `language` None detects it (an extra encoder pass); returns
        (text, language, its probability)."""
        audio = self._audio(pcm)
        if language is None and self.language != "auto":
            language = self.language
        segments, info = self._model.transcribe(
            audio, language=language, beam_size=1, condition_on_previous_text=False,
            vad_filter=False, initial_prompt=self.prompt,
        )
        text = " ".join(s.text.strip() for s in segments).strip()
        return text, info.language, float(info.language_probability)

    def transcribe_full(self, pcm: bytes, language: str | None = None) -> str:
        """Whole-buffer pass for the FINAL line (B10): one clean decode of
        the complete utterance — no chunk-boundary artifacts. Same decoder
        settings as windows; the model sees full word context."""
        return self.transcribe_pcm(pcm, language)

    def for_take(self, language: str | None = None, hint: str | None = None) -> WhisperTake:
        return WhisperTake(self, language or self.language, hint)


class WhisperTake:
    """One recording's view of the model. With a fixed language every decode uses it. With
    "auto" the first confident decode of at least LANGUAGE_LOCK_S, at a speech level that
    carries a language, fixes the language for the rest of the take, so partials and the final
    pay for detection once, not on every pass, and a take never flips language halfway.

    With a `hint` (the phone's locale, 2026-12-02) a detection that is not trusted decodes in
    the hint's language instead of its own guess: low-SNR takes used to open as the wrong
    language. A confident detection still wins, and locks the take as before.

    [`transcribe_full`] is [`transcribe_pcm`] on the same bytes, so when no final model is
    configured the stop-time decode of the whole buffer already is the final (2026-12-04 paced
    trials: it was run twice)."""

    #: See the class docstring: the server runs one whole-buffer decode at the stop when this is set.
    full_is_pcm = True

    def __init__(self, base: WhisperBackend, language: str, hint: str | None = None):
        self._base = base
        self.language: str | None = None if language == "auto" else language
        self.hint: str | None = None
        if self.language is None and hint and hint != "auto":
            self.hint = hint
        self.name = base.name
        self._level: float | None = None  # the speech level, once the buffer covers the detector's window

    def transcribe_pcm(self, pcm: bytes) -> str:
        if self.language is not None:
            return self._base.run(pcm, self.language)[0]
        if self.hint is not None:
            if len(pcm) < LANGUAGE_LOCK_S * BYTES_PER_SEC:
                # Under the lock length no detection is trusted (detection_trusted needs LANGUAGE_LOCK_S
                # of audio), so the hint decides whatever a detection would say: the pass is not spent
                # (2026-12-04 paced trials: 1.3 s a decode on the production model, on every decode of
                # a short take). The text is the hint's, as before.
                return self._base.run(pcm, self.hint)[0]
            detected, prob = self._base.detect(pcm)
            if not self.trusted(pcm, prob):
                return self._base.run(pcm, self.hint)[0]
            self.language = detected
            return self._base.run(pcm, detected)[0]
        text, lang, prob = self._base.run(pcm, None)
        if self.trusted(pcm, prob):
            self.language = lang
        return text

    def transcribe_full(self, pcm: bytes) -> str:
        return self.transcribe_pcm(pcm)

    def trusted(self, pcm: bytes, prob: float) -> bool:
        """Whether this decode's detection may fix the take's language."""
        if len(pcm) < LEVEL_SECONDS * BYTES_PER_SEC:
            return detection_trusted(pcm, prob)
        if self._level is None:  # the first 30 s are all the detector hears, and they are complete now
            self._level = speech_level(pcm)
        return detection_trusted(pcm, prob, level=self._level)


class StubTranscriber:
    """Test double: deterministic text per window, no model load.

    `texts` script the per-window results; `full` scripts the whole-buffer
    result (B10 final path); `full_raises` forces the fallback path.
    """

    name = "stub"
    # The stub scripts the final separately from the prefix decodes (the B10 contract under test).
    full_is_pcm = False

    def __init__(self, texts: list[str] | None = None, full: str | None = None,
                 full_raises: bool = False):
        self.texts = texts or []
        self.full = full
        self.full_raises = full_raises
        self._n = 0
        self.seen_windows: list[bytes] = []
        self.seen_full: list[bytes] = []

    def transcribe_pcm(self, pcm: bytes) -> str:
        # ST3-1: same odd-byte tolerance as WhisperTranscriber — the stub
        # records what the decoder would actually receive (even buffers).
        if len(pcm) % 2:
            pcm = pcm[:-1]
        self.seen_windows.append(pcm)
        text = self.texts[self._n] if self._n < len(self.texts) else f"win{self._n}"
        self._n += 1
        return text

    def transcribe_full(self, pcm: bytes) -> str:
        if self.full_raises:
            raise RuntimeError("simulated full-buffer failure")
        self.seen_full.append(pcm)
        return self.full if self.full is not None else f"full{len(self.seen_full)}"


# ── Pure helpers (unit-tested) ──────────────────────────────────────────────

def take_windows(buf: bytearray, window_bytes: int = WINDOW_BYTES):
    """Consume complete windows off the front of `buf`; return them."""
    out = []
    while len(buf) >= window_bytes:
        out.append(bytes(buf[:window_bytes]))
        del buf[:window_bytes]
    return out


def chunk_rms(pcm: bytes) -> float:
    """RMS of PCM16 little-endian bytes; a trailing odd byte is ignored.

    Pure (no numpy) — the server stays import-light; called per 10 ms
    slice of incoming audio for ST3-3 §2 pause detection.
    """
    n = (len(pcm) // 2) * 2
    if not n:
        return 0.0
    total = 0
    for i in range(0, n, 2):
        v = pcm[i] | (pcm[i + 1] << 8)
        if v >= 32768:
            v -= 65536
        total += v * v
    return math.sqrt(total / (n // 2))


def stable_partial(prev: str | None, candidate: str) -> str | None:
    """Return the partial to emit, or None if it did not change."""
    candidate = candidate.strip()
    if candidate and candidate != (prev or "").strip():
        return candidate
    return None


# ── Level (2026-12-02) ──────────────────────────────────────────────────────

def pcm_samples(pcm: bytes) -> array:
    """PCM16 little-endian bytes as int16 samples in native order (a trailing odd byte dropped)."""
    samples = array("h")
    samples.frombytes(pcm[: (len(pcm) // 2) * 2])
    if sys.byteorder == "big":
        samples.byteswap()
    return samples


def speech_level(pcm: bytes) -> float:
    """The speech level of a take: the int16 RMS of its 20 ms frames that are not silence
    (under SILENCE_RMS), over the first LEVEL_SECONDS. 0.0 when no frame is above the floor.

    The loud parts set it and the pauses do not pull it down, so it says how loud the speech
    is, not how much of the take was speech. Pure Python and bounded by the detector's window:
    the same cost for a 2-second partial and a 15-minute final."""
    samples = pcm_samples(pcm)[: int(SR * LEVEL_SECONDS)]
    quiet = SILENCE_RMS ** 2 * LEVEL_SAMPLES  # a whole frame's energy at the silence floor
    energy = 0.0
    count = 0
    for start in range(0, len(samples) - LEVEL_SAMPLES + 1, LEVEL_SAMPLES):
        frame_energy = sum(v * v for v in samples[start:start + LEVEL_SAMPLES])
        if frame_energy >= quiet:
            energy += frame_energy
            count += LEVEL_SAMPLES
    return math.sqrt(energy / count) if count else 0.0


def level_gain(level: float, peak: float) -> float:
    """The gain quiet speech is raised by before a decode: what brings its RMS to
    TARGET_SPEECH_RMS, and never so much that a sample passes PEAK_CAP.

    1.0 (nothing is touched) for audio that is already at the target or louder, and for
    silence, a noise floor and very low speech (a level under LOW_SPEECH_RMS, the same line
    that decides whether a language may be trusted). So the gain runs from unity up to
    TARGET_SPEECH_RMS over LOW_SPEECH_RMS (about 5.8, +15 dB); the phone's own capture gain
    (K75) is what lifts far-field speech above that line. Whenever the peak cap would want
    less than unity the gain is 1.0 as well: a take is never attenuated."""
    if level < LOW_SPEECH_RMS / 32768.0:
        return 1.0
    gain = TARGET_SPEECH_RMS / level
    if peak > 0.0:
        gain = min(gain, PEAK_CAP / peak)
    return max(1.0, gain)


def normalise_level(pcm: bytes, audio: np.ndarray, peak: float) -> np.ndarray:
    """A decode's float audio with [level_gain] applied; the same array when the gain is 1."""
    gain = level_gain(speech_level(pcm) / 32768.0, peak)
    return audio if gain == 1.0 else audio * gain


def detection_trusted(pcm: bytes, prob: float, min_seconds: float = LANGUAGE_LOCK_S,
                      level: float | None = None) -> bool:
    """Whether a language detection may be believed: the detector's confidence, over enough
    audio, and at a speech level that carries one. `level` is a cached [speech_level]; None
    measures it."""
    if len(pcm) < min_seconds * BYTES_PER_SEC or prob < LANGUAGE_LOCK_P:
        return False
    return (speech_level(pcm) if level is None else level) >= LOW_SPEECH_RMS


# ── Finals ──────────────────────────────────────────────────────────────────

def vocabulary_prompt(vocabulary: list[str] | None) -> str | None:
    """The user's own words (names, products, jargon) as Whisper's initial prompt: it biases the
    spelling toward them, the way a dictation app's personal dictionary does (Wispr Flow). None
    without a vocabulary, so the decode is exactly as before."""
    words = [w.strip() for w in (vocabulary or []) if w and w.strip()]
    return ("Glossary: " + ", ".join(words) + ".") if words else None


class FinalModelFinalizer:
    """The final line from a second, larger resident model (2026-11-27: `small` keeps the live
    partials quick, `large-v3-turbo` gives the text that lands in the draft; 87 s of speech took
    5.8 s on 16 threads against 3.2 s for `small`). The language is detected over the whole take,
    which is far surer than the 4-second guess the partials lock (or the configured language)."""

    def __init__(self, transcriber: WhisperBackend):
        self._transcriber = transcriber
        self.name = transcriber.name

    def finalize(self, pcm: bytes, language: str | None = None, hint: str | None = None) -> str:
        # a take that locked its language with confidence skips the detection pass (an encoder
        # pass of its own: about a third of a short take's final); otherwise the model detects
        # over its 30-second window. With the phone's hint, a detection that is not trusted
        # decodes in the hint instead (2026-12-02); the whole take is heard here, so the
        # partials' minimum length does not apply.
        if language is None and hint and hint != "auto":
            detected, prob = self._transcriber.detect(pcm)
            language = detected if detection_trusted(pcm, prob, min_seconds=0.0) else hint
        return self._transcriber.run(pcm, language)[0]


def final_call(finalizer, take, pcm: bytes) -> str:
    """The finalizer on a take's audio, with the take's locked language (and its hint) when it has them."""
    if isinstance(finalizer, FinalModelFinalizer):
        return finalizer.finalize(pcm, getattr(take, "language", None), getattr(take, "hint", None))
    return finalizer.finalize(pcm)


# ── Config ──────────────────────────────────────────────────────────────────

def whisper_languages() -> set[str]:
    try:
        from faster_whisper.tokenizer import _LANGUAGE_CODES
        return set(_LANGUAGE_CODES)
    except Exception:  # noqa: BLE001 — tests without faster-whisper: the common codes
        return {"en", "tr", "de", "fr", "es", "it", "pt", "nl", "ru", "uk", "pl", "ar", "zh", "ja", "ko"}


def normalize_language(value) -> str | None:
    """'auto', or a Whisper code. Accepts region tags ('en-US' -> 'en'). None when unknown."""
    if not isinstance(value, str):
        return None
    code = value.strip().lower()
    if code in ("", "auto"):
        return "auto"
    code = code.split("-")[0].split("_")[0]
    return code if code in whisper_languages() else None


def load_config(path: str) -> dict:
    try:
        with open(path, "rb") as f:
            cfg = tomllib.load(f)
    except OSError as e:
        raise SystemExit(f"cannot read config {path}: {e}") from e
    section = cfg.get("whisper", {})
    if not section.get("enabled", False):
        raise SystemExit("[whisper] not enabled in config — refusing to start")
    token = section.get("token", "")
    if not token:
        raise SystemExit("[whisper] enabled but token is empty — refusing to start")
    host = cfg.get("bind", "127.0.0.1:0").rsplit(":", 1)[0]
    partials = section.get("partials", PARTIALS)
    if partials not in ("tail", "windows"):
        raise SystemExit(f"[whisper] partials must be 'tail' or 'windows', got {partials!r}")
    cadence = float(section.get("partial_cadence_s", PARTIAL_CADENCE_S))
    if cadence < 0.5:
        raise SystemExit(f"[whisper] partial_cadence_s must be >= 0.5, got {cadence}")
    stale = float(section.get("partial_stale_s", PARTIAL_STALE_S))
    if stale < 0.0:
        raise SystemExit(f"[whisper] partial_stale_s must be >= 0, got {stale}")
    # ST3-3 long-take knobs (docs/contracts/stt-long-takes.md)
    max_audio_s = float(section.get("max_audio_s", MAX_AUDIO_S))
    seg_min_s = float(section.get("seg_min_s", SEGMENT_MIN_S))
    seg_max_s = float(section.get("seg_max_s", SEGMENT_MAX_S))
    if not 0.0 < seg_min_s <= seg_max_s:
        raise SystemExit(f"[whisper] need 0 < seg_min_s <= seg_max_s, "
                         f"got {seg_min_s}/{seg_max_s}")
    model = section.get("model", DEFAULT_MODEL)
    if not isinstance(model, str) or not re.fullmatch(r"[A-Za-z0-9._-]{1,64}", model):
        raise SystemExit(f"[whisper] model must be a model name like 'small', got {model!r}")
    cpu_threads = section.get("cpu_threads", DEFAULT_CPU_THREADS)
    if not isinstance(cpu_threads, int) or not 1 <= cpu_threads <= 256:
        raise SystemExit(f"[whisper] cpu_threads must be 1..256, got {cpu_threads!r}")
    language = normalize_language(section.get("language", DEFAULT_LANGUAGE))
    if language is None:
        raise SystemExit(f"[whisper] language must be 'auto' or a Whisper language code, "
                         f"got {section.get('language')!r}")
    final_model = section.get("final_model")
    if final_model is not None and (not isinstance(final_model, str) or not re.fullmatch(r"[A-Za-z0-9._-]{1,64}", final_model)):
        raise SystemExit(f"[whisper] final_model must be a model name like 'large-v3-turbo', got {final_model!r}")
    final_threads = section.get("final_cpu_threads", 16)
    if not isinstance(final_threads, int) or not 1 <= final_threads <= 256:
        raise SystemExit(f"[whisper] final_cpu_threads must be 1..256, got {final_threads!r}")
    vocabulary = section.get("vocabulary", [])
    if not isinstance(vocabulary, list) or len(vocabulary) > 200 or not all(
            isinstance(w, str) and 0 < len(w.strip()) <= 64 for w in vocabulary):
        raise SystemExit("[whisper] vocabulary must be a list of up to 200 words or names (64 characters each)")
    return {
        "final_model": final_model,
        "final_cpu_threads": final_threads,
        "vocabulary": [w.strip() for w in vocabulary],
        "host": host,
        "model": model,
        "language": language,
        "cpu_threads": cpu_threads,
        "port": int(section.get("port", DEFAULT_PORT)),
        "token": token,
        "model_dir": section.get("model_dir", "models"),
        "partials": partials,                        # tail | windows (B12)
        "partial_cadence_s": cadence,
        "partial_stale_s": stale,
        "segments": bool(section.get("segments", SEGMENTS)),
        "seg_min_s": seg_min_s,
        "seg_pause_s": float(section.get("seg_pause_s", SEGMENT_PAUSE_S)),
        "seg_max_s": seg_max_s,
        "seg_dip_s": float(section.get("seg_dip_s", SEGMENT_DIP_S)),
        "silence_rms": float(section.get("silence_rms", SILENCE_RMS)),
        # ST3-3b-3 (a)/(e): silence gate + fast-arrival gate
        "seg_speech_min_s": float(
            section.get("seg_speech_min_s", SEGMENT_SPEECH_MIN_S)),
        "seg_fast_min_s": float(section.get("seg_fast_min_s", SEG_FAST_MIN_S)),
        "seg_fast_max_s": float(section.get("seg_fast_max_s", SEG_FAST_MAX_S)),
        "fast_grace_s": float(section.get("fast_grace_s", FAST_GRACE_S)),
        "tick_s": float(section.get("tick_s", TICK_S)),
        "max_audio_s": max_audio_s,
        "limit_warn_s": float(section.get("limit_warn_s", max_audio_s - 60.0)),
    }


# ── App ─────────────────────────────────────────────────────────────────────

def openai_error(status: int, message: str) -> web.Response:
    return web.json_response({"error": {"message": message, "type": "invalid_request_error"}}, status=status)


async def read_limited(part, limit: int) -> bytes | None:
    """Read a multipart part up to `limit` bytes; None when it is larger."""
    data = bytearray()
    while True:
        chunk = await part.read_chunk()
        if not chunk:
            return bytes(data)
        data.extend(chunk)
        if len(data) > limit:
            return None


def wav_to_pcm16_16k_mono(blob: bytes) -> bytes:
    """Validate a WAV upload and return its raw PCM16 frames. Never converts."""
    try:
        with wave.open(io.BytesIO(blob), "rb") as w:
            if w.getnchannels() != 1 or w.getsampwidth() != 2 or w.getframerate() != SR:
                raise ValueError("send 16 kHz mono 16-bit PCM WAV (other formats are not converted)")
            frames = w.readframes(w.getnframes())
    except (wave.Error, EOFError) as e:
        raise ValueError(f"not a readable WAV file: {e}") from e
    if len(frames) > MAX_AUDIO_BYTES:
        raise ValueError(f"audio longer than {MAX_AUDIO_S:.0f} s")
    return frames


def build_app(cfg: dict, transcriber, finalizer=None) -> web.Application:
    state = {"streams": 0, "lock": asyncio.Lock()}

    def authorized(request: web.Request) -> bool:
        auth = request.headers.get("Authorization", "")
        expected = "Bearer " + cfg["token"]
        return hmac.compare_digest(auth.encode(), expected.encode())

    async def health(_request: web.Request) -> web.Response:
        return web.json_response(
            {"ok": True, "service": "karga-whisper", "streams": state["streams"],
             "engine": transcriber.name,
             "finals": finalizer.name if finalizer else transcriber.name},
        )

    async def stt(request: web.Request) -> web.StreamResponse:
        started = time.monotonic()
        if not authorized(request):
            log.warning("stt request unauthorized from %s (%.2fs)",
                        request.remote, time.monotonic() - started)
            return web.json_response({"error": "unauthorized"}, status=401)
        async with state["lock"]:
            if state["streams"] >= MAX_STREAMS:
                log.warning("stt request rejected: stream cap (%d active)", state["streams"])
                resp = web.json_response({"error": "too many streams"}, status=503)
                resp.headers["Retry-After"] = "1"
                return resp
            state["streams"] += 1
        try:
            return await run_stream(request, transcriber, finalizer)
        finally:
            async with state["lock"]:
                state["streams"] -= 1

    async def run_stream(request: web.Request, transcriber, finalizer) -> web.StreamResponse:
        # One recording, one language: ?language=auto|<code>, else the configured one.
        if hasattr(transcriber, "for_take"):
            asked = request.query.get("language")
            lang = normalize_language(asked) if asked is not None else None
            # 2026-12-02: ?language_hint=<code> is the phone's locale (karga-core forwards
            # x-karga-language-hint); under "auto" an unsure detection decodes in it
            transcriber = transcriber.for_take(lang, normalize_language(request.query.get("language_hint")))
        # B0: one log line per request — status, duration, audio seconds.
        # NEVER the transcript text.
        # B0: one log line per request — status, duration, audio seconds.
        # NEVER the transcript text. ST3-3 §6 adds id/partials/segments/
        # final_ms to the same line.
        started = time.monotonic()
        status = "error"
        total = 0
        n_partials = 0
        n_segments = 0
        take_id = request.headers.get("X-Karga-Take", "-")
        seg_on = (cfg.get("partials", PARTIALS) == "tail"
                  and bool(cfg.get("segments", SEGMENTS)))
        max_audio_s = float(cfg.get("max_audio_s", MAX_AUDIO_S))
        warn_s = float(cfg.get("limit_warn_s", max_audio_s - 60.0))
        tick_s = float(cfg.get("tick_s", TICK_S))
        cap_bytes = int(max_audio_s * BYTES_PER_SEC)
        warn_bytes = int(warn_s * BYTES_PER_SEC)
        eof_at: float | None = None
        tick_task: asyncio.Task | None = None
        seg_worker: asyncio.Task | None = None
        last_line = time.monotonic()
        try:
            resp = web.StreamResponse(
                headers={"Content-Type": "application/x-ndjson", "Cache-Control": "no-store"}
            )
            await resp.prepare(request)

            async def send(obj: dict) -> None:
                nonlocal last_line, n_partials
                last_line = time.monotonic()
                if "partial" in obj:
                    n_partials += 1
                await resp.write((json.dumps(obj) + "\n").encode())

            async def heartbeat() -> None:
                # ST3-3 §3: no line for tick_s -> {"tick": audio_s}; old
                # clients ignore the payload, the bytes reset their read
                # timeout (ST1-06).
                try:
                    while True:
                        await asyncio.sleep(min(2.0, max(0.01, tick_s / 2)))
                        if time.monotonic() - last_line >= tick_s:
                            await send({"tick": round(total / BYTES_PER_SEC, 3)})
                except asyncio.CancelledError:
                    pass

            tick_task = asyncio.create_task(heartbeat())
            # ST3-3 §4: the limit goes out first so the app can show the
            # ceiling before V says a word; the cap ends CLEANLY, never an
            # error line.
            await send({"limit": {"at_s": max_audio_s, "warn_s": warn_s}})

            buf = bytearray()      # pending window bytes (windows mode)
            full = bytearray()     # entire stream, for the final re-transcribe (B10)
            texts: list[str] = []  # windows mode concat parts
            prev_partial: str | None = None
            loop = asyncio.get_running_loop()
            # B12 tail mode: the next audio-second mark at which the whole
            # prefix is re-decoded, and how much audio the last partial saw.
            next_tick = cfg.get("partial_cadence_s", PARTIAL_CADENCE_S)
            cadence = cfg.get("partial_cadence_s", PARTIAL_CADENCE_S)
            stale_s = cfg.get("partial_stale_s", PARTIAL_STALE_S)
            covered = 0.0
            capped = False
            warned = False

            if seg_on:
                # ── ST3-3 §2: long-take segmentation ─────────────────────
                # Audio is processed in 10 ms slices so closes and ticks
                # land at exact audio marks regardless of transport chunk
                # sizes (the Android app sends 20 ms frames; a retry POST can
                # arrive as one body). Only the open segment is resident
                # (~0.65 MB — flat for any take length); committed
                # segments final through the B10 chain (the final
                # model -> internal -> fw), in order, off the reader loop.
                open_seg = bytearray()
                seg_texts: list[str] = []
                silence_run = 0
                open_tick = cadence
                pause_b = int(cfg.get("seg_pause_s", SEGMENT_PAUSE_S) * BYTES_PER_SEC)
                dip_b = int(cfg.get("seg_dip_s", SEGMENT_DIP_S) * BYTES_PER_SEC)
                min_b = int(cfg.get("seg_min_s", SEGMENT_MIN_S) * BYTES_PER_SEC)
                max_b = int(cfg.get("seg_max_s", SEGMENT_MAX_S) * BYTES_PER_SEC)
                rms_floor = float(cfg.get("silence_rms", SILENCE_RMS))
                speech_min_b = int(
                    cfg.get("seg_speech_min_s", SEGMENT_SPEECH_MIN_S)
                    * BYTES_PER_SEC)
                fast_min_b = int(
                    cfg.get("seg_fast_min_s", SEG_FAST_MIN_S)
                    * BYTES_PER_SEC)
                fast_max_b = int(
                    cfg.get("seg_fast_max_s", SEG_FAST_MAX_S)
                    * BYTES_PER_SEC)
                grace_s = float(cfg.get("fast_grace_s", FAST_GRACE_S))
                speech_b = 0
                fast = False
                fast_t0 = time.monotonic()
                seg_q: asyncio.Queue = asyncio.Queue()
                # segments given to commit_worker whose text is not in
                # seg_texts yet
                commits_outstanding = 0

                async def finalise_segment(pcm_b: bytes, what: str) -> str:
                    if finalizer is not None:
                        try:
                            # "" is a VALID final (a guardrail filtered a
                            # hallucination loop); only exceptions fall back.
                            return await loop.run_in_executor(
                                None, final_call, finalizer, transcriber, pcm_b)
                        except Exception as e:  # noqa: BLE001 — best-effort path (ST3-1)
                            log.warning("%s: the final model failed (%s); "
                                        "falling back to the internal full decode",
                                        what, e)
                    try:
                        return await loop.run_in_executor(
                            None, transcriber.transcribe_full, pcm_b)
                    except Exception as e:  # noqa: BLE001 — best-effort path (ST3-1)
                        log.warning("%s: internal full decode failed (%s); "
                                    "falling back to fw decode", what, e)
                    try:
                        return await loop.run_in_executor(
                            None, transcriber.transcribe_pcm, pcm_b)
                    except Exception as e:  # noqa: BLE001 — best-effort path (ST3-1)
                        log.warning("%s: fw decode failed (%s); "
                                    "segment text lost", what, e)
                        return ""

                async def commit_worker() -> None:
                    nonlocal n_segments, commits_outstanding
                    while True:
                        item = await seg_q.get()
                        if item is None:
                            seg_q.task_done()
                            return
                        pcm_b, end_s = item
                        try:
                            text = await finalise_segment(
                                pcm_b, f"segment {n_segments}")
                            if text:
                                seg_texts.append(text)
                            await send({"segment": {
                                "i": n_segments, "text": text,
                                "end_s": round(end_s, 3)}})
                            n_segments += 1
                        finally:
                            # the segment's line is out: its words may be
                            # repeated in a partial
                            commits_outstanding -= 1
                            seg_q.task_done()

                seg_worker = asyncio.create_task(commit_worker())
                SLICE = 320  # 10 ms of PCM16 mono 16 kHz
                # Slices are cut from a carry buffer so they stay aligned to
                # the STREAM start: iter_any() yields chunks at arbitrary
                # byte offsets (odd ones included), and a one-byte shift
                # turns the 0x3000 speech tone into 0x0030 = 48 — under the
                # silence floor. Transport chunk sizes must never change
                # what the segmenter hears.
                pending = bytearray()

                async for chunk in request.content.iter_any():
                    if capped:
                        break
                    if not fast:
                        # (e): arrival far above real time = retry upload;
                        # the grace keeps paced 20 ms frames from tripping at
                        # stream start (or when a decode stall coalesces reads)
                        arrived = (total + len(pending) + len(chunk)) \
                            / BYTES_PER_SEC
                        if arrived > FAST_RATE * (
                                time.monotonic() - fast_t0 + grace_s):
                            fast = True
                    pending += chunk
                    while len(pending) >= SLICE:
                        sl = bytes(pending[:SLICE])
                        del pending[:SLICE]
                        if total + len(sl) > cap_bytes:
                            capped = True
                            break
                        total += len(sl)
                        open_seg += sl
                        if chunk_rms(sl) < rms_floor:
                            silence_run += len(sl)
                        else:
                            silence_run = 0
                            speech_b += len(sl)
                        olen = len(open_seg)
                        min_eff = max(min_b, fast_min_b if fast else 0)
                        max_eff = max(max_b, fast_max_b if fast else 0)
                        closed = (
                            (olen >= min_eff and silence_run >= pause_b)
                            or (olen >= max_eff
                                and (silence_run >= dip_b
                                     or olen >= max_eff + dip_b)))
                        if closed:
                            # (a): all-silent segments are never finalised,
                            # and emit no line — neither a silent mid-take
                            # pause nor a silent stop tail
                            if speech_b >= speech_min_b:
                                commits_outstanding += 1
                                await seg_q.put(
                                    (bytes(open_seg),
                                     total / BYTES_PER_SEC))
                            open_seg.clear()
                            silence_run = 0
                            speech_b = 0
                            open_tick = cadence
                            continue
                        if fast:
                            # (e): retry upload — skip the open-segment
                            # partial decode, nobody is watching it
                            continue
                        # Contract §1: a partial is the committed segments plus
                        # the open one's live decode. A commit still running
                        # has not added its words yet; a partial sent now
                        # would drop them from the screen. It waits for the
                        # commit, from a later slice: the loop itself does
                        # not wait.
                        if (olen >= int(open_tick * BYTES_PER_SEC)
                                and not commits_outstanding):
                            # open-segment partial (B12 tail semantics scoped
                            # to the segment; ST3-1: a failed decode never
                            # kills the take)
                            prefix = bytes(
                                open_seg[:int(open_tick * BYTES_PER_SEC)])
                            try:
                                decoded = await loop.run_in_executor(
                                    None, transcriber.transcribe_pcm, prefix)
                            except Exception as e:  # noqa: BLE001 — best-effort path (ST3-1)
                                log.warning("partial decode failed at %.1fs "
                                            "(%s); partial skipped",
                                            total / BYTES_PER_SEC, e)
                                decoded = None
                            if decoded is not None:
                                partial = stable_partial(
                                    prev_partial,
                                    " ".join(seg_texts + [decoded]).strip())
                                if partial is not None:
                                    prev_partial = partial
                                    await send({"partial": partial})
                            open_tick += max(cadence, open_tick / 6)
                        if not warned and total >= warn_bytes:
                            warned = True
                            await send({"limit": {"at_s": max_audio_s,
                                                  "warn_s": warn_s}})
                    if capped:
                        status = "limit"
                        break
                eof_at = time.monotonic()
                if pending:  # < 10 ms remainder — still V's audio
                    total += len(pending)
                    open_seg += pending
                    pending.clear()
                # stop: commit the open tail, drain the commits, join (§2:
                # stop -> final <= ~3 s — only the tail is finalised).
                # (a): a silent tail is dropped, not finalised.
                if open_seg and speech_b >= speech_min_b:
                    commits_outstanding += 1
                    await seg_q.put((bytes(open_seg),
                                     total / BYTES_PER_SEC))
                await seg_q.put(None)
                await seg_worker
                final = " ".join(seg_texts).strip()
                await send({"final": final})
                await resp.write_eof()
                status = "limit" if capped else "ok"
                return resp

            async for chunk in request.content.iter_any():
                total += len(chunk)
                buf += chunk
                full += chunk
                if not warned and total >= warn_bytes:
                    warned = True
                    await send({"limit": {"at_s": max_audio_s,
                                          "warn_s": warn_s}})
                if total >= cap_bytes:
                    # ST3-3 §4: clean end — break to the final chain; the
                    # cap is never an {"error"} line anymore.
                    capped = True
                    status = "limit"
                    break
                if cfg.get("partials", PARTIALS) == "windows":
                    for window in take_windows(buf):
                        text = await loop.run_in_executor(None, transcriber.transcribe_pcm, window)
                        texts.append(text)
                        partial = stable_partial(prev_partial, " ".join(t for t in texts if t))
                        if partial is not None:
                            prev_partial = partial
                            await send({"partial": partial})
                else:
                    # B12: decode the whole prefix on the cadence clock —
                    # partials converge toward the final text (no window
                    # cuts, no context-free case/punct hallucinations).
                    # The cadence grows (>= t/6) so total decode work stays
                    # bounded on long streams.
                    avail = len(full) / BYTES_PER_SEC
                    while avail >= next_tick:
                        prefix = bytes(full[:int(next_tick * BYTES_PER_SEC)])
                        # ST3-1: a failing partial decode must never kill the
                        # take — one warning, no partial, cadence still moves.
                        decoded: str | None = None
                        try:
                            decoded = await loop.run_in_executor(
                                None, transcriber.transcribe_pcm, prefix)
                        except Exception as e:  # noqa: BLE001 — best-effort path (ST3-1)
                            log.warning("partial decode failed at %.1fs (%s); partial skipped",
                                        next_tick, e)
                        if decoded is not None:
                            partial = stable_partial(prev_partial, decoded)
                            if partial is not None:
                                prev_partial = partial
                                await send({"partial": partial})
                        covered = next_tick
                        next_tick += max(cadence, next_tick / 6)
            eof_at = time.monotonic()
            # The stop-tail decode's text, when one ran: with no final model it already is the final.
            stop_text: str | None = None
            if (cfg.get("partials", PARTIALS) != "windows"
                    and not seg_on and full
                    and len(full) / BYTES_PER_SEC - covered > stale_s):
                # stop: one last whole-buffer partial when the tail is
                # stale, so the visible text is complete before the final
                # ST3-1: the stop-tail partial is best-effort too — a
                # failure skips the partial; the final chain still runs.
                decoded: str | None = None
                try:
                    decoded = await loop.run_in_executor(
                        None, transcriber.transcribe_pcm, bytes(full))
                except Exception as e:  # noqa: BLE001 — best-effort path (ST3-1)
                    log.warning("stop-tail partial decode failed (%s); partial skipped", e)
                stop_text = decoded
                if decoded is not None:
                    partial = stable_partial(prev_partial, decoded)
                    if partial is not None:
                        prev_partial = partial
                        await send({"partial": partial})

            # Stream ended — the final goes through the finalizer (the larger
            # final model, when one is configured). Fallback chain if it fails:
            # the B10 internal full-buffer decode, then the concatenated windows
            # (live artifacts, but text). Partials above stay on the resident
            # fw-small windows (B9).
            final: str | None = None
            if full:
                if finalizer is not None:
                    try:
                        # "" is a VALID final (a guardrail filtered a
                        # hallucination loop; nothing is typed);
                        # only an exception falls back to the internal path.
                        final = await loop.run_in_executor(
                            None, final_call, finalizer, transcriber, bytes(full))
                    except Exception as e:  # noqa: BLE001 — best-effort path (ST3-1)
                        log.warning("the final model failed (%s); falling back to the internal full decode", e)
                        final = None
                if final is None and stop_text is not None and getattr(transcriber, "full_is_pcm", False):
                    # No final model, and this transcriber's whole-buffer decode is the one that just ran
                    # for the stop partial: the same bytes through the same decoder give the same text, so
                    # it is not run again (2026-12-04 paced trials: that second decode was a third of a
                    # short take's wait after stop, more on a quiet one).
                    final = stop_text
                if final is None:
                    try:
                        final = await loop.run_in_executor(
                            None, transcriber.transcribe_full, bytes(full))
                    except Exception:  # noqa: BLE001 — best-effort path (ST3-1)
                        final = None
            if final is None:
                if buf and cfg.get("partials", PARTIALS) == "windows":
                    texts.append(await loop.run_in_executor(
                        None, transcriber.transcribe_pcm, bytes(buf)))
                if texts:
                    final = " ".join(t for t in texts if t).strip()
                else:
                    # tail mode's last resort: the last emitted partial
                    final = (prev_partial or "").strip()
            await send({"final": final})
            await resp.write_eof()
            status = "limit" if capped else "ok"
            return resp
        except asyncio.CancelledError:
            status = "aborted"
            raise
        except Exception:
            status = "aborted"
            raise
        finally:
            for t in (tick_task, seg_worker):
                if t is not None and not t.done():
                    t.cancel()
            # B0: exactly one line per request — status, duration, audio
            # seconds. NEVER the transcript text. ST3-3 §6 adds the take
            # id and the counters (final_ms = EOF -> final line).
            final_ms = (int((time.monotonic() - eof_at) * 1000)
                        if eof_at is not None else 0)
            log.info("stt request status=%s id=%s audio=%.1fs dur=%.2fs "
                     "partials=%d segments=%d final_ms=%d",
                     status, take_id, total / BYTES_PER_SEC,
                     time.monotonic() - started, n_partials, n_segments,
                     final_ms)

    async def transcriptions(request: web.Request) -> web.Response:
        """OpenAI-compatible `POST /v1/audio/transcriptions` (multipart).

        karga-core calls this; so can any client that speaks the OpenAI
        audio API. Input: WAV, mono PCM16, 16 kHz (other formats are rejected,
        not converted). Output: {"text": ...} or plain text. One request,
        one whole-buffer decode: no partials on this surface.
        """
        started = time.monotonic()
        if not authorized(request):
            log.warning("transcription unauthorized from %s", request.remote)
            return web.json_response({"error": {"message": "unauthorized"}}, status=401)
        if not request.content_type.startswith("multipart/form-data"):
            return openai_error(400, "expected multipart/form-data with a 'file' field")
        language = None
        response_format = "json"
        upload: bytes | None = None
        reader = await request.multipart()
        while True:
            part = await reader.next()
            if part is None:
                break
            if not isinstance(part, BodyPartReader):
                return openai_error(400, "nested multipart parts are not supported")
            if part.name == "file":
                upload = await read_limited(part, MAX_AUDIO_BYTES + 4096)
                if upload is None:
                    return openai_error(413, f"audio longer than {MAX_AUDIO_S:.0f} s")
            elif part.name == "language":
                language = (await part.text()).strip().lower()
            elif part.name == "response_format":
                response_format = (await part.text()).strip().lower()
            # 'model' is accepted for client compatibility and ignored: the
            # engine is whatever this server is configured with.
        if upload is None:
            return openai_error(400, "missing 'file' field")
        if response_format not in ("json", "text"):
            return openai_error(400, "response_format must be 'json' or 'text'")
        lang = normalize_language(language) if language else None
        if language and lang is None:
            return openai_error(400, f"unknown language {language!r}")
        try:
            pcm = wav_to_pcm16_16k_mono(upload)
        except ValueError as e:
            return openai_error(400, str(e))
        if state["streams"] >= MAX_STREAMS:
            resp = openai_error(503, "too many concurrent transcriptions")
            resp.headers["Retry-After"] = "1"
            return resp
        async with state["lock"]:
            state["streams"] += 1
        try:
            loop = asyncio.get_running_loop()
            take = transcriber.for_take(lang) if hasattr(transcriber, "for_take") else transcriber
            fn = finalizer.finalize if finalizer else take.transcribe_full
            try:
                text = await loop.run_in_executor(None, fn, pcm)
            except Exception as e:  # noqa: BLE001 — the server must answer; the text is never logged
                log.warning("transcription failed (%s)", e)
                return openai_error(500, "transcription failed")
        finally:
            async with state["lock"]:
                state["streams"] -= 1
        log.info("transcription status=200 audio=%.1fs dur=%.2fs",
                 len(pcm) / BYTES_PER_SEC, time.monotonic() - started)
        if response_format == "text":
            return web.Response(text=text, content_type="text/plain")
        return web.json_response({"text": text})

    app = web.Application()
    app.router.add_get("/health", health)
    app.router.add_post("/v1/stt", stt)
    app.router.add_post("/v1/audio/transcriptions", transcriptions)
    return app


def main() -> None:
    # B0: INFO to stderr (journald captures it); without this the last-resort
    # handler showed only WARNING+ — the empty journal.
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s %(levelname)s %(name)s %(message)s",
    )
    cfg_path = os.environ.get("KARGA_WHISPER_CONFIG",
                              str(Path.home() / ".config" / "karga" / "karga-whisper.toml"))
    cfg = load_config(cfg_path)
    transcriber = WhisperTranscriber(cfg["model_dir"], cfg["model"], cfg["cpu_threads"],
                                     cfg.get("language", DEFAULT_LANGUAGE), cfg.get("vocabulary"))
    finalizer = None
    if cfg.get("final_model"):
        finalizer = FinalModelFinalizer(WhisperTranscriber(
            cfg["model_dir"], cfg["final_model"], cfg["final_cpu_threads"],
            cfg.get("language", DEFAULT_LANGUAGE), cfg.get("vocabulary")))
        log.info("finals: %s on %d threads", finalizer.name, cfg["final_cpu_threads"])
    app = build_app(cfg, transcriber, finalizer)
    log.info("karga-whisper listening on %s:%s (%s)",
             cfg["host"], cfg["port"], transcriber.name)
    web.run_app(app, host=cfg["host"], port=cfg["port"], print=None)


if __name__ == "__main__":
    main()
