// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.Manifest;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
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
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Random;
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
 *
 * <p>Siri mode (a switch) dresses it as Siri with what this iOS has itself: the answer is
 * spoken by iOS in a Siri voice the user has downloaded (pear-assistantd renders it to a WAV in
 * the root, played here), Siri's own sounds come from the same place, and a glow runs round the
 * screen ({@link SiriGlow}). "Hey Siri" is heard on the phone by {@link WakeListener}.
 */
final class PearAssistant {
    static final String ACTION = "dev.idroid.panel.ASSISTANT";
    static final int REQUEST = 397;  // RECORD_AUDIO (MicLink's is 396)
    static final String PREFS = "assistant", SIRI = "siri", WAKE = "wake", WAKE_SENSITIVE = "wake_sensitive", SIRI_VOICE = "siri_voice", SIRI_VOICE_NAME = "siri_voice_name";
    private static final String TAG = "Pear", LANGUAGE = "language";
    private static final String SIRI_DIR = "/private/var/pear-siri/";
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
    private final WakeListener wake;
    private ParcelFileDescriptor wakeAudio;  // what followed "Hey Siri", for the recognizer
    private boolean wakeAudioUsed, inFront;
    private SiriGlow glow;
    private MediaPlayer player;
    private float[] envelope;  // the answer's level, every 20 ms
    private final Random random = new Random();
    private Boolean torchOn;  // as the camera service last said; null before it has
    private Runnable endRecording, noAnswer;  // after "Hey Siri": see listen()
    private static final java.util.regex.Pattern WAKE_ONLY =
            java.util.regex.Pattern.compile("(?i)\\s*(hey|hi|hej)?[\\s,]*siri[\\s.,!?]*");
    private CameraManager.TorchCallback torchWatch;

    PearAssistant(MainActivity activity) {
        this.activity = activity;
        ui = new Ui(activity);
        link = new AssistantLink(activity);
        wake = WakeListener.available(activity) ? new WakeListener(activity, this::heard) : null;
    }

    private boolean siri() {
        return prefs().getBoolean(SIRI, false);
    }

    /** The panel is in front (resumed, focused, not a picture in picture): "Hey Siri" is listened for then. */
    void foreground(boolean front) {
        inFront = front;
        updateWake();
    }

    private void updateWake() {
        if (wake == null) return;
        boolean session = dialog != null;
        // tools/wakeword: at 0.8 about 0.4 false accepts an hour on openWakeWord's validation audio
        wake.setThreshold(prefs().getBoolean(WAKE_SENSITIVE, false) ? 0.5f : 0.8f);
        if (inFront && prefs().getBoolean(WAKE, false) && (!session || wakeAudio != null)) wake.start();
        else if (!session || wakeAudio == null) wake.stop();
    }

    /** "Hey Siri": the assistant, with the recording that goes on after it. */
    private void heard(ParcelFileDescriptor audio, float score) {
        if (dialog != null || !inFront) {
            closeQuietly(audio);
            wake.resume();
            return;
        }
        wakeAudio = audio;
        wakeAudioUsed = false;
        start();
    }

    private static void closeQuietly(ParcelFileDescriptor p) {
        if (p != null) try { p.close(); } catch (IOException ignored) { }
    }

    private void state(int s) {
        if (orb != null) orb.setState(s);
        if (glow != null) glow.setState(s);
    }

    private void level(float l) {
        if (orb != null) orb.level(l);
        if (glow != null) glow.level(l);
    }

    private void beat() {
        if (orb != null) orb.beat();
        if (glow != null) glow.beat();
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
        updateWake();  // started by hand: the recognizer takes the microphone
        sound(AssistantSounds.LISTEN);
        // After "Hey Siri" the recording runs on, so listening starts at once; by hand, after
        // the sound, which is then not heard as speech.
        main.postDelayed(() -> { if (s == session) listen(); }, wakeAudio != null ? 0 : 230);
        ensureTts();
        if (siri()) io.execute(this::siriSounds);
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
        stopPlayer();
        if (wakeAudio != null) {
            closeQuietly(wakeAudio);
            wakeAudio = null;
            if (wake != null) wake.resume();
        }
        final Dialog d = dialog;
        dialog = null;
        updateWake();
        if (d == null || !d.isShowing()) return;
        if (!animated) {
            d.dismiss();
            return;
        }
        if (glow != null) glow.leave(() -> { });
        card.animate().cancel();
        card.animate().alpha(0).translationY(ui.dp(48)).scaleX(0.94f).scaleY(0.94f).setDuration(220)
                .withEndAction(d::dismiss).start();
    }

