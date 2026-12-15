#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# 16 more slices of 25k windows, between the first 16 (acav_16..31).
B=https://huggingface.co/datasets/davidscripka/openwakeword_features/resolve/main/openwakeword_features_ACAV100M_2000_hrs_16bit.npy
cd "$(dirname "$0")/oww" || exit 1
N=5625000; K=25000; W=3072; H=128
for i in $(seq 0 15); do
  s=$(( (N - K) * i / 15 + 180000 ))
  j=$((i + 16))
  [ -s acav_$j.f16 ] && continue
  curl -sfL -r $((H + s * W))-$((H + (s + K) * W - 1)) -o acav_$j.part "$B" && mv acav_$j.part acav_$j.f16 && echo "slice $j at $s"
done
