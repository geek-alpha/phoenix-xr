package com.phoenixxr.app;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;

import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/** A web browser as a floating window: toolbar + the page (a WebView on a private virtual display) + grab bar. Pinch = tap, pinch and move = scroll/drag. */
public class NvBrowser implements NvContent {
    public interface KbHost { void showKeyboard(NvKeyboard.Sink s); }

    public KbHost kbHost;
    public Runnable onClose;
    public Runnable onNewWindow;
    public String err = "";

    // Two shapes. An everyday site is upright like a phone page: the page area is 720 x 1280 (a 480 CSS pixel wide layout)
    // and the two toolbar rows sit on top. A video site gets the wide one (1280 x 720, one toolbar row) — its player is
    // laid out for that shape and comes out as a stripe in a narrow column.
    private int PW = 720, PH = 1280, TB = 176, W = 720, H = 176 + 1280 + 44;
    private volatile boolean chrome = true;                  // 这块屏幕自己的工具栏在不在：闲着几秒它自己收起来
    private boolean land = false;
    public Runnable onRelayout = null;                       // the window changed shape: its size in the room has to follow
    public Runnable onChrome = null;                         // it lost or got back its toolbar: its size in the room follows too
    private static final int BACK = 0, FWD = 1, RELOAD = 2, NEWTAB = 3, TABS = 4, DESK = 5, KEYB = 6, CLOSE = 7, URL = 8, NEWWIN = 9;

    private static class B { int type; String label; final RectF r = new RectF(); }

    private final Activity act;
    private final Handler ui;
    private final VirtualBrowser vb;
    private Bitmap bmp;
    private final Canvas cv = new Canvas();
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final List<B> btns = new ArrayList<>();
    private final RectF handle = new RectF();
    private final Object lock = new Object();
    private Bitmap page;
    private volatile boolean frameDirty = false;
    private float sx0, sy0;
    private boolean dirty = true, dragging = false, wasPinch = false;
    private B hover = null, lastH = null;
    private boolean hoverHandle = false, lastHandle = false;
    private long lastHT = 0, lastAct = 0, pressT = 0;
    private B pressed = null;

    // page touch state
    private boolean touching = false, moved = false;
    // 点击必须是「短按」：按住时长不能等于「手指合着的时长」。浏览器看按下超过 500ms 就当长按，
    // 于是每一次想点链接都变成选词。标准做法是 Android 自己那套 tap/drag 消歧：100ms 内没动就是 tap。
    private static final long TAP_MS = 90;
    private static final float TAP_SLOP = 40f;
    private static final float DRAG_GAIN = 1.4f;
    private long downAt = 0;
    private boolean needRelease = false;
    private float tx0, ty0, tlx, tly;
    private static final int HN = 16;
    private final float[] hx = new float[HN], hy = new float[HN];
    private final long[] ht = new long[HN];
    private int hi = 0;

    // info (filled on the UI thread by poll())
    private volatile String title = "", url = "";
    private volatile int tabCount = 1, tabCur = 0;
    private volatile boolean desktopMode = false;
    private String urlEdit = null;          // not null = the address is being typed
    private boolean opened = false;

    public NvBrowser(Activity a, Handler uiHandler) {
        act = a; ui = uiHandler; vb = new VirtualBrowser(a);
        // a field on the page taking the focus brings the keyboard up by itself, the way a phone does it
        vb.onFieldFocus = () -> { if (kbHost != null) kbHost.showKeyboard(pageSink); };
        applyLayout(false);
    }

