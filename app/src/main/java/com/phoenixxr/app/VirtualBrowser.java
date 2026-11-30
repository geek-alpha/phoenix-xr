package com.phoenixxr.app;

import android.app.Activity;
import android.app.Presentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebChromeClient;
import android.widget.FrameLayout;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * A real browser (WebView) that lives on a private virtual display owned by this app. Its pictures are turned into
 * JPEG frames for the VR page, and touches / typing from the page are injected into it. Because the WebView belongs
 * to this app, Android allows all of it without any special permission.
 */
public class VirtualBrowser {
    public static volatile byte[] jpeg = null;
    public static volatile int seq = 0;
    public interface Sink { void onFrame(Bitmap b); }      // the native VR screen takes pictures directly (no JPEG step)
    public static volatile Sink sink = null;
    public volatile Sink inst = null;                      // per browser (several browser windows at once)
    /** a text field on the page took the focus: the VR keyboard should come up on its own, like the phone's does */
    public volatile Runnable onFieldFocus = null;
    private long lastFocusCall = 0;
    public volatile long myGap = -1;                        // per browser picture gap; -1 = use the shared gapMs
    public static volatile long gapMs = 66;
    public void setGap(int ms) { gapMs = Math.max(20, Math.min(1000, ms)); }

    private final Activity act;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler bg;
    private Presentation presentation;
    private final ArrayList<WebView> tabs = new ArrayList<>();
    private int cur = 0;
    private FrameLayout root;
    private Bitmap bmp;
    private long lastFrame = 0, downTime = 0;
    private int w = 1280, h = 720;
    private boolean desktop = false;
    public static volatile String dbg = "";
    // an ordinary desktop Chrome: a video site hands its phone player to a mobile agent and its PC player to this one
    private static final String DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    /** the sites whose PC page is the one worth having (the phone page keeps most of the player behind its own UI) */
    static boolean wantsDesktop(String url) {
        if (url == null) return false;
        String u = url.toLowerCase(java.util.Locale.ROOT);
        return u.contains("bilibili.com") || u.contains("b23.tv") || u.contains("youtube.com") || u.contains("youtu.be")
                || u.contains("v.qq.com") || u.contains("ixigua.com") || u.contains("douyin.com") || u.contains("acfun.cn")
                || u.contains("youku.com") || u.contains("iqiyi.com") || u.contains("mgtv.com");
    }

    private static String uaFor(String url) { return wantsDesktop(url) ? DESKTOP_UA : null; }

    /** a server on this phone's own network (home services sign their own certificate and speak plain http to each other) */
    static boolean isLan(String url) {
        try {
            String h = android.net.Uri.parse(url).getHost();
            if (h == null) return false;
            return h.startsWith("192.168.") || h.startsWith("10.") || h.equals("localhost") || h.startsWith("127.")
                    || h.matches("172\\.(1[6-9]|2\\d|3[01])\\..*");
        } catch (Throwable t) { return false; }
    }

    public VirtualBrowser(Activity a) { act = a; }

    /** 一个网页停在哪：滚到哪个容器的第几像素、视频第几毫秒 */
    public static final class Snap {
        public String path = "";
        public double top, left, ms;
    }

    // 页面自己随时把「停在哪」报上来（JS 是异步的，onPause 那一刻再去问来不及，所以让它一直报）
    private final java.util.Map<WebView, Snap> snaps = new java.util.concurrent.ConcurrentHashMap<>();
    // 本次打开要摆回去的位置：页面画完才执行（SPA 渲染慢，会多试几次）
    private final java.util.Map<WebView, Snap> wantSnap = new java.util.concurrent.ConcurrentHashMap<>();
    private NvSession.Item pendingItem = null;

    /** called from the page's JavaScript: a field was focused, or the page moved / the video played on. */
    private class FieldBridge {
        private final WebView self;
        FieldBridge(WebView v) { self = v; }

        @android.webkit.JavascriptInterface
        public void focus() {
            final Runnable r = onFieldFocus;
            if (r == null) return;
            long now = SystemClock.uptimeMillis();
            if (now - lastFocusCall < 600) return;
            lastFocusCall = now;
            note("键盘：网页输入框获得焦点 → 自动开键盘");
            act.runOnUiThread(r);
        }

        @android.webkit.JavascriptInterface
        public void state(String path, double top, double left, double ms) {
            try {
                Snap s = new Snap();
                s.path = path == null ? "" : path;
                s.top = top; s.left = left; s.ms = ms;
                snaps.put(self, s);
            } catch (Throwable ignored) { }
        }
    }

