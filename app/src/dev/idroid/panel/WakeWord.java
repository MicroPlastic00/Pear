// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;

/**
 * "Hey Siri" heard on the phone (Pear Assistant's wake word): openWakeWord's two feature models
 * and a small classifier trained for the phrase (tools/wakeword), run in plain Java from one
 * asset, wake/wake.bin. No Android classes: tools/wakeword checks it on a computer.
 *
 * Every 80 ms of 16 kHz audio gives 8 mel frames (the last 1760 samples, a 400-sample Hann window
 * in a 512-point FFT, 32 bands, dB floored 80 below the chunk's loudest), and the speech
 * embedding's 96 values for the last 76 frames. The embedding's convolutions have no padding in
 * time and its pools stride 8 frames in time altogether, the same as the step, so each layer
 * keeps its rows and computes only the new ones: about a ninth of the work of a whole window.
 * The classifier scores the last 16 embeddings (1.3 s).
 */
final class WakeWord {
    private static final int MAGIC = 0x50574B31;  // "PWK1"
    private static final int CHUNK = 1280, CONTEXT = 480, FRAMES = 8, FFT = 512, BINS = 257, MEL = 32;
    private static final int EMBEDDINGS = 16;

    /** A layer of the embedding: a convolution (leaky ReLU and a floor after it) or a max pool. */
    private static final class Layer {
        boolean conv;
        int kh, kw, sh = 1, sw = 1, padL, padR, cin, cout, win, wout;
        boolean act;
        float alpha, floor;
        float[] w, b;  // w: [kh][kw][cin][cout]
        final ArrayList<float[]> rows = new ArrayList<>();  // its output rows, from `base` on
        int base, next;  // `next`: the next output row to compute
        int count() { return base + rows.size(); }
        float[] row(int r) { return rows.get(r - base); }
    }

    private static final class Dense {
        int in, out, act;  // act 1: ReLU, 2: sigmoid; | 4: LayerNorm (g, beta) before it
        float[] w, b;  // w: [out][in]
        float[] g, beta;
    }

    private final float[] melW;
    private final Layer[] layers;
    private final Dense[] dense;
    private final ArrayList<float[]> input = new ArrayList<>();  // mel rows from frame 4 on
    private int inputBase, melRows;
    private final float[] ctx = new float[CONTEXT + CHUNK];
    private int fill = CONTEXT;
    private final float[][] emb = new float[EMBEDDINGS][];
    private int embCount;
    private final double[] win = new double[FFT], cos = new double[FFT / 2], sin = new double[FFT / 2];
    private final int[] rev = new int[FFT];
    private final double[] re = new double[FFT], im = new double[FFT];
    private final double[][] chunkDb = new double[FRAMES][MEL];

    WakeWord(InputStream model) throws IOException {
        DataInputStream in = new DataInputStream(model);
        byte[] all = readAll(in);
        ByteBuffer bb = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        if (bb.getInt() != MAGIC) throw new IOException("not a wake word model");
        if (bb.getInt() != BINS || bb.getInt() != MEL) throw new IOException("unexpected mel bands");
        melW = floats(bb, BINS * MEL);
        layers = new Layer[bb.getInt()];
        int c = 1, wd = MEL;
        for (int i = 0; i < layers.length; i++) {
            Layer l = layers[i] = new Layer();
            l.conv = bb.getInt() == 1;
            l.cin = c;
            l.win = wd;
            if (l.conv) {
                l.cout = bb.getInt();
                if (bb.getInt() != c) throw new IOException("layer " + i + ": channels");
                l.kh = bb.getInt(); l.kw = bb.getInt(); l.padL = bb.getInt(); l.padR = bb.getInt();
                l.act = bb.getInt() == 1; l.alpha = bb.getFloat(); l.floor = bb.getFloat();
                l.w = floats(bb, l.kh * l.kw * l.cout * l.cin);
                l.b = floats(bb, l.cout);
                l.wout = l.win + l.padL + l.padR - l.kw + 1;
                c = l.cout;
            } else {
                l.cout = c;
                l.kh = bb.getInt(); l.kw = bb.getInt(); l.sh = bb.getInt(); l.sw = bb.getInt();
                l.wout = (l.win - l.kw) / l.sw + 1;
            }
            wd = l.wout;
        }
        if (c * wd != 96) throw new IOException("embedding is " + c + "x" + wd);
        dense = new Dense[bb.getInt()];
        int n = EMBEDDINGS * 96;
        for (int i = 0; i < dense.length; i++) {
            Dense d = dense[i] = new Dense();
            d.in = bb.getInt(); d.out = bb.getInt(); d.act = bb.getInt();
            if (d.in != n) throw new IOException("dense " + i + ": inputs");
            d.w = floats(bb, d.in * d.out);
            d.b = floats(bb, d.out);
            if ((d.act & 4) != 0) {
                d.g = floats(bb, d.out);
                d.beta = floats(bb, d.out);
            }
            n = d.out;
        }
        if (n != 1) throw new IOException("classifier has " + n + " outputs");
        for (int i = 0; i < 400; i++) win[56 + i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / 400);
        for (int i = 0; i < FFT / 2; i++) { cos[i] = Math.cos(2 * Math.PI * i / FFT); sin[i] = -Math.sin(2 * Math.PI * i / FFT); }
        for (int i = 0, bits = Integer.numberOfTrailingZeros(FFT); i < FFT; i++)
            rev[i] = Integer.reverse(i) >>> (32 - bits);
    }

