package com.phoenixxr.app;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.Typeface;

/**
 * The start-up animation: a ring draws itself, the name comes up inside it, a light sweeps under it, and everything fades out.
 * It is a see-through window (the pointer goes straight through it) that the activity shows when the screen opens and hides again at {@link #TOTAL_MS}.
 */
public class NvSplash implements NvContent {
    public static final long TOTAL_MS = 3400;
    private final int W = 900, H = 520;
    private final Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
    private final Canvas cv = new Canvas(bmp);
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private long t0 = 0;
    private boolean done = false;
    private final RectF rr = new RectF();

    /** start again (when the window is shown) */
    public void restart() { t0 = 0; done = false; }

    @Override public Bitmap bitmap() { return bmp; }
    @Override public void markDirty() { }
    @Override public void update(boolean valid, float x, float y, boolean pinch) { }
    @Override public boolean handleRecent() { return false; }
    @Override public void setDragging(boolean d) { }
    @Override public boolean covers(float x, float y) { return false; }

    private static float ease(float x) { x = Math.max(0f, Math.min(1f, x)); return 1f - (1f - x) * (1f - x) * (1f - x); }
    private static float seg(float t, float a, float b) { return (t - a) / (b - a); }

    @Override public boolean takeDirty() {
        long now = System.currentTimeMillis();
        if (t0 == 0) t0 = now;
        long el = now - t0;
        if (el > TOTAL_MS) {
            if (done) return false;
            done = true;
            cv.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
            return true;
        }
        draw(el / 1000f);
        return true;
    }

    private void draw(float t) {
        cv.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
        p.setAlpha(255);                                                      // setAlpha sticks on the shared Paint, so it is reset before anything else this frame
        p.setShader(null);
        float fadeOut = 1f - ease(seg(t, 2.7f, 3.3f));                        // everything fades at the end
        float cx = W / 2f, cy = H / 2f - 20, R = 118f;
        // the mark sits on a dark bed, the same near-black the icon background uses: without it the room and the
        // purple 3D scene behind the see-through window wash the orange out to a pale yellow
        float glow = ease(seg(t, 0f, 0.9f)) * fadeOut;
        p.setStyle(Paint.Style.FILL);
        p.setShader(new RadialGradient(cx, cy + 24f, 306f,
                new int[]{Color.argb((int) (222 * glow), 14, 18, 22), Color.argb((int) (176 * glow), 14, 18, 22), Color.TRANSPARENT},
                new float[]{0f, 0.6f, 1f}, Shader.TileMode.CLAMP));
        cv.drawCircle(cx, cy + 24f, 306f, p);
        p.setShader(null);
        // warm light behind the ring
        p.setShader(new RadialGradient(cx, cy, R * 2.3f, Color.argb((int) (130 * glow), 226, 118, 30), Color.TRANSPARENT, Shader.TileMode.CLAMP));
        cv.drawCircle(cx, cy, R * 2.3f, p);
        p.setShader(null);
        // embers lifting off the ring: scatter comes from the index, so no state has to be kept between frames
        p.setStyle(Paint.Style.FILL);
        for (int i = 0; i < 20; i++) {
            float ph = (i * 0.618034f) % 1f;
            float life = seg(t, 0.25f + ph * 1.1f, 2.4f + ph * 0.7f);
            if (life <= 0f || life >= 1f) continue;
            float ang = ph * 6.2832f;
            float rad = R * (0.9f + 0.62f * life);
            float ex = cx + (float) Math.cos(ang) * rad;
            float ey = cy + (float) Math.sin(ang) * rad * 0.82f - 30f * life;
            p.setColor(Color.argb((int) (215 * (1f - life) * (1f - life) * fadeOut), 255, 178, 106));
            cv.drawCircle(ex, ey, 2.4f + 2.2f * (1f - life), p);
        }
        // the ring draws itself
        float sweep = 360f * ease(seg(t, 0.1f, 1.5f));
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(10f);
        rr.set(cx - R, cy - R, cx + R, cy + R);
        SweepGradient sg = new SweepGradient(cx, cy, new int[]{0xFFE47C24, 0xFFFFB26A, 0xFFFFF1DC, 0xFFE47C24}, null);
        cv.save();
        cv.rotate(-90f + 40f * t, cx, cy);
        p.setShader(sg);
        p.setAlpha((int) (255 * fadeOut));
        cv.drawArc(rr, 0f, sweep, false, p);
        cv.restore();
        p.setShader(null);
        // a thin inner feather arc turning the other way, so the ring reads as two wings and not one circle
        float sweep2 = 360f * ease(seg(t, 0.5f, 1.9f));
        rr.set(cx - R + 24f, cy - R + 24f, cx + R - 24f, cy + R - 24f);
        cv.save();
        cv.rotate(90f - 26f * t, cx, cy);
        p.setStrokeWidth(4f);
        p.setColor(Color.argb((int) (165 * ease(seg(t, 0.5f, 1.2f)) * fadeOut), 255, 214, 158));
        cv.drawArc(rr, 0f, sweep2 * 0.66f, false, p);
        cv.restore();
        // the name
        float a = ease(seg(t, 0.9f, 1.7f)) * fadeOut;
        float sc = 0.86f + 0.14f * ease(seg(t, 0.9f, 1.9f));
        p.setStyle(Paint.Style.FILL);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        p.setTextSize(64f * sc);
        p.setColor(Color.argb((int) (255 * a), 255, 246, 235));
        cv.drawText("Phoenix XR", cx, cy + 22f * sc, p);
        // a light that sweeps under the ring
        float ls = seg(t, 1.3f, 2.4f);
        if (ls > 0f && ls < 1f) {
            float lx = cx - 220f + 440f * ease(ls), la = (float) Math.sin(Math.PI * ls) * fadeOut;
            p.setShader(new RadialGradient(lx, cy + R + 52f, 90f, Color.argb((int) (235 * la), 255, 196, 120), Color.TRANSPARENT, Shader.TileMode.CLAMP));
            cv.drawRect(lx - 90f, cy + R + 44f, lx + 90f, cy + R + 60f, p);
            p.setShader(null);
        }
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(3f);
        p.setColor(Color.argb((int) (95 * ease(seg(t, 1.2f, 1.9f)) * fadeOut), 255, 190, 130));
        cv.drawLine(cx - 220f, cy + R + 52f, cx + 220f, cy + R + 52f, p);
        // the small line of words
        p.setStyle(Paint.Style.FILL);
        p.setTypeface(Typeface.DEFAULT);
        p.setTextSize(26f);
        p.setColor(Color.argb((int) (205 * ease(seg(t, 1.6f, 2.3f)) * fadeOut), 255, 218, 184));
        cv.drawText("Your phone, reborn in mixed reality", cx, cy + R + 100f, p);
    }
}
