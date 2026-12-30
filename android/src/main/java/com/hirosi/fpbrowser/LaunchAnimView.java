package com.hirosi.fpbrowser;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import java.util.Random;

/**
 * Launch animation (v0.5.4), native Canvas implementation of preview v2:
 * star particles converge into a ring, three cards fan out (front card
 * 3D-flips) and settle into the icon stack, fingerprint arcs draw in
 * with a glow + pulse rings, the 千面 PERSONA wordmark rises with a
 * shine sweep, then the overlay fades away revealing the home page.
 * Tap to skip. Timeline math lives in LaunchAnimLogic (unit-tested).
 */
public class LaunchAnimView extends View {
    public interface Callback {
        void onReveal();  // overlay starts fading: stagger home cards in
        void onFinish();  // remove overlay
    }

    private final int brand1, brand2, brand3;
    private final String slogan;
    private final Callback callback;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private float t = 0f;
    private boolean revealFired = false;
    private boolean finished = false;
    private ValueAnimator animator;

    // Deterministic star field: start pos (unit), ring angle, size, phase.
    private static final int STARS = 130;
    private final float[] starX = new float[STARS];
    private final float[] starY = new float[STARS];
    private final float[] starA = new float[STARS];
    private final float[] starR = new float[STARS];
    private final float[] starP = new float[STARS];

    public LaunchAnimView(Context ctx, Appearance.Palette palette,
                          String slogan, Callback callback) {
        super(ctx);
        this.brand1 = palette.brand1;
        this.brand2 = palette.brand2;
        this.brand3 = palette.brand3;
        this.slogan = slogan;
        this.callback = callback;
        this.density = getResources().getDisplayMetrics().density;
        setClickable(true);
        Random rnd = new Random(20261231L);
        for (int i = 0; i < STARS; i++) {
            starX[i] = rnd.nextFloat();
            starY[i] = rnd.nextFloat();
            starA[i] = (float) (rnd.nextFloat() * Math.PI * 2);
            starR[i] = 0.8f + rnd.nextFloat() * 1.9f;
            starP[i] = rnd.nextFloat() * 6.28f;
        }
    }

    public void start(long durationMs) {
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(Math.max(1, durationMs));
        animator.setInterpolator(null); // phases carry their own easing
        animator.addUpdateListener(a -> {
            t = (Float) a.getAnimatedValue();
            if (!revealFired && t >= LaunchAnimLogic.REVEAL_AT) {
                revealFired = true;
                callback.onReveal();
            }
            invalidate();
            if (t >= 1f) finish();
        });
        animator.start();
    }

    public void cancel() {
        if (animator != null) animator.cancel();
    }