    void release() {
        close(false);
        if (wake != null) wake.stop();
        if (tts != null) tts.shutdown();
        tts = null;
        sounds.release();
        io.shutdownNow();
        if (torchWatch != null) {
            ((CameraManager) activity.getSystemService(Context.CAMERA_SERVICE)).unregisterTorchCallback(torchWatch);
            torchWatch = null;
        }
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
        final boolean siri = siri();
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(ui.dp(8), ui.dp(8), ui.dp(14), ui.dp(8));
        card.setElevation(ui.dp(12));
        orb = new AssistantOrb(activity);
        glow = null;
        if (siri) {
            // Siri mode: the glow round the screen speaks for it; the words on a dark platter.
            GradientDrawable platter = new GradientDrawable();
            platter.setColor(0xE6161618);
            platter.setCornerRadius(ui.dp(26));
            card.setBackground(platter);
            card.setPadding(ui.dp(18), ui.dp(14), ui.dp(12), ui.dp(14));
            card.setClickable(true);
        } else {
            card.setBackground(ui.sheet(ui.dp(30)));
            card.addView(orb, new LinearLayout.LayoutParams(ui.dp(76), ui.dp(76)));
        }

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
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.setMargins(margin, margin, margin, margin);
        if (siri) {
            glow = new SiriGlow(activity);
            holder.addView(glow, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            lp.width = Math.min(activity.getResources().getDisplayMetrics().widthPixels - 2 * margin, ui.dp(520));
            lp.bottomMargin = ui.dp(34);
            holder.setOnClickListener(v -> {  // a tap beside the words
                sound(AssistantSounds.CANCEL);
                close(true);
            });
        }
        holder.addView(card, lp);
        dialog.setContentView(holder);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setOnCancelListener(d -> {
            sound(AssistantSounds.CANCEL);
            close(false);
        });
        Window w = dialog.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        w.setWindowAnimations(0);
        if (siri) {
            // The whole screen, edge to edge, without taking the focus: iOS stays immersive
            // and the panel keeps its window focus (and with it the microphone link).
            w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            w.setGravity(Gravity.FILL);
            if (Build.VERSION.SDK_INT >= 28)
                w.getAttributes().layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else {
            w.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            DisplayMetrics dm = activity.getResources().getDisplayMetrics();
            w.setLayout(Math.min(dm.widthPixels, ui.dp(520)), ViewGroup.LayoutParams.WRAP_CONTENT);
            WindowManager.LayoutParams a = w.getAttributes();
            a.y = ui.dp(10);
            w.setAttributes(a);
        }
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
        if (wakeAudio != null && wakeAudioUsed) {
            // Listening again ("For how long?"): the recognizer takes the microphone itself.
            closeQuietly(wakeAudio);
            wakeAudio = null;
            updateWake();
        }
        main.removeCallbacks(endRecording);
        main.removeCallbacks(noAnswer);
        recognizer = newRecognizer();
        if (recognizer == null) {
            fail(t("This phone has no speech recognizer.", "Ten telefon nie ma rozpoznawania mowy."), null);
            return;
        }
        partial = "";
        listening = true;
        state(AssistantOrb.LISTENING);
        line(heard, "");
        line(said, askingLength ? t("For how long?", "Na ile?") : t("Listening…", "Słucham…"));
        // After "Hey Siri" the recognizer reads the recording that went on, and Google's on-device
        // one then listens continuously: it reports no results until the recording ends, or by
        // segments when asked to. So the request's end is decided here: a pause after words
        // were heard, or 7 s; then the recording ends, and if no answer follows, the words so far.
        final boolean piped = wakeAudio != null && Build.VERSION.SDK_INT >= 33;
        final boolean[] done = {false};
        final SpeechRecognizer rec = recognizer;
        noAnswer = () -> {
            if (s != session || done[0]) return;
            done[0] = true;
            listening = false;
            Log.i(TAG, "Assistant: no result after the recording ended; heard \"" + partial + "\"");
            rec.cancel();
            if (!partial.isEmpty()) handle(partial);
            else fail(t("I didn't hear anything.", "Nic nie słyszę."), null);
        };
        endRecording = () -> {
            if (s != session || done[0]) return;
            Log.i(TAG, "Assistant: the request is over, ending the recording");
            if (wake != null) wake.endCommand();
            state(AssistantOrb.THINKING);
            main.postDelayed(noAnswer, 2500);
        };
        if (piped) main.postDelayed(endRecording, 7000);
        recognizer.setRecognitionListener(new RecognitionListener() {
            /** A result: the request is understood; the recording, if any, stops. */
            void result(String text) {
                done[0] = true;
                listening = false;
                main.removeCallbacks(endRecording);
                main.removeCallbacks(noAnswer);
                if (piped) {
                    if (wake != null) wake.endCommand();
                    rec.cancel();
                }
                handle(text);
            }

            @Override public void onReadyForSpeech(Bundle b) { }
            @Override public void onBeginningOfSpeech() {
                if (s == session && piped) main.removeCallbacks(endRecording);
            }
            @Override public void onBufferReceived(byte[] b) { }
            @Override public void onEvent(int type, Bundle b) { }

            @Override public void onRmsChanged(float db) {
                if (s == session) level((db + 2) / 12f);
            }

            @Override public void onPartialResults(Bundle b) {
                if (s != session) return;
                String text = first(b);
                if (text.isEmpty() || (piped && WAKE_ONLY.matcher(text).matches())) return;
                if (piped && partial.isEmpty()) Log.i(TAG, "Assistant: first words \"" + text + "\"");
                if (partial.isEmpty()) line(heard, text); else heard.setText(text);
                partial = text;
            }

            @Override public void onEndOfSpeech() {
                if (s != session) return;
                if (piped) {
                    // Continuous: it goes on listening. Words heard and a pause: that was it.
                    Log.i(TAG, "Assistant: end of speech, heard \"" + partial + "\"");
                    if (!partial.isEmpty()) {
                        main.removeCallbacks(endRecording);
                        main.postDelayed(endRecording, 700);
                    }
                    return;
                }
                listening = false;
                state(AssistantOrb.THINKING);
            }

            @Override public void onResults(Bundle b) {
                if (s != session || done[0]) return;
                // Google's on-device service may end with an empty bundle: its last partial stands.
                String text = first(b);
                if (piped) Log.i(TAG, "Assistant: results \"" + text + "\"");
                if (text.isEmpty() && partial.isEmpty() && piped) return;  // the recording goes on
                result(text.isEmpty() ? partial : text);
            }

            @Override public void onSegmentResults(Bundle b) {
                if (s != session || done[0]) return;
                String text = first(b);
                Log.i(TAG, "Assistant: segment \"" + text + "\"");
                if (text.isEmpty() || WAKE_ONLY.matcher(text).matches()) return;  // "Siri"'s end, or nothing
                result(text);
            }

            @Override public void onEndOfSegmentedSession() {
                if (s != session || done[0]) return;
                Log.i(TAG, "Assistant: end of the segmented session, heard \"" + partial + "\"");
                main.removeCallbacks(noAnswer);
                noAnswer.run();
            }

            @Override public void onError(int error) {
                if (s != session || done[0]) return;
                done[0] = true;
                listening = false;
                main.removeCallbacks(endRecording);
                main.removeCallbacks(noAnswer);
                Log.i(TAG, "Assistant: recognizer error " + error);
                if (wakeAudio != null && wakeAudioUsed && partial.isEmpty() && (error == SpeechRecognizer.ERROR_AUDIO
                        || error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY)) {
                    // This recognizer would not read the recording after "Hey Siri": the microphone, then.
                    closeQuietly(wakeAudio);
                    wakeAudio = null;
                    updateWake();
                    main.postDelayed(() -> { if (s == session) listen(); }, 150);
                    return;
                }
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
        Intent req = request();
        if (wakeAudio != null && Build.VERSION.SDK_INT >= 33) {
            req.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, wakeAudio)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, WakeListener.RATE)
                    .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE);
            wakeAudioUsed = true;
        } else if (wakeAudio != null) {
            closeQuietly(wakeAudio);
            wakeAudio = null;
            updateWake();
        }
        recognizer.startListening(req);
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
        state(AssistantOrb.THINKING);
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
        state(AssistantOrb.THINKING);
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
            case AssistantCommands.TIME: {
                String now = android.text.format.DateFormat.getTimeFormat(activity).format(new Date());
                tell(t("It's " + now + ".", "Jest " + now + "."), "🕘 " + now);
                break;
            }
            case AssistantCommands.DATE: {
                String today = new SimpleDateFormat(polish() ? "EEEE, d MMMM" : "EEEE, MMMM d",
                        polish() ? new Locale("pl", "PL") : Locale.US).format(new Date());
                tell(t("Today is " + today + ".", "Dziś jest " + today + "."), "📅 " + today);
                break;
            }
            case AssistantCommands.BATTERY:
                battery();
                break;
            case AssistantCommands.TORCH:
                torch(c.arg);
                break;
            case AssistantCommands.VOLUME:
                volume(c.arg, c.seconds);
                break;
            case AssistantCommands.MEDIA:
                music(c.arg);
                break;
            case AssistantCommands.MATH:
            case AssistantCommands.CONVERT:
                tell(AssistantCommands.answer(c, polish()), AssistantCommands.badge(c, polish()));
                break;
            case AssistantCommands.CHAT:
                tell(AssistantCommands.chat(c.topic, polish(), siri(), random), null);
                break;
            case AssistantCommands.CANCEL:
                sound(AssistantSounds.CANCEL);
                close(true);
                break;
            default:
                fail(text.isEmpty() ? t("I didn't hear anything.", "Nic nie słyszę.")
                        : t("I didn't get that. Ask me what I can do.", "Tego nie rozumiem. Zapytaj, co umiem."), null);
        }
    }

    /** An answer, without the chime an action gets. */
    private void tell(String reply, String badge) {
        state(AssistantOrb.DONE);
        if (badge != null) line(heard, badge + "  " + heard.getText());
        say(reply, AssistantOrb.SPEAKING, this::finish);
    }

    private void battery() {
        BatteryManager bm = (BatteryManager) activity.getSystemService(Context.BATTERY_SERVICE);
        int pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        String reply = t("You're at " + pct + "%.", "Masz " + pct + "% baterii.");
        if (bm.isCharging()) reply += t(" And charging.", " Ładuje się.");
        else if (pct <= 20) reply += t(" Might be time for the charger.", " Pora na ładowarkę.");
        tell(reply, "🔋 " + pct + "%");
    }

    /** The back camera's flash as a torch (no permission needed; not while a camera is open). */
    private void torch(int want) {
        CameraManager cm = (CameraManager) activity.getSystemService(Context.CAMERA_SERVICE);
        try {
            String id = null;
            for (String camera : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(camera);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (!Boolean.TRUE.equals(ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) continue;
                if (id == null || (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK)) id = camera;
            }
            if (id == null) {
                fail(t("This phone has no flashlight I can use.", "Ten telefon nie ma latarki, której mogę użyć."), null);
                return;
            }
            if (torchWatch == null) {
                torchWatch = new CameraManager.TorchCallback() {
                    @Override public void onTorchModeChanged(String camera, boolean enabled) { torchOn = enabled; }
                };
                cm.registerTorchCallback(torchWatch, main);
            }
            boolean on = want == AssistantCommands.ON
                    || (want == AssistantCommands.TOGGLE && !Boolean.TRUE.equals(torchOn));
            cm.setTorchMode(id, on);
            torchOn = on;
            succeed(on ? t("Flashlight on.", "Latarka włączona.") : t("Flashlight off.", "Latarka wyłączona."),
                    on ? "🔦" : null);
        } catch (CameraAccessException | IllegalArgumentException | SecurityException e) {
            Log.w(TAG, "Assistant: flashlight", e);
            fail(t("The camera is busy, so the flashlight can't go on.", "Aparat jest zajęty, więc latarka nie zadziała."), null);
        }
    }

    /** The media volume, Android's and with it iOS's sound. */
    private void volume(int how, int percent) {
        AudioManager am = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
        int stream = AudioManager.STREAM_MUSIC, max = am.getStreamMaxVolume(stream), now = am.getStreamVolume(stream);
        int step = Math.max(1, Math.round(max * 0.15f));
        String reply;
        try {
            switch (how) {
                case AssistantCommands.UP:
                    am.setStreamVolume(stream, Math.min(max, now + step), AudioManager.FLAG_SHOW_UI);
                    reply = t("Turned it up.", "Głośniej.");
                    break;
                case AssistantCommands.DOWN:
                    am.setStreamVolume(stream, Math.max(0, now - step), AudioManager.FLAG_SHOW_UI);
                    reply = t("Turned it down.", "Ciszej.");
                    break;
                case AssistantCommands.MUTE:
                    am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI);
                    reply = t("Muted.", "Wyciszone.");
                    break;
                case AssistantCommands.UNMUTE:
                    am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI);
                    reply = t("Sound's back on.", "Dźwięk włączony.");
                    break;
                default:
                    am.setStreamVolume(stream, Math.round(max * percent / 100f), AudioManager.FLAG_SHOW_UI);
                    reply = t("Volume at " + percent + "%.", "Głośność: " + percent + "%.");
            }
        } catch (SecurityException e) {
            Log.w(TAG, "Assistant: volume", e);
            fail(t("Android won't let me change the volume right now.", "Android nie pozwala teraz zmienić głośności."), null);
            return;
        }
        int level = Math.round(100f * am.getStreamVolume(stream) / Math.max(1, max));
        succeed(reply, (how == AssistantCommands.MUTE ? "🔇 " : "🔊 ") + (how == AssistantCommands.MUTE ? "" : level + "%"));
    }