    /** the wide shape for the video sites, the upright one for everything else. true = the shape really changed. */
    private boolean applyLayout(boolean wide) {
        final int tb = chrome ? (wide ? 86 : 176) : 0;
        if (wide == land && bmp != null && tb == TB) return false;
        land = wide;
        if (wide) { PW = 1280; PH = 720; } else { PW = 720; PH = 1280; }
        TB = tb;
        W = PW; H = TB + PH + 44;
        // 换画布必须和 GL 线程的绘制互斥：Canvas.setBitmap 会把 save 栈清零，
        // 正好插在 takeDirty 的 save/restore 之间就是 "Underflow in restore" 崩溃
        synchronized (lock) {
            bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
            cv.setBitmap(bmp);
        }
        handle.set(W / 2f - 110, H - 36, W / 2f + 110, H - 6);
        hover = null; pressed = null; lastH = null; lastHandle = false;
        btns.clear();
        float r1 = 10f;
        if (wide) {                                                      // one row: back / forward / reload, the address, then the window buttons
            mk(BACK, "◀", 10, r1); mk(FWD, "▶", 76, r1); mk(RELOAD, "⟳", 142, r1);
            float x = W - 70;
            mkr(CLOSE, "✕", x, r1); x -= 66; mkr(DESK, "🖥", x, r1); x -= 66;
            mkr(NEWWIN, "⧉", x, r1); x -= 66; mkr(NEWTAB, "＋", x, r1); x -= 66; mkr(TABS, "1", x, r1);
            B u = new B(); u.type = URL; u.label = ""; u.r.set(208, r1, x - 6, r1 + 64); btns.add(u);
        } else {                                                         // row 1: the address and close / desktop, row 2: the rest
            float r2 = 94f;
            mk(BACK, "◀", 10, r2); mk(FWD, "▶", 76, r2); mk(RELOAD, "⟳", 142, r2);
            float x = W - 70;
            mkr(CLOSE, "✕", x, r1); x -= 66; mkr(DESK, "🖥", x, r1);
            float t = W - 70;
            mkr(NEWWIN, "⧉", t, r2); t -= 66; mkr(NEWTAB, "＋", t, r2); t -= 66; mkr(TABS, "1", t, r2);
            B u = new B(); u.type = URL; u.label = ""; u.r.set(10, r1, x - 6, r1 + 64); btns.add(u);
        }
        dirty = true;
        return true;
    }

    public boolean landscape() { return land; }

    /** 收起 / 亮出这块屏幕自己的工具栏：收起之后它就是一块干净的画面，房间里也跟着矮一截 */
    public void setChrome(final boolean on) {
        if (on == chrome) return;
        chrome = on;
        ui.post(() -> {
            if (applyLayout(land)) {
                dirty = true;
                if (onChrome != null) try { onChrome.run(); } catch (Throwable ignored) { }
            }
        });
    }

    private void mk(int t, String l, float x, float y) { B b = new B(); b.type = t; b.label = l; b.r.set(x, y, x + 60, y + 64); btns.add(b); }
    private void mkr(int t, String l, float x, float y) { mk(t, l, x, y); }

    // ---------- browser control ----------
    public boolean isOpen() { return opened; }

    public void open(final String start) {
        vb.inst = this::onFrame;
        vb.myGap = 50;
        if (url.isEmpty()) url = start;          // 页面还没画出第一帧时也有地址可记：会话里存的就是它
        loadUrl(start);
    }

    /** a video site wants the wide shape and the PC layout; every other site the upright phone one */
    static boolean wantsLandscape(String url) { return VirtualBrowser.wantsDesktop(url); }

    /** go to a page with the shape that page needs: the browser keeps its tabs and its login, only the screen size changes */
    private void loadUrl(final String target) {
        final boolean wide = wantsLandscape(target);
        ui.post(() -> {
            boolean changed = applyLayout(wide);
            if (changed) { synchronized (lock) { page = null; } frameDirty = false; vb.log("浏览器：形状 " + (wide ? "横屏 " + PW + "x" + PH : "竖屏 " + PW + "x" + PH)); }
            vb.setDesktopMode(wide);                  // a video site gets the PC page: its own player, all the controls a PC has
            vb.resize(PW, PH);
            String e = vb.open(target, PW, PH);
            if (e != null) { err = e; opened = false; } else { err = ""; opened = true; }
            dirty = true;
            if (changed && onRelayout != null) try { onRelayout.run(); } catch (Throwable ignored) { }
        });
    }

    //不在最前面 = 少发帧，但页面必须继续画：onPause 会让 Chromium 把 visibilityState 变成 hidden、合成彻底停下，窗口就白在那里
    public void setActive(boolean on) { vb.myGap = on ? 50 : 150; }