    private void finish() {
        if (finished) return;
        finished = true;
        if (!revealFired) {
            revealFired = true;
            callback.onReveal();
        }
        callback.onFinish();
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_DOWN) {
            cancel();
            finish();
            return true;
        }
        return super.onTouchEvent(e);
    }

    private float dp(float v) { return v * density; }

    private static int withAlpha(int color, float alpha) {
        int a = Math.round(255f * LaunchAnimLogic.clamp01(alpha));
        return (a << 24) | (color & 0x00FFFFFF);
    }

    @Override protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (w == 0 || h == 0) return;
        float min = Math.min(w, h);
        float cx = w / 2f;
        float cy = h * 0.42f;

        // ---- background: brand gradient + soft centre glow, slow push-in
        paint.setShader(new LinearGradient(0, 0, w, h,
                new int[]{brand1, brand2, brand3}, null, Shader.TileMode.CLAMP));
        paint.setAlpha(255);
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(new RadialGradient(cx, cy, min * 0.75f,
                withAlpha(Color.WHITE, 0.20f), withAlpha(Color.WHITE, 0f),
                Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(null);

        float push = LaunchAnimLogic.lerp(1.07f, 1.0f,
                LaunchAnimLogic.easeOut(LaunchAnimLogic.phase(t, 0f, 0.9f)));
        canvas.save();
        canvas.scale(push, push, cx, cy);

        drawStars(canvas, w, h, cx, cy, min);
        drawPulseRings(canvas, cx, cy, min);
        drawCards(canvas, cx, cy, min);
        drawTitle(canvas, cx, cy, min);

        canvas.restore();

        // ---- exit: fade + sink (home cards stagger in behind)
        float exit = LaunchAnimLogic.phase(t, LaunchAnimLogic.REVEAL_AT, 1f);
        if (exit > 0f) {
            // Re-drawn by parent alpha animation instead; here just fade
            // the whole view so any host works.
            setAlpha(1f - LaunchAnimLogic.easeOut(exit));
            setTranslationY(dp(26) * LaunchAnimLogic.easeOut(exit));
        }
    }

    private void drawStars(Canvas canvas, int w, int h,
                           float cx, float cy, float min) {
        float conv = LaunchAnimLogic.easeOut(
                LaunchAnimLogic.phase(t, 0f, 0.5f));
        float fade = 1f - LaunchAnimLogic.phase(t, 0.55f, 0.8f);
        if (fade <= 0f) return;
        float ringR = min * 0.34f;
        for (int i = 0; i < STARS; i++) {
            float sx = starX[i] * w, sy = starY[i] * h;
            float tx = cx + (float) Math.cos(starA[i]) * ringR;
            float ty = cy + (float) Math.sin(starA[i]) * ringR;
            float x = LaunchAnimLogic.lerp(sx, tx, conv);
            float y = LaunchAnimLogic.lerp(sy, ty, conv);
            float twinkle = 0.55f + 0.45f
                    * (float) Math.sin(starP[i] + t * 22f);
            paint.setColor(withAlpha(Color.WHITE,
                    0.85f * twinkle * fade));
            canvas.drawCircle(x, y, dp(starR[i]), paint);
        }
    }

    private void drawPulseRings(Canvas canvas, float cx, float cy, float min) {
        for (int i = 0; i < 2; i++) {
            float p = LaunchAnimLogic.phase(t, 0.45f + i * 0.16f,
                    0.95f + i * 0.05f);
            if (p <= 0f || p >= 1f) continue;
            float r = min * LaunchAnimLogic.lerp(0.16f, 0.46f,
                    LaunchAnimLogic.easeOut(p));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            paint.setColor(withAlpha(Color.WHITE, 0.35f * (1f - p)));
            canvas.drawCircle(cx, cy, r, paint);
            paint.setStyle(Paint.Style.FILL);
        }
    }

    private void drawCards(Canvas canvas, float cx, float cy, float min) {
        float cardW = min * 0.36f;
        float cardH = cardW * 1.08f;
        float radius = cardW * 0.22f;
        float enter = LaunchAnimLogic.easeOut(
                LaunchAnimLogic.phase(t, 0.06f, 0.5f));
        // Fan amount: opens, then settles back into the icon stack.
        float fan = LaunchAnimLogic.easeOut(
                LaunchAnimLogic.phase(t, 0.08f, 0.42f))
                * (1f - LaunchAnimLogic.easeOut(
                        LaunchAnimLogic.phase(t, 0.45f, 0.68f)));
        int[] colors = {brand1, brand3, Color.WHITE};
        // settle offsets (icon stack) and fan offsets/rotations
        float[][] settle = {{0.055f, -0.055f, 6f},
                            {0.028f, -0.028f, 3f},
                            {0f, 0f, 0f}};
        float[][] fanPos = {{-0.20f, 0.03f, -22f},
                            {0f, -0.05f, 0f},
                            {0.20f, 0.03f, 22f}};
        for (int i = 0; i < 3; i++) {
            float ox = min * (settle[i][0] * enter
                    + fanPos[i][0] * fan);
            float oy = min * (settle[i][1] * enter
                    + fanPos[i][1] * fan)
                    + (1f - enter) * min * 0.35f;
            float rot = settle[i][2] * enter + fanPos[i][2] * fan;
            float scaleX = 1f;
            if (i == 2) { // front card 3D flip
                float flip = LaunchAnimLogic.phase(t, 0.14f, 0.55f);
                scaleX = Math.max(0.12f,
                        Math.abs((float) Math.cos(Math.PI * flip)));
            }
            canvas.save();
            canvas.translate(cx + ox, cy + oy);
            canvas.rotate(rot);
            canvas.scale(scaleX, 1f);
            // shadow
            paint.setColor(withAlpha(Color.BLACK, 0.28f * enter));
            RectF shadow = new RectF(-cardW / 2, -cardH / 2 + dp(10),
                    cardW / 2, cardH / 2 + dp(10));
            canvas.drawRoundRect(shadow, radius, radius, paint);
            // card body (front card gets a soft gradient)
            if (i == 2) {
                paint.setShader(new LinearGradient(-cardW / 2, -cardH / 2,
                        cardW / 2, cardH / 2,
                        new int[]{Color.WHITE, 0xFFE9E6FF}, null,
                        Shader.TileMode.CLAMP));
            } else {
                paint.setColor(withAlpha(colors[i], enter));
            }
            paint.setAlpha(Math.round(255 * enter));
            RectF body = new RectF(-cardW / 2, -cardH / 2,
                    cardW / 2, cardH / 2);
            canvas.drawRoundRect(body, radius, radius, paint);
            paint.setShader(null);
            paint.setAlpha(255);
            if (i == 2) drawFingerprint(canvas, cardW);
            canvas.restore();
        }
    }

    private void drawFingerprint(Canvas canvas, float cardW) {
        float maxR = cardW * 0.30f;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        for (int i = 0; i < 4; i++) {
            float p = LaunchAnimLogic.easeOut(LaunchAnimLogic.phase(
                    t, 0.30f + i * 0.09f, 0.62f + i * 0.09f));
            if (p <= 0f) continue;
            float r = maxR * (0.38f + i * 0.21f);
            RectF arc = new RectF(-r, -r * 1.08f, r, r * 1.08f);
            // glow underlay
            paint.setStrokeWidth(dp(7));
            paint.setColor(withAlpha(brand2, 0.30f * p));
            canvas.drawArc(arc, -210f, 240f * p, false, paint);
            // core stroke
            paint.setStrokeWidth(dp(3.2f));
            paint.setColor(withAlpha(brand1, 0.92f));
            canvas.drawArc(arc, -210f, 240f * p, false, paint);
        }
        // centre stem lands last
        float stem = LaunchAnimLogic.easeOut(
                LaunchAnimLogic.phase(t, 0.62f, 0.8f));
        if (stem > 0f) {
            paint.setStrokeWidth(dp(3.6f));
            paint.setColor(withAlpha(brand1, 0.95f));
            canvas.drawLine(0, -maxR * 0.34f * stem,
                    0, maxR * 0.42f * stem, paint);
        }
        paint.setStyle(Paint.Style.FILL);
    }

    private void drawTitle(Canvas canvas, float cx, float cy, float min) {
        float rise = LaunchAnimLogic.easeOut(
                LaunchAnimLogic.phase(t, 0.48f, 0.78f));
        if (rise <= 0f) return;
        float baseY = cy + min * 0.34f + (1f - rise) * dp(26);
        paint.setTextAlign(Paint.Align.CENTER);

        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextSize(dp(40));
        paint.setColor(withAlpha(Color.WHITE, rise));
        String title = "千面";
        float titleW = paint.measureText(title);
        canvas.drawText(title, cx - dp(52), baseY, paint);

        paint.setTextSize(dp(15));
        paint.setColor(withAlpha(Color.WHITE, 0.88f * rise));
        drawSpacedText(canvas, "PERSONA", cx + dp(38), baseY - dp(4),
                dp(5));

        // shine sweep across the wordmark
        float shine = LaunchAnimLogic.phase(t, 0.62f, 0.92f);
        if (shine > 0f && shine < 1f) {
            float bandX = cx - dp(120) + shine * dp(240);
            paint.setShader(new LinearGradient(bandX - dp(34), 0,
                    bandX + dp(34), 0,
                    new int[]{withAlpha(Color.WHITE, 0f),
                              withAlpha(Color.WHITE, 0.55f * rise),
                              withAlpha(Color.WHITE, 0f)},
                    null, Shader.TileMode.CLAMP));
            paint.setXfermode(new PorterDuffXfermode(
                    PorterDuff.Mode.SRC_ATOP));
            canvas.drawRect(cx - dp(130), baseY - dp(46),
                    cx + dp(130), baseY + dp(10), paint);
            paint.setXfermode(null);
            paint.setShader(null);
        }

        paint.setTypeface(Typeface.DEFAULT);
        paint.setTextSize(dp(13));
        paint.setColor(withAlpha(Color.WHITE, 0.82f * rise));
        canvas.drawText(slogan, cx, baseY + dp(30), paint);
        paint.setAlpha(255);
    }

    private void drawSpacedText(Canvas canvas, String text,
                                float cx, float y, float spacing) {
        float total = 0;
        for (int i = 0; i < text.length(); i++) {
            total += paint.measureText(text, i, i + 1) + spacing;
        }
        total -= spacing;
        float x = cx - total / 2f;
        Paint.Align old = paint.getTextAlign();
        paint.setTextAlign(Paint.Align.LEFT);
        for (int i = 0; i < text.length(); i++) {
            String ch = text.substring(i, i + 1);
            canvas.drawText(ch, x, y, paint);
            x += paint.measureText(ch) + spacing;
        }
        paint.setTextAlign(old);
    }
}