    /** one line in the same log the VR screen writes: typing problems are diagnosed from here */
    private void note(String s) {
        try {
            java.io.File f = new java.io.File(act.getExternalFilesDir(null), "nvdbg.log");
            if (f.length() > 400_000L) return;
            try (java.io.FileWriter w = new java.io.FileWriter(f, true)) { w.write(s + "\n"); }
        } catch (Throwable ignored) { }
    }

    /** the browser window keeps its own notes in that log (a page's shape, a failed resize) */
    public void log(String s) { note(s); }

    // watches for the focus landing in anything that can be typed into
    private static final String FOCUS_JS =
            "(function(){if(window.__pxrF)return;window.__pxrF=1;"
                    + "document.addEventListener('focusin',function(e){var t=e.target;if(!t)return;"
                    + "if(t.tagName==='INPUT'||t.tagName==='TEXTAREA'||t.isContentEditable){try{pxrField.focus();}catch(_){}}},true);})()";

    // 一直盯着页面：滚到哪、视频看到哪，随时报上来（节流 400ms；页面里真正滚动的往往不是窗口而是某个 div，所以取滚得最深的那个）
    private static final String STATE_JS =
            "(function(){if(window.__pxrS)return;window.__pxrS=1;"
                    + "function P(el){var ps=[];while(el&&el.nodeType===1&&el!==document.documentElement&&el!==document.body){"
                    + "var i=0,s=el;while((s=s.previousElementSibling))if(s.tagName===el.tagName)i++;"
                    + "ps.unshift(el.tagName.toLowerCase()+':'+i);el=el.parentElement;}return ps.join('>');}"
                    + "function F(){var b=null,bt=0,all=document.querySelectorAll('*');"
                    + "for(var k=0;k<all.length&&k<4000;k++){var e=all[k];"
                    + "if(e!==document.documentElement&&e!==document.body&&e.scrollTop>bt){bt=e.scrollTop;b=e;}}"
                    + "var wt=window.pageYOffset||document.documentElement.scrollTop||0;"
                    + "if(wt>bt)return{e:null,t:wt,l:window.pageXOffset||0};"
                    + "return{e:b,t:bt,l:b?b.scrollLeft:0};}"
                    + "var tm=0;"
                    + "function G(){try{tm=0;var s=F(),v=document.querySelector('video');"
                    + "var ms=(v&&v.currentTime)?Math.round(v.currentTime*1000):0;"
                    + "pxrField.state(s.e?P(s.e):'',s.t||0,s.l||0,ms);}catch(_){}}"
                    + "function Q(){if(tm)return;tm=setTimeout(G,400);}"
                    + "window.addEventListener('scroll',Q,true);"
                    + "document.addEventListener('scroll',Q,true);"
                    + "document.addEventListener('timeupdate',Q,true);"
                    + "setInterval(G,3000);})()";

    // 视频画面是单独一层（SurfaceView）直出屏幕的，虚拟屏的抓帧读不到它：手机上有声、VR 窗口里却是一块黑。
    // 把解码帧再画进一个盖在 video 上的 canvas，视频像素就成了普通页面内容，抓帧能拿到。
    private static final String MIRROR_JS =
            "(function(){if(window.__pxrM)return;window.__pxrM=1;"
                    + "var last=0;"
                    + "function A(v){if(!v||v.__pxrCv)return;"
                    + "var c=document.createElement('canvas');"
                    + "c.style.cssText='position:fixed;left:0;top:0;width:0;height:0;pointer-events:none;background:#000;';"
                    + "v.__pxrCv=c;try{v.style.opacity='0.01';}catch(_){}"
                    + "try{(v.parentNode||document.body).insertBefore(c,v.nextSibling);}catch(_){}}"
                    + "function T(ts){requestAnimationFrame(T);if(ts-last<50)return;last=ts;"
                    + "var vs=document.getElementsByTagName('video');"
                    + "for(var i=0;i<vs.length;i++){var v=vs[i];if(!v.__pxrCv)A(v);var c=v.__pxrCv;if(!c)continue;"
                    + "var r=v.getBoundingClientRect();"
                    + "if(r.width<40||r.height<40||!v.videoWidth){c.style.width='0px';c.style.height='0px';continue;}"
                    + "var d=Math.min(2,window.devicePixelRatio||1),w=Math.min(960,Math.round(r.width*d)),h=Math.round(w*r.height/r.width);"
                    + "if(c.width!==w||c.height!==h){c.width=w;c.height=h;}"
                    + "c.style.left=r.left+'px';c.style.top=r.top+'px';c.style.width=r.width+'px';c.style.height=r.height+'px';"
                    + "try{c.getContext('2d').drawImage(v,0,0,w,h);}catch(_){}}}"
                    // 原生全屏会把视频提到独立一层，虚拟屏又是抓不到——改成网页全屏：铺满的还是同一个页面，镜像继续有效
                    + "try{var F=Element.prototype.requestFullscreen||Element.prototype.webkitRequestFullscreen;"
                    + "if(F){Element.prototype.requestFullscreen=Element.prototype.webkitRequestFullscreen=function(){"
                    + "try{var w=document.querySelector('.bpx-player-ctrl-web');if(w){w.click();return Promise.resolve();}}catch(_){}"
                    + "return F.apply(this,arguments);};}}catch(_){}"
                    + "requestAnimationFrame(T);})()";