    /** 窗口真的从视野里收起来了（不是「没焦点」）：这时才让页面停下来，省电 */
    public void setShown(boolean on) { ui.post(() -> vb.pause(!on)); }

    public void close() {
        vb.inst = null;
        opened = false;
        ui.post(() -> { try { vb.close(); } catch (Throwable ignored) { } });
        synchronized (lock) { page = null; }
        urlEdit = null; title = ""; url = ""; dirty = true;
    }

    private void onFrame(Bitmap src) {                      // browser picture thread
        synchronized (lock) {
            if (page == null || page.getWidth() != PW || page.getHeight() != PH) page = Bitmap.createBitmap(PW, PH, Bitmap.Config.ARGB_8888);
            new Canvas(page).drawBitmap(src, 0, 0, null);
        }
        frameDirty = true;
    }

    /** UI thread, about twice a second */
    public void poll() {
        if (!opened) return;
        try {
            JSONObject o = vb.tabsInfo();
            int n = o.getJSONArray("tabs").length(), c = o.getInt("cur");
            String t = "", u = vb.url();
            if (n > 0) t = o.getJSONArray("tabs").getJSONObject(c).getString("t");
            if (n != tabCount || c != tabCur || !t.equals(title) || !u.equals(url) || desktopMode != vb.isDesktop()) {
                tabCount = Math.max(1, n); tabCur = c; title = t; url = u; desktopMode = vb.isDesktop(); dirty = true;
            }
        } catch (Throwable ignored) { }
    }

    public void navigate(String url) { go(url); }
    /** a page in here asked for the microphone or the camera and the phone had to be asked: this is its answer */
    public void onPermissionResult(final int code, final boolean granted) { ui.post(() -> vb.onPermissionResult(code, granted)); }
    public String pageTitle() { String t = title; return t == null || t.isEmpty() ? "浏览器" : t; }
    /** the page on screen right now ("" while nothing is loaded): this is what a saved session puts back */
    public String currentUrl() { String u = url; return u == null ? "" : u; }

    /** 这一格现在停在哪：地址、标题、滚到哪、视频第几秒、窗口里几个标签、能退回几页 */
    public NvSession.Item snapshot(int slot) {
        NvSession.Item it = new NvSession.Item();
        it.slot = slot;
        it.url = currentUrl();
        it.title = pageTitle();
        VirtualBrowser.Snap s = vb.snapCur();
        if (s != null) {
            it.scrollPath = s.path;
            it.scrollTop = (int) s.top;
            it.scrollLeft = (int) s.left;
            it.videoMs = (int) s.ms;
        }
        try {
            org.json.JSONObject ti = vb.tabsInfo();
            it.tabs = ti.optString("tabs", "");
            it.tabCur = ti.optInt("cur", 0);
        } catch (Throwable ignored) { }
        it.hist = vb.dumpHist();
        return it;
    }

    /** 照着上次离开时的现场重开这一格（形状、地点、返回栈、滚动、视频进度都跟着来） */
    public void restore(final NvSession.Item it) {
        vb.inst = this::onFrame;                 // 恢复的窗口和 open() 打开的走同一条帧路：漏了这一句，页面在唱、窗口却永远停在「正在加载…」
        vb.myGap = 50;
        ui.post(() -> {
            final boolean wide = wantsLandscape(it.url);
            boolean changed = applyLayout(wide);
            if (changed) synchronized (lock) { page = null; }
            frameDirty = false;
            vb.setDesktopMode(wide);
            vb.resize(PW, PH);
            vb.willRestore(it);
            String e = vb.open(it.url, PW, PH);
            if (e != null) { err = e; opened = false; } else { err = ""; opened = true; }
            dirty = true;
            if (changed && onRelayout != null) try { onRelayout.run(); } catch (Throwable ignored) { }
        });
    }
    public void nav(final String a) { ui.post(() -> vb.nav(a)); }

