// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.role.RoleManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

/**
 * Pear as the phone's Home app, if the user makes it one (Android's Settings, default apps,
 * Home; or Pear's settings): Android's Home, the gesture or the button, comes here, and this
 * brings iOS's task (MainActivity) back to the front and presses iOS's own Home button, so
 * going Home on the phone lands on iOS's Home Screen and iOS is never left with one swipe.
 *
 * The way out to Android's own home screen (the system's launcher, the Home app before Pear):
 * a silent notification while Pear holds the Home role, a row in Pear's settings, and this
 * screen's buttons, shown when there is no iOS to go back to (it went to the back by itself,
 * with nothing on its panel, or keeps closing).
 */
public final class HomeActivity extends Activity {
    private static final String PREFS = "home";
    private static final String CHANNEL = "home";
    private static final int NOTIFICATION = 7;
    /** More starts of iOS than this, each within LOOP_MS of the last and none reaching iOS: a loop. */
    private static final int LOOP_STARTS = 4;
    private static final long LOOP_MS = 15_000;
    /** iOS takes two Home presses this close together for its App Switcher: one Home is one. */
    private static final long HOME_APART_MS = 600;
    /** The role's dialog, for an activity's onActivityResult (SettingsActivity). */
    static final int REQUEST_HOME = 0x484d;
    /** A Home asked for is pressed by a link that reaches iOS this soon after, or not at all. */
    static final long HOME_WITHIN_MS = 5_000;

    /** When a Home last came for iOS, for MainActivity's next resume (takeHome); 0: none. */
    private static volatile long homeAt;
    /** MainActivity went to the back by itself (backWithoutGesture): Home does not send it back. */
    static volatile boolean iosLeft;

    private boolean pressed;  // a Home (or the boot's start) came since the last resume
    private Ui ui;
    private LinearLayout body;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ui = new Ui(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = ui.dp(32);
        body.setPadding(pad, pad, pad, pad);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(body, lp);
        setContentView(root);
        pressed = true;
        notifyWayOut(this);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        pressed = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean home = pressed;
        pressed = false;
        // Back here with no Home pressed: iOS left by itself (nothing on its panel), so this
        // screen stays; otherwise (Home, or a system that comes back Home without saying so,
        // as a gesture's end may) iOS comes back to the front.
        if (!home && iosLeft) {
            show(false);
            return;
        }
        if (looping()) {
            show(true);
            return;
        }
        toIos(home);
    }

    @Override
    protected void onPause() {
        super.onPause();
        body.removeAllViews();  // a screen for one visit: the next is built for what it finds
    }

    @Override
    public void onBackPressed() {
        // The Home app has nothing behind it.
    }

    /** iOS's task to the front (MainActivity, as the launcher's icon opens it), and its Home pressed. */
    private void toIos(boolean home) {
        iosLeft = false;
        long now = SystemClock.uptimeMillis();
        if (home && now - lastHome >= HOME_APART_MS) homeAt = now;
        if (home) lastHome = now;
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        long at = SystemClock.elapsedRealtime();
        int starts = at - p.getLong("start_at", -LOOP_MS) < LOOP_MS ? p.getInt("starts", 0) + 1 : 1;
        p.edit().putLong("start_at", at).putInt("starts", starts).apply();
        Intent ios = new Intent(this, MainActivity.class)
                .setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        startActivity(ios, ActivityOptions.makeCustomAnimation(this, android.R.anim.fade_in, 0).toBundle());
    }

    private static long lastHome;

