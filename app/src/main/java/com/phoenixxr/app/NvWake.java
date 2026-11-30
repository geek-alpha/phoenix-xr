package com.phoenixxr.app;

import android.content.Context;
import android.content.res.AssetManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotter;
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotterResult;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineNeMoCtcModelConfig;
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;
import com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 本机唤醒词：sherpa-onnx 的 KWS 模型在手机上直接听「你好大白」，一个字节都不出设备。
 *
 * 为什么不用 NvVoice 那套在线识别：那要先连电脑、走 ASR，常驻监听会把整天的环境音
 * 全传出去，也扛不住断网。KWS 是 3M 的小 transducer，只认几个固定词，常驻跑不吃电。
 *
 * 和 NvEars 抢同一个麦克风：Android 一次只给一个 AudioRecord，
 * 所以录音前 suspend()，录完 resume()。
 */
public final class NvWake {
    public interface Out {
        void onWake(String keyword);     // 听到了唤醒词
        void onFail(String why);         // 给用户看的一句话
    }

    private static final int RATE = 16000;
    private static final int FRAME = RATE / 10;          // 100ms 一帧，KWS 就是这么喂的

    /** 拼音音素串 + @显示名，和 assets/kws/tokens.txt 里的音素一一对应 */
    private static final String[] KEYWORDS = {
            "n ǐ h ǎo d à b ái @你好大白",
    };

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Context ctx;
    private final Out out;

    private KeywordSpotter kws;
    private AudioRecord rec;
    private volatile boolean on = false;
    private volatile boolean suspended = false;
    private Thread pump;

    public NvWake(Context c, Out o) {
        ctx = c.getApplicationContext();
        out = o;
    }

    public boolean isOn() { return on; }

    /** 建模型（几百毫秒）在后台做，别卡住界面线程 */
    public void start() {
        if (on) return;
        on = true;
        Thread t = new Thread(this::boot, "nv-wake");
        t.setDaemon(true);
        t.start();
    }

    private void boot() {
        try {
            if (kws == null) {
                File dir = ensureModels();
                OnlineModelConfig mc = new OnlineModelConfig(
                        new OnlineTransducerModelConfig(
                                new File(dir, "encoder.onnx").getAbsolutePath(),
                                new File(dir, "decoder.onnx").getAbsolutePath(),
                                new File(dir, "joiner.onnx").getAbsolutePath()),
                        new OnlineParaformerModelConfig(),
                        new OnlineZipformer2CtcModelConfig(),
                        new OnlineNeMoCtcModelConfig(),
                        new File(dir, "tokens.txt").getAbsolutePath(), 1, false, "cpu", "", "", "");
                KeywordSpotterConfig cfg = new KeywordSpotterConfig(
                        new FeatureConfig(RATE, 80), mc, 4, new File(dir, "keywords.txt").getAbsolutePath(), 1.5f, 0.25f, 2);
                android.util.Log.e("NVDBG", "cfg tokens=[" + mc.getTokens() + "] type=[" + mc.getModelType()
                        + "] nthread=" + mc.getNumThreads() + " sr=" + cfg.getFeatConfig().getSampleRate());
                kws = new KeywordSpotter((AssetManager) null, cfg);
                android.util.Log.e("NVDBG", "kws ready, keywords=" + KEYWORDS.length);
            }
            if (!openMic()) return;
            pump = new Thread(this::loop, "nv-wake-mic");
            pump.setDaemon(true);
            pump.start();
        } catch (Throwable e) {
            on = false;
            closeMic();
            android.util.Log.e("NVDBG", "kws init failed", e);
            ui.post(() -> out.onFail("唤醒词起不来：" + e.getClass().getSimpleName()));
        }
    }