    /** Back to silence: a new listening starts here. */
    void reset() {
        java.util.Arrays.fill(ctx, 0);
        fill = CONTEXT;
        input.clear();
        inputBase = melRows = 0;
        for (Layer l : layers) { l.rows.clear(); l.base = l.next = 0; }
        embCount = embedded = 0;
    }

    /** Feeds 16 kHz audio. The highest score of the 80 ms steps it completed, or -1 if none. */
    float feed(short[] pcm, int off, int n) {
        float best = -1;
        for (int i = 0; i < n; i++) {
            ctx[fill++] = pcm[off + i];
            if (fill == ctx.length) {
                best = Math.max(best, chunk());
                System.arraycopy(ctx, CHUNK, ctx, 0, CONTEXT);
                fill = CONTEXT;
            }
        }
        return best;
    }

    /** The last embedding's 96 values (tools/wakeword compares them), or null before the first. */
    float[] lastEmbedding() {
        return embCount == 0 ? null : emb[(embCount - 1) % EMBEDDINGS];
    }

    private float chunk() {
        double max = Double.NEGATIVE_INFINITY;
        for (int f = 0; f < FRAMES; f++) {
            for (int i = 0; i < FFT; i++) { re[rev[i]] = ctx[f * 160 + i] * win[i]; im[rev[i]] = 0; }
            fft();
            double[] db = chunkDb[f];
            java.util.Arrays.fill(db, 0);
            for (int k = 0; k < BINS; k++) {
                double p = re[k] * re[k] + im[k] * im[k];
                if (p == 0) continue;
                for (int m = 0, o = k * MEL; m < MEL; m++) db[m] += p * melW[o + m];
            }
            for (int m = 0; m < MEL; m++) {
                db[m] = 10 * Math.log10(Math.max(db[m], 1e-10));
                if (db[m] > max) max = db[m];
            }
        }
        float best = -1;
        for (int f = 0; f < FRAMES; f++) {
            float[] row = new float[MEL];
            for (int m = 0; m < MEL; m++) row[m] = (float) (Math.max(chunkDb[f][m], max - 80) / 10 + 2);
            if (melRows++ >= 4) input.add(row);  // windows start at mel frame 4 + 8j
        }
        for (int i = 0; i < layers.length; i++) advance(i);
        Layer last = layers[layers.length - 1];
        while (embedded < last.count()) {
            emb[embCount % EMBEDDINGS] = last.row(embedded++);
            embCount++;
            if (embCount >= EMBEDDINGS) best = Math.max(best, classify());
        }
        if (embedded - last.base > 4) { last.rows.subList(0, embedded - last.base).clear(); last.base = embedded; }
        return best;
    }

    private int embedded;

    private int inCount(int i) { return i == 0 ? inputBase + input.size() : layers[i - 1].count(); }

    private float[] inRow(int i, int r) { return i == 0 ? input.get(r - inputBase) : layers[i - 1].row(r); }

    private void advance(int i) {
        Layer l = layers[i];
        int have = inCount(i);
        for (int r = l.next; l.conv ? r + l.kh <= have : r * l.sh + l.kh <= have; r = ++l.next)
            l.rows.add(l.conv ? conv(i, l, r) : pool(i, l, r));
        // what the next row needs of the input is kept, the rest goes
        int keep = l.conv ? l.next : l.next * l.sh;
        if (i == 0) {
            if (keep - inputBase > 16) { input.subList(0, keep - inputBase).clear(); inputBase = keep; }
        } else {
            Layer p = layers[i - 1];
            if (keep - p.base > 16) { p.rows.subList(0, keep - p.base).clear(); p.base = keep; }
        }
    }

