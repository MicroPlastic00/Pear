// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.Manifest;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.ModelDownloadListener;
import android.speech.RecognitionListener;
import android.speech.RecognitionService;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Pear Assistant: spoken requests for iOS, heard on Android and done in iOS, with no network.
 *
 * <p>Android's speech recognizer listens: the platform's on-device one where the system names
 * one, otherwise Google's Speech Services (com.google.android.tts), which recognizes on the
 * phone from the offline language packs it has (HyperOS names no on-device recognizer, so
 * {@link SpeechRecognizer#isOnDeviceRecognitionAvailable} is false there while that service
 * recognizes in airplane mode). What was heard is read by {@link AssistantCommands} and done
 * in iOS by pear-assistantd over {@link AssistantLink}; the answer is spoken with Android's
 * text to speech. Siri is not involved: its server side needs Apple's account, and nothing
 * here stands in for it.
 */
final class PearAssistant {
    static final String ACTION = "dev.idroid.panel.ASSISTANT";
    static final int REQUEST = 397;  // RECORD_AUDIO (MicLink's is 396)
    private static final String TAG = "Pear", PREFS = "assistant", LANGUAGE = "language";
    private static final String GOOGLE_SPEECH = "com.google.android.tts";

    private final MainActivity activity;
    private final Ui ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final AssistantLink link;
    private final AssistantSounds sounds = new AssistantSounds();
    private Dialog dialog;
    private LinearLayout card;
    private AssistantOrb orb;
    private TextView heard, said, chip;
    private SpeechRecognizer recognizer;
    private TextToSpeech tts;
    private boolean ttsReady, listening, askingLength, pendingStart, downloaded;
    private int session;  // every start and close: callbacks of an older one do nothing
    private String partial = "";
    private List<AssistantCommands.App> apps;
    private Runnable afterSpeech;

    PearAssistant(MainActivity activity) {
        this.activity = activity;
        ui = new Ui(activity);
        link = new AssistantLink(activity);
    }

    private SharedPreferences prefs() {
        return activity.getSharedPreferences(PREFS, 0);
    }

    /** The language to listen in: the chip's choice, else Polish on a Polish phone, else English. */
    private boolean polish() {
        String l = prefs().getString(LANGUAGE, "");
        return l.isEmpty() ? Locale.getDefault().getLanguage().equals("pl") : l.equals("pl");
    }

    private String t(String en, String pl) {
        return polish() ? pl : en;
    }

    // ---- Starting and stopping --------------------------------------------------------------

    /** The trigger: opens the panel and listens; again while it listens, stops listening. */
    void start() {
        if (dialog != null && dialog.isShowing()) {
            if (listening && recognizer != null) recognizer.stopListening();
            else listen();
            return;
        }
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingStart = true;
            activity.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST);
            return;
        }
        final int s = ++session;
        askingLength = false;
        show();
        sounds.play(AssistantSounds.LISTEN);
        main.postDelayed(() -> { if (s == session) listen(); }, 230);  // the sound is not heard as speech
        ensureTts();
        io.execute(() -> {
            List<AssistantCommands.App> list = link.apps();
            main.post(() -> apps = list);
        });
    }

    void permissionResult(boolean granted) {
        if (!pendingStart) return;
        pendingStart = false;
        if (granted) main.post(this::start);
    }

    /** Away from the panel (pause), or a tap beside the card. */
    void close(boolean animated) {
        session++;
        listening = false;
        afterSpeech = null;
        if (recognizer != null) {
            recognizer.destroy();
            recognizer = null;
        }
        if (tts != null) tts.stop();
        final Dialog d = dialog;
        dialog = null;
        if (d == null || !d.isShowing()) return;
        if (!animated) {
            d.dismiss();
            return;
        }
        card.animate().cancel();
        card.animate().alpha(0).translationY(ui.dp(48)).scaleX(0.94f).scaleY(0.94f).setDuration(220)
                .withEndAction(d::dismiss).start();
    }

    void release() {
        close(false);
        if (tts != null) tts.shutdown();
        tts = null;
        sounds.release();
        io.shutdownNow();
    }

    // ---- The panel ---------------------------------------------------------------------------

    private TextView text(float sp, int color, boolean bold) {
        TextView v = new TextView(activity);
        v.setTextSize(sp);
        v.setTextColor(color);
        if (bold) v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return v;
    }

    private void show() {
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(ui.dp(8), ui.dp(8), ui.dp(14), ui.dp(8));
        card.setBackground(ui.sheet(ui.dp(30)));
        card.setElevation(ui.dp(12));
        orb = new AssistantOrb(activity);
        card.addView(orb, new LinearLayout.LayoutParams(ui.dp(76), ui.dp(76)));

        LinearLayout lines = new LinearLayout(activity);
        lines.setOrientation(LinearLayout.VERTICAL);
        lines.setPadding(ui.dp(6), 0, ui.dp(8), 0);
        heard = text(19, ui.textPrimary, true);
        heard.setMaxLines(3);
        heard.setEllipsize(TextUtils.TruncateAt.START);
        said = text(14, ui.textSecondary, false);
        said.setMaxLines(3);
        lines.addView(heard);
        lines.addView(said);
        card.addView(lines, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        chip = text(12, ui.textPrimary, true);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(ui.dp(9), ui.dp(4), ui.dp(9), ui.dp(4));
        GradientDrawable pill = new GradientDrawable();
        pill.setCornerRadius(ui.dp(12));
        pill.setStroke(ui.dp(1), 0x66ffffff);
        chip.setBackground(pill);
        chip.setText(polish() ? "PL" : "EN");
        chip.setContentDescription(activity.getString(R.string.assistant_language));
        chip.setOnClickListener(v -> {
            prefs().edit().putString(LANGUAGE, polish() ? "en" : "pl").apply();
            chip.setText(polish() ? "PL" : "EN");
            askingLength = false;
            listen();
        });
        card.addView(chip);

        FrameLayout holder = new FrameLayout(activity);
        int margin = ui.dp(12);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        lp.setMargins(margin, margin, margin, margin);
        holder.addView(card, lp);
        dialog.setContentView(holder);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setOnCancelListener(d -> {
            sounds.play(AssistantSounds.CANCEL);
            close(false);
        });
        Window w = dialog.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        w.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        w.setLayout(Math.min(dm.widthPixels, ui.dp(520)), ViewGroup.LayoutParams.WRAP_CONTENT);
        w.setWindowAnimations(0);
        WindowManager.LayoutParams a = w.getAttributes();
        a.y = ui.dp(10);
        w.setAttributes(a);
        heard.setText("");
        said.setText("");
        dialog.show();
        // It springs up from below, a little small, and settles.
        card.setAlpha(0);
        card.setTranslationY(ui.dp(70));
        card.setScaleX(0.88f);
        card.setScaleY(0.88f);
        card.animate().alpha(1).translationY(0).scaleX(1).scaleY(1).setDuration(420)
                .setInterpolator(new OvershootInterpolator(1.15f)).start();
    }

    /** A line's new text eases in from just below. */
    private void line(TextView v, String text) {
        if (v == null || text.contentEquals(v.getText())) return;
        v.animate().cancel();
        v.setAlpha(0);
        v.setTranslationY(ui.dp(6));
        v.setText(text);
        v.animate().alpha(1).translationY(0).setDuration(200).start();
    }

    // ---- Listening -----------------------------------------------------------------------------

    private SpeechRecognizer newRecognizer() {
        if (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(activity))
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(activity);
        PackageManager pm = activity.getPackageManager();
        ComponentName best = null;
        int rank = Integer.MAX_VALUE;
        for (ResolveInfo ri : pm.queryIntentServices(new Intent(RecognitionService.SERVICE_INTERFACE), 0)) {
            String pkg = ri.serviceInfo.packageName;
            int r = pkg.equals(GOOGLE_SPEECH) ? 0 : pkg.equals("com.google.android.as") ? 1 : Integer.MAX_VALUE;
            if (r < rank) {
                rank = r;
                best = new ComponentName(pkg, ri.serviceInfo.name);
            }
        }
        if (best != null) return SpeechRecognizer.createSpeechRecognizer(activity, best);
        // Whatever the phone's settings name: may need the network.
        return SpeechRecognizer.isRecognitionAvailable(activity) ? SpeechRecognizer.createSpeechRecognizer(activity) : null;
    }

    private Intent request() {
        String tag = polish() ? "pl-PL" : "en-US";
        return new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.getPackageName());
    }

    private void listen() {
        if (dialog == null) return;
        final int s = ++session;
        afterSpeech = null;
        if (tts != null) tts.stop();
        if (recognizer != null) recognizer.destroy();
        recognizer = newRecognizer();
        if (recognizer == null) {
            fail(t("This phone has no speech recognizer.", "Ten telefon nie ma rozpoznawania mowy."), null);
            return;
        }
        partial = "";
        listening = true;
        orb.setState(AssistantOrb.LISTENING);
        line(heard, "");
        line(said, askingLength ? t("For how long?", "Na ile?") : t("Listening…", "Słucham…"));
        recognizer.setRecognitionListener(new RecognitionListener() {
            boolean done;

            @Override public void onReadyForSpeech(Bundle b) { }
            @Override public void onBeginningOfSpeech() { }
            @Override public void onBufferReceived(byte[] b) { }
            @Override public void onEvent(int type, Bundle b) { }

            @Override public void onRmsChanged(float db) {
                if (s == session) orb.level((db + 2) / 12f);
            }

            @Override public void onPartialResults(Bundle b) {
                if (s != session) return;
                String text = first(b);
                if (text.isEmpty()) return;
                if (partial.isEmpty()) line(heard, text); else heard.setText(text);
                partial = text;
            }

            @Override public void onEndOfSpeech() {
                if (s != session) return;
                listening = false;
                orb.setState(AssistantOrb.THINKING);
            }

            @Override public void onResults(Bundle b) {
                if (s != session || done) return;
                done = true;
                listening = false;
                // Google's on-device service may end with an empty bundle: its last partial stands.
                String text = first(b);
                handle(text.isEmpty() ? partial : text);
            }

            @Override public void onError(int error) {
                if (s != session || done) return;
                done = true;
                listening = false;
                Log.i(TAG, "Assistant: recognizer error " + error);
                if ((error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                        && !partial.isEmpty()) {
                    handle(partial);
                } else if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    fail(t("I didn't hear anything.", "Nic nie słyszę."), null);
                } else if ((error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                        || error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED) && !downloaded) {
                    download();
                } else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    fail(t("Pear needs the microphone.", "Pear potrzebuje mikrofonu."), null);
                } else if (error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                        || error == SpeechRecognizer.ERROR_SERVER || error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED) {
                    fail(t("The speech recognizer wants the network.", "Rozpoznawanie mowy chce internetu."), null);
                } else {
                    fail(t("Speech recognition failed.", "Rozpoznawanie mowy nie zadziałało.") + " (" + error + ")", null);
                }
            }

            @Override public void onLanguageDetection(Bundle b) { }
        });
        recognizer.startListening(request());
    }

    private static String first(Bundle b) {
        if (b == null) return "";
        ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return r == null || r.isEmpty() || r.get(0) == null ? "" : r.get(0).trim();
    }

    /** The language's offline pack, from the recognizer's own service (once, with the network). */
    private void download() {
        downloaded = true;
        final int s = session;
        orb.setState(AssistantOrb.THINKING);
        line(said, t("Getting the offline speech model…", "Pobieram model mowy offline…"));
        String missing = t("The offline English speech model is missing. Connect to the internet once and try again.",
                "Brakuje modelu mowy offline po polsku. Połącz się raz z internetem i spróbuj ponownie.");
        if (Build.VERSION.SDK_INT < 33 || recognizer == null) {
            fail(missing, null);
            return;
        }
        if (Build.VERSION.SDK_INT < 34) {
            recognizer.triggerModelDownload(request());
            main.postDelayed(() -> { if (s == session) listen(); }, 8000);
            return;
        }
        recognizer.triggerModelDownload(request(), activity.getMainExecutor(), new ModelDownloadListener() {
            @Override public void onProgress(int percent) {
                if (s == session) line(said, t("Getting the offline speech model… ", "Pobieram model mowy offline… ") + percent + "%");
            }
            @Override public void onSuccess() { if (s == session) listen(); }
            @Override public void onScheduled() { if (s == session) fail(missing, null); }
            @Override public void onError(int error) { if (s == session) fail(missing, null); }
        });
    }

    // ---- Doing it ------------------------------------------------------------------------------

    private void handle(String text) {
        if (dialog == null) return;
        heard.setText(text);
        orb.setState(AssistantOrb.THINKING);
        Log.i(TAG, "Assistant heard: " + text);
        if (askingLength) {
            askingLength = false;
            int seconds = AssistantCommands.duration(AssistantCommands.fold(text));
            if (seconds > 0) timer(seconds);
            else fail(t("I didn't get how long.", "Nie wiem, na ile."), null);
            return;
        }
        AssistantCommands.Command c = AssistantCommands.parse(text);
        switch (c.kind) {
            case AssistantCommands.TIMER:
                timer(c.seconds);
                break;
            case AssistantCommands.TIMER_NO_LENGTH:
                askingLength = true;
                say(t("For how long?", "Na ile?"), AssistantOrb.SPEAKING, this::listen);
                break;
            case AssistantCommands.OPEN:
                open(c.app);
                break;
            default:
                fail(text.isEmpty() ? t("I didn't hear anything.", "Nic nie słyszę.")
                        : t("For now I can set timers and open apps.", "Na razie umiem nastawiać minutnik i otwierać aplikacje."), null);
        }
    }

    private void timer(int seconds) {
        final int s = session;
        final boolean pl = polish();
        io.execute(() -> {
            String error = null, how = "";
            try {
                AssistantLink.Reply r = link.call("TIMER " + seconds, 5000);
                if (r.ok) how = r.detail; else error = r.detail;
            } catch (AssistantLink.NotRunning e) {
                error = "not running";
            } catch (IOException e) {
                error = e.getMessage();
            }
            final String failed = error, result = how;
            main.post(() -> {
                if (s != session) return;
                String length = AssistantCommands.length(seconds, pl);
                if (failed != null) {
                    Log.w(TAG, "Assistant: timer: " + failed);
                    fail(notDone(failed), null);
                } else if (result.startsWith("shown")) {
                    // iOS has the Clock's timers open, but this firmware would not start one.
                    succeed(t("The Clock's timers are open: start " + length + " there.",
                            "Oto minutniki. Nastaw tam " + length + "."), "⏱ " + AssistantCommands.clock(seconds));
                } else {
                    succeed(t("Timer set for " + length + ".", "Minutnik nastawiony na " + length + "."),
                            "⏱ " + AssistantCommands.clock(seconds));
                }
            });
        });
    }

    private void open(String name) {
        final int s = session;
        io.execute(() -> {
            List<AssistantCommands.App> list = apps != null ? apps : link.apps();
            AssistantCommands.App app = AssistantCommands.findApp(name, list != null ? list : AssistantCommands.systemApps());
            String error = null;
            if (app != null) {
                try {
                    AssistantLink.Reply r = link.call("OPEN " + app.bundle, 5000);
                    if (!r.ok) error = r.detail;
                } catch (AssistantLink.NotRunning e) {
                    error = "not running";
                } catch (IOException e) {
                    error = e.getMessage();
                }
            }
            final String failed = error;
            main.post(() -> {
                if (s != session) return;
                if (app == null) {
                    fail(t("I can't find an app called “" + name + "”.", "Nie mogę znaleźć aplikacji „" + name + "”."), null);
                } else if (failed != null) {
                    Log.w(TAG, "Assistant: open " + app.bundle + ": " + failed);
                    fail(notDone(failed), null);
                } else {
                    succeed(t("Opening " + app.name + ".", "Otwieram: " + app.name + "."), null);
                }
            });
        });
    }

    private String notDone(String why) {
        if ("not running".equals(why)) return t("iOS isn't ready yet.", "iOS nie jest jeszcze gotowy.");
        return t("That didn't work in iOS.", "Nie udało się w iOS.");
    }

    private void succeed(String reply, String badge) {
        sounds.play(AssistantSounds.DONE);
        orb.setState(AssistantOrb.DONE);
        if (badge != null) line(heard, badge + "  " + heard.getText());
        say(reply, AssistantOrb.SPEAKING, this::finish);
    }

    private void fail(String reply, Runnable after) {
        if (dialog == null) return;
        sounds.play(AssistantSounds.ERROR);
        orb.setState(AssistantOrb.ERROR);
        say(reply, AssistantOrb.ERROR, after != null ? after : this::finish);
    }

    /** Shown a moment once it has spoken, then away. */
    private void finish() {
        final int s = session;
        main.postDelayed(() -> { if (s == session) close(true); }, 1300);
    }

    // ---- Talking back ------------------------------------------------------------------------

    private void ensureTts() {
        if (tts != null) return;
        tts = new TextToSpeech(activity.getApplicationContext(), status -> main.post(() -> {
            ttsReady = status == TextToSpeech.SUCCESS;
            if (!ttsReady || tts == null) return;
            tts.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { }
                @Override public void onDone(String id) { main.post(() -> spoken(id)); }
                @Override public void onError(String id) { main.post(() -> spoken(id)); }
                @Override public void onStop(String id, boolean interrupted) { }
                @Override public void onRangeStart(String id, int start, int end, int frame) {
                    main.post(() -> { if (orb != null) orb.beat(); });
                }
            });
        }));
    }

    /** A voice that needs no network, for the language spoken. */
    private void voice(Locale locale) {
        Voice best = null;
        try {
            for (Voice v : tts.getVoices()) {
                if (!v.getLocale().getLanguage().equals(locale.getLanguage()) || v.isNetworkConnectionRequired()
                        || v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
                boolean region = v.getLocale().getCountry().equals(locale.getCountry());
                if (best == null || (region && !best.getLocale().getCountry().equals(locale.getCountry()))
                        || (region == best.getLocale().getCountry().equals(locale.getCountry()) && v.getQuality() > best.getQuality()))
                    best = v;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Assistant: voices", e);
        }
        if (best != null) tts.setVoice(best); else tts.setLanguage(locale);
    }

    private void say(String reply, int state, Runnable after) {
        if (dialog == null) return;
        line(said, reply);
        orb.setState(state);
        final int s = session;
        afterSpeech = () -> { if (s == session && after != null) after.run(); };
        if (!ttsReady || tts == null) {
            main.postDelayed(afterSpeech, 1600 + 40L * reply.length());
            return;
        }
        voice(polish() ? new Locale("pl", "PL") : Locale.US);
        Bundle params = new Bundle();
        tts.speak(reply.replace("“", "").replace("”", "").replace("„", ""), TextToSpeech.QUEUE_FLUSH, params, "pear-" + s);
    }

    private void spoken(String id) {
        if (!("pear-" + session).equals(id) || afterSpeech == null) return;
        Runnable r = afterSpeech;
        afterSpeech = null;
        if (orb != null && dialog != null) orb.setState(AssistantOrb.IDLE);
        r.run();
    }
}