    /**
     * assets 里的模型先落到应用目录：文件模式在电脑上验过，asset 模式在这个 JNI 版本上卡死。
     * <p>
     * 拷贝必须原子、必须校验长度：ORT 读到半截模型抛的是 C++ 异常，Java 拦不住，进程直接 abort。
     * 而进程被杀时正好在拷贝中，就会留下半截文件——所以要写 .tmp 再改名，并且长度对不上就重拷。
     */
    private File ensureModels() throws Exception {
        File dir = new File(ctx.getFilesDir(), "kws");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("建不了 " + dir);
        String[] names = {"encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt", "keywords.txt"};
        for (String n : names) {
            File f = new File(dir, n);
            InputStream probe = ctx.getAssets().open("kws/" + n);
            long want;
            try {
                want = probe.available();          // 解压后的完整长度，压缩/不压缩都对
            } finally {
                try { probe.close(); } catch (Throwable ignored) { }
            }
            if (f.length() == want) continue;
            File tmp = new File(dir, n + ".tmp");
            if (tmp.exists() && !tmp.delete()) throw new IOException("删不掉 " + tmp);
            InputStream in = ctx.getAssets().open("kws/" + n);
            OutputStream os = new FileOutputStream(tmp);
            try {
                byte[] b = new byte[1 << 16];
                int r;
                while ((r = in.read(b)) > 0) os.write(b, 0, r);
            } finally {
                try { in.close(); } catch (Throwable ignored) { }
                try { os.close(); } catch (Throwable ignored) { }
            }
            if (tmp.length() != want) throw new IOException(n + " 拷贝不完整 " + tmp.length() + "/" + want);
            if (!tmp.renameTo(f) && !(f.delete() && tmp.renameTo(f)))
                throw new IOException("改名失败 " + tmp);
        }
        return dir;
    }

    private boolean openMic() {
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min < RATE) min = RATE * 2;
        try {
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, min * 2);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                closeMic();
                on = false;
                ui.post(() -> out.onFail("麦克风打不开"));
                return false;
            }
            rec.startRecording();
            return true;
        } catch (Throwable e) {
            closeMic();
            on = false;
            ui.post(() -> out.onFail("麦克风打不开：" + e.getClass().getSimpleName()));
            return false;
        }
    }

    private void loop() {
        float[] buf = new float[FRAME];
        short[] raw = new short[FRAME];
        OnlineStream stream = null;
        try {
            stream = kws.createStream(String.join("\n", KEYWORDS));
        } catch (Throwable e) {
            android.util.Log.e("NVDBG", "createStream failed", e);
            return;
        }
        while (on) {
            if (suspended) {
                try { Thread.sleep(100); } catch (InterruptedException e) { break; }
                continue;
            }
            AudioRecord r = rec;
            if (r == null) break;
            int n;
            try {
                n = r.read(raw, 0, FRAME);
            } catch (Throwable e) {
                break;
            }
            if (n <= 0) continue;
            for (int i = 0; i < n; i++) buf[i] = raw[i] / 32768.0f;
            try {
                stream.acceptWaveform(buf, RATE);
                while (kws.isReady(stream)) kws.decode(stream);
                KeywordSpotterResult res = kws.getResult(stream);
                String hit = res == null ? "" : res.getKeyword();
                if (hit != null && !hit.isEmpty()) {
                    android.util.Log.e("NVDBG", "wake: " + hit);
                    kws.reset(stream);
                    final String k = hit;
                    ui.post(() -> out.onWake(k));
                }
            } catch (Throwable e) {
                android.util.Log.e("NVDBG", "kws decode failed", e);
                break;
            }
        }
        try { stream.release(); } catch (Throwable ignored) { }
    }

    /** 录音/说话要用麦克风时让路，但不释放模型 */
    public void suspend() {
        suspended = true;
        android.util.Log.d("NVDBG", "wake suspend");
    }

    public void resume() {
        suspended = false;
        android.util.Log.d("NVDBG", "wake resume");
    }

    public void stop() {
        on = false;
        suspended = false;
        if (pump != null) {
            try { pump.join(1000); } catch (InterruptedException ignored) { }
            pump = null;
        }
        closeMic();
        ui.post(() -> { });
    }

    public void release() {
        stop();
        if (kws != null) {
            try { kws.release(); } catch (Throwable ignored) { }
            kws = null;
        }
    }

    private void closeMic() {
        if (rec != null) {
            try {
                if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) rec.stop();
            } catch (Throwable ignored) { }
            try { rec.release(); } catch (Throwable ignored) { }
            rec = null;
        }
    }

    /** 界面上显示用的：当前在听哪些词 */
    public List<String> words() {
        List<String> l = new ArrayList<>();
        for (String s : KEYWORDS) {
            int at = s.lastIndexOf('@');
            l.add(at >= 0 ? s.substring(at + 1) : s);
        }
        return l;
    }
}