    /**
     * Play, pause, next, previous: a media key, as headphones send it, to whatever plays on
     * Android. Pausing goes first; the rest wait until the answer is said, not to talk over it.
     */
    private void music(int what) {
        final int code = what == AssistantCommands.PLAY ? KeyEvent.KEYCODE_MEDIA_PLAY
                : what == AssistantCommands.PAUSE ? KeyEvent.KEYCODE_MEDIA_PAUSE
                : what == AssistantCommands.NEXT ? KeyEvent.KEYCODE_MEDIA_NEXT : KeyEvent.KEYCODE_MEDIA_PREVIOUS;
        final AudioManager am = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
        Runnable press = () -> {
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
        };
        String reply = what == AssistantCommands.PLAY ? t("Playing.", "Gram.")
                : what == AssistantCommands.PAUSE ? t("Paused.", "Pauza.")
                : what == AssistantCommands.NEXT ? t("Next one.", "Następny.") : t("Going back.", "Poprzedni.");
        sound(AssistantSounds.DONE);
        state(AssistantOrb.DONE);
        if (what == AssistantCommands.PAUSE) {
            press.run();
            say(reply, AssistantOrb.SPEAKING, this::finish);
        } else {
            say(reply, AssistantOrb.SPEAKING, () -> { press.run(); finish(); });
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
        sound(AssistantSounds.DONE);
        state(AssistantOrb.DONE);
        if (badge != null) line(heard, badge + "  " + heard.getText());
        say(reply, AssistantOrb.SPEAKING, this::finish);
    }

    private void fail(String reply, Runnable after) {
        if (dialog == null) return;
        sound(AssistantSounds.ERROR);
        state(AssistantOrb.ERROR);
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
                    main.post(PearAssistant.this::beat);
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
        state(state);
        final int s = session;
        afterSpeech = () -> { if (s == session && after != null) after.run(); };
        String text = reply.replace("“", "").replace("”", "").replace("„", "");
        if (siri()) sayInIos(text, s);
        else sayOnAndroid(text, s);
    }

    private void sayOnAndroid(String text, int s) {
        if (s != session || afterSpeech == null) return;
        if (!ttsReady || tts == null) {
            main.postDelayed(afterSpeech, 1600 + 40L * text.length());
            return;
        }
        voice(polish() ? new Locale("pl", "PL") : Locale.US);
        Bundle params = new Bundle();
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, "pear-" + s);
    }

