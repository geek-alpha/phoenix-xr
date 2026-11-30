package com.phoenixxr.app;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;

import java.util.ArrayList;
import java.util.List;

/** A small floating window: dark glass, title, close button, grab bar, a drawn body and buttons. */
public class NvPanel implements NvContent {
    public interface Body { void draw(Canvas cv, Paint p, float w, float h); }

    public final List<NvUi.Btn> btns = new ArrayList<>();
    public Runnable onClose;
    public Body body;
    public String title = "";
    public long refreshMs = 0;                 // > 0: redraw this often (clock, numbers)

    private final int W, H;
    private final Bitmap bmp;
    private final Canvas cv;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final NvUi.Btn closeB, handleB;
    private boolean dirty = true, dragging = false, wasPinch = false;
    private long lastDraw = 0, lastAct = 0, lastHT = 0;
    private Object hover = null, lastH = null;

    public NvPanel(int w, int h, String title) {
        W = w; H = h; this.title = title;
        bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        cv = new Canvas(bmp);
        float u = H / 300f;
        closeB = new NvUi.Btn("✕", () -> "", null, null, 0, 0, () -> { if (onClose != null) onClose.run(); });
        closeB.r.set(W - 52 * u, 10 * u, W - 14 * u, 48 * u);
        handleB = new NvUi.Btn("", () -> "", null, null, 0, 0, null);
        handleB.r.set(W / 2f - 120 * u, H - 54 * u, W / 2f + 120 * u, H - 4 * u);
    }

    public void add(NvUi.Btn b, float x, float y, float w, float h) { b.r.set(x, y, x + w, y + h); btns.add(b); dirty = true; }
    public void invalidate() { dirty = true; }
    @Override public void markDirty() { dirty = true; }

    @Override public Bitmap bitmap() { return bmp; }
    @Override public void setDragging(boolean d) { if (d != dragging) { dragging = d; dirty = true; } }
    @Override public boolean covers(float x, float y) { return true; }
    @Override public boolean inGrip(float x, float y) { return y > H * 0.78f && (x < W * 0.16f || x > W * 0.84f); }
    @Override public boolean handleRecent() { return hover == handleB || (lastH == handleB && System.currentTimeMillis() - lastHT < 300); }

    @Override public boolean takeDirty() {
        long now = System.currentTimeMillis();
        if (refreshMs > 0 && now - lastDraw >= refreshMs) dirty = true;
        if (!dirty) return false;
        dirty = false;
        lastDraw = now;
        draw();
        return true;
    }

    private void round(RectF r, int color, float rad) {
        p.setShader(null); p.setStyle(Paint.Style.FILL); p.setColor(color);
        cv.drawRoundRect(r, rad, rad, p);
    }

    private void stroke(RectF r, int color, float w, float rad) {
        p.setShader(null); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(w); p.setColor(color);
        cv.drawRoundRect(r, rad, rad, p);
        p.setStyle(Paint.Style.FILL);
    }

    private void text(String s, float cx, float cy, float size, int color, Paint.Align al, float maxW) {
        s = Tr.t(s);
        p.setShader(null); p.setStyle(Paint.Style.FILL); p.setColor(color); p.setTextSize(size); p.setTextAlign(al);
        while (maxW > 0 && p.measureText(s) > maxW && size > 8) { size -= 1; p.setTextSize(size); }
        cv.drawText(s, cx, cy + size * 0.35f, p);
    }