    // typed into the address bar these mean "go to that site". Searched instead, "B站" landed on a search engine that
    // gives no answer here at all, which reads as "the browser cannot find anything".
    private static final String[][] SHORTCUT = {
            {"b站", "https://www.bilibili.com"}, {"bilibili", "https://www.bilibili.com"}, {"bili", "https://www.bilibili.com"},
            {"哔哩哔哩", "https://www.bilibili.com"}, {"哔哩", "https://www.bilibili.com"},
            {"youtube", "https://www.youtube.com"}, {"油管", "https://www.youtube.com"},
            {"百度", "https://www.baidu.com"}, {"微博", "https://m.weibo.cn"}, {"知乎", "https://www.zhihu.com"},
            {"淘宝", "https://m.taobao.com"}, {"京东", "https://m.jd.com"},
    };

    /** a bare word that is really a site, or null */
    private static String shortcut(String s) {
        String k = s.trim().toLowerCase(java.util.Locale.ROOT).replace(" ", "");
        for (String[] p : SHORTCUT) if (k.equals(p[0])) return p[1];
        return null;
    }

    private void go(String text) {
        String s = text.trim();
        if (s.isEmpty()) return;
        final String target;
        String sc = shortcut(s);
        if (sc != null) target = sc;
        else if (s.contains("://")) target = s;
        else if (s.contains(".") && !s.contains(" ")) target = "https://" + s;
        else { String q; try { q = URLEncoder.encode(s, "UTF-8"); } catch (Throwable t) { q = s; } target = "https://cn.bing.com/search?q=" + q; }
        loadUrl(target);
    }

    public final NvKeyboard.Sink pageSink = new NvKeyboard.Sink() {
        @Override public void onText(String s) { ui.post(() -> vb.text(s)); }
        @Override public void onBackspace() { ui.post(() -> vb.key("backspace")); }
        @Override public void onEnter(String all) { ui.post(() -> vb.key("enter")); }
    };

    public final NvKeyboard.Sink urlSink = new NvKeyboard.Sink() {
        @Override public void onText(String s) { if (urlEdit == null) urlEdit = ""; urlEdit += s; dirty = true; }
        @Override public void onBackspace() { if (urlEdit != null && !urlEdit.isEmpty()) urlEdit = urlEdit.substring(0, urlEdit.length() - 1); dirty = true; }
        @Override public void onEnter(String all) { String t = urlEdit; urlEdit = null; dirty = true; if (t != null) go(t); if (kbHost != null) kbHost.showKeyboard(pageSink); }
    };

    private void act(B b) {
        switch (b.type) {
            case BACK: ui.post(() -> vb.nav("back")); break;
            case FWD: ui.post(() -> vb.nav("forward")); break;
            case RELOAD: ui.post(() -> vb.nav("reload")); break;
            case NEWTAB: ui.post(() -> vb.newTab("https://cn.bing.com")); break;
            case TABS: ui.post(() -> { int n = tabCount; if (n > 1) vb.switchTab((tabCur + 1) % n); }); break;
            case DESK: ui.post(() -> vb.setDesktop(!vb.isDesktop())); break;
            case KEYB: if (kbHost != null) kbHost.showKeyboard(pageSink); break;
            case URL: urlEdit = ""; if (kbHost != null) kbHost.showKeyboard(urlSink); break;
            case CLOSE: if (onClose != null) onClose.run(); break;
            case NEWWIN: if (onNewWindow != null) onNewWindow.run(); break;
            default: break;
        }
    }

    // ---------- NvContent ----------
    @Override public Bitmap bitmap() { return bmp; }
    @Override public void markDirty() { dirty = true; }
    @Override public void setDragging(boolean d) { if (d != dragging) { dragging = d; dirty = true; } }
    @Override public boolean covers(float x, float y) { return true; }
    @Override public boolean inGrip(float x, float y) { return y > H * 0.94f && (x < W * 0.10f || x > W * 0.90f); }
    @Override public boolean handleRecent() { return hoverHandle || (lastHandle && System.currentTimeMillis() - lastHT < 120); }

    @Override public boolean takeDirty() {
        synchronized (lock) { return takeDirtyLocked(); }                     // 画布换底只可能发生在持锁期间，绘制全程锁住就不会崩
    }

