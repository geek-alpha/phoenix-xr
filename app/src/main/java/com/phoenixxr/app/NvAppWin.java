package com.phoenixxr.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * A real phone app as a floating window. The app is started on a private virtual display that belongs to PhoenixXR
 * (Shizuku gives the shell rights needed for that), the display's picture is shown here, and pinches are sent back
 * to that display as taps / swipes. Experimental: not every app accepts running on a second display.
 */
public class NvAppWin implements NvContent {
    public interface KbHost { void showKeyboard(NvKeyboard.Sink s); }

    public KbHost kbHost;
    public Runnable onClose;
    public String err = "";

    static final int PW = 960, PH = 540, TB = 72, W = PW, H = TB + PH + 44;          // the window shows the app like a small wide screen
    private static final int BACK = 0, HOMEK = 1, RESTART = 2, KEYB = 3, CLOSE = 4, ROTATE = 5;
    private boolean land = true;                                   // the app's screen is wide (960x540); false = tall (540x960, shown smaller in the middle)
    private int dw() { return land ? 960 : 540; }
    private int dh() { return land ? 540 : 960; }
    private float dscale() { return land ? 1f : (float) PH / 960f; }                 // picture pixels per app-screen pixel
    private float doffX() { return land ? 0f : (PW - 540f * dscale()) / 2f; }

    private static class B { int type; String label; final RectF r = new RectF(); }

    private final Activity act;
    private final Handler ui;
    private final Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
    private final Canvas cv = new Canvas(bmp);
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final List<B> btns = new ArrayList<>();
    private final RectF handle = new RectF(W / 2f - 100, H - 36, W / 2f + 100, H - 6);
    private final Object lock = new Object();
    private Bitmap page, frameBmp;
    private volatile boolean frameDirty = false;
    private boolean dirty = true, dragging = false, wasPinch = false;
    private B hover = null, lastH = null, pressed = null;
    private boolean hoverHandle = false, lastHandle = false;
    private long lastHT = 0, lastAct = 0, pressT = 0, lastStatusT = 0;

    // the app
    private volatile boolean opened = false;
    private String pkg = "", comp = "", label = "";
    private VirtualDisplay display;
    private volatile ImageReader reader;
    private HandlerThread thread;
    private Handler bg;
    private int displayId = -1;
    private volatile long gapMs = 50;
    private long lastFrame = 0, launchT = 0;
    private volatile boolean jumped = false, framePending = false;

    // touch
    private boolean touching = false, moved = false;
    private float tx0, ty0, tlx, tly, sx0, sy0;
    private boolean streaming = false;
    private long tDown = 0;
    private static final int HN = 16;
    private final float[] hx = new float[HN], hy = new float[HN];
    private final long[] ht = new long[HN];
    private int hi = 0;

    public NvAppWin(Activity a, Handler uiHandler) {
        act = a; ui = uiHandler;
        float x = 10;
        mk(BACK, "◀", x); x += 66; mk(HOMEK, "⌂", x); x += 66; mk(RESTART, "⟳", x); x += 66; mk(ROTATE, "⟲", x);
        x = W - 70;
        mk(CLOSE, "✕", x); x -= 66; mk(KEYB, "⌨", x);
    }

    private void mk(int t, String l, float x) { B b = new B(); b.type = t; b.label = l; b.r.set(x, 6, x + 60, 66); btns.add(b); }

    // ---------- app control ----------
    public boolean isOpen() { return opened; }
    public String pkg() { return pkg; }
    public String component() { return comp; }
    public String appLabel() { return label == null ? "" : label; }