    // ---- Siri mode: iOS's voice and sounds -------------------------------------------------------

    /** iOS speaks it, in a Siri voice (Polish: iOS's Polish voice), into a WAV played here. */
    private void sayInIos(String text, int s) {
        String chosen = prefs().getString(SIRI_VOICE, "");
        final String voice = polish() ? "pl-PL" : chosen.isEmpty() ? "siri" : chosen;
        io.execute(() -> {
            File wav = null;
            try {
                AssistantLink.Reply r = link.call("SAY " + voice + " " + text, 15000);
                if (r.ok) wav = link.guestFile(r.detail.split(" ")[0]);
                else Log.i(TAG, "Assistant: iOS did not speak: " + r.detail);
            } catch (IOException e) {
                Log.i(TAG, "Assistant: iOS did not speak: " + e.getMessage());
            }
            final File f = wav;
            main.post(() -> {
                if (s != session) {
                    if (f != null) f.delete();
                    return;
                }
                if (f == null || !play(f, s)) sayOnAndroid(text, s);
            });
        });
    }

    private boolean play(File f, int s) {
        stopPlayer();
        try {
            envelope = envelope(f);
            MediaPlayer p = new MediaPlayer();
            p.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            p.setDataSource(f.getPath());
            p.setOnCompletionListener(mp -> { stopPlayer(); f.delete(); spoken("pear-" + s); });
            p.setOnErrorListener((mp, what, extra) -> { stopPlayer(); f.delete(); spoken("pear-" + s); return true; });
            p.prepare();
            p.start();
            player = p;
            main.post(new Runnable() {
                @Override public void run() {
                    if (player == null || s != session || envelope == null) return;
                    int i = player.getCurrentPosition() / 20;
                    level(i < envelope.length ? envelope[i] : 0);
                    main.postDelayed(this, 33);
                }
            });
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Assistant: cannot play " + f, e);
            stopPlayer();
            f.delete();
            return false;
        }
    }

