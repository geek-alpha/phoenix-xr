package com.phoenixxr.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Plays the spoken pieces the brain sends back, one after another, in the order they arrived.
 * Each piece is a base64 blob (mp3/wav — whatever the server's TTS produced), so it goes through a file
 * and the platform player; nothing of the voice has to be reimplemented here.
 */
public final class NvSpeak {
    public interface Out { void onSpeaking(boolean on); }

    private final Context ctx;
    private final Out out;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<byte[]> q = new ArrayList<>();
    private MediaPlayer mp;
    private boolean playing = false;
    private int turn = 0;                 // a new turn throws away whatever was still queued from the old one
    private File tmp;

    public NvSpeak(Context c, Out o) {
        ctx = c.getApplicationContext();
        out = o;
        tmp = new File(ctx.getCacheDir(), "nv_tts.bin");
    }

    public boolean isPlaying() { return playing; }

    public void push(String b64, String mime) {
        if (b64 == null || b64.isEmpty()) return;
        byte[] data;
        try { data = Base64.decode(b64, Base64.DEFAULT); } catch (Throwable e) { return; }
        if (data == null || data.length < 64) return;
        synchronized (q) { q.add(data); }
        ui.post(this::next);
    }

    /** the answer is over: let the queue run dry, then stop */
    public void endTurn() { /* nothing to do: the queue empties itself */ }

    /** stop right now and drop what is left */
    public void stop() {
        turn++;
        synchronized (q) { q.clear(); }
        ui.post(() -> {
            if (mp != null) { try { mp.stop(); } catch (Throwable ignored) { } try { mp.release(); } catch (Throwable ignored) { } mp = null; }
            if (playing) { playing = false; if (out != null) out.onSpeaking(false); }
        });
    }

    public void release() {
        stop();
        try { if (tmp != null && tmp.exists()) tmp.delete(); } catch (Throwable ignored) { }
    }

    private void next() {
        if (playing) return;
        final byte[] data;
        synchronized (q) {
            if (q.isEmpty()) return;
            data = q.remove(0);
        }
        final int my = turn;
        File f = new File(ctx.getCacheDir(), "nv_tts_" + (my % 4) + ".bin");
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(data); } catch (Throwable e) { ui.post(this::next); return; }

        try {
            MediaPlayer pl = new MediaPlayer();
            pl.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            pl.setDataSource(f.getAbsolutePath());
            pl.setOnCompletionListener(m -> {
                try { m.release(); } catch (Throwable ignored) { }
                if (mp == m) mp = null;
                playing = false;
                if (my != turn) return;
                if (out != null) out.onSpeaking(false);
                next();
            });
            pl.setOnErrorListener((m, what, extra) -> {
                try { m.release(); } catch (Throwable ignored) { }
                if (mp == m) mp = null;
                playing = false;
                if (my == turn) next();
                return true;
            });
            pl.prepare();
            pl.start();
            mp = pl;
            if (!playing) { playing = true; if (out != null) out.onSpeaking(true); }
        } catch (Throwable e) {
            ui.postDelayed(this::next, 60);
        }
    }
}
