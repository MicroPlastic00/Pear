# SPDX-License-Identifier: GPL-3.0-or-later
"""openWakeWord's features as Pear computes them on the phone (WakeWord.java), in numpy.

Audio: 16 kHz int16 values as floats (not scaled). Every 1280 new samples (80 ms) the last 1760
(480 of context) give 8 mel frames: 512-point FFT of a periodic 400-sample Hann window padded to
512, power, 32 mel bands, 10*log10 floored at 1e-10 and at the chunk's maximum - 80 dB, then
x/10 + 2. The speech embedding (96 values) sees 76 frames; one per chunk, the windows starting at
mel frame 4 + 8j. The classifier sees the last 16 embeddings.
"""
import os
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
CHUNK, CONTEXT, FRAMES = 1280, 480, 8
WIN = np.pad(0.5 - 0.5 * np.cos(2 * np.pi * np.arange(400) / 400), (56, 56))
_mel = None
_emb = None


def mel_matrix():
    global _mel
    if _mel is None:
        import onnx
        from onnx import numpy_helper as nh
        m = onnx.load(os.path.join(HERE, "models/melspectrogram.onnx"))
        _mel = {t.name: nh.to_array(t) for t in m.graph.initializer}["1.melW"].astype(np.float64)
    return _mel


def mel_stream(x):
    """int16 audio -> mel rows [8 * (len // 1280), 32] (float32), as streamed from silence."""
    x = np.concatenate([np.zeros(CONTEXT), np.asarray(x, np.float64)])
    n = (len(x) - CONTEXT) // CHUNK
    if n <= 0:
        return np.zeros((0, 32), np.float32)
    idx = (np.arange(n)[:, None, None] * CHUNK + np.arange(FRAMES)[None, :, None] * 160
           + np.arange(512)[None, None, :])
    frames = x[idx] * WIN
    p = np.abs(np.fft.rfft(frames, axis=-1)) ** 2
    db = 10 * np.log10(np.maximum(p @ mel_matrix(), 1e-10))
    db = np.maximum(db, db.max(axis=(1, 2), keepdims=True) - 80)
    return (db / 10 + 2).reshape(-1, 32).astype(np.float32)


def embedder():
    global _emb
    if _emb is None:
        import onnxruntime as ort
        o = ort.SessionOptions()
        o.intra_op_num_threads = int(os.environ.get("PEARWAKE_THREADS", 4))  # leave the PC some CPU
        _emb = ort.InferenceSession(os.path.join(HERE, "models/embedding_model.onnx"), o,
                                    providers=["CPUExecutionProvider"])
    return _emb


def embeddings(mel):
    """mel rows -> embeddings [J, 96], J = windows starting at row 4 + 8j that fit."""
    j = (len(mel) - 4 - 76) // 8 + 1
    if j <= 0:
        return np.zeros((0, 96), np.float32)
    idx = 4 + np.arange(j)[:, None] * 8 + np.arange(76)[None, :]
    w = mel[idx][..., None]
    out = []
    s = embedder()
    for i in range(0, len(w), 4096):
        out.append(s.run(None, {"input_1": w[i:i + 4096]})[0].reshape(-1, 96))
    return np.concatenate(out)


def embedding_end_sample(j):
    """The audio sample (from the stream's start) after which embedding j is known."""
    return (j + 10) * CHUNK


def windows(emb):
    """embeddings -> classifier inputs [J - 15, 16, 96] (input k ends at embedding k + 15)."""
    if len(emb) < 16:
        return np.zeros((0, 16, 96), np.float32)
    idx = np.arange(len(emb) - 15)[:, None] + np.arange(16)[None, :]
    return emb[idx]
