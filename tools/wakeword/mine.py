# SPDX-License-Identifier: GPL-3.0-or-later
"""Hard negatives from openWakeWord's whole ACAV100M feature file, streamed: nothing of the 17 GB
is kept but the windows a classifier scores over a threshold.

    python mine.py classifier.npz out.f16 [threshold] [cap]
"""
import os
import sys
import urllib.request

import numpy as np

URL = ("https://huggingface.co/datasets/davidscripka/openwakeword_features/resolve/main/"
       "openwakeword_features_ACAV100M_2000_hrs_16bit.npy")
N, W, H = 5625000, 16 * 96 * 2, 128
CHUNK = 100000

clf = np.load(sys.argv[1])
out = sys.argv[2]
thr = float(sys.argv[3]) if len(sys.argv) > 3 else 0.02
cap = int(sys.argv[4]) if len(sys.argv) > 4 else 600000
layers = len([k for k in clf.files if k.startswith("w")])


def score(x):
    h = x.reshape(len(x), -1).astype(np.float32)
    for j in range(layers):
        h = h @ clf[f"w{j}"].T + clf[f"b{j}"]
        if f"g{j}" in clf.files:
            mu = h.mean(1, keepdims=True)
            h = (h - mu) / np.sqrt(((h - mu) ** 2).mean(1, keepdims=True) + 1e-5) * clf[f"g{j}"] + clf[f"be{j}"]
        h = np.maximum(h, 0) if j < layers - 1 else 1 / (1 + np.exp(-np.clip(h, -60, 60)))
    return h[:, 0]


kept = 0
done = set()
if os.path.exists(out + ".done"):
    done = {int(x) for x in open(out + ".done").read().split()}
with open(out, "ab") as f, open(out + ".done", "a") as log:
    for s in range(0, N, CHUNK):
        if s in done:
            continue
        e = min(N, s + CHUNK)
        for attempt in range(5):
            try:
                req = urllib.request.Request(URL, headers={"Range": f"bytes={H + s * W}-{H + e * W - 1}"})
                data = urllib.request.urlopen(req, timeout=120).read()
                if len(data) == (e - s) * W:
                    break
            except OSError as err:
                print("retry", s, err, flush=True)
        else:
            print("gave up at", s, flush=True)
            continue
        x = np.frombuffer(data, np.float16).reshape(-1, 16, 96)
        sc = np.concatenate([score(x[i:i + 20000]) for i in range(0, len(x), 20000)])
        hard = x[sc > thr]
        f.write(hard.tobytes())
        f.flush()
        log.write(f"{s}\n")
        log.flush()
        kept += len(hard)
        print(f"{e}/{N}: kept {len(hard)} (total {kept}), max {sc.max():.3f}", flush=True)
        if kept >= cap:
            break
print("mining done", kept)