    private void stopPlayer() {
        MediaPlayer p = player;
        player = null;
        if (p != null) p.release();
    }

    /** A 16-bit WAV's loudness every 20 ms, 0 to 1. */
    private static float[] envelope(File f) {
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            byte[] head = new byte[12];
            in.readFully(head);
            int channels = 1, rate = 16000, bits = 16;
            long data = -1, size = 0;
            byte[] h = new byte[8];
            while (in.getFilePointer() + 8 <= in.length()) {
                in.readFully(h);
                String id = new String(h, 0, 4, java.nio.charset.StandardCharsets.US_ASCII);
                long len = (h[4] & 0xff) | (h[5] & 0xff) << 8 | (h[6] & 0xff) << 16 | (long) (h[7] & 0xff) << 24;
                if (id.equals("fmt ")) {
                    byte[] fmt = new byte[(int) Math.min(len, 64)];
                    in.readFully(fmt);
                    channels = (fmt[2] & 0xff) | (fmt[3] & 0xff) << 8;
                    rate = (fmt[4] & 0xff) | (fmt[5] & 0xff) << 8 | (fmt[6] & 0xff) << 16;
                    bits = (fmt[14] & 0xff) | (fmt[15] & 0xff) << 8;
                    in.seek(in.getFilePointer() - fmt.length + len + (len & 1));
                } else if (id.equals("data")) {
                    data = in.getFilePointer();
                    size = Math.min(len, in.length() - data);
                    break;
                } else {
                    in.seek(in.getFilePointer() + len + (len & 1));
                }
            }
            if (data < 0 || bits != 16 || channels < 1 || rate <= 0) return null;
            byte[] pcm = new byte[(int) Math.min(size, 8 << 20)];
            in.seek(data);
            in.readFully(pcm);
            int frame = 2 * channels, per = Math.max(1, rate / 50);
            int n = pcm.length / frame / per;
            float[] e = new float[n];
            float max = 1e-6f;
            for (int i = 0; i < n; i++) {
                double sum = 0;
                for (int j = 0; j < per; j++) {
                    int o = (i * per + j) * frame;
                    short v = (short) ((pcm[o] & 0xff) | pcm[o + 1] << 8);
                    sum += (double) v * v;
                }
                e[i] = (float) Math.sqrt(sum / per);
                max = Math.max(max, e[i]);
            }
            for (int i = 0; i < n; i++) e[i] = (float) Math.sqrt(e[i] / max);
            return e;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Siri's sounds as WAVs in the root (once; iOS converts its own). */
    private void siriSounds() {
        if (link.guestFile(SIRI_DIR + "siri-begin-improved.wav").isFile()) return;
        try {
            AssistantLink.Reply r = link.call("SOUNDS", 15000);
            if (!r.ok) Log.i(TAG, "Assistant: no Siri sounds: " + r.detail);
        } catch (IOException e) {
            Log.i(TAG, "Assistant: no Siri sounds: " + e.getMessage());
        }
    }

    /** In Siri mode Siri's own sound where iOS has one (none for a failure, as Siri), else Pear's. */
    private void sound(int which) {
        if (siri()) {
            String name = which == AssistantSounds.LISTEN ? "siri-begin-improved"
                    : which == AssistantSounds.DONE ? "jbl_success_sae"
                    : which == AssistantSounds.CANCEL ? "dt-cancel" : null;
            if (name == null) return;
            File f = link.guestFile(SIRI_DIR + name + ".wav");
            if (f.isFile()) {
                try {
                    MediaPlayer p = new MediaPlayer();
                    p.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
                    p.setDataSource(f.getPath());
                    p.setOnCompletionListener(MediaPlayer::release);
                    p.prepare();
                    p.start();
                    return;
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "Assistant: cannot play " + f, e);
                }
            }
        }
        sounds.play(which);
    }

    private void spoken(String id) {
        if (!("pear-" + session).equals(id) || afterSpeech == null) return;
        Runnable r = afterSpeech;
        afterSpeech = null;
        if (dialog != null) state(AssistantOrb.IDLE);
        r.run();
    }
}
