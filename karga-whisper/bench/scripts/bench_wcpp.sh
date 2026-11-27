#!/usr/bin/env bash
# whisper.cpp CLI benchmark (B8). Each invocation is cold (CLI process loads
# the model); internal timings split load vs compute. 5 runs per clip.
# Writes results/wcpp_<model>.json (same schema as fw results for wer.py).
# The repository keeps no recordings (K64): whoever runs this records the
# clips first; see samples/.gitignore.
set -u
cd "$(dirname "$0")/.."
CLI=whisper.cpp/build/bin/whisper-cli
THREADS=${THREADS:-8}
MODEL=${1:?base|small}
RUNS=5

declare -a CLIPS=(
  brief1_approval brief2_slash brief3_background brief4_reminder
  brief5_terminal short_ping edge_silence edge_noise
)

# Every clip before anything is written: a missing one must not cost a recorded result.
for clip in "${CLIPS[@]}"; do
  f=samples/${clip}.wav
  if [ ! -f "$f" ]; then
    echo "no recording $f: the repository keeps none (K64). Record its line from scripts/texts.sh (silence or noise for the edge probes) as a 16 kHz mono PCM16 WAV with that name, then run again." >&2
    exit 1
  fi
done

OUT=results/wcpp_${MODEL}.json
TMP=$(mktemp)
echo "{" > "$OUT"
echo "\"engine\": \"whisper.cpp\", \"commit\": \"6e4ab85\", \"model\": \"$MODEL\", \"device\": \"cpu\", \"compute\": \"f16-ggml\", \"threads\": $THREADS," >> "$OUT"
echo "\"rows\": [" >> "$OUT"
first=1
for clip in "${CLIPS[@]}"; do
  f=samples/${clip}.wav
  wall=(); loads=(); totals=(); text=""
  for r in $(seq $RUNS); do
    timeout 120 /usr/bin/time -f "%e %M" -o /tmp/wcpp_time.txt \
      "$CLI" -m whisper.cpp/models/ggml-${MODEL}.bin -f "$f" \
      -t "$THREADS" -l en -bs 1 -nt > /tmp/wcpp_out.txt 2> /tmp/wcpp_err.txt
    rc=$?
    if [ $rc -ne 0 ]; then echo "RUN FAILED rc=$rc on $clip" >&2; break; fi
    read -r w rss < /tmp/wcpp_time.txt
    wall+=("$w"); rssmax=$(( ${rssmax:-0} > rss ? rssmax : rss ))
    l=$(grep -oP 'load time =\s+\K[0-9.]+' /tmp/wcpp_err.txt | tail -1)
    t=$(grep -oP 'total time =\s+\K[0-9.]+' /tmp/wcpp_err.txt | tail -1)
    loads+=("${l:-0}"); totals+=("${t:-0}")
    text=$(tr '\n' ' ' < /tmp/wcpp_out.txt | sed 's/  */ /g;s/^ //;s/ $//')
  done
  med=$(printf '%s\n' "${wall[@]}" | sort -n | awk '{a[NR]=$1} END{print (NR%2)?a[(NR+1)/2]:(a[NR/2]+a[NR/2+1])/2}')
  mx=$(printf '%s\n' "${wall[@]}" | sort -n | tail -1)
  lmed=$(printf '%s\n' "${loads[@]}" | sort -n | awk '{a[NR]=$1} END{print (NR%2)?a[(NR+1)/2]:(a[NR/2]+a[NR/2+1])/2}')
  tmed=$(printf '%s\n' "${totals[@]}" | sort -n | awk '{a[NR]=$1} END{print (NR%2)?a[(NR+1)/2]:(a[NR/2]+a[NR/2+1])/2}')
  dur=$(python3 -c "import sys, wave; w = wave.open(sys.argv[1]); print(round(w.getnframes() / w.getframerate(), 3))" "$f")
  [ $first -eq 0 ] && echo "," >> "$OUT"; first=0
  # python-safe json fragment via printf
  printf '  {"clip": "%s.wav", "runs": %d, "dur_s": %s, "median_s": %s, "p95_s(max,n<=5)": %s, "rtf": %s, "cold_load_s": %s, "compute_ms": %s, "text": %s}' \
    "$clip" "${#wall[@]}" "$dur" "$med" "$mx" "$(python3 -c "print(round($dur/$med,2))")" \
    "$(python3 -c "print(round($lmed/1000,3))")" "$(python3 -c "print(round(($tmed-$lmed),0))")" \
    "$(python3 -c "import json,sys; print(json.dumps(sys.argv[1]))" "$text")" >> "$OUT"
done
echo "" >> "$OUT"
echo "], \"peak_rss_mib\": $(python3 -c "print(round(${rssmax:-0}/1024,1))") }" >> "$OUT"
echo "wrote $OUT"
