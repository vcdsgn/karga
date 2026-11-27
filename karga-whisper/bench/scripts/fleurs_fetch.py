import sys, tarfile, urllib.request, csv, json, os, io
out = sys.argv[1]; N = int(sys.argv[2])
base = "https://huggingface.co/datasets/google/fleurs/resolve/main/data/"
manifest = []
for lang in ["en_us", "tr_tr", "de_de"]:
    tsv = urllib.request.urlopen(base + f"{lang}/test.tsv", timeout=60).read().decode()
    refs = {}
    for row in csv.reader(io.StringIO(tsv), delimiter="\t", quoting=csv.QUOTE_NONE):
        if len(row) > 2: refs[row[1]] = row[2]   # file name -> raw transcription
    os.makedirs(f"{out}/{lang}", exist_ok=True)
    resp = urllib.request.urlopen(base + f"{lang}/audio/test.tar.gz", timeout=120)
    got = 0
    with tarfile.open(fileobj=resp, mode="r|gz") as tar:
        for m in tar:
            name = os.path.basename(m.name)
            if not m.isfile() or name not in refs: continue
            data = tar.extractfile(m).read()
            path = f"{out}/{lang}/{name}"
            open(path, "wb").write(data)
            manifest.append({"lang": lang[:2], "path": path, "ref": refs[name]})
            got += 1
            if got >= N: break
    resp.close()
json.dump(manifest, open(f"{out}/manifest.json", "w"), ensure_ascii=False, indent=1)
print(len(manifest))
