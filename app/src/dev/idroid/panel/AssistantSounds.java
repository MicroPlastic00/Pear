// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

/**
 * Pear Assistant's own short sounds, synthesized here (no recordings in the package): soft
 * glassy tones, a sine with a quieter octave and a faint inharmonic shimmer, each with a quick
 * attack and an exponential fade.
 */
final class AssistantSounds {
    static final int LISTEN = 0, DONE = 1, CANCEL = 2, ERROR = 3;
    private static final int RATE = 48000;
    private final AudioTrack[] tracks = new AudioTrack[4];

    /** Note frequencies in Hz, with when each starts (seconds) and how long it rings. */
    private static final float[][][] SOUNDS = {
            {{659.3f, 0f, 0.20f}, {987.8f, 0.075f, 0.30f}},                         // listen: up a fifth
            {{784.0f, 0f, 0.18f}, {1046.5f, 0.07f, 0.20f}, {1318.5f, 0.14f, 0.36f}}, // done: up a chord
            {{987.8f, 0f, 0.16f}, {659.3f, 0.07f, 0.26f}},                          // cancel: back down
            {{415.3f, 0f, 0.16f}, {349.2f, 0.11f, 0.30f}},                          // error: low, falling
    };

    private static short[] render(float[][] notes) {
        float end = 0;
        for (float[] n : notes) end = Math.max(end, n[1] + n[2]);
        int count = (int) ((end + 0.05f) * RATE);
        float[] mix = new float[count];
        for (float[] n : notes) {
            int from = (int) (n[1] * RATE), len = (int) (n[2] * RATE);
            for (int i = 0; i < len && from + i < count; i++) {
                double t = (double) i / RATE;
                double attack = Math.min(1, t / 0.008);
                double env = attack * Math.exp(-t * 5.5 / n[2]);
                double w = 2 * Math.PI * n[0] * t;
                double s = Math.sin(w) + 0.28 * Math.sin(2 * w) * Math.exp(-t * 18)
                        + 0.10 * Math.sin(3.01 * w) * Math.exp(-t * 40);
                mix[from + i] += (float) (s * env);
            }
        }
        short[] pcm = new short[count];
        for (int i = 0; i < count; i++) pcm[i] = (short) (Math.max(-1, Math.min(1, mix[i] * 0.22f)) * 32767);
        return pcm;
    }

    void play(int sound) {
        try {
            AudioTrack t = tracks[sound];
            if (t == null) {
                short[] pcm = render(SOUNDS[sound]);
                t = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                        .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .setBufferSizeInBytes(pcm.length * 2).build();
                t.write(pcm, 0, pcm.length);
                tracks[sound] = t;
            } else {
                t.stop();
                t.reloadStaticData();
            }
            t.play();
        } catch (RuntimeException e) {
            android.util.Log.w("Pear", "Assistant sound", e);
        }
    }

    void release() {
        for (int i = 0; i < tracks.length; i++) {
            if (tracks[i] != null) tracks[i].release();
            tracks[i] = null;
        }
    }
}
