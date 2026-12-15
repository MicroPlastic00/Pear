// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;

/**
 * Listens for "Hey Siri" while iOS is in front (Pear Assistant's Siri mode, a switch in the
 * settings): 16 kHz from the microphone through {@link WakeWord}, on a thread of its own. Heard,
 * the same recording goes on into a pipe the speech recognizer reads (its EXTRA_AUDIO_SOURCE), so
 * "Hey Siri, set a timer" said in one breath loses nothing to a microphone changing hands. The
 * assistant gives it back with {@link #resume}. It steps aside while iOS records (MicLink).
 */
final class WakeListener {
    private static final String TAG = "Pear";
    static final int RATE = 16000;
    private static final int STEP = 1280;  // 80 ms: WakeWord's chunk

    interface Host {
        /** Main thread: the wake word, and the pipe whose audio follows it. */
        void heard(ParcelFileDescriptor audio, float score);
    }

    private final Context context;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Thread worker;
    private volatile boolean detecting = true;
    private volatile ParcelFileDescriptor command;  // the recognizer's pipe, after the wake word
    private volatile long quietUntil;
    private WakeWord model;
    private float threshold = 0.5f;

    WakeListener(Context context, Host host) {
        this.context = context.getApplicationContext();
        this.host = host;
    }

    /** The model is in this build (assets/wake/wake.bin). */
    static boolean available(Context c) {
        try (InputStream in = c.getAssets().open("wake/wake.bin")) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    void setThreshold(float t) { threshold = t; }

    boolean running() { return worker != null; }

    /** Starts listening, if the microphone may be used. */
    synchronized void start() {
        if (worker != null) return;
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
        detecting = true;
        quietUntil = SystemClock.elapsedRealtime() + 600;
        Thread t = new Thread(this::run, "pear-wake");
        worker = t;
        t.start();
    }

    /** Stops and lets go of the microphone. */
    synchronized void stop() {
        Thread t = worker;
        worker = null;
        if (t != null) t.interrupt();
        closeCommand();
    }

    /** After the assistant: back to listening for the wake word, after a short quiet. */
    void resume() {
        closeCommand();
        quietUntil = SystemClock.elapsedRealtime() + 1200;
        detecting = true;
    }

    /** The request is over: the recognizer reads to the end of the recording and answers. */
    void endCommand() {
        closeCommand();
    }

    private void closeCommand() {
        ParcelFileDescriptor p = command;
        command = null;
        if (p != null) try { p.close(); } catch (IOException ignored) { }
    }

    private void run() {
        Thread self = Thread.currentThread();
        AudioRecord rec = null;
        short[] pcm = new short[STEP];
        byte[] bytes = new byte[STEP * 2];
        int hits = 0;
        try {
            if (model == null) {
                try (InputStream in = context.getAssets().open("wake/wake.bin")) {
                    model = new WakeWord(in);
                }
            }
            model.reset();
            while (worker == self) {
                if (MicLink.recording) {  // iOS has the microphone
                    if (rec != null) { rec.release(); rec = null; }
                    SystemClock.sleep(400);
                    continue;
                }
                if (rec == null) {
                    int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                    rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, Math.max(min, RATE));
                    rec.startRecording();
                    if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                        Log.w(TAG, "Wake word: the microphone did not start");
                        rec.release();
                        rec = null;
                        SystemClock.sleep(2000);
                        continue;
                    }
                    model.reset();
                    hits = 0;
                }
                int n = rec.read(pcm, 0, STEP);
                if (n <= 0) {
                    if (n < 0) { rec.release(); rec = null; SystemClock.sleep(500); }
                    continue;
                }
                ParcelFileDescriptor out = command;
                if (out != null) {
                    for (int i = 0; i < n; i++) { bytes[2 * i] = (byte) pcm[i]; bytes[2 * i + 1] = (byte) (pcm[i] >> 8); }
                    try {
                        Os.write(out.getFileDescriptor(), bytes, 0, n * 2);
                    } catch (ErrnoException e) {
                        // EAGAIN: the recognizer is behind or done reading; EPIPE: it closed
                        if (e.errno != OsConstants.EAGAIN) closeCommand();
                    }
                    continue;
                }
                if (!detecting) continue;
                float score = model.feed(pcm, 0, n);
                if (score < 0) continue;
                if (SystemClock.elapsedRealtime() < quietUntil) { hits = 0; continue; }
                hits = score >= threshold ? hits + 1 : 0;
                if (hits >= 2 || score >= Math.min(0.95f, threshold + 0.35f)) {
                    hits = 0;
                    detecting = false;
                    model.reset();
                    ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                    Os.fcntlInt(pipe[1].getFileDescriptor(), OsConstants.F_SETFL, OsConstants.O_NONBLOCK);
                    command = pipe[1];
                    final float s = score;
                    Log.i(TAG, "Wake word heard: " + s);
                    main.post(() -> host.heard(pipe[0], s));
                }
            }
        } catch (IOException | ErrnoException | RuntimeException e) {
            Log.w(TAG, "Wake word listener stopped", e);
        } finally {
            if (rec != null) rec.release();
            if (worker == self) worker = null;
        }
    }
}