    private boolean takeDirtyLocked() {
        long now = System.currentTimeMillis();
        if (pressed != null && now - pressT > 150) { pressed = null; dirty = true; }
        if (!dirty && !frameDirty) return false;
        boolean onlyPage = !dirty && page != null;           // only a new page picture: no need to redraw the toolbar
        dirty = false; frameDirty = false;
        if (onlyPage) {
            synchronized (lock) {
                if (page != null) { cv.save(); cv.clipRect(0, TB, PW, TB + PH); cv.drawBitmap(page, 0, TB, null); cv.restore(); }
            }
            if (touching) { p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3); p.setColor(0x9922B8CF); cv.drawCircle(tlx, tly, 16, p); p.setStyle(Paint.Style.FILL); }
        } else draw();
        return true;
    }

    @Override public void update(boolean valid, float x, float y, boolean pinch) {
        long now = System.currentTimeMillis();
        boolean inPage = valid && y >= TB && y < TB + PH && x >= 0 && x < PW;
        // ---- page touch ----
        boolean edge = pinch && !wasPinch;
        // recent pointer positions: closing the fingers (or pushing the finger) moves the pointer a little, so a tap lands where it was just before
        if (valid && !pinch) { hx[hi] = x; hy[hi] = y; ht[hi] = now; hi = (hi + 1) % HN; }
        if (!touching && edge && !needRelease && inPage) {
            float sx = x, sy = y;
            for (int i = 0; i < HN; i++) {
                int k = (hi + i) % HN;                       // oldest first
                if (ht[k] != 0 && now - ht[k] <= 300 && now - ht[k] >= 70 && Math.hypot(hx[k] - x, hy[k] - y) < 110) { sx = hx[k]; sy = hy[k]; break; }
            }
            touching = true; moved = false; downAt = now; tx0 = tlx = sx; ty0 = tly = sy;
            send(0, sx, sy - TB);
        } else if (touching && pinch) {
            // a click is the default: only a clear, deliberate move becomes a scroll; small shakes are ignored
            if (valid && !moved && Math.hypot(x - tx0, y - ty0) > TAP_SLOP) { moved = true; sx0 = x; sy0 = y; }
            if (moved) {                                  // scroll relative to where the move began, so the page does not jump
                if (valid) { tlx = tx0 + (x - sx0) * DRAG_GAIN; tly = ty0 + (y - sy0) * DRAG_GAIN; }
                send(2, tlx, tly - TB);
            } else if (now - downAt >= TAP_MS) {
                // 手还没松开，但这下点击已经成立了：自己把 UP 补上，按住时长就锁在 90ms，
                // 浏览器永远看不到一次“长按”。之后手必须松开才能再按，免得一直捏着反复点。
                touching = false; needRelease = true;
                send(1, tx0, ty0 - TB);
            }
        } else if (touching && !pinch) {
            touching = false;
            send(1, moved ? tlx : tx0, (moved ? tly : ty0) - TB);
        }
        if (!pinch) needRelease = false;
        // ---- toolbar ----
        B h = null; boolean hh = false;
        if (valid && !touching && chrome) {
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

    private boolean scOn = false, scTouch = false; private float scX0 = 0f, scY0 = 0f, scLy = 0f;
    @Override public void scroll(boolean on, boolean valid, float x, float y) {
        if (!on) {
            if (scOn && scTouch) send(1, scX0, scLy);
            scOn = false; scTouch = false; return;
        }
        // a blink of the hand is not the end of the slide. Letting go fires the browser's fling, which is what threw
        // a page back up halfway down; holding it still for that frame keeps the slide running from where it was.
        if (!valid) return;
        if (touching) return;
        if (!scOn) { if (y < TB || y >= TB + PH || x < 0 || x >= PW) return; scOn = true; scTouch = false; scX0 = x; scY0 = y - TB; scLy = scY0; return; }
        float ly = Math.max(0f, Math.min(PH, scY0 + (y - TB - scY0)));
        if (!scTouch) {                                                  // nothing is sent until the hand has really moved: no tap on a link when the hand only rests
            if (Math.abs(ly - scY0) < 30f) return;
            scTouch = true; send(0, scX0, scY0); scLy = scY0;
        }
        send(2, scX0, ly); scLy = ly;
    }

    private void send(final int a, float px, float py) {
        final float fx = Math.max(0f, Math.min(1f, px / PW)), fy = Math.max(0f, Math.min(1f, py / PH));
        ui.post(() -> vb.touch(a, fx, fy));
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

    private static String shortUrl(String u) {
        String s = u == null ? "" : u;
        int i = s.indexOf("://");
        if (i >= 0) s = s.substring(i + 3);
        if (s.startsWith("www.")) s = s.substring(4);
        return s;
    }

    private void draw() {
        cv.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
        RectF pr = new RectF(2, 2, W - 2, H - 2);
        NvGlass.panel(cv, p, pr, 36, 1.6f);
        NvPanel.grips(cv, p, pr, 36, 1.4f);

        for (B b : btns) if (chrome) {
            if (b.type == URL) {
                round(b.r, 0xFF15171D, 16);
                stroke(b.r, urlEdit != null ? 0xFF22B8CF : (hover == b ? 0xFF9ED8FF : 0x33FFFFFF), urlEdit != null ? 3f : 2f, 16);
                if (urlEdit != null) {
                    String s = urlEdit;
                    p.setTextSize(26);
                    while (p.measureText(s + "|") > b.r.width() - 28 && s.length() > 1) s = s.substring(1);
                    text(s + "|", b.r.left + 14, b.r.centerY(), 26, 0xFFFFFFFF, Paint.Align.LEFT, 0);
                } else {
                    String t = !title.isEmpty() ? title : shortUrl(url);
                    if (!opened && !err.isEmpty()) t = "错误：" + err;
                    else if (t.isEmpty()) t = "点击输入网址或搜索词";
                    text(t, b.r.left + 14, b.r.centerY(), 24, title.isEmpty() ? 0x99FFFFFF : 0xFFFFFFFF, Paint.Align.LEFT, b.r.width() - 28);
                }
                continue;
            }
            int c1 = 0xFF454A58, c2 = 0xFF2B2E38;
            if (b.type == CLOSE) { c1 = 0xFF6A3036; c2 = 0xFF4A2024; }
            if (b.type == DESK && desktopMode) { c1 = 0xFF4D8DFF; c2 = 0xFF2E6BFF; }
            if (pressed == b) { c1 = 0xFF6FA8FF; c2 = 0xFF4D8DFF; }
            else if (hover == b) { c1 = 0xFF5F6675; c2 = 0xFF454B59; }
            p.setShader(new LinearGradient(0, b.r.top, 0, b.r.bottom, c1, c2, Shader.TileMode.CLAMP));
            p.setStyle(Paint.Style.FILL);
            cv.drawRoundRect(b.r, 16, 16, p);
            p.setShader(null);
            if (hover == b) stroke(b.r, 0xFF22B8CF, 3f, 16);
            String lab = b.type == TABS ? String.valueOf(tabCount) : b.label;
            text(lab, b.r.centerX(), b.r.centerY(), 28, 0xFFFFFFFF, Paint.Align.CENTER, b.r.width() - 8);
        }

        // the page
        RectF pg = new RectF(0, TB, PW, TB + PH);
        synchronized (lock) {
            if (page != null) cv.drawBitmap(page, 0, TB, null);
            else {
                round(pg, 0xFF101218, 0);
                text(err.isEmpty() ? (opened ? "正在加载…" : "还没打开浏览器") : "打不开浏览器：" + err, PW / 2f, TB + PH / 2f, 30, 0xCCFFFFFF, Paint.Align.CENTER, PW - 60);
            }
        }
        if (touching) { p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3); p.setColor(0x9922B8CF); cv.drawCircle(tlx, tly, 16, p); p.setStyle(Paint.Style.FILL); }

        float hp = 6;
        RectF hb = new RectF(handle.left + hp, handle.centerY() - 5, handle.right - hp, handle.centerY() + 5);
        round(hb, dragging ? 0xFFFFA24D : (hoverHandle ? 0xFF22B8CF : 0xE6FFFFFF), 5);
    }
}
