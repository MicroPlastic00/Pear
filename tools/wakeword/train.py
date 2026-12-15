# SPDX-License-Identifier: GPL-3.0-or-later
"""Train Pear's "Hey Siri" classifier on openWakeWord features.

  features: python train.py feats      (augmented clips -> embedding windows, cached in feats/)
  training: python train.py train      (MLP 1536-128-128-1 in torch -> classifier.npz + report)

Positives: Piper "hey siri" clips (data/pos_*.npz), each mixed several times into noise, music
or babble at random SNR, gain, reverb and a phone-ish band; the windows ending 0-3 steps after
the phrase are positive. Negatives: every window of the confusable/command/sentence clips under
the same augmentation, noise alone, and slices of openWakeWord's ACAV100M features (oww/).
Speakers are split so the report's recall is on voices the model never heard.
False accepts: openWakeWord's ~11 h validation stream (oww/validation_set_features.npy), with
the phone's rule (two steps in a row over the threshold, or one well over it).
"""
import glob
import os
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)  # run with -I: feat.py is beside it
import feat  # noqa: E402
SR = 16000
RNG = np.random.default_rng(7)
# too close to "hey siri" to be called a miss
DROP = {"hey seri", "hey suri", "hey shiri", "hey siri-us", "hey ciri", "hey siri no", "hey kiri", "hej kiri"}


def load(name):
    d = np.load(f"{HERE}/data/{name}.npz", allow_pickle=False)
    # each d[key] reads (and unzips) the whole array again: once, then slices
    audio, lens = d["audio"], d["lens"]
    off = np.concatenate([[0], np.cumsum(lens)])
    clips = [audio[off[i]:off[i + 1]] for i in range(len(lens))]
    return clips, list(d["tags"]), list(d["texts"])


