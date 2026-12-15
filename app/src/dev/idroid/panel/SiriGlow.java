// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SweepGradient;
import android.os.Build;
import android.view.RoundedCorner;
import android.view.View;
import android.view.WindowInsets;

/**
 * Pear Assistant's Siri mode: light running around the screen's edge, in the screen's own
 * rounded corners. Strokes from wide and faint to thin and bright make the glow; the colours turn
 * slowly while it listens, faster while it thinks, and it swells with the voice's level, the
 * user's or the answer's. Drawn here, of nothing but gradients.
 */
final class SiriGlow extends View {
    private static final int[] COLORS = {0xFFFF8A00, 0xFFFF2D6F, 0xFFB84DFF, 0xFF2F7BFF, 0xFF27D7E8, 0xFFFF8A00};
    private static final int[] ERROR_COLORS = {0xFFFF6A3D, 0xFFFF3B30, 0xFFFF9F0A, 0xFFFF3B30, 0xFFFF6A3D};
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix rotate = new Matrix();
    private final RectF rect = new RectF();
    private SweepGradient sweep, errorSweep;
    private float corner, density;
    private int state = AssistantOrb.IDLE;
    private float level, levelTarget, angle, presence, presenceTarget = 1, pulse;
    private long last;

    SiriGlow(Context c) {
        super(c);
        density = c.getResources().getDisplayMetrics().density;
        corner = 40 * density;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    void setState(int s) {
        state = s;
        if (s == AssistantOrb.DONE) pulse = 1;
        invalidate();
    }

    void level(float l) { levelTarget = Math.max(0, Math.min(1, l)); }

    void beat() { pulse = Math.max(pulse, 0.6f); }

    /** Fades it away; `then` once it is gone. */
    void leave(Runnable then) {
        presenceTarget = 0;
        postDelayed(then, 320);
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 31) {
            RoundedCorner rc = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT);
            if (rc != null && rc.getRadius() > 0) corner = rc.getRadius();
        }
        return super.onApplyWindowInsets(insets);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        sweep = new SweepGradient(w / 2f, h / 2f, COLORS, null);
        errorSweep = new SweepGradient(w / 2f, h / 2f, ERROR_COLORS, null);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        long now = android.os.SystemClock.uptimeMillis();
        float dt = last == 0 ? 0.016f : Math.min(0.05f, (now - last) / 1000f);
        last = now;
        float speed = state == AssistantOrb.THINKING ? 220 : state == AssistantOrb.SPEAKING ? 120 : 60;
        angle = (angle + speed * dt) % 360;
        level += (levelTarget - level) * Math.min(1, dt * 14);
        presence += (presenceTarget - presence) * Math.min(1, dt * 9);
        pulse = Math.max(0, pulse - dt * 1.6f);
        float breathe = state == AssistantOrb.THINKING ? 0.5f + 0.5f * (float) Math.sin(now / 160.0) : 0;
        float strength = presence * (0.55f + 0.45f * Math.max(level, Math.max(pulse, breathe * 0.6f)));

        int w = getWidth(), h = getHeight();
        SweepGradient g = state == AssistantOrb.ERROR ? errorSweep : sweep;
        if (g == null) return;
        rotate.setRotate(angle, w / 2f, h / 2f);
        g.setLocalMatrix(rotate);
        paint.setShader(g);
        // wide and faint inside, thin and bright on the edge
        float reach = (18 + 26 * strength) * density;
        int layers = 7;
        for (int i = layers - 1; i >= 0; i--) {
            float f = i / (float) (layers - 1);  // 1: the widest
            float width = 2 * density + reach * f * 2;
            paint.setStrokeWidth(width);
            paint.setAlpha((int) (255 * strength * (0.9f - 0.78f * f) * (0.35f + 0.65f * (1 - f))));
            float inset = 0;  // centred on the edge: half the stroke is off the screen
            rect.set(inset, inset, w - inset, h - inset);
            canvas.drawRoundRect(rect, corner, corner, paint);
        }
        if (presence > 0.01f || presenceTarget > 0) postInvalidateOnAnimation();
    }
}
