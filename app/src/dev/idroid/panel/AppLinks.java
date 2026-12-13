// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Android apps as icons on the iOS Home Screen: launchers only, nothing of the app runs in iOS.
 * For each app the user switches on (settings), the launcher bundle the APK carries
 * (guest/applink, assets/applink/) goes into iOS's install inbox with that app's name, icon and
 * package in its Info.plist. Tapped in iOS, it asks over loopback (127.0.0.1:{@link #PORT},
 * served while the panel is in front) for its package, then goes back to the Home Screen; the
 * panel starts the Android app as a launcher would.
 *
 * <p>Any app on the phone can reach the loopback port, so a request carries a token kept in this
 * app's private preferences and written only into the bundles, and names a package the user
 * switched on: anything else is refused.
 */
final class AppLinks {
    static final int PORT = 27047;
    /** What Pear Assistant's iOS icon asks for: no Android package has a colon. */
    static final String ASSISTANT = ":assistant";
    private static final String TAG = "Pear";
    private static final String PREFS = "applinks", TOKEN = "token", PACKAGES = "packages";
    private static final String BUNDLE = "Payload/PearLink.app/";
    // The launcher's answers (guest/applink/main.m).
    private static final byte FAILED = 0, STARTED = 1, NOT_INSTALLED = 2, REFUSED = 3;

    /** An app a launcher shows: what the settings list. */
    static final class App {
        final String pkg, label;
        final ResolveInfo info;

        App(String pkg, String label, ResolveInfo info) {
            this.pkg = pkg;
            this.label = label;
            this.info = info;
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static synchronized String token(Context c) {
        SharedPreferences p = prefs(c);
        String t = p.getString(TOKEN, null);
        if (t == null) {
            byte[] b = new byte[16];
            new SecureRandom().nextBytes(b);
            StringBuilder s = new StringBuilder();
            for (byte x : b) s.append(String.format("%02x", x & 0xff));
            t = s.toString();
            p.edit().putString(TOKEN, t).commit();
        }
        return t;
    }

    static synchronized Set<String> chosen(Context c) {
        return new HashSet<>(prefs(c).getStringSet(PACKAGES, Collections.<String>emptySet()));
    }

    private static synchronized void choose(Context c, String pkg, boolean on) {
        Set<String> s = chosen(c);
        if (on ? s.add(pkg) : s.remove(pkg)) prefs(c).edit().putStringSet(PACKAGES, s).commit();
    }

    /** What a launcher shows, one row an app (some have several launcher activities), by name. */
    static List<App> launchable(Context c) {
        PackageManager pm = c.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Map<String, App> apps = new LinkedHashMap<>();
        for (ResolveInfo r : pm.queryIntentActivities(main, 0)) {
            String pkg = r.activityInfo.packageName;
            if (pkg.equals(c.getPackageName()) || apps.containsKey(pkg)) continue;
            CharSequence label = r.loadLabel(pm);
            apps.put(pkg, new App(pkg, label != null ? label.toString().trim() : pkg, r));
        }
        List<App> list = new ArrayList<>(apps.values());
        Collator order = Collator.getInstance();
        Collections.sort(list, (a, b) -> order.compare(a.label, b.label));
        return list;
    }

    /** Puts the app's icon on the iOS Home Screen (again, if it is there: with its icon now). */
    static void add(Context context, App app) {
        Context c = context.getApplicationContext();
        install(c, app.pkg, app.label, bundleId(app.pkg), app.info.loadIcon(c.getPackageManager()));
    }

    /**
     * Pear Assistant's icon on the iOS Home Screen: the same launcher, which asks for
     * {@link #ASSISTANT} instead of a package; the panel then listens (PearAssistant).
     */
    static void addAssistant(Context context) {
        Context c = context.getApplicationContext();
        install(c, ASSISTANT, c.getString(R.string.assistant_short), "dev.pear.assistant",
                new android.graphics.drawable.BitmapDrawable(c.getResources(), AssistantOrb.icon(c, 180)));
    }

    private static void install(Context c, String pkg, String label, String bundleId, Drawable icon) {
        choose(c, pkg, true);
        String token = token(c);
        byte[] icon2x = png(icon, 120), icon3x = png(icon, 180);  // 60 pt, an iPhone's @2x and @3x
        String name = label.replaceAll("\\s+", " ");
        Installer.installAsset(c, "assets/applink/", stage -> {
            File bundle = new File(stage, BUNDLE);
            File plist = new File(bundle, "Info.plist");
            String info = new String(Files.readAllBytes(plist.toPath()), StandardCharsets.UTF_8)
                    .replace("@NAME@", xml(name))
                    .replace("@BUNDLE_ID@", bundleId)
                    .replace("@PACKAGE@", pkg)
                    .replace("@TOKEN@", token)
                    .replace("@PORT@", String.valueOf(PORT))
                    .replace("@VERSION@", String.valueOf(System.currentTimeMillis() / 1000));
            write(plist, info.getBytes(StandardCharsets.UTF_8));
            write(new File(bundle, "AppIcon60x60@2x.png"), icon2x);
            write(new File(bundle, "AppIcon60x60@3x.png"), icon3x);
        }, c.getString(R.string.applinks_pending, name), c.getString(R.string.applinks_failed, name));
    }

    /** Its icon in iOS stops working: iOS removes it (touch and hold). */
    static void remove(Context c, String pkg) {
        choose(c.getApplicationContext(), pkg, false);
    }

    /** iOS's bundle identifiers take letters, digits, '-' and '.'; Android's packages also '_'. */
    static String bundleId(String pkg) {
        return "dev.pear.android." + pkg.replace('_', '-');
    }

    private static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static void write(File f, byte[] bytes) throws IOException {
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(bytes);
        }
    }

    /**
     * The icon as a full square: iOS draws its own rounded shape over it. An adaptive icon's
     * layers are 108 dp of which a launcher shows the middle 72, so they reach a quarter of the
     * side past each edge; an older icon brings its own shape and margins, on white.
     */
    static byte[] png(Drawable icon, int size) {
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(Color.WHITE);
        if (icon instanceof AdaptiveIconDrawable) {
            AdaptiveIconDrawable adaptive = (AdaptiveIconDrawable) icon;
            int out = size / 4;
            for (Drawable layer : new Drawable[]{adaptive.getBackground(), adaptive.getForeground()}) {
                if (layer == null) continue;
                layer.setBounds(-out, -out, size + out, size + out);
                layer.draw(canvas);
            }
        } else if (icon != null) {
            icon.setBounds(0, 0, size, size);
            icon.draw(canvas);
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, png);
        bitmap.recycle();
        return png.toByteArray();
    }

    /** Answers the iOS icons while the panel is in front (MainActivity's onStart to onStop). */
    static final class Server implements Runnable {
        private final Activity activity;
        private final Handler ui = new Handler(Looper.getMainLooper());
        private volatile boolean stopped;
        private volatile ServerSocket socket;

        Server(Activity activity) {
            this.activity = activity;
        }

        void start() {
            Thread t = new Thread(this, "applinks");
            t.setDaemon(true);
            t.start();
        }

        void stop() {
            stopped = true;
            close(socket);
        }

        @Override
        public void run() {
            ServerSocket s = null;
            // The last one's socket may still be closing: a few tries.
            for (int i = 0; i < 10 && s == null && !stopped; i++) {
                try {
                    s = new ServerSocket();
                    s.setReuseAddress(true);
                    s.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), PORT), 4);
                } catch (IOException e) {
                    close(s);
                    s = null;
                    if (i == 9) Log.w(TAG, "App links: cannot listen on " + PORT, e);
                    else try { Thread.sleep(300); } catch (InterruptedException ie) { return; }
                }
            }
            if (s == null) return;
            Log.i(TAG, "App links: listening on 127.0.0.1:" + PORT);
            socket = s;
            if (stopped) close(s);
            while (!s.isClosed()) {
                try (Socket client = s.accept()) {
                    serve(client);
                } catch (IOException e) {
                    if (!s.isClosed()) Log.w(TAG, "App links: " + e.getMessage());
                }
            }
        }

        private void serve(Socket client) throws IOException {
            client.setSoTimeout(3000);
            InputStream in = client.getInputStream();
            byte[] buf = new byte[512];
            int n = 0;
            for (int r; n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0; ) {
                n += r;
                if (buf[n - 1] == '\n') break;
            }
            String[] f = new String(buf, 0, n, StandardCharsets.US_ASCII).trim().split(" ");
            Log.i(TAG, "App links: a request (" + n + " bytes, " + f.length + " fields)");
            byte status = REFUSED;
            if (f.length == 4 && f[0].equals("PEAR-LINK") && f[1].equals("1")
                    && MessageDigest.isEqual(f[2].getBytes(StandardCharsets.US_ASCII),
                            token(activity).getBytes(StandardCharsets.US_ASCII))
                    && chosen(activity).contains(f[3])) {
                status = f[3].equals(ASSISTANT) ? assistant() : launch(f[3]);
            } else {
                Log.w(TAG, "App links: refused a request");
            }
            client.getOutputStream().write(status);
            Log.i(TAG, "App links: answered " + status);
        }

        /** Pear Assistant listens, over iOS's Home Screen (the icon goes back to it). */
        private byte assistant() {
            ui.post(() -> {
                if (activity instanceof MainActivity && !activity.isFinishing())
                    ((MainActivity) activity).startAssistant();
            });
            return STARTED;
        }

        /**
         * As a launcher starts it: its task to the front, or a new one. From the panel while it
         * is there, else from the application (Pear is in front either way: this serves only
         * between the panel's onStart and onStop).
         */
        private byte launch(String pkg) {
            Intent intent = activity.getPackageManager().getLaunchIntentForPackage(pkg);
            if (intent == null) {
                Log.w(TAG, "App links: no launch intent for " + pkg);
                return NOT_INSTALLED;
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            byte[] result = {FAILED};
            CountDownLatch done = new CountDownLatch(1);
            ui.post(() -> {
                try {
                    boolean gone = activity.isFinishing() || activity.isDestroyed();
                    (gone ? activity.getApplicationContext() : activity).startActivity(intent);
                    result[0] = STARTED;
                    Log.i(TAG, "App links: started " + pkg + (gone ? " (from the application)" : ""));
                } catch (ActivityNotFoundException e) {
                    Log.w(TAG, "App links: " + pkg + " has no activity to start", e);
                    result[0] = NOT_INSTALLED;
                } catch (RuntimeException e) {
                    Log.w(TAG, "App links: cannot start " + pkg, e);
                }
                done.countDown();
            });
            try {
                if (!done.await(3, TimeUnit.SECONDS)) {
                    Log.w(TAG, "App links: the main thread did not start " + pkg + " in 3 s");
                    return FAILED;
                }
            } catch (InterruptedException e) {
                return FAILED;
            }
            return result[0];
        }

        private static void close(ServerSocket s) {
            if (s == null) return;
            try { s.close(); } catch (IOException ignored) { }
        }
    }
}