def read_wav(path):
    import soundfile as sf
    x, sr = sf.read(path, dtype="float32", always_2d=True)
    x = x.mean(axis=1)
    if sr != SR:
        from scipy.signal import resample_poly
        from math import gcd
        g = gcd(sr, SR)
        x = resample_poly(x, SR // g, sr // g).astype(np.float32)
    return x


def noise_bank():
    # music, game sounds, room noise: any WAVs (PEARWAKE_NOISE, a directory searched recursively)
    files = glob.glob(os.path.join(os.environ.get("PEARWAKE_NOISE", f"{HERE}/noise"), "**/*.wav"), recursive=True)
    bank = []
    for f in files:
        try:
            x = read_wav(f)
        except Exception:
            continue
        if len(x) > SR // 2:
            bank.append(x / (np.abs(x).max() + 1e-6))
    return bank


def colored(n):
    w = RNG.standard_normal(n)
    f = np.fft.rfft(w)
    k = np.arange(len(f)) + 1.0
    f /= k ** RNG.choice([0, 0.5, 1.0, 1.5])  # white, pink, brown-ish
    x = np.fft.irfft(f, n)
    return (x / (np.abs(x).max() + 1e-9)).astype(np.float32)


class Mixer:
    def __init__(self, babble):
        self.bank = noise_bank()
        self.babble = babble  # negative speech clips, float, for talk in the background
        print(f"noise bank: {len(self.bank)} files, babble {len(babble)} clips", flush=True)

    def background(self, n):
        r = RNG.random()
        if r < 0.15:
            return np.zeros(n, np.float32) + RNG.standard_normal(n).astype(np.float32) * 1e-4
        if r < 0.45:
            return colored(n)
        if r < 0.85 and self.bank:
            x = self.bank[RNG.integers(len(self.bank))]
            if len(x) < n:
                x = np.tile(x, n // len(x) + 1)
            s = RNG.integers(0, len(x) - n + 1)
            return x[s:s + n].copy()
        out = np.zeros(n, np.float32)
        for _ in range(RNG.integers(1, 4)):
            b = self.babble[RNG.integers(len(self.babble))]
            s = RNG.integers(-len(b) // 2, n)
            a, z = max(0, s), min(n, s + len(b))
            if z > a:
                out[a:z] += b[a - s:z - s] * RNG.uniform(0.3, 1)
        return out

    @staticmethod
    def reverb(x):
        t = RNG.uniform(0.15, 0.7)  # RT60
        n = int(SR * t)
        ir = RNG.standard_normal(n) * np.exp(-6.9 * np.arange(n) / n)
        ir[0] = 1 / RNG.uniform(0.25, 0.8)  # direct path
        from scipy.signal import fftconvolve
        y = fftconvolve(x, ir)[:len(x)]
        return (y / (np.abs(y).max() + 1e-9) * np.abs(x).max()).astype(np.float32)

    @staticmethod
    def band(x):
        from scipy.signal import butter, sosfilt
        lo, hi = RNG.uniform(60, 300), RNG.uniform(3400, 7600)
        return sosfilt(butter(4, [lo, hi], "bandpass", fs=SR, output="sos"), x).astype(np.float32)

    def mix(self, clip, total, at=None):
        """clip (int16) into `total` samples of background; returns int16 audio and the clip's end."""
        x = clip.astype(np.float32) / 32768
        if RNG.random() < 0.5:
            x = self.reverb(x)
        if at is None:
            at = RNG.integers(0, max(1, total - len(x)))
        y = self.background(total)
        sig = np.sqrt(np.mean(x ** 2) + 1e-12)
        nb = np.sqrt(np.mean(y ** 2) + 1e-12)
        snr = RNG.uniform(-3, 30) if RNG.random() < 0.9 else 60
        y = y * (sig / nb) / (10 ** (snr / 20))
        e = min(total, at + len(x))
        y[at:e] += x[:e - at]
        if RNG.random() < 0.7:
            y = self.band(y)
        peak = 10 ** (RNG.uniform(-32, -1) / 20)
        y = y / (np.abs(y).max() + 1e-9) * peak
        return np.clip(y * 32767, -32768, 32767).astype(np.int16), e


def windows_of(audio):
    return feat.windows(feat.embeddings(feat.mel_stream(audio)))


def window_end(k):
    """The sample after which window k (ending at embedding k + 15) is known."""
    return feat.embedding_end_sample(k + 15)


def speaker_split(tags):
    """True for the held-out speakers: one in ten of LibriTTS's, and Polish 'darkman'."""
    out = []
    for t in tags:
        if t.startswith("libri"):
            out.append(int(t[5:]) % 10 == 3)
        else:
            out.append("darkman" in t or "ryan" in t)
    return np.array(out)


def feats(only=None):
    """only: "pos" redoes just the positives."""
    os.makedirs(f"{HERE}/feats", exist_ok=True)
    neg_names = [n for n in ("neg_confuse_en", "neg_confuse_pl", "neg_cmd", "neg_cmd_pl", "neg_sent_en", "neg_sent_pl")
                 if os.path.exists(f"{HERE}/data/{n}.npz")]
    babble = []
    for n in ("neg_sent_en", "neg_sent_pl", "neg_cmd"):
        if os.path.exists(f"{HERE}/data/{n}.npz"):
            babble += [c.astype(np.float32) / 32768 for c in load(n)[0][::3]]
    mixer = Mixer(babble)
    # positives: each clip 4 times, its end 0-0.6 s before the stream's end
    for name, reps in (("pos_en", 4), ("pos_pl", 6)):
        clips, tags, _ = load(name)
        held = speaker_split(tags)
        X, H, M = [], [], []
        mix = 0
        for i, c in enumerate(clips):
            for _ in range(reps):
                mix += 1
                total = 32000 + len(c) + RNG.integers(0, 10000)
                at = total - len(c) - RNG.integers(0, 10000)
                a, e = mixer.mix(c, total, at)
                w = windows_of(a)
                ks = [k for k in range(len(w)) if 0 <= window_end(k) - e < 4 * feat.CHUNK]
                for k in ks:
                    X.append(w[k])
                    H.append(held[i])
                    M.append(mix)
            if i % 500 == 0:
                print(name, i, len(X), flush=True)
        np.savez(f"{HERE}/feats/{name}.npz", x=np.array(X, np.float16), held=np.array(H), mix=np.array(M))
    if only == "pos":
        print("features done", flush=True)
        return
    for name in neg_names:
        clips, tags, texts = load(name)
        held = speaker_split(tags)
        X, H = [], []
        for i, c in enumerate(clips):
            if texts[i].strip(" ,.!?").lower() in DROP:
                continue
            for _ in range(2):
                total = 24000 + len(c) + RNG.integers(0, 16000)
                a, _ = mixer.mix(c, total)
                w = windows_of(a)[RNG.integers(0, 3)::3]  # neighbours are near copies: a third saves disk
                X.extend(w)
                H.extend([held[i]] * len(w))
            if i % 500 == 0:
                print(name, i, len(X), flush=True)
        np.savez(f"{HERE}/feats/{name}.npz", x=np.array(X, np.float16), held=np.array(H))
    # noise and music alone
    X = []
    for i in range(1500):
        a, _ = mixer.mix(np.zeros(1, np.int16), int(SR * RNG.uniform(3, 8)))
        X.extend(windows_of(a)[RNG.integers(0, 4)::4])
    np.savez(f"{HERE}/feats/neg_noise.npz", x=np.array(X, np.float16), held=RNG.random(len(X)) < 0.1)
    print("features done", flush=True)


def acav():
    parts = sorted(glob.glob(f"{HERE}/oww/acav_*.f16"))
    xs = [np.fromfile(p, np.float16).reshape(-1, 16, 96) for p in parts]
    return np.concatenate(xs) if xs else np.zeros((0, 16, 96), np.float16)


def val_stream():
    e = np.load(f"{HERE}/oww/validation_set_features.npy", mmap_mode="r")
    return np.asarray(e, np.float32)


def fires(scores, t):
    """The phone's rule over a score stream: 2 in a row >= t, or one >= min(0.95, t + 0.35)."""
    n, hits, last = 0, 0, -100
    for i, s in enumerate(scores):
        hits = hits + 1 if s >= t else 0
        if (hits >= 2 or s >= min(0.95, t + 0.35)) and i - last > 25:  # ~2 s before it listens again
            n += 1
            last = i
            hits = 0
    return n


def train():
    """v2: batches mostly negatives (ACAV-heavy), the negatives' weight ramped far up, and two
    rounds of hard-negative mining. No big concatenations: each source stays its own float16 array."""
    import torch
    torch.set_num_threads(int(os.environ.get("PEARWAKE_THREADS", 4)))
    steps = int(os.environ.get("STEPS", 30000))
    wmax = float(os.environ.get("WNEG", 100))
    P = np.load(f"{HERE}/feats/pos_en.npz"), np.load(f"{HERE}/feats/pos_pl.npz")
    PX = np.concatenate([p["x"] for p in P])
    PH = np.concatenate([p["held"] for p in P])
    PM = np.concatenate([P[0]["mix"], P[1]["mix"] + 10 ** 6])
    del P
    NX, NH = [], []
    for f in sorted(glob.glob(f"{HERE}/feats/neg_*.npz")):
        d = np.load(f)
        NX.append(d["x"])
        NH.append(d["held"])
    NX, NH = np.concatenate(NX), np.concatenate(NH)
    A = acav()
    AH = np.zeros(len(A), bool)
    AH[::20] = True  # one window in 20 held out
    print(f"positives {len(PX)} ({int(PH.sum())} held out), negatives {len(NX)}, acav {len(A)}", flush=True)
    pi, ni, ai = np.where(~PH)[0], np.where(~NH)[0], np.where(~AH)[0]
    T = lambda a, idx: torch.from_numpy(np.asarray(a[idx], np.float32))

    m = torch.nn.Sequential(torch.nn.Flatten(), torch.nn.Linear(1536, 128), torch.nn.ReLU(),
                            torch.nn.Linear(128, 128), torch.nn.ReLU(), torch.nn.Linear(128, 1))
    opt = torch.optim.AdamW(m.parameters(), lr=1e-3, weight_decay=1e-4)

    def score(x, idx=None):
        m.eval()
        out = []
        n = len(x) if idx is None else len(idx)
        with torch.no_grad():
            for i in range(0, n, 16384):
                xb = x[i:i + 16384] if idx is None else x[idx[i:i + 16384]]
                out.append(torch.sigmoid(m(torch.from_numpy(np.asarray(xb, np.float32)))).squeeze(1).numpy())
        m.train()
        return np.concatenate(out) if out else np.zeros(0)

    hardN, hardA = np.zeros(0, int), np.zeros(0, int)
    bp, bn = 256, 1792
    for step in range(steps):
        if step in (steps // 3, 2 * steps // 3):
            sn, sa = score(NX, ni), score(A, ai)
            hardN = ni[np.argsort(-sn)[:20000]]
            hardA = ai[np.argsort(-sa)[:40000]]
            print(f"step {step}: mined hard negatives; over 0.5: own {(sn > 0.5).sum()}, acav {(sa > 0.5).sum()}", flush=True)
        nh = bn // 4 if len(hardA) else 0
        na = (bn - nh) * 2 // 3
        nn = bn - nh - na
        parts = [T(PX, RNG.choice(pi, bp)), T(A, np.sort(RNG.choice(ai, na))), T(NX, RNG.choice(ni, nn))]
        if nh:
            parts.append(T(A, np.sort(RNG.choice(hardA, nh // 2))))
            parts.append(T(NX, RNG.choice(hardN, nh - nh // 2)))
        xb = torch.cat(parts)
        yb = torch.cat([torch.ones(bp), torch.zeros(bn)])
        if RNG.random() < 0.5:
            xb = xb + 0.02 * torch.randn_like(xb)
        wneg = 1 + (wmax - 1) * min(1, step / (steps * 0.5))
        w = torch.cat([torch.ones(bp), torch.full((bn,), wneg)])
        loss = torch.nn.functional.binary_cross_entropy_with_logits(m(xb).squeeze(1), yb, weight=w) / (1 + wneg * bn / bp) * 2
        opt.zero_grad()
        loss.backward()
        opt.step()
        for g in opt.param_groups:
            g["lr"] = 1e-3 * 0.5 * (1 + np.cos(np.pi * step / steps))
        if step % 2000 == 0 or step == steps - 1:
            print(f"step {step} loss {loss.item():.5f} wneg {wneg:.0f}", flush=True)

    hp = np.where(PH)[0]
    sp = score(PX, hp)
    mixes = PM[hp]
    sn = score(NX, np.where(NH)[0])
    sa = score(A, np.where(AH)[0])
    vs = val_stream()
    stream = np.concatenate([score(feat.windows(vs[i:i + 50015])) for i in range(0, len(vs) - 15, 50000)])
    hours = len(vs) * 0.08 / 3600
    print(f"held out: {len(np.unique(mixes))} utterances; stream {hours:.1f} h")
    for t in (0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 0.95):
        heard = sum(fires(sp[mixes == u], t) > 0 for u in np.unique(mixes))
        fa = fires(stream, t)
        print(f"t={t:.2f}  utterances heard {heard / len(np.unique(mixes)):.3f}  "
              f"own neg over {(sn >= t).mean() * 100:.3f}%  acav over {(sa >= t).mean() * 100:.4f}%  "
              f"false accepts {fa} = {fa / hours:.2f}/h", flush=True)
    sd = {k: v.numpy() for k, v in m.state_dict().items()}
    out = os.environ.get("OUT", "classifier.npz")
    np.savez(f"{HERE}/{out}", w0=sd["1.weight"], b0=sd["1.bias"], w1=sd["3.weight"], b1=sd["3.bias"],
             w2=sd["5.weight"], b2=sd["5.bias"])
    print("saved", out)


def train3():
    """v3, openWakeWord's shape: 1536 -> L -> LayerNorm -> ReLU -> L -> LayerNorm -> ReLU -> 1,
    batches of ~1024 real-world negatives (ACAV slices and hard windows mined from the whole set,
    oww/hard_*.f16) beside own negatives and positives, the negatives' weight ramped high."""
    import torch
    torch.set_num_threads(int(os.environ.get("PEARWAKE_THREADS", 4)))
    steps = int(os.environ.get("STEPS", 40000))
    wmax = float(os.environ.get("WNEG", 500))
    L = int(os.environ.get("LAYER", 32))
    P = np.load(f"{HERE}/feats/pos_en.npz"), np.load(f"{HERE}/feats/pos_pl.npz")
    PX = np.concatenate([p["x"] for p in P])
    PH = np.concatenate([p["held"] for p in P])
    PM = np.concatenate([P[0]["mix"], P[1]["mix"] + 10 ** 6])
    del P
    NX, NH = [], []
    for f in sorted(glob.glob(f"{HERE}/feats/neg_*.npz")):
        d = np.load(f)
        NX.append(d["x"])
        NH.append(d["held"])
    NX, NH = np.concatenate(NX), np.concatenate(NH)
    A = acav()
    AH = np.zeros(len(A), bool)
    AH[::20] = True
    hard = [np.fromfile(f, np.float16).reshape(-1, 16, 96) for f in sorted(glob.glob(f"{HERE}/oww/hard_*.f16"))]
    HX = np.concatenate(hard) if hard else np.zeros((0, 16, 96), np.float16)
    print(f"positives {len(PX)}, own negatives {len(NX)}, acav {len(A)}, hard {len(HX)}", flush=True)
    pi, ni, ai = np.where(~PH)[0], np.where(~NH)[0], np.where(~AH)[0]
    T = lambda a, idx: torch.from_numpy(np.asarray(a[np.sort(idx)], np.float32))

    m = torch.nn.Sequential(torch.nn.Flatten(), torch.nn.Linear(1536, L), torch.nn.LayerNorm(L), torch.nn.ReLU(),
                            torch.nn.Linear(L, L), torch.nn.LayerNorm(L), torch.nn.ReLU(), torch.nn.Linear(L, 1))
    opt = torch.optim.Adam(m.parameters(), lr=1e-4 * 10)

    def score(x, idx=None):
        m.eval()
        out = []
        n = len(x) if idx is None else len(idx)
        with torch.no_grad():
            for i in range(0, n, 16384):
                xb = x[i:i + 16384] if idx is None else x[idx[i:i + 16384]]
                out.append(torch.sigmoid(m(torch.from_numpy(np.asarray(xb, np.float32)))).squeeze(1).numpy())
        m.train()
        return np.concatenate(out) if out else np.zeros(0)

    vs = val_stream()
    half = len(vs) // 2

    def stream_scores():
        return np.concatenate([score(feat.windows(vs[i:i + 50015])) for i in range(0, len(vs) - 15, 50000)])

    bp, bo, ba = 128, 128, 1024
    best = None
    for step in range(steps):
        nh = ba // 4 if len(HX) else 0
        parts = [T(PX, RNG.choice(pi, bp)), T(NX, RNG.choice(ni, bo)), T(A, RNG.choice(ai, ba - nh))]
        if nh:
            parts.append(T(HX, RNG.integers(0, len(HX), nh)))
        xb = torch.cat(parts)
        yb = torch.cat([torch.ones(bp), torch.zeros(bo + ba)])
        wneg = 1 + (wmax - 1) * min(1, step / (steps * 0.4))
        w = torch.cat([torch.ones(bp), torch.full((bo + ba,), wneg)])
        loss = torch.nn.functional.binary_cross_entropy_with_logits(m(xb).squeeze(1), yb, weight=w)
        opt.zero_grad()
        loss.backward()
        opt.step()
        for g in opt.param_groups:
            g["lr"] = 1e-3 * (min(1, step / 1000)) * 0.5 * (1 + np.cos(np.pi * step / steps))
        if (step + 1) % 5000 == 0 or step == steps - 1:
            st = stream_scores()
            fa = fires(st[:half], 0.5) / (half * 0.08 / 3600)
            sp = score(PX, np.where(PH)[0])
            mixes = PM[PH]
            u = np.unique(mixes)
            rec = np.mean([fires(sp[mixes == k], 0.5) > 0 for k in u])
            print(f"step {step + 1} loss {loss.item():.4f} wneg {wneg:.0f}  t=0.5: heard {rec:.3f}, "
                  f"false accepts (first half of stream) {fa:.2f}/h", flush=True)
            sd = {k: v.detach().clone() for k, v in m.state_dict().items()}
            if step + 1 >= steps * 0.5 and (best is None or rec - 0.05 * fa > best[0]):
                best = (rec - 0.05 * fa, step + 1, sd)
    if best:
        m.load_state_dict(best[2])
        print(f"kept the checkpoint of step {best[1]}")
    sp = score(PX, np.where(PH)[0])
    mixes = PM[PH]
    u = np.unique(mixes)
    sn = score(NX, np.where(NH)[0])
    st = stream_scores()
    h2 = (len(st) - half) * 0.08 / 3600
    print(f"held out: {len(u)} utterances; second half of the stream {h2:.1f} h (not used to choose)")
    for t in (0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 0.95):
        heard = np.mean([fires(sp[mixes == k], t) > 0 for k in u])
        fa = fires(st[half:], t)
        print(f"t={t:.2f}  heard {heard:.3f}  own neg over {(sn >= t).mean() * 100:.3f}%  "
              f"false accepts {fa} = {fa / h2:.2f}/h", flush=True)
    sd = {k: v.numpy() for k, v in m.state_dict().items()}
    out = os.environ.get("OUT", "classifier.npz")
    np.savez(f"{HERE}/{out}", w0=sd["1.weight"], b0=sd["1.bias"], g0=sd["2.weight"], be0=sd["2.bias"],
             w1=sd["4.weight"], b1=sd["4.bias"], g1=sd["5.weight"], be1=sd["5.bias"],
             w2=sd["7.weight"], b2=sd["7.bias"])
    print("saved", out)


if __name__ == "__main__":
    {"feats": feats, "train": train, "train3": train3}[sys.argv[1]](*sys.argv[2:])
