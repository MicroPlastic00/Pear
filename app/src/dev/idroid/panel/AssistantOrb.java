// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * Pear Assistant's orb: Pear's colours (pear green, gold, a cool mint) as three soft lights
 * drifting inside a glass ball. It breathes while it waits, swells with the voice it hears,
 * spins a comet ring while it works, beats with each spoken word, and rings out on success.
 */
final class AssistantOrb extends View {
    static final int IDLE = 0, LISTENING = 1, THINKING = 2, SPEAKING = 3, DONE = 4, ERROR = 5;
    private static final int[] COLORS = {0xFFB5E61D, 0xFFF4C430, 0xFF3DDBB0};
    private static final int[] ERROR_COLORS = {0xFFFF8A3D, 0xFFF4C430, 0xFFFF5C5C};

    private final Paint blob = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gloss = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RadialGradient[] shaders = new RadialGradient[3];
    private final RadialGradient[] errorShaders = new RadialGradient[3];
    private final Matrix m = new Matrix();
    private final Path clip = new Path();
    private final ValueAnimator clock = ValueAnimator.ofFloat(0, 1);
    private int state = IDLE;
    private boolean icon;  // drawn once, filling a Home Screen icon
    private long last;
    private float time, level, levelTarget, pulse, ripple = -1, spin = 1, errorMix;

    AssistantOrb(Context c) {
        super(c);
        for (int i = 0; i < 3; i++) {
            shaders[i] = new RadialGradient(0, 0, 1, new int[]{COLORS[i], COLORS[i] & 0x00ffffff},
                    null, Shader.TileMode.CLAMP);
            errorShaders[i] = new RadialGradient(0, 0, 1, new int[]{ERROR_COLORS[i], ERROR_COLORS[i] & 0x00ffffff},
                    null, Shader.TileMode.CLAMP);
        }
        blob.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeCap(Paint.Cap.ROUND);
        rim.setStyle(Paint.Style.STROKE);
        clock.setRepeatCount(ValueAnimator.INFINITE);
        clock.setDuration(1000);
        clock.setInterpolator(new LinearInterpolator());
        clock.addUpdateListener(a -> {
            long now = android.os.SystemClock.uptimeMillis();
            float dt = last == 0 ? 0 : Math.min(0.05f, Math.max(0, (now - last) / 1000f));
            last = now;
            step(dt);
            invalidate();
        });
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        last = 0;
        clock.start();
    }

    @Override protected void onDetachedFromWindow() {
        clock.cancel();
        super.onDetachedFromWindow();
    }

    /** The orb, still, as a square icon on black (iOS rounds its corners): AppLinks.addAssistant. */
    static android.graphics.Bitmap icon(Context c, int size) {
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(b);
        canvas.drawColor(Color.BLACK);
        AssistantOrb orb = new AssistantOrb(c);
        orb.icon = true;
        orb.time = 0.7f;
        orb.level = 0.35f;
        orb.layout(0, 0, size, size);
        orb.draw(canvas);
        return b;
    }

    void setState(int s) {
        if (s == DONE && state != DONE) ripple = 0;
        if (s == ERROR) pulse = 1;
        state = s;
    }

    /** The microphone's level, 0 to 1. */
    void level(float l) { levelTarget = Math.max(0, Math.min(1, l)); }

    /** A spoken word. */
    void beat() { pulse = Math.max(pulse, 0.85f); }

