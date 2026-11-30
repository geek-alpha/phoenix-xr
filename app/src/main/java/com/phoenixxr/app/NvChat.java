package com.phoenixxr.app;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;

import java.util.ArrayList;
import java.util.List;

/**
 * The agent's own window in the VR space: the conversation so far, a big talk button, and what the server is doing.
 * Everything is drawn into one bitmap, so it reaches the GL layer the same way a floating app window does.
 */
public final class NvChat implements NvContent {
    public interface Host {
        void onTalk();        // the big button: start or stop listening
        void onNewTalk();     // forget this conversation on the far side
        void onStopTalk();    // cut the answer short
    }

    static final int W = 900, H = 660;
    static final int TOP = 62;          // status strip
    static final int BOT = 620;         // talk button strip

    private final Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
    private final Canvas cv = new Canvas(bmp);
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint f = new Paint(Paint.ANTI_ALIAS_FLAG);

    private static final class Line { final boolean user; String text; Line(boolean u, String s) { user = u; text = s; } }

    private final List<Line> lines = new ArrayList<>();
    private final Object lock = new Object();
    private volatile boolean dirty = true;

    public volatile String status = "未连接";
    public volatile String hint = "";
    public volatile boolean talking = false;      // the microphone is open right now
    public volatile boolean busy = false;         // the brain is working
    public volatile String tool = "";             // what it is doing on the phone

    private Host host;
    private boolean hoverClose, hoverNew, hoverStop, hoverTalk;
    private boolean pressed;                        // a pinch stays down across frames: act once per press

    public NvChat(Host h) {
        host = h;
        f.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        t.setTypeface(Typeface.SANS_SERIF);
        markDirty();
    }

    // ---------- content ----------
    public void addUser(String s) { add(true, s); }
    public void addReply(String s) { add(false, s); }

    private void add(boolean user, String s) {
        if (s == null) return;
        String v = s.trim();
        if (v.isEmpty()) return;
        synchronized (lock) {
            if (!lines.isEmpty()) {
                Line last = lines.get(lines.size() - 1);
                if (last.user == user && !user && last.text.length() < 400) { last.text = last.text + " " + v; }
                else lines.add(new Line(user, v));
            } else lines.add(new Line(user, v));
            while (lines.size() > 60) lines.remove(0);
        }
        markDirty();
    }

    public void clearTalk() {
        synchronized (lock) { lines.clear(); }
        markDirty();
    }

    public String lastLine() {
        synchronized (lock) { return lines.isEmpty() ? "" : lines.get(lines.size() - 1).text; }
    }

    // ---------- NvContent ----------
    @Override public Bitmap bitmap() { return bmp; }
    @Override public boolean takeDirty() {
        if (!dirty) return false;
        dirty = false;
        draw();
        return true;
    }
    @Override public void markDirty() { dirty = true; }
    @Override public boolean covers(float x, float y) { return true; }
    @Override public boolean handleRecent() { return false; }
    @Override public void setDragging(boolean d) { }

    @Override public void update(boolean valid, float x, float y, boolean pinch) {
        boolean wasTalk = hoverTalk, wasNew = hoverNew, wasStop = hoverStop, wasClose = hoverClose;
        hoverTalk = hoverNew = hoverStop = hoverClose = false;
        if (valid) {
            if (y >= BOT - 10 && y < H) hoverTalk = x > 250 && x < 650;
            else if (y < TOP) {
                hoverNew = x > W - 260 && x < W - 140;
                hoverStop = x > W - 130 && x < W - 20;
            }
        }
        if (wasTalk != hoverTalk || wasNew != hoverNew || wasStop != hoverStop || wasClose != hoverClose) markDirty();

        if (!valid || !pinch) { pressed = false; return; }
        // a pinch is a click here: update() runs every frame, so only the rising edge counts as a click
        if (pressed) return;
        pressed = true;
        if (hoverTalk) { if (host != null) host.onTalk(); markDirty(); return; }
        if (hoverNew) { if (host != null) host.onNewTalk(); markDirty(); return; }
        if (hoverStop) { if (host != null) host.onStopTalk(); markDirty(); return; }
    }

    // ---------- drawing ----------
    private void draw() {
        cv.drawColor(0xFF10161C);

        // status strip
        p.setColor(0xFF1B2530);
        cv.drawRect(0, 0, W, TOP, p);
        t.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        t.setTextSize(30);
        t.setColor(0xFF7FE3F0);
        cv.drawText("大白", 24, 42, t);
        t.setTypeface(Typeface.SANS_SERIF);
        t.setTextSize(24);
        t.setColor(0xFF9AB0C0);
        String st = status == null ? "" : status;
        if (busy && tool != null && !tool.isEmpty()) st = st + " · " + tool;
        else if (busy) st = st + " · 在想…";
        float room = W - 300 - 24;
        cv.drawText(cut(st, room, t), 110, 42, t);

        // two small buttons on the right of the strip
        chip(W - 260, W - 140, "新话题", hoverNew);
        chip(W - 130, W - 20, "停", hoverStop);

        drawLines();

        // talk button strip
        p.setColor(0xFF16202A);
        cv.drawRect(0, BOT - 10, W, H, p);
        drawTalk();

        if (hint != null && !hint.isEmpty()) {
            t.setTextSize(22);
            t.setColor(0xFFC9A227);
            cv.drawText(cut(hint, W - 40, t), 20, H - 14, t);
        }
    }