    // 把上次停的地方摆回去：先滚到位，再把视频跳到那一秒。SPA 渲染慢，隔几秒反复试几次
    private static String restoreJs(Snap s) {
        String p = s.path == null ? "" : s.path.replace("\\", "\\\\").replace("'", "\\'");
        return "(function(){var P='" + p + "',T=" + (int) s.top + ",L=" + (int) s.left + ",MS=" + (int) s.ms + ";"
                + "function D(p){if(!p)return null;var el=document.documentElement,S=p.split('>');"
                + "for(var k=0;k<S.length;k++){var A=S[k].split(':'),tag=A[0],idx=parseInt(A[1],10)||0,n=0,f=null;"
                + "for(var c=el.firstElementChild;c;c=c.nextElementSibling){if(c.tagName.toLowerCase()===tag){if(n===idx){f=c;break;}n++;}}"
                + "if(!f)return null;el=f;}return el;}"
                + "function G(){try{var e=D(P);if(e){e.scrollTop=T;e.scrollLeft=L;}else if(!P){window.scrollTo(L,T);}"
                + "if(MS>3000){var v=document.querySelector('video');"
                + "if(v&&(!v.currentTime||Math.abs(v.currentTime*1000-MS)>4000)){"
                + "try{v.currentTime=MS/1000;}catch(_){}}}}}catch(_){}}"
                + "G();setTimeout(G,700);setTimeout(G,2000);setTimeout(G,4500);})()";
    }

    /** 当前标签页停在哪（随时可读，不靠 JS 回调：它是页面一直在报的） */
    public Snap snapCur() {
        WebView wv = current();
        return wv == null ? null : snaps.get(wv);
    }

    /** 下次 open 要摆回去的现场（返回栈、多标签、滚动、视频进度） */
    public void willRestore(NvSession.Item it) { pendingItem = it; }