    private void step(float dt) {
        float speed = state == THINKING ? 3.2f : state == LISTENING ? 1.4f : 1f;
        spin += (speed - spin) * Math.min(1, dt * 4);
        time += dt * spin;
        float target = state == LISTENING ? levelTarget : state == SPEAKING ? 0.25f : 0;
        level += (target - level) * Math.min(1, dt * (target > level ? 18 : 6));
        pulse = Math.max(0, pulse - dt * 3.2f);
        if (ripple >= 0) ripple = ripple + dt * 1.6f > 1 ? -1 : ripple + dt * 1.6f;
        errorMix += ((state == ERROR ? 1 : 0) - errorMix) * Math.min(1, dt * 5);
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), cx = w / 2, cy = h / 2;
        float max = Math.min(w, h) / 2;
        float breathe = state == IDLE || state == DONE ? 0.02f * (float) Math.sin(time * 2.4) : 0;
        float r = max * (icon ? 0.86f : 0.5f) * (1 + breathe + 0.10f * level + 0.10f * pulse);
        if (state == ERROR) cx += (float) Math.sin(time * 60) * pulse * max * 0.08f;

        // The light it gives off, wider with the voice.
        if (!icon) glow.setShader(new RadialGradient(cx, cy, r * (1.55f + 0.35f * level),
                new int[]{(errorMix > 0.5f ? 0x66FF8A3D : 0x66B5E61D), 0x22F4C430, 0x00000000},
                new float[]{0.35f, 0.7f, 1f}, Shader.TileMode.CLAMP));
        if (!icon) c.drawCircle(cx, cy, r * (1.55f + 0.35f * level), glow);

        // The ball: a dark glass with the three lights added inside it.
        int save = c.saveLayer(cx - r, cy - r, cx + r, cy + r, null);
        clip.reset();
        clip.addCircle(cx, cy, r, Path.Direction.CW);
        c.clipPath(clip);
        c.drawColor(0xFF0E1410);
        for (int i = 0; i < 3; i++) {
            double a = time * (0.9 + 0.37 * i) + i * 2.1;
            float orbit = r * (0.30f + 0.22f * level + 0.08f * (float) Math.sin(time * 1.3 + i));
            float bx = cx + (float) Math.cos(a) * orbit, by = cy + (float) Math.sin(a * 1.1) * orbit;
            float br = r * (0.85f + 0.18f * (float) Math.sin(time * 1.7 + i * 1.3) + 0.25f * level);
            m.setScale(br, br);
            m.postTranslate(bx, by);
            RadialGradient s = errorMix > 0.5f ? errorShaders[i] : shaders[i];
            s.setLocalMatrix(m);
            blob.setShader(s);
            blob.setAlpha(errorMix > 0.5f ? 230 : 210);
            c.drawCircle(bx, by, br, blob);
        }
        // Glass: a highlight up and to the left, and a darker edge.
        gloss.setShader(new RadialGradient(cx - r * 0.35f, cy - r * 0.45f, r * 0.75f,
                0x55FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, r, gloss);
        rim.setStrokeWidth(r * 0.12f);
        rim.setShader(new RadialGradient(cx, cy, r, new int[]{0x00000000, 0x00000000, 0x66000000},
                new float[]{0, 0.8f, 1}, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, r - r * 0.06f, rim);
        c.restoreToCount(save);

        // Working: a comet running round the ball.
        if (state == THINKING) {
            ring.setStrokeWidth(max * 0.07f);
            SweepGradient sweep = new SweepGradient(cx, cy, new int[]{0x00F4C430, 0x00F4C430, 0xFFF4C430, 0xFFB5E61D},
                    new float[]{0, 0.55f, 0.95f, 1});
            m.setRotate((time * 140) % 360, cx, cy);
            sweep.setLocalMatrix(m);
            ring.setShader(sweep);
            ring.setAlpha(255);
            c.drawCircle(cx, cy, r + max * 0.16f, ring);
        }
        // Done: a ring that spreads out and fades.
        if (ripple >= 0) {
            ring.setShader(null);
            ring.setStrokeWidth(max * 0.05f * (1 - ripple));
            ring.setColor(COLORS[0]);
            ring.setAlpha((int) (255 * (1 - ripple)));
            c.drawCircle(cx, cy, r + (max - r) * ripple, ring);
            ring.setColor(Color.WHITE);
        }
    }
}