    private float[] conv(int i, Layer l, int r) {
        int ci = l.cin, co = l.cout;
        float[] out = new float[l.wout * co];
        for (int x = 0; x < l.wout; x++)
            System.arraycopy(l.b, 0, out, x * co, co);
        for (int dh = 0; dh < l.kh; dh++) {
            float[] in = inRow(i, r + dh);
            for (int dw = 0; dw < l.kw; dw++) {
                int wb = (dh * l.kw + dw) * co * ci;
                for (int x = 0; x < l.wout; x++) {
                    int xi = x + dw - l.padL;
                    if (xi < 0 || xi >= l.win) continue;
                    int ib = xi * ci, ob = x * co;
                    // out[x][:] += in[xi][k] * w[dh][dw][k][:]: a loop the compiler can vectorize
                    for (int k = 0, wk = wb; k < ci; k++, wk += co) {
                        float v = in[ib + k];
                        float[] wt = l.w;
                        for (int o = 0; o < co; o++) out[ob + o] += v * wt[wk + o];
                    }
                }
            }
        }
        if (l.act)
            for (int k = 0; k < out.length; k++) {
                float v = out[k];
                v = v < 0 ? v * l.alpha : v;
                out[k] = Math.max(v, l.floor);
            }
        return out;
    }

    private float[] pool(int i, Layer l, int r) {
        int c = l.cin;
        float[] out = new float[l.wout * c];
        java.util.Arrays.fill(out, Float.NEGATIVE_INFINITY);
        for (int dh = 0; dh < l.kh; dh++) {
            float[] in = inRow(i, r * l.sh + dh);
            for (int x = 0; x < l.wout; x++)
                for (int dw = 0; dw < l.kw; dw++) {
                    int ib = (x * l.sw + dw) * c, ob = x * c;
                    for (int k = 0; k < c; k++) if (in[ib + k] > out[ob + k]) out[ob + k] = in[ib + k];
                }
        }
        return out;
    }

    private float classify() {
        float[] x = new float[EMBEDDINGS * 96];
        for (int t = 0; t < EMBEDDINGS; t++)
            System.arraycopy(emb[(embCount - EMBEDDINGS + t) % EMBEDDINGS], 0, x, t * 96, 96);
        for (Dense d : dense) {
            float[] y = new float[d.out];
            for (int o = 0; o < d.out; o++) {
                float s = d.b[o];
                for (int k = 0, wo = o * d.in; k < d.in; k++) s += x[k] * d.w[wo + k];
                y[o] = s;
            }
            if (d.g != null) {
                float mean = 0, var = 0;
                for (float v : y) mean += v;
                mean /= d.out;
                for (float v : y) var += (v - mean) * (v - mean);
                float inv = (float) (1 / Math.sqrt(var / d.out + 1e-5));
                for (int o = 0; o < d.out; o++) y[o] = (y[o] - mean) * inv * d.g[o] + d.beta[o];
            }
            int act = d.act & 3;
            for (int o = 0; o < d.out; o++)
                y[o] = act == 1 ? Math.max(y[o], 0) : act == 2 ? (float) (1 / (1 + Math.exp(-y[o]))) : y[o];
            x = y;
        }
        return x[0];
    }

    private void fft() {
        for (int size = 2; size <= FFT; size <<= 1) {
            int half = size >> 1, step = FFT / size;
            for (int s = 0; s < FFT; s += size)
                for (int j = 0; j < half; j++) {
                    double c = cos[j * step], sn = sin[j * step];
                    int a = s + j, b = a + half;
                    double tr = re[b] * c - im[b] * sn, ti = re[b] * sn + im[b] * c;
                    re[b] = re[a] - tr; im[b] = im[a] - ti;
                    re[a] += tr; im[a] += ti;
                }
        }
    }

    private static float[] floats(ByteBuffer bb, int n) {
        float[] f = new float[n];
        bb.asFloatBuffer().get(f);
        bb.position(bb.position() + 4 * n);
        return f;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(1 << 21);
        byte[] buf = new byte[1 << 16];
        for (int r; (r = in.read(buf)) > 0; ) out.write(buf, 0, r);
        return out.toByteArray();
    }
}
