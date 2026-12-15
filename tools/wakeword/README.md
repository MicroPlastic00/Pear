<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# "Hey Siri" detector

Pear Assistant's Siri mode listens for "Hey Siri" on the phone (`WakeListener.java`,
`WakeWord.java`). The detector is openWakeWord's: its mel spectrogram and speech embedding
models, then a small classifier trained here. `app/wake/wake.bin` holds all three; it is
CC BY-NC-SA 4.0 (`app/wake/NOTICE`), not GPL.

Nothing of Apple's is used: the training speech is synthetic (Piper), the negatives are Piper
speech, noise, music and openWakeWord's ACAV100M features.

## Making wake.bin

Python 3 with numpy, scipy, soundfile, onnx, onnxruntime and torch; `piper-tts` for `gen.py`.

1. `models/`: `melspectrogram.onnx` and `embedding_model.onnx` from openWakeWord's release v0.5.1.
2. `voices/` (or `PEARWAKE_VOICES`): the Piper voices `gen.py` names, then
   `python gen.py data` (about 4 hours of clips; hours of CPU).
3. `oww/`: `validation_set_features.npy` from the
   [openwakeword_features](https://huggingface.co/datasets/davidscripka/openwakeword_features)
   dataset, and slices of its 17 GB ACAV100M file: `./fetch_acav.sh; ./fetch_acav2.sh` (2.4 GB).
4. `noise/` (or `PEARWAKE_NOISE`): any WAVs of music, game sound and rooms.
5. `python train.py feats` (augmented features, ~400 MB).
6. Hard negatives from the whole 17 GB ACAV file, streamed (~40 min, keeps ~5k windows):
   `python mine.py <a first classifier.npz> oww/hard_v2.f16 0.002`.
7. `STEPS=20000 WNEG=1500 LAYER=32 OUT=classifier.npz python train.py train3` (openWakeWord's
   shape: 1536-32-LayerNorm-32-LayerNorm-1). It keeps the best checkpoint by the first half of
   openWakeWord's ~11 h validation stream and reports, per threshold, the share of held-out
   speakers' "hey siri"s heard and the false accepts per hour on the second half. (`train` is
   the older plain MLP: it overfits to 40+ false accepts an hour.)
8. `python export.py ../../app/wake/wake.bin classifier.npz`, and `python compare.py classifier.npz`
   to check that `WakeWord.java` scores as numpy does (compile it with `WakeTest.java` into `jc/`).

The shipped wake.bin (2026-12-15): on augmented held-out Piper speakers (SNR down to -3 dB,
-32 dBFS, reverb), 49% heard at 0.37 false accepts an hour (threshold 0.8, Pear's default);
55% at 1.7 an hour (0.5, "More sensitive").

Run the heavy steps with a memory cap (`systemd-run --user --scope -p MemoryMax=8G …`):
the PC stays usable. `PEARWAKE_THREADS` sets the CPU threads (default 4).
