# SPDX-License-Identifier: GPL-3.0-or-later
"""Java (WakeWord.java via WakeTest) against numpy (feat.py + the classifier), on one stream.

    python compare.py classifier.npz          (writes wake.bin, test.raw; needs jc/ compiled)
"""
import os
import subprocess
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import feat  # noqa: E402
import train  # noqa: E402

clf = np.load(sys.argv[1])
rng = np.random.default_rng(3)
clips, tags, _ = train.load("pos_en")
held = np.where(train.speaker_split(tags))[0]
neg, _, _ = train.load("neg_sent_en")
parts = []
for i in rng.choice(held, 4, replace=False):
    parts += [np.zeros(16000, np.int16), clips[i]]
for c in neg[:3]:
    parts += [np.zeros(8000, np.int16), c]
parts.append(np.zeros(16000, np.int16))
audio = np.concatenate(parts)
noise = (rng.standard_normal(len(audio)) * 30).astype(np.int16)
audio = np.clip(audio.astype(np.int32) + noise, -32768, 32767).astype(np.int16)
audio.tofile(f"{HERE}/test.raw")

subprocess.run([sys.executable, "-I", f"{HERE}/export.py", f"{HERE}/wake.bin", sys.argv[1]], cwd=HERE, check=True)
java = os.environ.get("JAVA", "java")
subprocess.run([java, "-cp", f"{HERE}/jc", "dev.idroid.panel.WakeTest", f"{HERE}/wake.bin", f"{HERE}/test.raw",
                f"{HERE}/test_java.txt"], check=True)
J = np.loadtxt(f"{HERE}/test_java.txt", ndmin=2)

emb = feat.embeddings(feat.mel_stream(audio))
w = feat.windows(emb).reshape(-1, 1536).astype(np.float64)
h = w
layers = len([k for k in clf.files if k.startswith("w")])
for j in range(layers):
    h = h @ clf[f"w{j}"].T.astype(np.float64) + clf[f"b{j}"]
    if f"g{j}" in clf.files:  # LayerNorm, before the activation
        mu = h.mean(1, keepdims=True)
        h = (h - mu) / np.sqrt(((h - mu) ** 2).mean(1, keepdims=True) + 1e-5) * clf[f"g{j}"] + clf[f"be{j}"]
    h = np.maximum(h, 0) if j < layers - 1 else 1 / (1 + np.exp(-h))
py = h[:, 0]
n = min(len(J), len(emb))
print("embeddings", len(emb), "java lines", len(J), "max |emb diff|", np.abs(J[:n, 1:] - emb[:n]).max())
js = J[15:15 + len(py), 0]
m = min(len(js), len(py))
print("scores: max |diff|", np.abs(js[:m] - py[:m]).max(), " java max", js.max(), " numpy max", py.max())
print("steps over 0.5 (numpy):", np.where(py > 0.5)[0].tolist())
