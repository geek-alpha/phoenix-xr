package com.phoenixxr.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Base64;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Talks to the big computer's brain over its WebSocket (/ws): what the webpage in a browser would use,
 * so the whole agent (memory, tools, voice) is already there and nothing of it has to live on the phone.
 *
 * Wire format, both directions, one JSON object per text frame:
 *   out  {"type":"set_user","user_id":"phoenixxr"}   once, right after the handshake
 *   out  {"type":"text","text":"..."}               one thing the wearer said
 *   in   {"type":"audio_chunk","seq":n,"text":"...","audio_b64":"...","audio_mime":"..."}
 *   in   {"type":"audio_end","full_text":"..."}     the turn is over
 *   in   {"type":"transcript"|"system_msg"|"tool_call_start"|...}
 * The home server uses a self-signed certificate, so only a private address is trusted (host check off).
 */
public final class NvBrain {
    public interface Out {
        void onState(String s);                    // short line for the window ("连接中…", "在听…")
        void onUser(String text);                  // what went out
        void onReply(String text);                 // a finished sentence of the answer
        void onAudio(String b64, String mime, String text);   // a spoken piece, ready to play
        void onTurnEnd(String fullText);
        void onTool(String name);                  // the agent is doing something on the phone
    }

    public static final String DEF_HOST = "192.168.31.144";
    public static final int DEF_PORT = 8008;

    private static final SecureRandom rnd = new SecureRandom();

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Context ctx;
    private final Out out;

    private Socket sock;
    private InputStream in;
    private OutputStream os;
    private Thread rx;
    private volatile boolean on = false;
    private volatile boolean reconnectWanted = false;
    private volatile boolean reconnecting = false;
    private volatile long lastRx = 0;
    private final Object sendLock = new Object();
    private String pending = "";               // text frames are small; this is just the fragment buffer

    public volatile String status = "未连接";

    public NvBrain(Context c, Out o) {
        ctx = c.getApplicationContext();
        out = o;
    }

    // ---------- address ----------
    public static String host(Context c) { return prefs(c).getString("host", DEF_HOST); }
    public static int port(Context c) { return prefs(c).getInt("port", DEF_PORT); }

    public static void setAddr(Context c, String h, int p) {
        prefs(c).edit().putString("host", h).putInt("port", p).apply();
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("pxr_brain", Context.MODE_PRIVATE);
    }

    public boolean isOn() { return on; }

    // ---------- lifecycle ----------
    public void connect() {
        reconnectWanted = true;
        if (on) return;
        on = true;
        final String h = host(ctx), p = String.valueOf(port(ctx));
        set("连接中…");
        Thread t = new Thread(() -> {
            try {
                open(h, Integer.parseInt(p));
            } catch (Throwable e) {
                fail(shortErr(e));
            }
        }, "nv-brain-conn");
        t.setDaemon(true);
        t.start();
    }

    public void close() {
        reconnectWanted = false;
        on = false;
        Thread t = rx;
        rx = null;
        try { if (sock != null) sock.close(); } catch (Throwable ignored) { }
        sock = null; in = null; os = null;
        set("已断开");
    }

    /** one thing the wearer said; false = nothing is connected, the caller should say so */
    public boolean say(String text) {
        if (text == null) return false;
        String s = text.trim();
        if (s.isEmpty()) return false;
        if (!on || os == null) { set("未连接，说不了"); return false; }
        try {
            JSONObject o = new JSONObject();
            o.put("type", "text");
            o.put("content", s);
            sendText(o.toString());
            out.onUser(s);
            return true;
        } catch (Throwable e) {
            set("发送失败：" + shortErr(e));
            return false;
        }
    }

    /** a fresh conversation on the far side; the old one stays in its history */
    public void newSession() {
        try { sendText(new JSONObject().put("type", "new_session").toString()); } catch (Throwable ignored) { }
    }

    /** the phone is busy talking to someone else: cut the answer short */
    public void interrupt() {
        try { sendText(new JSONObject().put("type", "interrupt").toString()); } catch (Throwable ignored) { }
    }

