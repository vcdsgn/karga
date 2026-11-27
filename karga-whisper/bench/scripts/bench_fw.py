#!/usr/bin/env python3
"""faster-whisper benchmark runner (B8).

One process per (model, compute, threads) config: measures model load
(cold, from a fresh process), then warm per-clip transcription 5x.
Greedy decoding (beam_size=1) — matches live-dictation usage. Writes JSON
to results/. A soft deadline aborts cleanly (shared box, time-boxed runs).

The repository keeps no recordings (K64): whoever runs this records the
clips first; see samples/.gitignore.
"""
import json
import os
import resource
import statistics
import subprocess
import sys
import time

SAMPLES = os.path.join(os.path.dirname(__file__), "..", "samples")
RESULTS = os.path.join(os.path.dirname(__file__), "..", "results")
RUNS = 5

SCORED = [
    "brief1_approval.wav",
    "brief2_slash.wav",
    "brief3_background.wav",
    "brief4_reminder.wav",
    "brief5_terminal.wav",
    "short_ping.wav",
]
LATENCY_ONLY: list[str] = []  # clips with no reference text would go here: timed, not scored
EDGE = ["edge_silence.wav", "edge_noise.wav"]  # behavior probes

# The repository keeps no recordings (K64): whoever runs the benchmark records the clips first.
MISSING = ("no recording {} in {}: the repository keeps none (K64). Record its line from "
           "scripts/texts.sh (silence or noise for the edge probes) as a 16 kHz mono PCM16 WAV "
           "with that name, then run again.")


def clip_dur(path):
    out = subprocess.check_output(
        ["ffprobe", "-v", "error", "-show_entries", "format=duration",
         "-of", "csv=p=0", path], text=True).strip()
    return float(out)


def main():
    model_size = sys.argv[1]          # "base" | "small"
    compute = sys.argv[2]             # "int8"
    threads = int(sys.argv[3])
    deadline = time.monotonic() + 600  # hard-ish budget for this config
    tag = f"fw_{model_size}_{compute}_t{threads}"
    missing = [n for n in SCORED + LATENCY_ONLY + EDGE if not os.path.isfile(os.path.join(SAMPLES, n))]
    if missing:
        sys.exit(MISSING.format(missing[0], os.path.normpath(SAMPLES)))

    from faster_whisper import WhisperModel
    t0 = time.perf_counter()
    model = WhisperModel(model_size, device="cpu", compute_type=compute,
                         cpu_threads=threads, download_root="models/")
    load_s = time.perf_counter() - t0

    rows = []
    for name in SCORED + LATENCY_ONLY + EDGE:
        path = os.path.join(SAMPLES, name)
        times, text = [], None
        for _ in range(RUNS):
            if time.monotonic() > deadline:
                text = (text or "") + " [DEADLINE-ABORT]"
                break
            t0 = time.perf_counter()
            segments, _ = model.transcribe(path, language="en", beam_size=1,
                                           vad_filter=False, condition_on_previous_text=False)
            text = " ".join(s.text.strip() for s in segments).strip()
            times.append(time.perf_counter() - t0)
        if not times:
            continue
        med = statistics.median(times)
        rows.append({
            "clip": name, "runs": len(times), "dur_s": round(clip_dur(path), 3),
            "median_s": round(med, 4), "p95_s(max,n<=5)": round(max(times), 4),
            "rtf": round(clip_dur(path) / med, 2), "text": text,
        })
        print(f"{tag} {name}: median {med:.3f}s rtf {rows[-1]['rtf']}", flush=True)

    rss_mib = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024
    out = {"engine": "faster-whisper", "version": "1.2.1/ct2-4.8.2",
           "model": model_size, "device": "cpu", "compute": compute,
           "threads": threads, "cold_load_s": round(load_s, 3),
           "peak_rss_mib": round(rss_mib, 1), "rows": rows}
    os.makedirs(RESULTS, exist_ok=True)
    with open(os.path.join(RESULTS, tag + ".json"), "w") as f:
        json.dump(out, f, indent=1)
    print(json.dumps({k: v for k, v in out.items() if k != "rows"}, indent=1))


if __name__ == "__main__":
    main()
