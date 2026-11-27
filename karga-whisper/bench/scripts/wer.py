#!/usr/bin/env python3
"""Word Error Rate vs ground truth (B8). Word-level Levenshtein; lowercase,
punctuation stripped. Ground truth = flite TTS source text (keep in sync
with scripts/texts.sh). Usage: wer.py results/fw_base_int8_t8.json ...
"""
import json
import re
import sys

GROUND_TRUTH = {
    "brief1_approval.wav": "The deployment finished. Check the staging dashboard and approve the rollout if the error rate looks fine.",
    "brief2_slash.wav": "Start a fresh session for the pairing work and show me the session list.",
    "brief3_background.wav": "Summarize today's cron results and send me the table when it is ready.",
    "brief4_reminder.wav": "What is on my calendar tomorrow morning? Also queue a reminder for the dentist at nine.",
    "brief5_terminal.wav": "The wifi keeps dropping on the second floor. Open a terminal and run the diagnostic script from the tools folder.",
    "short_ping.wav": "Approve the rollout.",
}

EDGES = {"edge_silence.wav", "edge_noise.wav"}


def norm(s):
    return re.sub(r"[^a-z0-9 ]", "", s.lower()).split()


def wer(ref, hyp):
    r, h = norm(ref), norm(hyp)
    if not r:
        return 0.0 if not h else 1.0
    prev = list(range(len(h) + 1))
    for i, rw in enumerate(r, 1):
        cur = [i]
        for j, hw in enumerate(h, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (rw != hw)))
        prev = cur
    return prev[-1] / len(r)


def main():
    for path in sys.argv[1:]:
        with open(path) as f:
            data = json.load(f)
        wers = []
        print(f"\n== {path} ==")
        for row in data["rows"]:
            clip = row["clip"]
            if clip in EDGES:
                print(f"  {clip:26s} (not scored) -> {row['text']!r}")
                continue
            if clip not in GROUND_TRUTH:
                continue
            w = wer(GROUND_TRUTH[clip], row["text"])
            wers.append(w)
            print(f"  {clip:26s} WER {w*100:5.1f}%  -> {row['text']!r}")
        if wers:
            macro = sum(wers) / len(wers)
            print(f"  macro WER: {macro*100:.1f}%")
            data["macro_wer"] = round(macro, 4)
            with open(path, "w") as f:
                json.dump(data, f, indent=1)


if __name__ == "__main__":
    main()