    /** start (or restart) an app on this window's virtual display. `component` is "package/activity". */
    public void open(final String packageName, final String component, final String name) {
        pkg = packageName; comp = component; label = name; err = "";
        ui.post(() -> {
            try {
                if (display == null) {
                    thread = new HandlerThread("pxr-app");
                    thread.start();
                    bg = new Handler(thread.getLooper());
                    final ImageReader rd = ImageReader.newInstance(dw(), dh(), PixelFormat.RGBA_8888, 3);
                    rd.setOnImageAvailableListener(this::onFrame, bg);
                    reader = rd;
                    DisplayManager dm = (DisplayManager) act.getSystemService(Context.DISPLAY_SERVICE);
                    int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
                    display = dm.createVirtualDisplay("PhoenixXR-app", dw(), dh(), 240, rd.getSurface(), flags);
                    if (display == null) throw new IllegalStateException("createVirtualDisplay returned null");
                    displayId = display.getDisplay().getDisplayId();
                }
                opened = true;
                try { NvShizuku.startInput(act.getPackageCodePath()); } catch (Throwable ignored) { }
                launch();
            } catch (Throwable t) {
                err = String.valueOf(t);
                dbg("open failed: " + t);
                opened = false;
                release();
            }
            dirty = true;
        });
    }

    private void launch() {
        NvShizuku.clearLog();
        final int id = displayId;
        // an app cannot be started straight onto our own virtual display (Android 14 asks for ACTIVITY_EMBEDDING even
        // from the display's owner), but its task can be moved onto it right after it starts on the phone's screen.
        ui.postDelayed(() -> new Thread(() -> {
            NvShizuku.runSync("settings put global force_resizable_activities 1");
            NvShizuku.runSync("am force-stop " + pkg);
            try { Thread.sleep(250); } catch (Throwable ignored) { }
            // "am start -W" would hold the shell for as long as a cold start takes, and runSync gives up after 8s with
            // whatever it has printed by then (no task line yet): start without -W and poll for the task instead
            NvShizuku.runSync("am start -n '" + comp + "' >/dev/null 2>&1");
            // the task is named after its affinity (vivo's browser runs as "vivo.task.browser", no package in it), but
            // its ActivityRecord line always carries both the real package and "t<task> d<display>"
            int task = -1;
            for (int k = 0; k < 12 && task < 0; k++) {
                task = taskOf(NvShizuku.runSync("dumpsys activity activities | grep 'ActivityRecord{.*" + pkg + "'"), pkg);
                if (task < 0) try { Thread.sleep(300); } catch (Throwable ignored) { }
            }
            if (task < 0) { dbg("launch: no task ready=" + NvShizuku.ready()); return; }
            // the window manager may not know the new display yet ("Unknown displayId"): the move then does nothing
            // at all and the app just sits there on the phone's screen, so it is tried again until the task really moved
            for (int k = 0; k < 5; k++) {
                String chk = NvShizuku.runSync("am display move-stack " + task + " " + id + " >/dev/null 2>&1; sleep 0.3; "
                        + "dumpsys activity activities | grep 'ActivityRecord{.*" + pkg + "' | grep -c ' d" + id + "}'");
                if (chk != null) {
                    try { if (Integer.parseInt(chk.trim()) > 0) return; } catch (Throwable ignored) { }
                }
                dbg("move try " + k + " -> " + id + " : [" + chk + "]");
                try { Thread.sleep(400); } catch (Throwable ignored) { }
            }
        }).start(), 400);
        launchT = System.currentTimeMillis();
        jumped = false;
        // if the app took over the phone's own screen instead of the window, PhoenixXR is no longer in front: bring it back (only then, so nothing blinks otherwise)
        for (int ms : new int[]{2500, 6000}) ui.postDelayed(() -> {
            if (opened && !NativeVRActivity.resumed) {
                jumped = true;
                NvShizuku.run("am start -f 0x20020000 -n " + act.getPackageName() + "/.NativeVRActivity");
                dirty = true;
            }
        }, ms);
        dirty = true;
    }


    /** the task id of the app out of an ActivityRecord line ("... com.foo/.Bar t2067 d0"); -1 = not found */
    private static int taskOf(String dump, String pkg) {
        if (dump == null) return -1;
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(" t(\\d+) d[-0-9]");
        for (String line : dump.split("\n")) {
            if (!line.contains(pkg) || !line.contains("ActivityRecord{")) continue;
            java.util.regex.Matcher m = p.matcher(line);
            if (m.find()) {
                try { return Integer.parseInt(m.group(1)); } catch (Throwable t) { }
            }
        }
        return -1;
    }