    /** iOS was started again and again without coming up (MainActivity.onResume: reached). */
    private boolean looping() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        return p.getInt("starts", 0) >= LOOP_STARTS
                && SystemClock.elapsedRealtime() - p.getLong("start_at", 0) < LOOP_MS;
    }

    /** MainActivity came up: the starts so far were no loop. */
    static void reached(Context c) {
        iosLeft = false;
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (p.getInt("starts", 0) != 0) p.edit().putInt("starts", 0).apply();
    }

    /** A Home that came for iOS since the last call, and recently enough to press: taken once. */
    static boolean takeHome() {
        long at = homeAt;
        homeAt = 0;
        return at != 0 && SystemClock.uptimeMillis() - at < HOME_WITHIN_MS;
    }

    /** This screen, when it stays: back to iOS, Android's home screen, Pear's settings, the Home app. */
    private void show(boolean loop) {
        body.removeAllViews();
        ui.label(body, "Pear", 28, ui.textPrimary).setGravity(Gravity.CENTER);
        ui.text(body, getString(loop ? R.string.home_loop : R.string.home_left), 15, ui.textSecondary, ui.dp(8))
                .setGravity(Gravity.CENTER);
        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.VERTICAL);
        buttons.setGravity(Gravity.CENTER_HORIZONTAL);
        body.addView(buttons, ui.wrap(ui.dp(24)));
        Button ios = ui.button(buttons, getString(R.string.home_open_ios), v -> {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt("starts", 0).apply();
            toIos(false);
        });
        ui.primary(ios);
        Intent android = androidHome(this);
        if (android != null) ui.button(buttons, getString(R.string.home_android), v -> startActivity(android));
        ui.button(buttons, getString(R.string.settings_title),
                v -> startActivity(new Intent(this, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        ui.button(buttons, getString(R.string.home_choose), v -> chooseHome(this));
    }

    // ---- the way out, for the notification and the settings too ----

    /** Whether Pear is the phone's Home app now. */
    static boolean isHome(Context c) {
        if (Build.VERSION.SDK_INT < 29) return false;
        RoleManager roles = c.getSystemService(RoleManager.class);
        return roles != null && roles.isRoleAvailable(RoleManager.ROLE_HOME) && roles.isRoleHeld(RoleManager.ROLE_HOME);
    }

    /**
     * Android's own home screen: the Home app other than Pear, the system's own first (on this
     * phone the one it came with), as an ordinary activity in a task of its own. Null if there
     * is none (Android's FallbackHome, which only waits for the user's unlock, does not count).
     */
    static Intent androidHome(Context c) {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ComponentName best = null;
        boolean bestSystem = false;
        for (ResolveInfo r : c.getPackageManager().queryIntentActivities(home, 0)) {
            ActivityInfo a = r.activityInfo;
            if (a == null || a.packageName.equals(c.getPackageName()) || r.priority < 0) continue;
            boolean system = (a.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            if (best == null || (system && !bestSystem)) {
                best = new ComponentName(a.packageName, a.name);
                bestSystem = system;
            }
        }
        if (best == null) return null;
        return new Intent(Intent.ACTION_MAIN).setComponent(best)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
    }

    /**
     * The Home app, the user's to choose: not Pear yet, Android's own ask (the role's dialog);
     * Pear already, Android's settings of the default Home app, to choose another.
     */
    static void chooseHome(Activity a) {
        if (Build.VERSION.SDK_INT >= 29 && !isHome(a)) {
            RoleManager roles = a.getSystemService(RoleManager.class);
            if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_HOME)) {
                try {
                    a.startActivityForResult(roles.createRequestRoleIntent(RoleManager.ROLE_HOME), REQUEST_HOME);
                    return;
                } catch (android.content.ActivityNotFoundException ignored) {
                    // no dialog for it on this system: its settings, as below
                }
            }
        }
        try {
            a.startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
        } catch (android.content.ActivityNotFoundException e) {
            a.startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    /**
     * While Pear is the Home app, a silent notification (at the bottom of the shade, no icon in
     * the status bar) opens Android's home screen; otherwise there is none. Needs the
     * notification permission, which the settings' Home row asks for.
     */
    static void notifyWayOut(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        Intent android = isHome(c) ? androidHome(c) : null;
        if (android == null) {
            nm.cancel(NOTIFICATION);
            return;
        }
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, c.getString(R.string.home_channel),
                NotificationManager.IMPORTANCE_MIN));
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(c, NOTIFICATION, android, flags);
        PendingIntent choose = PendingIntent.getActivity(c, NOTIFICATION + 1,
                new Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags);
        Notification n = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(c.getString(R.string.home_note_title))
                .setContentText(c.getString(R.string.home_note_text))
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, c.getString(R.string.home_choose), choose).build())
                .setOngoing(true)
                .setShowWhen(false)
                .setLocalOnly(true)
                .build();
        try {
            nm.notify(NOTIFICATION, n);
        } catch (SecurityException ignored) {
            // no notification permission: the settings' row and this screen remain
        }
    }
}
