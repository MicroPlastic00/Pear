# SPDX-License-Identifier: GPL-3.0-or-later
"""Writes wake.bin for WakeWord.java: mel matrix, the embedding's layers, the classifier.

    python export.py out.bin [classifier.npz]
classifier.npz holds w0,b0,w1,b1,... ([out, in] weights); without it a random classifier is
written (enough to compare embeddings).
"""
import struct, sys
import numpy as np
import onnx
from onnx import numpy_helper as nh

out = sys.argv[1]
clf = np.load(sys.argv[2]) if len(sys.argv) > 2 else None
f = open(out, "wb")
i32 = lambda *v: f.write(struct.pack("<%di" % len(v), *v))
f32 = lambda a: f.write(np.ascontiguousarray(a, "<f4").tobytes())

m = onnx.load("models/melspectrogram.onnx")
mel = {t.name: nh.to_array(t) for t in m.graph.initializer}["1.melW"]
i32(0x50574B31, 257, 32)
f32(mel)

m = onnx.load("models/embedding_model.onnx")
I = {t.name: nh.to_array(t) for t in m.graph.initializer}
nodes = list(m.graph.node)
layers = []
for k, n in enumerate(nodes):
    a = {x.name: onnx.helper.get_attribute_value(x) for x in n.attribute}
    if n.op_type == "Conv":
        w = I[n.input[1]]
        b = I[n.input[2]] if len(n.input) > 2 else np.zeros(w.shape[0], np.float32)
        p = list(a.get("pads", [0, 0, 0, 0]))
        assert p[0] == 0 and p[2] == 0 and a.get("strides", [1, 1]) == [1, 1] and a.get("group", 1) == 1
        act = k + 2 < len(nodes) and nodes[k + 1].op_type == "LeakyRelu" and nodes[k + 2].op_type == "Max"
        alpha = floor = 0.0
        if act:
            alpha = [onnx.helper.get_attribute_value(x) for x in nodes[k + 1].attribute if x.name == "alpha"][0]
            floor = float(I[nodes[k + 2].input[1]].ravel()[0])
        layers.append(("conv", w, b, p[1], p[3], act, alpha, floor))
    elif n.op_type == "MaxPool":
        assert list(a.get("pads", [0, 0, 0, 0])) == [0, 0, 0, 0]
        layers.append(("pool", a["kernel_shape"], a["strides"]))
i32(len(layers))
for L in layers:
    if L[0] == "conv":
        _, w, b, pl, pr, act, alpha, floor = L
        o, i, kh, kw = w.shape
        i32(1, o, i, kh, kw, pl, pr, 1 if act else 0)
        f.write(struct.pack("<2f", alpha, floor))
        f32(w.transpose(2, 3, 1, 0))  # [kh][kw][cin][cout]
        f32(b)
    else:
        _, (kh, kw), (sh, sw) = L
        i32(2, kh, kw, sh, sw)

if clf is None:
    rng = np.random.default_rng(0)
    dims = [16 * 96, 32, 1]
    ws = [(rng.standard_normal((dims[j + 1], dims[j])) * 0.01, np.zeros(dims[j + 1])) for j in range(2)]
else:
    ws = [(clf[f"w{j}"], clf[f"b{j}"]) for j in range(len([k for k in clf.files if k.startswith("w")]))]
i32(len(ws))
for j, (w, b) in enumerate(ws):
    ln = clf is not None and f"g{j}" in clf.files  # LayerNorm after the linear part, before the activation
    i32(w.shape[1], w.shape[0], (2 if j == len(ws) - 1 else 1) | (4 if ln else 0))
    f32(w)
    f32(b)
    if ln:
        f32(clf[f"g{j}"])
        f32(clf[f"be{j}"])
f.close()
print(out, sum(1 for L in layers if L[0] == "conv"), "convs", len(ws), "dense")