    /** 返回栈存成 base64：有它重进后「◀」能接着按，没它就只能从当前页重新开始 */
    public String dumpHist() {
        WebView wv = current();
        if (wv == null) return "";
        try {
            Bundle b = new Bundle();
            if (wv.saveState(b) == null) return "";          // 返回的是历史列表，null = 没得存
            android.os.Parcel p = android.os.Parcel.obtain();
            p.writeBundle(b);
            byte[] raw = p.marshall();
            p.recycle();
            if (raw == null || raw.length == 0 || raw.length > 400_000) return "";
            return android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP);
        } catch (Throwable t) {
            return "";
        }
    }

    private boolean restoreHist(WebView wv, String b64) {
        if (b64 == null || b64.isEmpty()) return false;
        try {
            byte[] raw = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP);
            android.os.Parcel p = android.os.Parcel.obtain();
            p.unmarshall(raw, 0, raw.length);
            p.setDataPosition(0);
            Bundle b = p.readBundle(VirtualBrowser.class.getClassLoader());
            p.recycle();
            if (b == null) return false;
            wv.restoreState(b);
            note("浏览器：返回栈已恢复");
            return true;
        } catch (Throwable t) {
            note("浏览器：返回栈没恢复成，改按地址重开 " + t);
            return false;
        }
    }

    private View fsView;
    // a page asking for the microphone or the camera: this app already has those permissions (asked once on the phone), so it is passed on to it
    private android.webkit.PermissionRequest pendingPerm = null;
    private int pendingPermCode = 0;
    private boolean pendingPermAudio = false;
    private boolean pageMic = false;
    private WebChromeClient.CustomViewCallback fsCb;
    public boolean inFullscreen() { return fsView != null; }

    /** leave the video's full screen (UI thread); true if there was one */
    public boolean exitFullscreen() {
        if (fsView == null) return false;
        try { if (root != null) root.removeView(fsView); } catch (Throwable ignored) { }
        fsView = null;
        try { if (fsCb != null) fsCb.onCustomViewHidden(); } catch (Throwable ignored) { }
        fsCb = null;
        return true;
    }

    public boolean isOpen() { return root != null; }

    private WebView current() { return tabs.isEmpty() ? null : tabs.get(Math.min(cur, tabs.size() - 1)); }

    /** Must be called on the UI thread. Returns null on success, otherwise an error text. */
    public String open(String url, int width, int height) {
        try {
            if (root == null) {
                // the view never appeared last time (presentation.show() threw), so close() was never reached and that
                // display is still alive: they piled up to 20 in one session, each holding a full-size buffer
                if (display != null || reader != null || thread != null) close();
                w = width; h = height;
                thread = new HandlerThread("pxr-browser");
                thread.start();
                bg = new Handler(thread.getLooper());
                reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
                reader.setOnImageAvailableListener(this::onFrame, bg);
                DisplayManager dm = (DisplayManager) act.getSystemService(Context.DISPLAY_SERVICE);
                int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
                // density chosen so pages lay out about 480 CSS pixels wide (phone layout): big text that stays readable through VR box lenses
                int dpi = dpiFor(desktop);
                display = dm.createVirtualDisplay("PhoenixXR-browser", w, h, dpi, reader.getSurface(), flags);
                if (display == null) throw new IllegalStateException("createVirtualDisplay returned null");
                presentation = new Presentation(act, display.getDisplay()) {
                    @Override
                    protected void onCreate(Bundle b) {
                        super.onCreate(b);
                        root = new FrameLayout(getContext());
                        setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                    }
                };
                presentation.show();
                placePending(newTabRaw(url), url);
            } else {
                placePending(current(), url);
            }
            return null;
        } catch (Throwable t) {
            note("VB.open failed: " + t);
            close();
            return String.valueOf(t);
        }
    }

    /** UI 线程。把上次离开时的现场挂到这屏幕上：返回栈优先（“◀”还能接着按），其次按地址重开；再排好滚动与视频进度 */
    private void placePending(WebView wv, String url) {
        NvSession.Item it = pendingItem;
        pendingItem = null;
        if (wv == null) return;
        boolean byHist = it != null && restoreHist(wv, it.hist);
        if (!byHist && url != null && !url.isEmpty()) load(wv, url);
        if (it == null) return;
        // 窗口里另外几个标签：只按地址重开（每个标签都是一个整页，不摆回各自的滚动位置）
        if (tabs.size() == 1) {
            try {
                JSONArray a = new JSONArray(it.tabs);
                for (int k = 0; k < a.length() && k < 4; k++) {
                    JSONObject o = a.optJSONObject(k);
                    String u = o == null ? "" : o.optString("u", "");
                    if (u.isEmpty() || u.startsWith("about:") || k == it.tabCur) continue;
                    WebView t = newTabRaw(u);
                    if (t != null) load(t, u);
                }
                if (tabs.size() > 1) showTab(0);          // 回到刚才正看的那一个
            } catch (Throwable ignored) { }
        }
        if (!it.scrollPath.isEmpty() || it.scrollTop > 0 || it.videoMs > 0) {
            Snap s = new Snap();
            s.path = it.scrollPath; s.top = it.scrollTop; s.left = it.scrollLeft; s.ms = it.videoMs;
            wantSnap.put(wv, s);
        }
    }

    // 480 CSS pixels stands in for a phone; a PC page gets a PC width (1000), so the site lays itself out the way it does on a desktop
    private int dpiFor(boolean desk) { return (int) Math.round(w * 160.0 / (desk ? 1000.0 : (w > h ? 640.0 : 480.0))); }

    /** the same pages on a screen of another shape (a video site wants the wide one): no reload, the tabs and the login stay */
    public void resize(int width, int height) {
        if (root == null || (w == width && h == height)) return;
        final int ow = w, oh = h;
        ImageReader old = reader;
        try {
            w = width; h = height;
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(this::onFrame, bg);
            display.setSurface(null);                      // the old buffer no longer fits the new shape: let go of it first
            display.resize(w, h, dpiFor(desktop));
            display.setSurface(reader.getSurface());
            bmp = null;
            if (old != null) try { old.close(); } catch (Throwable ignored) { }
            note("浏览器：屏幕改为 " + w + "x" + h);
        } catch (Throwable t) {
            // the display would not take the new shape: put the picture back on the old one rather than lose the window
            note("浏览器：改尺寸失败 " + t + "，回到 " + ow + "x" + oh);
            w = ow; h = oh; reader = old;
            try { display.resize(ow, oh, dpiFor(desktop)); display.setSurface(old == null ? null : old.getSurface()); } catch (Throwable ignored) { }
        }
    }

    private void applyUa(WebView wv) {
        WebSettings s = wv.getSettings();
        Object tag = wv.getTag();
        // per-tab agent (a site that rejects the WebView one) wins over the global desktop switch
        s.setUserAgentString(desktop ? DESKTOP_UA : (tag instanceof String ? (String) tag : null));      // null = the WebView's own mobile user agent
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
    }

    /** UI thread. Desktop mode = desktop user agent + a wider page layout (smaller text). Reloads every tab. */
    public void setDesktop(boolean on) {
        if (desktop == on) return;
        desktop = on;
        try { if (display != null) display.resize(w, h, dpiFor(on)); } catch (Throwable ignored) { }
        for (final WebView wv : tabs) {
            applyUa(wv);
            wv.postDelayed(wv::reload, 250);
        }
    }

    public boolean isDesktop() { return desktop; }

    /** UI thread. Switch to the PC layout without reloading: the page that needs it is about to be loaded anyway. */
    public void setDesktopMode(boolean on) {
        if (desktop == on) return;
        desktop = on;
        try { if (display != null) display.resize(w, h, dpiFor(on)); } catch (Throwable ignored) { }
        for (final WebView wv : tabs) applyUa(wv);
    }

    /** UI thread: go to a page with the agent that page needs (a site like bilibili rejects the WebView one) */
    private void load(WebView wv, String url) {
        if (wv == null || url == null || url.isEmpty()) return;
        wv.setTag(uaFor(url));
        applyUa(wv);
        try {
            wv.getSettings().setMixedContentMode(isLan(url) ? WebSettings.MIXED_CONTENT_ALWAYS_ALLOW : WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        } catch (Throwable ignored) { }
        // 刚建好的 WebView 还没挂到 Presentation 的窗口上，这一瞬 loadUrl 会丢（文档停在 about:blank、画面永远白）
        if (!wv.isAttachedToWindow()) {
            wv.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {
                    v.removeOnAttachStateChangeListener(this);
                    v.post(() -> { try { wv.loadUrl(url); } catch (Throwable ignored) { } });
                }
                @Override public void onViewDetachedFromWindow(View v) { }
            });
            return;
        }
        wv.loadUrl(url);
    }

    private WebView makeWeb() { return makeWeb(null); }

    private WebView makeWeb(String url) {
        WebView wv = new WebView(presentation.getContext());
        String ua = uaFor(url);
        if (ua != null) wv.setTag(ua);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true);
        applyUa(wv);
        wv.addJavascriptInterface(new FieldBridge(wv), "pxrField");
        wv.setWebViewClient(new WebViewClient() {        // links stay inside this browser
            @Override public void onPageStarted(WebView v, String u, android.graphics.Bitmap f) { pageMic(false); }   // 页面换了：旧页面的录音已经不存在了，麦还给唤醒词
            @Override public void onPageFinished(WebView v, String u) {
                try { v.evaluateJavascript(FOCUS_JS, null); } catch (Throwable ignored) { }   // the form fields report their focus from now on
                // 上次停在哪：滚回去、视频跳回那一秒（页面画完了才做，SPA 渲染得晚会让脚本扑空）
                Snap want = wantSnap.remove(v);
                if (want != null) {
                    try {
                        v.evaluateJavascript(restoreJs(want), null);
                        note("浏览器：摆回上次的位置 滚动 " + (int) want.top + "px / 视频 " + (want.ms / 1000) + "s");
                    } catch (Throwable ignored) { }
                }
                try { v.evaluateJavascript(STATE_JS, null); } catch (Throwable ignored) { }     // 从这儿起页面自己报它滚到哪了
                try { v.evaluateJavascript(MIRROR_JS, null); } catch (Throwable ignored) { }    // 视频画面也画成页面内容：虚拟屏抓帧才拿得到
                // proves the watcher is really in the page: without it a field can be focused and nothing comes up
                try {
                    v.evaluateJavascript("(function(){return document.querySelectorAll('input,textarea,[contenteditable=true]').length + '/' + (window.__pxrF?'1':'0');})()",
                            r -> note("键盘：焦点监听 " + (r != null && r.contains("/1") ? "已装" : "未装!") + " 输入框数/标记=" + r));
                } catch (Throwable ignored) { }
                try { CookieManager.getInstance().flush(); } catch (Throwable ignored) { }   // keep the login after the app is closed
            }
            // v3.252: what goes wrong is written to the screen's number list, and a page whose process was killed (little memory) is opened again instead of staying blank or broken
            @Override public void onReceivedError(WebView v, android.webkit.WebResourceRequest rq, android.webkit.WebResourceError er) {
                try { if (rq.isForMainFrame()) dbg = "网页：错误 " + er.getErrorCode() + " " + er.getDescription(); } catch (Throwable ignored) { }
            }
            @Override public void onReceivedHttpError(WebView v, android.webkit.WebResourceRequest rq, android.webkit.WebResourceResponse rs) {
                try {
                    String h = rq.getUrl().getHost();
                    if (rq.isForMainFrame() || (h != null && h.contains("googlevideo"))) dbg = "网页：HTTP " + rs.getStatusCode() + " " + h + " @" + new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date());
                } catch (Throwable ignored) { }
            }
            // 家里的服务用的是自签证书：只有私网放行，公网站的证书错误照旧拒绕
            @Override public void onReceivedSslError(WebView v, android.webkit.SslErrorHandler h, android.net.http.SslError er) {
                try {
                    if (er != null && isLan(er.getUrl())) { h.proceed(); return; }
                    dbg = "网页：证书错误 " + (er == null ? "?" : er.getUrl());
                } catch (Throwable ignored) { }
                h.cancel();
            }
            @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                try {
                    dbg = "网页：渲染器停止 (" + (d.didCrash() ? "崩溃" : "内存不足被系统关闭") + ") 已重新打开页面";
                    final String u = v.getUrl();
                    int i = tabs.indexOf(v);
                    if (i >= 0 && root != null) {
                        root.removeView(v); v.destroy();
                        WebView nv = makeWeb(u);
                        tabs.set(i, nv);
                        showTab(cur);
                        if (u != null && !u.isEmpty()) load(nv, u);
                    }
                } catch (Throwable ignored) { }
                return true;
            }
        });
        wv.setWebChromeClient(new WebChromeClient() {
            // the video's own "full screen" button (YouTube and others): the video fills this browser window
            @Override public void onShowCustomView(View v, CustomViewCallback c) {
                if (fsView != null) { c.onCustomViewHidden(); return; }
                fsView = v; fsCb = c;
                root.addView(v, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }
            @Override public void onHideCustomView() { exitFullscreen(); }
            // a page that wants the microphone (a voice chat, 大白's own page): WebView denies it unless this is answered, and the answer here is yes
            @Override public void onPermissionRequest(final android.webkit.PermissionRequest request) {
                act.runOnUiThread(() -> askPermission(request));
            }
        });
        root.addView(wv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return wv;
    }

    /** a page wants the microphone (or the camera): grant what the app itself may use, ask Android for the rest */
    private void askPermission(android.webkit.PermissionRequest rq) {
        boolean audio = false, video = false;
        for (String r : rq.getResources()) {
            if (android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) audio = true;
            else if (android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) video = true;
        }
        String need = null; int code = 0;
        if (audio && act.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) { need = android.Manifest.permission.RECORD_AUDIO; code = 79; }
        else if (video && act.checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) { need = android.Manifest.permission.CAMERA; code = 80; }
        if (need == null) { grantPage(rq, audio); return; }
        pendingPerm = rq; pendingPermCode = code; pendingPermAudio = audio;
        note("网页：等系统授权 " + need);
        try { act.requestPermissions(new String[]{need}, code); }
        catch (Throwable t) { pendingPerm = null; pendingPermCode = 0; rq.deny(); }
    }

    /** the phone's answer to requestPermissions (79 microphone / 80 camera); UI thread */
    public void onPermissionResult(int code, boolean granted) {
        final android.webkit.PermissionRequest rq = pendingPerm;
        if (rq == null || code != pendingPermCode) return;
        final boolean wasAudio = pendingPermAudio;
        pendingPerm = null; pendingPermCode = 0; pendingPermAudio = false;
        try {
            if (granted) { note("网页：系统授权通过"); grantPage(rq, wasAudio); }
            else { note("网页：系统拒绝授权"); rq.deny(); }
        } catch (Throwable ignored) { }
    }

    /** 放行：要麦克风就先让唤醒词撒手，等它真放开了再给页面——否则页面拿到的还是一个被占着的麦 */
    private void grantPage(final android.webkit.PermissionRequest rq, boolean audio) {
        if (!audio) {
            try { note("网页：放行 " + java.util.Arrays.toString(rq.getResources())); rq.grant(rq.getResources()); }
            catch (Throwable t) { note("网页：放行失败 " + t); }
            return;
        }
        pageMic(true);
        note("网页：麦克风交给页面，唤醒词让路");
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            try { rq.grant(rq.getResources()); } catch (Throwable t) { note("网页：放行失败 " + t); }
        }, 350);
    }

    private void pageMic(boolean on) {
        if (pageMic == on) return;
        pageMic = on;
        try { if (act instanceof NativeVRActivity) ((NativeVRActivity) act).pageMic(on); } catch (Throwable ignored) { }
    }

    private void showTab(int i) {
        cur = i;
        for (int k = 0; k < tabs.size(); k++) {
            WebView t = tabs.get(k);
            t.setVisibility(k == i ? View.VISIBLE : View.GONE);
            // tabs that are not shown are put to rest (timers / animations slow down like a background tab in Chrome; sound keeps playing) so many tabs do not make the phone lag
            if (k == i) t.onResume(); else t.onPause();
        }
    }

    /** UI thread. */
    public void newTab(String url) {
        WebView wv = newTabRaw(url);
        if (wv != null && url != null && !url.isEmpty()) load(wv, url);
    }

    /** UI thread. 先摆一张空白标签：加载不在这里做，恢复现场的路径要自己决定是按返回栈还是按地址 */
    private WebView newTabRaw(String url) {
        if (root == null) return null;
        WebView wv = makeWeb(url);
        tabs.add(wv);
        showTab(tabs.size() - 1);
        return wv;
    }

    public void switchTab(int i) { if (i >= 0 && i < tabs.size()) showTab(i); }

    public void closeTab(int i) {
        if (i < 0 || i >= tabs.size()) return;
        WebView wv = tabs.remove(i);
        root.removeView(wv);
        wv.destroy();
        if (tabs.isEmpty()) { cur = 0; return; }
        if (i < cur) cur--;
        showTab(Math.min(cur, tabs.size() - 1));
    }

    public JSONObject tabsInfo() {
        JSONObject o = new JSONObject();
        try {
            JSONArray a = new JSONArray();
            for (WebView wv : tabs) {
                JSONObject t = new JSONObject();
                t.put("t", wv.getTitle() == null ? "" : wv.getTitle());
                t.put("u", wv.getUrl() == null ? "" : wv.getUrl());
                a.put(t);
            }
            o.put("tabs", a);
            o.put("cur", Math.min(cur, Math.max(0, tabs.size() - 1)));
        } catch (Exception ignored) {
        }
        return o;
    }

    private void onFrame(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            long now = SystemClock.uptimeMillis();
            long gap = myGap > 0 ? myGap : gapMs;
            if (now - lastFrame < gap) return;          // picture rate chosen by the page (saves CPU)
            lastFrame = now;
            Image.Plane p = img.getPlanes()[0];
            ByteBuffer buf = p.getBuffer();
            int iw = img.getWidth(), ih = img.getHeight();
            int bw = p.getRowStride() / p.getPixelStride();
            if (bmp == null || bmp.getWidth() != bw || bmp.getHeight() != ih) bmp = Bitmap.createBitmap(bw, ih, Bitmap.Config.ARGB_8888);
            bmp.copyPixelsFromBuffer(buf);
            Bitmap src = bw == iw ? bmp : Bitmap.createBitmap(bmp, 0, 0, iw, ih);
            Sink sk = inst != null ? inst : sink;
            if (sk != null) { sk.onFrame(src); seq++; DBG_DUMP(src); return; }
            // the page is out of sight (the web side asks for a slow picture rate): a smaller, lighter picture is enough and costs far less CPU
            boolean far = gap >= 400;
            if (far) src = Bitmap.createScaledBitmap(src, Math.max(2, iw * 6 / 10), Math.max(2, ih * 6 / 10), true);
            ByteArrayOutputStream out = new ByteArrayOutputStream(far ? 40000 : 90000);
            src.compress(Bitmap.CompressFormat.JPEG, far ? 55 : 72, out);
            jpeg = out.toByteArray();
            seq++;
        } catch (Throwable ignored) {
        } finally {
            if (img != null) img.close();
        }
    }

    /** 调试口：外部目录里放个 dump_req 文件，就把送进 VR 窗口的那一帧存成 frame.png（查画面到底有没有过来用） */
    private static void DBG_DUMP(Bitmap b) {
        try {
            java.io.File dir = new java.io.File("/sdcard/Android/data/com.phoenixxr.app/files");
            java.io.File rq = new java.io.File(dir, "dump_req");
            if (!rq.exists()) return;
            rq.delete();
            try (java.io.FileOutputStream fo = new java.io.FileOutputStream(new java.io.File(dir, "frame.png"))) {
                b.compress(Bitmap.CompressFormat.PNG, 100, fo);
            }
        } catch (Throwable ignored) { }
    }

    /** action 0 = down, 1 = up, 2 = move; fx / fy are 0..1 across the page. UI thread. */
    public void touch(int action, float fx, float fy) {
        WebView web = current();
        if (web == null) return;
        int a = action == 0 ? MotionEvent.ACTION_DOWN : (action == 1 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE);
        long t = SystemClock.uptimeMillis();
        if (a == MotionEvent.ACTION_DOWN) downTime = t;
        MotionEvent ev = MotionEvent.obtain(downTime, t, a, Math.max(0, Math.min(1, fx)) * w, Math.max(0, Math.min(1, fy)) * h, 0);
        ev.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        // while a video is full screen it sits over the page: touches (skip ad, play, seek) must go to it, not to the page behind
        View tv = fsView != null ? fsView : web;
        tv.dispatchTouchEvent(ev);
        ev.recycle();
    }

    /** Types text into whatever field the page has focused. */
    public void text(String t) {
        WebView web = current();
        if (web == null || t == null) return;
        // typing into nothing is the same as losing the words: if no field has the focus, the first one that can be typed into takes it
        web.evaluateJavascript("(function(){var e=document.activeElement;"
                + "if(!e||!(e.tagName==='INPUT'||e.tagName==='TEXTAREA'||e.isContentEditable)){"
                + "var c=document.querySelectorAll('input:not([type=hidden]),textarea,[contenteditable=true]');"
                + "for(var i=0;i<c.length;i++){var r=c[i].getBoundingClientRect();if(r.width>4&&r.height>4){c[i].focus();e=c[i];break;}}}"
                + "if(e)document.execCommand('insertText',false," + JSONObject.quote(t) + ");})()", null);
    }

    /** key: "backspace" or "enter". */
    public void key(String k) {
        WebView web = current();
        if (web == null) return;
        if ("backspace".equals(k)) {
            web.evaluateJavascript("(function(){document.execCommand('delete');})()", null);
        } else if ("enter".equals(k)) {
            web.evaluateJavascript("(function(){var e=document.activeElement;if(!e)return;"
                    + "var o={key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true,cancelable:true};"
                    + "var ok=e.dispatchEvent(new KeyboardEvent('keydown',o));e.dispatchEvent(new KeyboardEvent('keypress',o));e.dispatchEvent(new KeyboardEvent('keyup',o));"
                    + "if(ok&&e.form){if(e.form.requestSubmit)e.form.requestSubmit();else e.form.submit();}"
                    + "else if(ok&&e.tagName==='TEXTAREA'||e.isContentEditable){document.execCommand('insertText',false,'\\n');}})()", null);
        }
    }

    /** nav: back, forward, reload. */
    public void nav(String a) {
        WebView web = current();
        if (web == null) return;
        if ("back".equals(a)) { if (exitFullscreen()) return; if (web.canGoBack()) web.goBack(); }
        else if ("forward".equals(a)) { if (web.canGoForward()) web.goForward(); }
        else if ("reload".equals(a)) web.reload();
    }

    public String url() { WebView web = current(); return web == null ? "" : String.valueOf(web.getUrl()); }

    /** a window nobody is looking at stops drawing and running its page scripts (saves a lot of power and speed for the rest) */
    public void pause(boolean p) {
        for (WebView wv : tabs) { try { if (p) wv.onPause(); else wv.onResume(); } catch (Throwable ignored) { } }
    }

    public void close() {
        pageMic(false);
        try { if (presentation != null) presentation.dismiss(); } catch (Throwable ignored) { }
        for (WebView wv : tabs) { try { wv.destroy(); } catch (Throwable ignored) { } }
        tabs.clear(); cur = 0; root = null;
        try { if (display != null) display.release(); } catch (Throwable ignored) { }
        try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
        try { if (thread != null) thread.quitSafely(); } catch (Throwable ignored) { }
        presentation = null; display = null; reader = null; thread = null; bmp = null; jpeg = null;
    }
}
