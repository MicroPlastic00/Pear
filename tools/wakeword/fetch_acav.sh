#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# 16 slices of 25k windows from across openWakeWord's 2000 h negative features (float16 [N,16,96]).
B=https://huggingface.co/datasets/davidscripka/openwakeword_features/resolve/main/openwakeword_features_ACAV100M_2000_hrs_16bit.npy
cd "$(dirname "$0")/oww" || exit 1
N=5625000; K=25000; W=3072; H=128
for i in $(seq 0 15); do
  s=$(( (N - K) * i / 15 ))
  [ -s acav_$i.f16 ] && continue
  curl -sfL -r $((H + s * W))-$((H + (s + K) * W - 1)) -o acav_$i.part "$B" && mv acav_$i.part acav_$i.f16 && echo "slice $i at $s"
done
