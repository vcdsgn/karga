"""One engine, one process: load time, per-language WER, speed (x real time) and peak memory, at fixed threads."""
import sys, json, time, resource, unicodedata, re, glob, os
engine, model, threads, mode, manifest, out = sys.argv[1], sys.argv[2], int(sys.argv[3]), sys.argv[4], sys.argv[5], sys.argv[6]
import soundfile as sf, numpy as np

def norm(text, lang):
    text = unicodedata.normalize("NFKC", text)
    if lang == "tr":
        text = text.replace("İ", "i").replace("I", "ı")
    text = text.lower()
    text = "".join(" " if unicodedata.category(c).startswith(("P", "S")) else c for c in text)
    return text.split()

def wer(ref, hyp):
    d = list(range(len(hyp) + 1))
    for i, r in enumerate(ref, 1):
        prev, d[0] = d[0], i
        for j, h in enumerate(hyp, 1):
            prev, d[j] = d[j], min(d[j] + 1, d[j - 1] + 1, prev + (r != h))
    return d[len(hyp)], len(ref)

t0 = time.perf_counter()
if engine == "fw":
    from faster_whisper import WhisperModel
    m = WhisperModel(model, device="cpu", compute_type="int8", cpu_threads=threads)
    def run(audio, lang):
        segs, info = m.transcribe(audio, language=(lang if mode == "given" else None), beam_size=1,
                                  condition_on_previous_text=False)
        return " ".join(s.text for s in segs), info.language
else:
    import sherpa_onnx as so
    f = lambda pat: glob.glob(os.path.join(model, pat))[0]
    if engine == "parakeet":
        rec = so.OfflineRecognizer.from_transducer(encoder=f("encoder*.onnx"), decoder=f("decoder*.onnx"), joiner=f("joiner*.onnx"),
                                                   tokens=f("tokens.txt"), num_threads=threads, model_type="nemo_transducer")
    elif engine == "omni":
        rec = so.OfflineRecognizer.from_omnilingual_asr_ctc(model=f("model*.onnx"), tokens=f("tokens.txt"), num_threads=threads)
    elif engine == "qwen3":
        rec = so.OfflineRecognizer.from_qwen3_asr(conv_frontend=f("conv_frontend.onnx"), encoder=f("encoder*.onnx"),
                                                  decoder=f("decoder*.onnx"), tokenizer=os.path.join(model, "tokenizer"),
                                                  num_threads=threads, max_new_tokens=256)
    def run(audio, lang):
        s = rec.create_stream(); s.accept_waveform(16000, audio); rec.decode_stream(s)
        return s.result.text, ""
load = time.perf_counter() - t0
items = json.load(open(manifest))
per = {}
detected_wrong = 0
for it in items:
    audio, sr = sf.read(it["path"], dtype="float32")
    if audio.ndim > 1: audio = audio.mean(axis=1)
    t = time.perf_counter(); text, det = run(audio, it["lang"]); dt = time.perf_counter() - t
    if det and det != it["lang"]: detected_wrong += 1
    e, n = wer(norm(it["ref"], it["lang"]), norm(text, it["lang"]))
    p = per.setdefault(it["lang"], {"err": 0, "words": 0, "audio": 0.0, "decode": 0.0, "samples": []})
    p["err"] += e; p["words"] += n; p["audio"] += len(audio) / 16000; p["decode"] += dt
    if len(p["samples"]) < 2: p["samples"].append({"ref": it["ref"], "hyp": text.strip()})
res = {"engine": engine, "model": os.path.basename(model.rstrip("/")), "mode": mode, "threads": threads, "load_s": round(load, 1),
       "peak_rss_mib": resource.getrusage(resource.RUSAGE_SELF).ru_maxrss // 1024, "lang_misdetected": detected_wrong,
       "langs": {k: {"wer": round(100 * v["err"] / max(v["words"], 1), 1), "x_realtime": round(v["audio"] / v["decode"], 1), "samples": v["samples"]} for k, v in per.items()}}
json.dump(res, open(out, "w"), ensure_ascii=False, indent=1)
print(json.dumps({k: v for k, v in res.items() if k != "langs"}), {k: (v["wer"], v["x_realtime"]) for k, v in res["langs"].items()})
