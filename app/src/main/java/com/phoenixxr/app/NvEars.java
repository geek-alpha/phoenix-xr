package com.phoenixxr.app;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * 自己录一句话，交给电脑端 /api/asr 转写。
 *
 * 为什么不用 android.speech.SpeechRecognizer：这台 vivo 上
 * pm query-services -a android.speech.RecognitionService 只回一个
 * com.vivo.ai.copilot/CopilotRecognitionService（isDefault=false，专供语音唤醒），
 * 第三方 app startListening 之后一个回调都不来，每次都被 11 秒超时收场。
 * 于是手机只负责存 PCM，识别交给电脑——那边 speech_to_text 已经在跑了。
 */
public final class NvEars {
    public interface Out {
        void onHeard(String text);      // 转写出来的那句话
        void onFail(String why);        // 给用户看的一句话
        void onLevel(float rms);        // 0~1，画音量环用
    }

    private static final int RATE = 16000;
    private static final int MAX_MS = 25000;        // 录满 25 秒自动收工，别无限开着麦克风

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Out out;
    public volatile String host = NvBrain.DEF_HOST;
    public volatile int port = NvBrain.DEF_PORT;

    private AudioRecord rec;
    private volatile boolean on = false;
    private final ByteArrayOutputStream pcm = new ByteArrayOutputStream(1 << 17);
    private long startedAt;

    public NvEars(Out o) { out = o; }

    public boolean isOn() { return on; }
    public float level;

    public boolean start() {
        if (on) return true;
        synchronized (pcm) { pcm.reset(); }
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min < RATE) min = RATE * 2;             // 有些机器回 0/-2，给个确定能用的大小
        try {
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, min * 2);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                close();
                out.onFail("麦克风打不开");
                return false;
            }
            on = true;
            startedAt = System.currentTimeMillis();
            rec.startRecording();
            Thread t = new Thread(this::pump, "nv-ears");
            t.setDaemon(true);
            t.start();
            return true;
        } catch (Throwable e) {
            on = false;
            close();
            out.onFail("麦克风打不开：" + e.getClass().getSimpleName());
            return false;
        }
    }

    private void pump() {
        byte[] buf = new byte[RATE / 2];             // 一次 1/4 秒
        long lastVoice = 0;
        boolean voiced = false;
        while (on) {
            int n;
            try {
                n = rec.read(buf, 0, buf.length);
            } catch (Throwable e) {
                break;
            }
            if (n <= 0) {
                if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE) break;
                continue;
            }
            synchronized (pcm) { pcm.write(buf, 0, n); }
            double sum = 0;
            for (int i = 0; i + 1 < n; i += 2) {
                short v = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
                sum += (double) v * v;
            }
            double rms = Math.sqrt(sum / Math.max(1, n / 2));
            level = (float) Math.min(1.0, rms / 8000.0);
            final float f = level;
            ui.post(() -> out.onLevel(f));
            long now = System.currentTimeMillis();
            if (rms > 700) { lastVoice = now; voiced = true; }
            // 听到过人声之后再静 1.2 秒 = 说完了；一直没人说话就等 8 秒收工
            if (voiced ? now - lastVoice > 1200 : now - startedAt > 8000) { stop(); return; }
            if (now - startedAt > MAX_MS) { stop(); return; }
        }
    }

    /** 停录并把收到的声音送去转写；返回录到的秒数 */
    public float stop() {
        on = false;
        try {
            if (rec != null && rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) rec.stop();
        } catch (Throwable ignored) { }
        close();
        level = 0;
        byte[] body;
        synchronized (pcm) { body = pcm.toByteArray(); pcm.reset(); }
        float secs = body.length / (float) (RATE * 2);
        if (body.length < RATE / 2) {                // 不到半秒，多半是误触
            out.onFail("刚才没录到声音");
            return secs;
        }
        final byte[] wav = wav(body);
        Thread t = new Thread(() -> upload(wav), "nv-ears-up");
        t.setDaemon(true);
        t.start();
        return secs;
    }

    private void close() {
        if (rec != null) {
            try { rec.release(); } catch (Throwable ignored) { }
            rec = null;
        }
    }

    private static byte[] wav(byte[] pcm) {
        int n = pcm.length;
        ByteBuffer b = ByteBuffer.allocate(44 + n).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        b.putInt(36 + n);
        b.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        b.putInt(16);
        b.putShort((short) 1);                       // PCM
        b.putShort((short) 1);                       // 单声道
        b.putInt(RATE);
        b.putInt(RATE * 2);
        b.putShort((short) 2);
        b.putShort((short) 16);
        b.put("data".getBytes(StandardCharsets.US_ASCII));
        b.putInt(n);
        b.put(pcm);
        return b.array();
    }

    private void upload(byte[] wav) {
        Socket raw = null;
        try {
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, new TrustManager[]{new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] c, String a) { }
                @Override public void checkServerTrusted(X509Certificate[] c, String a) { }
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }}, new SecureRandom());
            raw = sc.getSocketFactory().createSocket();
            raw.connect(new InetSocketAddress(host, port), 6000);
            ((SSLSocket) raw).setSoTimeout(60000);
            ((SSLSocket) raw).startHandshake();

            String head = "POST /api/asr HTTP/1.0\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
                    + "Content-Type: audio/wav\r\n"
                    + "Content-Length: " + wav.length + "\r\n"
                    + "\r\n";
            OutputStream os = raw.getOutputStream();
            os.write(head.getBytes(StandardCharsets.UTF_8));
            os.write(wav);
            os.flush();

            String resp = readAll(raw.getInputStream());
            int a = resp.indexOf('{'), z = resp.lastIndexOf('}');
            if (a < 0 || z <= a) { fail("电脑没有回话"); return; }
            JSONObject j = new JSONObject(resp.substring(a, z + 1));
            String text = j.optString("text", "").trim();
            if (text.isEmpty()) {
                String err = j.optString("error", "").trim();
                fail(err.isEmpty() ? "没听清，再说一次" : "识别失败：" + err);
                return;
            }
            ui.post(() -> out.onHeard(text));
        } catch (Throwable e) {
            fail("发不出去：" + e.getClass().getSimpleName());
        } finally {
            try { if (raw != null) raw.close(); } catch (Throwable ignored) { }
        }
    }

    private void fail(String why) { ui.post(() -> out.onFail(why)); }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
        byte[] b = new byte[4096];
        int n;
        while ((n = in.read(b)) > 0) bos.write(b, 0, n);
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }
}
