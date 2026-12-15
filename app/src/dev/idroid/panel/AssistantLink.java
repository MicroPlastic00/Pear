// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Pear Assistant's way into iOS: two FIFOs in the root that the guest's pear-assistantd
 * (guest/assistant) reads and answers, as the microphone's (MicLink) and the clipboard's are.
 * They are in this app's private directory, so no other Android app reaches them, and in iOS
 * they are root's alone. One request at a time, a line each way:
 *
 * <pre>
 *   "&lt;id&gt; OPEN &lt;bundle id&gt;"      "&lt;id&gt; OK" | "&lt;id&gt; ERR &lt;why&gt;"
 *   "&lt;id&gt; TIMER &lt;seconds&gt;"       "&lt;id&gt; OK &lt;how&gt;" | "&lt;id&gt; ERR &lt;why&gt;"
 *   "&lt;id&gt; APPS"                  "&lt;id&gt; APP &lt;bundle id&gt;\t&lt;name&gt;" ... "&lt;id&gt; OK &lt;count&gt;"
 * </pre>
 */
final class AssistantLink {
    private static final String TAG = "Pear";
    static final String IN = "private/var/pear-assist-in", OUT = "private/var/pear-assist-out";

    /** iOS's answer: ok, what the daemon said after OK or ERR, and the lines before it. */
    static final class Reply {
        final boolean ok;
        final String detail;
        final List<String> lines;

        Reply(boolean ok, String detail, List<String> lines) {
            this.ok = ok;
            this.detail = detail;
            this.lines = lines;
        }
    }

    /** No daemon is reading: iOS is not up yet, or an older build's root. */
    static final class NotRunning extends IOException {
        NotRunning() { super("pear-assistantd is not running"); }
    }

    private final File root, in, out;
    private int next = (int) (System.nanoTime() & 0xffff);

    AssistantLink(Context c) {
        root = new File(Device.PHONE.home(c), "root");
        in = new File(root, IN);
        out = new File(root, OUT);
    }

    /** The FIFOs, before iOS starts (GuestFiles): the daemon only opens them. */
    static void prepare(File root) {
        for (String name : new String[]{IN, OUT}) {
            try {
                Os.mkfifo(new File(root, name).getPath(), 0600);
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.EEXIST) Log.w(TAG, "Assistant FIFO unavailable", e);
            }
        }
    }

    synchronized Reply call(String command, long timeoutMs) throws IOException {
        int id = next++ & 0xffff;
        byte[] request = (id + " " + command.replace('\n', ' ') + "\n").getBytes(StandardCharsets.UTF_8);
        if (request.length > 4096) throw new IOException("request too long");
        FileDescriptor r = null, w = null;
        try {
            r = Os.open(out.getPath(), OsConstants.O_RDONLY | OsConstants.O_NONBLOCK | OsConstants.O_CLOEXEC, 0);
            if (!OsConstants.S_ISFIFO(Os.fstat(r).st_mode)) throw new IOException("not a FIFO: " + out);
            byte[] buf = new byte[8192];
            try {  // an answer to a request given up on
                while (Os.read(r, buf, 0, buf.length) > 0) { }
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.EAGAIN) throw e;
            }
            try {
                w = Os.open(in.getPath(), OsConstants.O_WRONLY | OsConstants.O_NONBLOCK | OsConstants.O_CLOEXEC, 0);
            } catch (ErrnoException e) {
                if (e.errno == OsConstants.ENXIO || e.errno == OsConstants.ENOENT) throw new NotRunning();
                throw e;
            }
            if (Os.write(w, request, 0, request.length) != request.length) throw new IOException("short write");
            Os.close(w);
            w = null;

            String prefix = id + " ";
            List<String> lines = new ArrayList<>();
            StringBuilder pending = new StringBuilder();
            byte[] partial = new byte[0];
            long deadline = System.currentTimeMillis() + timeoutMs;
            StructPollfd p = new StructPollfd();
            p.fd = r;
            p.events = (short) OsConstants.POLLIN;
            while (true) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) throw new IOException("iOS did not answer in " + timeoutMs + " ms");
                if (Os.poll(new StructPollfd[]{p}, (int) Math.min(left, Integer.MAX_VALUE)) == 0) continue;
                int n;
                try {
                    n = Os.read(r, buf, 0, buf.length);
                } catch (ErrnoException e) {
                    if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) continue;
                    throw e;
                }
                if (n <= 0) continue;
                // Lines may split anywhere, a multibyte character too: decode whole lines only.
                byte[] all = new byte[partial.length + n];
                System.arraycopy(partial, 0, all, 0, partial.length);
                System.arraycopy(buf, 0, all, partial.length, n);
                int start = 0;
                for (int i = 0; i < all.length; i++) {
                    if (all[i] != '\n') continue;
                    String line = new String(all, start, i - start, StandardCharsets.UTF_8);
                    start = i + 1;
                    if (!line.startsWith(prefix)) continue;  // another request's
                    String rest = line.substring(prefix.length());
                    if (rest.equals("OK") || rest.startsWith("OK ")) return new Reply(true, rest.length() > 3 ? rest.substring(3) : "", lines);
                    if (rest.equals("ERR") || rest.startsWith("ERR ")) return new Reply(false, rest.length() > 4 ? rest.substring(4) : "", lines);
                    lines.add(rest);
                }
                partial = new byte[all.length - start];
                System.arraycopy(all, start, partial, 0, partial.length);
            }
        } catch (ErrnoException e) {
            throw new IOException(e.getMessage(), e);
        } finally {
            close(w);
            close(r);
        }
    }

    /** A file iOS names by its path in iOS, where it is on Android. */
    File guestFile(String iosPath) {
        return new File(root, iosPath.startsWith("/") ? iosPath.substring(1) : iosPath);
    }

    /** The apps on iOS's Home Screen, as iOS names them, or null where it does not say. */
    /** A voice iOS can speak with (AVSpeechSynthesisVoice). */
    static final class Voice {
        final String id, name, language;
        final boolean siri;

        Voice(String id, String name, String language) {
            this.id = id;
            this.name = name;
            this.language = language;
            siri = id.toLowerCase(java.util.Locale.ROOT).contains("siri");
        }
    }

    /** iOS's installed voices, or null when it cannot say. */
    List<Voice> voices() {
        try {
            Reply reply = call("VOICES", 6000);
            if (!reply.ok) return null;
            List<Voice> voices = new ArrayList<>();
            for (String line : reply.lines) {
                if (!line.startsWith("VOICE ")) continue;
                String[] f = line.substring(6).split("\t");
                if (f.length >= 3) voices.add(new Voice(f[0], f[1], f[2]));
            }
            return voices;
        } catch (IOException e) {
            Log.i(TAG, "Assistant: no voice list: " + e.getMessage());
            return null;
        }
    }

    List<AssistantCommands.App> apps() {
        try {
            Reply reply = call("APPS", 4000);
            if (!reply.ok) return null;
            List<AssistantCommands.App> apps = new ArrayList<>();
            for (String line : reply.lines) {
                if (!line.startsWith("APP ")) continue;
                int tab = line.indexOf('\t');
                if (tab > 4) apps.add(new AssistantCommands.App(line.substring(4, tab), line.substring(tab + 1)));
            }
            return apps.isEmpty() ? null : apps;
        } catch (IOException e) {
            Log.i(TAG, "Assistant: no app list: " + e.getMessage());
            return null;
        }
    }

    private static void close(FileDescriptor fd) {
        if (fd == null) return;
        try {
            Os.close(fd);
        } catch (ErrnoException ignored) {
        }
    }
}