    private static int lighten(int c) {
        int r = Math.min(255, ((c >> 16) & 0xFF) + 40), g = Math.min(255, ((c >> 8) & 0xFF) + 40), b = Math.min(255, (c & 0xFF) + 40);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    /** glowing corner arcs on the bottom corners: these are the places to pull to resize */
    static void grips(android.graphics.Canvas cv, Paint p, RectF pr, float r, float u) {
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(4f * u);
        p.setColor(0xB3FFFFFF);
        float in = 3f * u;
        cv.drawArc(new RectF(pr.left + in, pr.bottom - 2 * r + in, pr.left + 2 * r - in, pr.bottom - in), 105f, 60f, false, p);
        cv.drawArc(new RectF(pr.right - 2 * r + in, pr.bottom - 2 * r + in, pr.right - in, pr.bottom - in), 15f, 60f, false, p);
        p.setStyle(Paint.Style.FILL);
    }

    private void draw() {
        cv.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
        float u = H / 300f;
        RectF pr = new RectF(2, 2, W - 2, H - 2);
        NvGlass.panel(cv, p, pr, 30 * u, u);
        grips(cv, p, pr, 30 * u, u);
        NvGlass.font(p, true);
        text(title, 26 * u, 30 * u, 20 * u, NvGlass.TEXT, Paint.Align.LEFT, W - 100 * u);
        NvGlass.fill(cv, p, closeB.r, hover == closeB ? 0xFFE5484D : 0x33FFFFFF, closeB.r.width() / 2);
        if (hover == closeB) NvGlass.ring(cv, p, closeB.r, NvGlass.RING, 2.4f * u, closeB.r.width() / 2);
        text("✕", closeB.r.centerX(), closeB.r.centerY(), 17 * u, NvGlass.TEXT, Paint.Align.CENTER, 0);
        if (body != null) { try { body.draw(cv, p, W, H); } catch (Throwable ignored) { } }
        for (NvUi.Btn b : btns) {
            if (b.r.isEmpty()) continue;
            boolean on = b.on != null && b.on.get();
            int c1 = b.c1 == 0 ? 0xFF5A5A63 : b.c1, c2 = b.c2 == 0 ? 0xFF38383E : b.c2;
            if (hover == b) { c1 = lighten(c1); c2 = lighten(c2); }
            RectF r = b.r;
            p.setShader(new LinearGradient(0, r.top, 0, r.bottom, c1, c2, Shader.TileMode.CLAMP));
            p.setStyle(Paint.Style.FILL);
            cv.drawRoundRect(r, 24 * u, 24 * u, p);
            p.setShader(null);
            NvGlass.ring(cv, p, r, hover == b ? NvGlass.RING : 0x33FFFFFF, (hover == b ? 2.4f : 1.2f) * u, 24 * u);
            if (on) stroke(r, 0xFF9ED8FF, 2.5f * u, 24 * u);
            float h = r.height();
            if (b.icon != null) {
                if (b.icon != null) {
                    float s = h * 0.46f;
                    RectF d = new RectF(r.centerX() - s / 2, r.top + h * 0.10f, r.centerX() + s / 2, r.top + h * 0.10f + s);
                    cv.drawBitmap(b.icon, null, d, p);
                }
                text(b.label.get(), r.centerX(), r.top + h * 0.72f, 14 * u, 0xFFFFFFFF, Paint.Align.CENTER, r.width() - 10 * u);
                if (b.sub != null) text(b.sub.get(), r.centerX(), r.top + h * 0.88f, 11 * u, 0xCCFFFFFF, Paint.Align.CENTER, r.width() - 10 * u);
            } else {
                text(b.label.get(), r.centerX(), r.centerY(), 22 * u, 0xFFFFFFFF, Paint.Align.CENTER, r.width() - 12 * u);
            }
        }
        float hp = 6 * u;
        RectF hb = new RectF(handleB.r.left + hp, handleB.r.centerY() - 5 * u, handleB.r.right - hp, handleB.r.centerY() + 5 * u);
        round(hb, dragging ? 0xFFFFA24D : (hover == handleB ? 0xFFFFFFFF : 0xA6FFFFFF), hb.height() / 2);
    }

    @Override public void update(boolean valid, float x, float y, boolean pinch) {
        Object h = null;
        if (valid) {
            if (NvHit.near(closeB.r, x, y)) h = closeB;
            else {
                float hitD = Float.MAX_VALUE;
                for (int i = btns.size() - 1; i >= 0; i--) {
                    NvUi.Btn b = btns.get(i);
                    if (!NvHit.near(b.r, x, y)) continue;
                    float d = NvHit.dist(b.r, x, y);
                    if (d < hitD) { hitD = d; h = b; }
                }
                if (h == null && NvHit.near(handleB.r, x, y)) h = handleB;
            }
        }
        long now = System.currentTimeMillis();
        if (h != null) { lastH = h; lastHT = now; }
        if (h != hover) { hover = h; dirty = true; }
        boolean edge = pinch && !wasPinch;
        wasPinch = pinch;
        Object tgt = h != null ? h : ((lastH != null && now - lastHT < 250) ? lastH : null);
        if (edge && tgt != null && tgt != handleB && now - lastAct > 400) {
            lastAct = now;
            NvUi.Btn b = (NvUi.Btn) tgt;
            try { if (b.act != null) b.act.run(); } catch (Throwable ignored) { }
            dirty = true;
        }
    }
}