    private void chip(float x0, float x1, String label, boolean lit) {
        RectF r = new RectF(x0, 12, x1, TOP - 12);
        p.setColor(lit ? 0xFF2E4356 : 0xFF223040);
        cv.drawRoundRect(r, 12, 12, p);
        t.setTextSize(24);
        t.setColor(lit ? 0xFFFFFFFF : 0xFF9AB0C0);
        t.setTextAlign(Paint.Align.CENTER);
        cv.drawText(label, r.centerX(), r.centerY() + 9, t);
        t.setTextAlign(Paint.Align.LEFT);
    }

    private void drawTalk() {
        float cx = W / 2f, cy = (BOT - 10 + H) / 2f - 4;
        float r = 62;
        p.setColor(talking ? 0xFFE2564A : (hoverTalk ? 0xFF35C0D6 : 0xFF24707F));
        cv.drawCircle(cx, cy, r, p);
        if (talking) {                                  // a ring that says "the microphone is live"
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(6);
            p.setColor(0x66FFFFFF);
            cv.drawCircle(cx, cy, r + 14, p);
            p.setStyle(Paint.Style.FILL);
        }
        // a little microphone glyph
        p.setColor(0xFFFFFFFF);
        RectF cap = new RectF(cx - 13, cy - 30, cx + 13, cy + 8);
        cv.drawRoundRect(cap, 13, 13, p);
        Path u = new Path();
        u.moveTo(cx - 24, cy - 4);
        u.quadTo(cx, cy + 30, cx + 24, cy - 4);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(6);
        cv.drawPath(u, p);
        cv.drawLine(cx, cy + 24, cx, cy + 38, p);
        p.setStyle(Paint.Style.FILL);

        t.setTextSize(24);
        t.setColor(0xFF8FA6B8);
        t.setTextAlign(Paint.Align.CENTER);
        cv.drawText(talking ? "点一下结束" : "点一下说话", cx, H - 26, t);
        t.setTextAlign(Paint.Align.LEFT);
    }

    private void drawLines() {
        List<Line> copy;
        synchronized (lock) { copy = new ArrayList<>(lines); }

        float y = TOP + 20;
        float maxW = W - 80;
        t.setTextSize(26);
        // work backwards: the newest line is the one that must be visible
        List<float[]> heights = new ArrayList<>();
        List<List<String>> wrapped = new ArrayList<>();
        for (Line l : copy) {
            List<String> w = wrap(l.text, maxW - 40, t);
            wrapped.add(w);
            heights.add(new float[]{w.size() * 34 + 28});
        }
        float total = 0;
        int first = copy.size();
        for (int i = copy.size() - 1; i >= 0; i--) {
            total += heights.get(i)[0] + 12;
            if (total > BOT - TOP - 40) break;
            first = i;
        }
        for (int i = first; i < copy.size(); i++) {
            Line l = copy.get(i);
            List<String> w = wrapped.get(i);
            float hh = heights.get(i)[0];
            boolean user = l.user;
            float bw = 0;
            for (String s : w) bw = Math.max(bw, t.measureText(s));
            bw += 40;
            float bx = user ? W - 40 - bw : 40;
            RectF r = new RectF(bx, y, bx + bw, y + hh);
            p.setColor(user ? 0xFF2A6F7E : 0xFF25313D);
            cv.drawRoundRect(r, 16, 16, p);
            t.setColor(user ? 0xFFEAF7FA : 0xFFDCE6EE);
            float ty = y + 34;
            for (String s : w) { cv.drawText(s, bx + 20, ty, t); ty += 34; }
            y += hh + 12;
        }
        if (copy.isEmpty()) {
            t.setTextSize(26);
            t.setColor(0xFF66798A);
            cv.drawText("点下面那个圆按钮，跟我说句话。", 40, TOP + 60, t);
            t.setTextSize(22);
            cv.drawText("我在这台手机上的权限跟电脑一样：能开应用、点屏幕、查东西。", 40, TOP + 100, t);
        }
    }

    private List<String> wrap(String s, float maxW, Paint paint) {
        List<String> outS = new ArrayList<>();
        if (s == null || s.isEmpty()) { outS.add(""); return outS; }
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            cur.append(c);
            if (paint.measureText(cur.toString()) > maxW) {
                int br = cur.length() - 1;
                outS.add(cur.substring(0, Math.max(1, br)));
                cur = new StringBuilder();
                cur.append(c);
            }
            if (c == '\n') { outS.add(cur.toString().trim()); cur = new StringBuilder(); }
        }
        if (cur.length() > 0) outS.add(cur.toString());
        if (outS.size() > 14) return outS.subList(0, 14);
        return outS;
    }

    private String cut(String s, float maxW, Paint paint) {
        if (paint.measureText(s) <= maxW) return s;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            b.append(s.charAt(i));
            if (paint.measureText(b.toString() + "…") > maxW) { b.setLength(Math.max(0, b.length() - 1)); return b + "…"; }
        }
        return s;
    }
}
