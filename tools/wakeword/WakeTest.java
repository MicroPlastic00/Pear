// SPDX-License-Identifier: GPL-3.0-or-later
// Feeds a raw 16 kHz int16 file through WakeWord in random-sized pieces (as AudioRecord gives
// them) and prints each 80 ms step's score and embedding, to compare with feat.py.
//   java -cp classes dev.idroid.panel.WakeTest wake.bin audio.raw out.txt
package dev.idroid.panel;

import java.io.*;
import java.nio.*;
import java.nio.file.*;

public class WakeTest {
    public static void main(String[] a) throws Exception {
        WakeWord w = new WakeWord(new FileInputStream(a[0]));
        byte[] raw = Files.readAllBytes(Paths.get(a[1]));
        short[] pcm = new short[raw.length / 2];
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm);
        java.util.Random rnd = new java.util.Random(1);
        PrintWriter out = new PrintWriter(a[2]);
        long t0 = System.nanoTime();
        float[] prev = null;
        for (int i = 0; i < pcm.length; ) {
            int n = Math.min(pcm.length - i, 1 + rnd.nextInt(1280));
            float s = w.feed(pcm, i, n);
            i += n;
            float[] e = w.lastEmbedding();
            if (e != null && e != prev) {
                StringBuilder b = new StringBuilder();
                b.append(s);
                for (float v : e) b.append(' ').append(v);
                out.println(b);
                prev = e;
            }
        }
        out.close();
        System.err.printf("%.1f s of audio in %.0f ms%n", pcm.length / 16000.0, (System.nanoTime() - t0) / 1e6);
    }
}