    // ---------- the socket ----------
    private void open(String host, int port) throws Exception {
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(null, new TrustManager[]{new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] c, String a) { }
            @Override public void checkServerTrusted(X509Certificate[] c, String a) { }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }}, rnd);
        Socket raw = sc.getSocketFactory().createSocket();
        raw.connect(new InetSocketAddress(host, port), 6000);
        sock = raw;
        ((SSLSocket) raw).setSoTimeout(9000);
        ((SSLSocket) raw).startHandshake();
        raw.setSoTimeout(0);

        in = new BufferedInputStream(raw.getInputStream());
        os = raw.getOutputStream();

        String key = b64(randomBytes(16));
        String req = "GET /ws HTTP/1.1\r\n"
                + "Host: " + host + ":" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Origin: https://" + host + ":" + port + "\r\n"
                + "\r\n";
        os.write(req.getBytes(StandardCharsets.UTF_8));
        os.flush();

        String head = readHead();
        if (head == null) throw new IllegalStateException("没有回话");
        if (!head.startsWith("HTTP/1.1 101") && !head.contains(" 101 ")) {
            String first = head.split("\r\n", 2)[0];
            throw new IllegalStateException("握手被拒：" + first);
        }

        lastRx = System.currentTimeMillis();
        set("已连接");
        sendText(new JSONObject().put("type", "set_user").put("user_id", "phoenixxr").toString());

        Thread t = new Thread(this::loop, "nv-brain-rx");
        t.setDaemon(true);
        rx = t;
        t.start();

        Thread hb = new Thread(this::heartbeat, "nv-brain-hb");
        hb.setDaemon(true);
        hb.start();
    }

    /** reads the handshake's header lines (never more: the first frame may follow in the same packet) */
    private String readHead() throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c, state = 0;
        while ((c = in.read()) >= 0) {
            b.write(c);
            state = (c == '\r' && (state == 0 || state == 2)) || (c == '\n' && (state == 1 || state == 3)) ? state + 1 : (c == '\r' ? 1 : 0);
            if (state == 4) break;
            if (b.size() > 8192) break;
        }
        return b.size() == 0 ? null : b.toString("UTF-8");
    }

    private void loop() {
        try {
            while (on) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                if (b1 < 0) break;
                boolean fin = (b0 & 0x80) != 0;
                int op = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) len = ((long) rd() << 8) | rd();
                else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | rd(); }
                if (len > 4_000_000) throw new IllegalStateException("帧太大：" + len);
                byte[] mk = new byte[4];
                if (masked) readFully(mk, 4);
                byte[] data = new byte[(int) len];
                readFully(data, data.length);
                if (masked) for (int i = 0; i < data.length; i++) data[i] ^= mk[i & 3];
                lastRx = System.currentTimeMillis();

                if (op == 0x8) break;                                  // close
                if (op == 0x9) { sendFrame(0xA, data); continue; }      // ping → pong
                if (op == 0xA) continue;
                if (op == 0x1 || op == 0x0 || op == 0x2) {
                    if (op == 0x1) pending = "";
                    pending += new String(data, StandardCharsets.UTF_8);
                    if (fin) { String whole = pending; pending = ""; handle(whole); }
                }
            }
            if (on) fail("连接断了");
        } catch (Throwable e) {
            if (on) fail(shortErr(e));
        }
    }

    private int rd() throws Exception {
        int v = in.read();
        if (v < 0) throw new IllegalStateException("连接断了");
        return v;
    }

    private void readFully(byte[] b, int n) throws Exception {
        int got = 0;
        while (got < n) {
            int r = in.read(b, got, n - got);
            if (r < 0) throw new IllegalStateException("连接断了");
            got += r;
        }
    }

    private void heartbeat() {
        while (on && sock != null) {
            try {
                Thread.sleep(3000);
                if (!on) return;
                if (System.currentTimeMillis() - lastRx > 30000) { fail("没有心跳，重连"); return; }
                sendText("{\"type\":\"ping\"}");
            } catch (InterruptedException e) {
                return;
            } catch (Throwable ignored) { }
        }
    }

    // ---------- what the brain sent ----------
    private void handle(String raw) {
        JSONObject m;
        try { m = new JSONObject(raw); } catch (Throwable e) { return; }
        String type = m.optString("type");
        android.util.Log.d("NVDBG", "rx " + type);
        switch (type) {
            case "ready":
                set("已连接");
                out.onState("已连接");
                break;
            case "pong":
                break;
            case "thinking":
                out.onState("在想…");
                break;
            case "listening":
                out.onState("在听…");
                break;
            case "transcript":
                out.onUser(m.optString("text"));
                break;
            case "stream_text":
            case "turn_text_done":
                break;
            case "tool_call_start": {
                String n = m.optString("name");
                if (n.isEmpty()) n = m.optString("tool");
                out.onTool(n);
                break;
            }
            case "audio_chunk": {
                String text = m.optString("text");
                String a = m.optString("audio_b64");
                if (!text.isEmpty()) out.onReply(text);
                if (!a.isEmpty()) out.onAudio(a, m.optString("audio_mime"), text);
                break;
            }
            case "audio_end":
                out.onTurnEnd(m.optString("full_text"));
                break;
            case "system_msg":
                out.onState(m.optString("text"));
                break;
            case "error":
                out.onState("出错：" + m.optString("message"));
                break;
            default:
                break;
        }
    }

    // ---------- frames out ----------
    private void sendText(String s) {
        if (os == null) return;
        try { sendFrame(0x1, s.getBytes(StandardCharsets.UTF_8)); } catch (Throwable ignored) { }
    }

    private void sendFrame(int op, byte[] payload) {
        try {
            synchronized (sendLock) {
                if (os == null) return;
                os.write(0x80 | op);
                int n = payload.length;
                if (n < 126) os.write(0x80 | n);
                else if (n < 65536) { os.write(0x80 | 126); os.write(n >> 8); os.write(n & 0xFF); }
                else { os.write(0x80 | 127); for (int i = 7; i >= 0; i--) os.write((int) ((long) n >> (8 * i)) & 0xFF); }
                byte[] mk = randomBytes(4);
                os.write(mk);
                byte[] m = new byte[n];
                for (int i = 0; i < n; i++) m[i] = (byte) (payload[i] ^ mk[i & 3]);
                os.write(m);
                os.flush();
            }
        } catch (Throwable ignored) { }
    }

    // ---------- small stuff ----------
    private void fail(String why) {
        if (!on) return;
        on = false;
        try { if (sock != null) sock.close(); } catch (Throwable ignored) { }
        sock = null; in = null; os = null;
        set("断开：" + why);
        scheduleReconnect();
    }

    /** 服务端重启、WiFi 抖动都会断线；断了就自己接回来，别让用户去关窗口再开 */
    private void scheduleReconnect() {
        if (!reconnectWanted || reconnecting) return;
        reconnecting = true;
        Thread t = new Thread(() -> {
            long wait = 2000;
            try {
                while (reconnectWanted) {
                    try { Thread.sleep(wait); } catch (InterruptedException e) { return; }
                    if (!reconnectWanted) return;
                    set("重连中…");
                    on = true;
                    try {
                        open(host(ctx), port(ctx));
                        return;
                    } catch (Throwable e) {
                        on = false;
                        sock = null; in = null; os = null;
                        set("未连上，稍后重试");
                        wait = Math.min(30000, wait * 2);
                    }
                }
            } finally {
                reconnecting = false;
            }
        }, "nv-brain-retry");
        t.setDaemon(true);
        t.start();
    }

    private void set(final String s) {
        android.util.Log.d("NVDBG", "brain: " + s);
        status = s;
        ui.post(() -> { try { out.onState(s); } catch (Throwable ignored) { } });
    }

    private static String shortErr(Throwable e) {
        String s = e.getMessage();
        if (s == null || s.isEmpty()) s = e.getClass().getSimpleName();
        return s.length() > 60 ? s.substring(0, 60) : s;
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        rnd.nextBytes(b);
        return b;
    }

    private static String b64(byte[] b) { return Base64.getEncoder().encodeToString(b); }
}