    public void setActive(boolean on) { gapMs = on ? 50 : 1000; }

    /** quit the app and free the display */
    public void close() {
        final String pk = pkg;
        opened = false;
        if (!pk.isEmpty()) NvShizuku.run("am force-stop " + pk);
        ui.postDelayed(() -> { release(); }, 600);
        synchronized (lock) { page = null; }
        dirty = true;
    }

    private void release() {
        try { if (display != null) display.release(); } catch (Throwable ignored) { }
        display = null; displayId = -1;
        try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
        reader = null;
        try { if (thread != null) thread.quitSafely(); } catch (Throwable ignored) { }
        thread = null; bg = null;
    }

    private final Runnable pollFrame = () -> {
        framePending = false;
        ImageReader r = reader;
        if (r != null) onFrame(r);
    };

    private int fCnt = 0;
    private void dbg(String s) {
        try {
            java.io.FileOutputStream f = new java.io.FileOutputStream(new java.io.File(act.getExternalFilesDir(null), "dbg.txt"), true);
            f.write((new java.util.Date() + " " + s + "\n").getBytes("UTF-8"));
            f.close();
        } catch (Throwable ignored) { }
    }

    private void onFrame(ImageReader r) {
        long now = SystemClock.uptimeMillis();
        long wait = gapMs - (now - lastFrame);
        if (wait > 0) {                                  // too soon: look again a little later (this may be the last change, and nothing else would follow it)
            Handler h = bg;
            if (!framePending && h != null) { framePending = true; h.postDelayed(pollFrame, wait); }
            return;
        }
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            lastFrame = now;
            Image.Plane pl = img.getPlanes()[0];
            ByteBuffer buf = pl.getBuffer();
            int iw = img.getWidth(), ih = img.getHeight();
            int bw = pl.getRowStride() / pl.getPixelStride();
            if (frameBmp == null || frameBmp.getWidth() != bw || frameBmp.getHeight() != ih) frameBmp = Bitmap.createBitmap(bw, ih, Bitmap.Config.ARGB_8888);
            frameBmp.copyPixelsFromBuffer(buf);
            if (++fCnt % 20 == 1 && fCnt < 60) dbg("frame " + fCnt + " " + bw + "x" + ih);
            synchronized (lock) {
                if (page == null || page.getWidth() != PW || page.getHeight() != PH) page = Bitmap.createBitmap(PW, PH, Bitmap.Config.ARGB_8888);
                Canvas pc = new Canvas(page);
                if (land) pc.drawBitmap(frameBmp, 0, 0, null);
                else {
                    pc.drawColor(0xFF000000);
                    float sc = dscale(), ox = doffX();
                    pc.drawBitmap(frameBmp, new android.graphics.Rect(0, 0, Math.min(iw, 540), ih), new RectF(ox, 0, ox + 540 * sc, 960 * sc), null);
                }
            }
            frameDirty = true;
        } catch (Throwable t) {
            dbg("frame failed: " + t);
        } finally {
            if (img != null) img.close();
        }
    }

    // ---------- sending input to the app's display ----------
    private float ax(float x) { return (x - doffX()) / dscale(); }
    private float ay(float y) { return y / dscale(); }
    private void tap(float x, float y) { NvShizuku.run("input -d " + displayId + " tap " + Math.round(ax(x)) + " " + Math.round(ay(y))); }
    private void swipe(float x0, float y0, float x1, float y1, long ms) {
        NvShizuku.run("input -d " + displayId + " swipe " + Math.round(ax(x0)) + " " + Math.round(ay(y0)) + " " + Math.round(ax(x1)) + " " + Math.round(ay(y1)) + " " + Math.max(80, Math.min(600, ms)));
    }
    private void key(int code) {
        if (NvShizuku.inputReady()) NvShizuku.sendInput("k " + code + " " + displayId);
        else NvShizuku.run("input -d " + displayId + " keyevent " + code);
    }
    private void touchLine(char a, float x, float y) { NvShizuku.sendInput(a + " " + Math.round(ax(x)) + " " + Math.round(ay(y)) + " " + displayId); }

    public final NvKeyboard.Sink sink = new NvKeyboard.Sink() {
        @Override public void onText(final String s) {
            if (displayId < 0 || s == null || s.isEmpty()) return;
            if (s.equals(" ")) { key(62); return; }
            if (s.length() == 1 && Character.isLetterOrDigit(s.charAt(0)) && s.charAt(0) < 128) { NvShizuku.run("input -d " + displayId + " text " + s); return; }
            ui.post(() -> {                                       // anything else (Thai, symbols): copy it and paste it
                try {
                    ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("phoenixxr", s));
                } catch (Throwable ignored) { }
                key(279);
            });
        }
        @Override public void onBackspace() { if (displayId >= 0) key(67); }
        @Override public void onEnter(String all) { if (displayId >= 0) key(66); }
    };

    /** turn the app's screen between wide and tall */
    private void rotate() {
        land = !land;
        synchronized (lock) { page = null; }
        ui.post(() -> {
            try {
                if (display != null) {
                    ImageReader nr = ImageReader.newInstance(dw(), dh(), PixelFormat.RGBA_8888, 3);
                    nr.setOnImageAvailableListener(this::onFrame, bg);
                    display.setSurface(nr.getSurface());
                    display.resize(dw(), dh(), 240);
                    ImageReader old = reader;
                    reader = nr;
                    try { if (old != null) old.close(); } catch (Throwable ignored) { }
                }
            } catch (Throwable t) { err = "无法旋转：" + t; }
            dirty = true;
        });
    }

    private void act(B b) {
        switch (b.type) {
            case ROTATE: rotate(); break;
            case BACK: if (displayId >= 0) key(4); break;
            case HOMEK: if (displayId >= 0) launch(); break;                       // bring the app's first screen back
            case RESTART: if (!pkg.isEmpty()) { NvShizuku.run("am force-stop " + pkg); ui.postDelayed(this::launch, 500); } break;
            case KEYB: if (kbHost != null) kbHost.showKeyboard(sink); break;
            case CLOSE: if (onClose != null) onClose.run(); break;
            default: break;
        }
    }

    // ---------- NvContent ----------
    @Override public Bitmap bitmap() { return bmp; }
    @Override public void markDirty() { dirty = true; }
    @Override public void setDragging(boolean d) { if (d != dragging) { dragging = d; dirty = true; } }
    @Override public boolean covers(float x, float y) { return true; }
    @Override public boolean inGrip(float x, float y) { return y > H * 0.95f && (x < W * 0.12f || x > W * 0.88f); }
    @Override public boolean handleRecent() { return hoverHandle || (lastHandle && System.currentTimeMillis() - lastHT < 300); }

    @Override public boolean takeDirty() {
        long now = System.currentTimeMillis();
        if (pressed != null && now - pressT > 150) { pressed = null; dirty = true; }
        if (page == null && opened && now - lastStatusT > 700) { lastStatusT = now; dirty = true; }       // keeps the "starting…" message (and any error the shell printed) fresh
        if (!dirty && !frameDirty) return false;
        boolean onlyPage = !dirty && page != null;
        dirty = false; frameDirty = false;
        if (onlyPage) {
            synchronized (lock) {
                if (page != null) { cv.save(); cv.clipRect(0, TB, PW, TB + PH); cv.drawBitmap(page, 0, TB, null); cv.restore(); }
            }
            drawTouch();
        } else draw();
        return true;
    }

    private void drawTouch() {
        if (!touching) return;
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3); p.setColor(0x9922B8CF);
        cv.drawCircle(tlx, tly + TB, 16, p);
        p.setStyle(Paint.Style.FILL);
    }

    private boolean scOn = false, scTouch = false, scStream = false; private float scX0 = 0f, scY0 = 0f, scLy = 0f;
    @Override public void scroll(boolean on, boolean valid, float x, float y) {
        if (!on || !valid) {
            if (scOn && scTouch && scStream) touchLine('u', scX0, scLy);
            scOn = false; scTouch = false; return;
        }
        if (touching || !opened) return;
        if (!scOn) { if (y < TB || y >= TB + PH) return; scOn = true; scTouch = false; scX0 = x; scY0 = y - TB; scLy = scY0; scStream = NvShizuku.inputReady(); return; }
        float ly = Math.max(0f, Math.min(PH, scY0 + (y - TB - scY0) * 1.5f));
        if (!scTouch) {
            if (Math.abs(ly - scY0) < 30f) return;
            scTouch = true; scLy = scY0;
            if (scStream) touchLine('d', scX0, scY0);
        }
        if (scStream) { touchLine('m', scX0, ly); scLy = ly; }
        else if (Math.abs(ly - scLy) > 70f) { swipe(scX0, scLy, scX0, ly, 160); scLy = ly; }          // without the fast input channel: one short swipe for each bit of the move
    }

    @Override public void update(boolean valid, float x, float y, boolean pinch) {
        long now = System.currentTimeMillis();
        boolean inPage = valid && y >= TB && y < TB + PH && x >= doffX() && x < PW - doffX();
        boolean edge = pinch && !wasPinch;
        if (valid && !pinch) { hx[hi] = x; hy[hi] = y; ht[hi] = now; hi = (hi + 1) % HN; }
        if (!touching && edge && inPage && opened) {
            float sx = x, sy = y;
            for (int i = 0; i < HN; i++) {                            // closing the fingers moves the pointer a little: tap where it was just before
                int k = (hi + i) % HN;
                if (ht[k] != 0 && now - ht[k] <= 300 && now - ht[k] >= 70 && Math.hypot(hx[k] - x, hy[k] - y) < 90) { sx = hx[k]; sy = hy[k]; break; }
            }
            touching = true; moved = false; tx0 = tlx = sx; ty0 = tly = sy - TB; tDown = now;
            streaming = NvShizuku.inputReady();
            if (streaming) touchLine('d', tx0, ty0);
            dirty = true;
        } else if (touching && pinch) {
            // a tap is the default: only a clear move starts a drag, and the drag is measured from where it began (no jump)
            float cx = x, cy = y - TB;
            if (valid && !moved && Math.hypot(cx - tx0, cy - ty0) > (streaming ? 40 : 60)) { moved = true; sx0 = cx; sy0 = cy; }
            if (valid && moved) {
                tlx = Math.max(0, Math.min(PW, tx0 + (cx - sx0))); tly = Math.max(0, Math.min(PH, ty0 + (cy - sy0)));
                if (streaming) touchLine('m', tlx, tly);
            }
            dirty = true;
        } else if (touching && !pinch) {
            touching = false;
            long held = now - tDown;
            if (streaming) touchLine('u', moved ? tlx : tx0, moved ? tly : ty0);
            else if (moved) swipe(tx0, ty0, tlx, tly, Math.min(400, held));
            else if (held > 700) swipe(tx0, ty0, tx0 + 1, ty0 + 1, 800);       // held without moving: long press
            else tap(tx0, ty0);
            dirty = true;
        }
        B h = null; boolean hh = false;
        if (valid && !touching) {
            float hitD = Float.MAX_VALUE;
            for (B b : btns) { float d = NvHit.near(b.r, x, y) ? NvHit.dist(b.r, x, y) : Float.MAX_VALUE; if (d < hitD) { hitD = d; h = b; } }
            if (h == null && NvHit.near(handle, x, y)) hh = true;
        }
        if (h != null) { lastH = h; lastHT = now; lastHandle = false; }
        else if (hh) { lastHandle = true; lastHT = now; }
        if (h != hover || hh != hoverHandle) { hover = h; hoverHandle = hh; dirty = true; }
        B tgt = h != null ? h : ((lastH != null && !lastHandle && now - lastHT < 250) ? lastH : null);
        if (edge && !touching && tgt != null && now - lastAct > 350) {
            lastAct = now; pressed = tgt; pressT = now; dirty = true;
            act(tgt);
        }
        wasPinch = pinch;
    }

    // ---------- drawing ----------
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
        s = Tr.x(s);
        p.setShader(null); p.setStyle(Paint.Style.FILL); p.setColor(color); p.setTextSize(size); p.setTextAlign(al);
        while (maxW > 0 && p.measureText(s) > maxW && size > 10) { size -= 1; p.setTextSize(size); }
        cv.drawText(s, cx, cy + size * 0.35f, p);
    }

    private void draw() {
        cv.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
        RectF pr = new RectF(2, 2, W - 2, H - 2);
        NvGlass.panel(cv, p, pr, 36, 1.6f);
        NvPanel.grips(cv, p, pr, 36, 1.4f);

        for (B b : btns) {
            int c1 = 0xFF454A58, c2 = 0xFF2B2E38;
            if (b.type == CLOSE) { c1 = 0xFF6A3036; c2 = 0xFF4A2024; }
            if (pressed == b) { c1 = 0xFF6FA8FF; c2 = 0xFF4D8DFF; }
            else if (hover == b) { c1 = 0xFF5F6675; c2 = 0xFF454B59; }
            p.setShader(new LinearGradient(0, b.r.top, 0, b.r.bottom, c1, c2, Shader.TileMode.CLAMP));
            p.setStyle(Paint.Style.FILL);
            cv.drawRoundRect(b.r, 16, 16, p);
            p.setShader(null);
            if (hover == b) stroke(b.r, 0xFF22B8CF, 3f, 16);
            text(b.label, b.r.centerX(), b.r.centerY(), 28, 0xFFFFFFFF, Paint.Align.CENTER, b.r.width() - 8);
        }
        float tl = 10 + 66 * 4 + 6, tr = W - 70 - 66 - 6;
        text((label.isEmpty() ? "应用" : label) + (NvShizuku.inputReady() ? "  ⚡" : "  🐢"), (tl + tr) / 2f, TB / 2f, 24, 0xFFFFFFFF, Paint.Align.CENTER, tr - tl);

        RectF pg = new RectF(0, TB, PW, TB + PH);
        synchronized (lock) {
            if (page != null) cv.drawBitmap(page, 0, TB, null);
            else {
                round(pg, 0xFF101218, 0);
                String m;
                if (!err.isEmpty()) m = "打不开：" + err;
                else if (jumped) m = "这个应用不愿待在悬浮窗口里（弹回真实屏幕）\n没法浮动使用，换别的应用，或点 ⟳";
                else if (!NvShizuku.ready()) m = "Shizuku 尚未就绪";
                else if (opened) {
                    m = "正在打开应用…";
                    String lg = NvShizuku.lastLog.trim();
                    if (!lg.isEmpty()) m += "\n" + lg;
                    if (System.currentTimeMillis() - launchT > 6000) m += "\n如果还是不显示：这个应用可能不肯在虚拟屏上打开，或者弹回真实屏幕";
                }
                else m = "还没打开应用";
                float yy = TB + PH / 2f - 20;
                for (String line : m.split("\n")) { text(line, PW / 2f, yy, 24, 0xCCFFFFFF, Paint.Align.CENTER, PW - 40); yy += 34; if (yy > TB + PH - 30) break; }
            }
        }
        drawTouch();

        float hp = 6;
        RectF hb = new RectF(handle.left + hp, handle.centerY() - 5, handle.right - hp, handle.centerY() + 5);
        round(hb, dragging ? 0xFFFFA24D : (hoverHandle ? 0xFF22B8CF : 0xE6FFFFFF), 5);
    }
}
