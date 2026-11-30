package com.phoenixxr.app;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The app's own camera (Camera2). One stream goes straight to the screen texture, a second small one is turned into a
 * little picture for the hand model. Nothing is read back from the graphics chip and no JPEG is made.
 */
public class NvCam {
    public interface Listener {
        void onImageSize(int w, int h, boolean rot180);
        void onError(String msg);
    }

    private final Activity act;
    private final NvHands hands;
    /** how sure the hand model is about each hand in the last answer (0..1) */
    public float[] handConf() { return hands.conf; }
    private final Listener lis;

    private HandlerThread ht;
    private Handler h;
    private CameraDevice dev;
    private CameraCaptureSession sess;
    private ImageReader reader;
    private Surface previewSurface;
    private ExecutorService detEx;
    private final AtomicBoolean detBusy = new AtomicBoolean(false);
    private volatile boolean running = false;
    private boolean handsOpened = false, handsFailed = false;

    public volatile float[] result = new float[]{0};

    /** what is in the room right now (MediaPipe ObjectDetector). The renderer draws it over the camera picture. */
    public final NvObjects objects = new NvObjects();
    public volatile boolean objOn = false;
    public volatile String objErr = "";
    private boolean objOpened = false;
    private long lastObj = 0;
    public volatile boolean flowOn = true;         // follow the hand between the model's answers by looking at how the picture moved (NvFlow)
    public volatile boolean flowOk = false;
    public volatile boolean tipsOn = true;         // follow thumb / index / middle fingertips on their own (a pinch closing is seen at the camera rate)
    public volatile float[] tipNow = new float[NvFlow.NT * 3], resTip = new float[NvFlow.NT * 3];       // per fingertip: moves added up now / at the time of the model's picture, and whether they can be trusted
    public static final int[] TIPS = {4, 8, 12};
    private final float[] tmp2 = new float[2];
    // four followers (hand 0 / 1 x palm / fingers): their moves added up now / at the time of the picture behind `result` (x, y per follower), and which ones can be trusted (bit k = follower k)
    public volatile float[] flowNow = new float[NvFlow.NTRK * 2], resFl = new float[NvFlow.NTRK * 2];
    public volatile int flowMask = 0;
    private final float[] kfA = new float[21], hsx = new float[21], hsy = new float[21], shO = new float[2];
    public volatile long flowT = 0;
    private final NvFlow flow = new NvFlow();
    private final byte[] gray = new byte[NvFlow.GW * NvFlow.GH];
    private final float[] cat = new float[2];
    /** the colour of THIS person's skin in the light of the moment, learnt from points on the palm of the hand the model found:
     *  {Cb mean, Cr mean, Cb spread, Cr spread, time (ms) it was learnt}. The renderer uses it to tell skin from background (an adaptive skin model, not a fixed colour range). */
    public volatile float[] skin = new float[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    private static final int[][] SKIN_PTS = {{0, 0}, {1, 1}, {2, 2}, {5, 5}, {9, 9}, {13, 13}, {17, 17}, {0, 9}, {0, 5}, {0, 17}, {5, 9}, {9, 13}, {13, 17}, {2, 5}, {1, 5}, {5, 6}, {9, 10}, {13, 14}, {0, 2}};
    private void updateSkin(Bitmap bmp, float[] res) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        float[] cbs = new float[SKIN_PTS.length], crs = new float[SKIN_PTS.length], yys = new float[SKIN_PTS.length];
        int n = 0;
        for (int[] pp : SKIN_PTS) {
            float x = (res[1 + pp[0] * 3] + res[1 + pp[1] * 3]) * 0.5f * w, y = (res[1 + pp[0] * 3 + 1] + res[1 + pp[1] * 3 + 1]) * 0.5f * h;
            int xi = (int) x, yi = (int) y;
            if (xi < 2 || yi < 2 || xi >= w - 2 || yi >= h - 2) continue;
            float r = 0, g = 0, b = 0;
            for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) { int p = bmp.getPixel(xi + dx, yi + dy); r += (p >> 16) & 255; g += (p >> 8) & 255; b += p & 255; }
            r /= 9 * 255f; g /= 9 * 255f; b /= 9 * 255f;
            if (0.299f * r + 0.587f * g + 0.114f * b < 0.10f) continue;                 // too dark to tell
            yys[n] = 0.299f * r + 0.587f * g + 0.114f * b; cbs[n] = -0.169f * r - 0.331f * g + 0.5f * b + 0.5f; crs[n] = 0.5f * r - 0.419f * g - 0.081f * b + 0.5f; n++;
        }
        if (n < 5) return;
        float[] a = java.util.Arrays.copyOf(cbs, n), bb = java.util.Arrays.copyOf(crs, n);
        java.util.Arrays.sort(a); java.util.Arrays.sort(bb);
        float mcb = a[n / 2], mcr = bb[n / 2];
        float sc = 0, sr = 0; int k = 0;
        for (int i = 0; i < n; i++) if (Math.abs(cbs[i] - mcb) < 0.07f && Math.abs(crs[i] - mcr) < 0.07f) { sc += cbs[i]; sr += crs[i]; k++; }   // points on a ring, a nail or a background seen between the fingers are thrown away
        if (k < 4) return;
        float ec = sc / k, er = sr / k, vc = 0, vr = 0, ey = 0;
        for (int i = 0; i < n; i++) ey += yys[i];
        ey /= n;
        for (int i = 0; i < n; i++) if (Math.abs(cbs[i] - mcb) < 0.07f && Math.abs(crs[i] - mcr) < 0.07f) { vc += (cbs[i] - ec) * (cbs[i] - ec); vr += (crs[i] - er) * (crs[i] - er); }
        float dc = Math.max(0.022f, (float) Math.sqrt(vc / k)) + 0.012f, dr = Math.max(0.022f, (float) Math.sqrt(vr / k)) + 0.012f;      // some room for the shade over the hand
        // the BACKGROUND round the hand (what lies just beyond the fingertips and to the sides), learnt the same way: a pixel is skin only if it is closer to the hand's colour than to the background's.
        // (a wooden floor or table has nearly the colour of skin, but not the same as THIS hand and THIS floor)
        float bcb = 0, bcr = 0, bdc = 0, bdr = 0, bgOn = 0;
        {
            float sz = (float) Math.hypot((res[1 + 9 * 3] - res[1]) * w, (res[1 + 9 * 3 + 1] - res[2]) * h);
            float[] bx = new float[9], by = new float[9];
            int nb = 0;
            int[][] tips = {{4, 3}, {8, 7}, {12, 11}, {16, 15}, {20, 19}};
            for (int[] t : tips) {
                float dx = (res[1 + t[0] * 3] - res[1 + t[1] * 3]) * w, dy = (res[1 + t[0] * 3 + 1] - res[1 + t[1] * 3 + 1]) * h, l = (float) Math.hypot(dx, dy);
                if (l < 1e-3f) continue;
                bx[nb] = res[1 + t[0] * 3] * w + dx / l * sz * 0.45f; by[nb] = res[1 + t[0] * 3 + 1] * h + dy / l * sz * 0.45f; nb++;
            }
            {   // the side of the little finger and the side of the thumb, away from the palm's middle
                float mx = (res[1 + 0 * 3] + res[1 + 9 * 3]) * 0.5f * w, my = (res[1 + 0 * 3 + 1] + res[1 + 9 * 3 + 1]) * 0.5f * h;
                int[] sd = {17, 2};
                for (int q : sd) {
                    float dx = res[1 + q * 3] * w - mx, dy = res[1 + q * 3 + 1] * h - my, l = (float) Math.hypot(dx, dy);
                    if (l < 1e-3f) continue;
                    bx[nb] = mx + dx / l * sz * 1.05f; by[nb] = my + dy / l * sz * 1.05f; nb++;
                }
            }
            float[] bc = new float[nb], br2 = new float[nb]; int m = 0;
            for (int i = 0; i < nb; i++) {
                int xi = (int) bx[i], yi = (int) by[i];
                if (xi < 2 || yi < 2 || xi >= w - 2 || yi >= h - 2) continue;
                float r = 0, g = 0, b = 0;
                for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) { int p = bmp.getPixel(xi + dx, yi + dy); r += (p >> 16) & 255; g += (p >> 8) & 255; b += p & 255; }
                r /= 9 * 255f; g /= 9 * 255f; b /= 9 * 255f;
                float cb2 = -0.169f * r - 0.331f * g + 0.5f * b + 0.5f, cr2 = 0.5f * r - 0.419f * g - 0.081f * b + 0.5f;
                if (Math.abs(cb2 - ec) < dc * 1.2f && Math.abs(cr2 - er) < dr * 1.2f) continue;          // that is the hand itself (a bent finger): not background
                bc[m] = cb2; br2[m] = cr2; m++;
            }
            if (m >= 3) {
                float[] a2 = java.util.Arrays.copyOf(bc, m), b2 = java.util.Arrays.copyOf(br2, m);
                java.util.Arrays.sort(a2); java.util.Arrays.sort(b2);
                float mc = a2[m / 2], mr = b2[m / 2], s1 = 0, s2 = 0; int kk = 0;
                for (int i = 0; i < m; i++) if (Math.abs(bc[i] - mc) < 0.07f && Math.abs(br2[i] - mr) < 0.07f) { s1 += bc[i]; s2 += br2[i]; kk++; }
                if (kk >= 2) {
                    bcb = s1 / kk; bcr = s2 / kk; float v1 = 0, v2 = 0;
                    for (int i = 0; i < m; i++) if (Math.abs(bc[i] - mc) < 0.07f && Math.abs(br2[i] - mr) < 0.07f) { v1 += (bc[i] - bcb) * (bc[i] - bcb); v2 += (br2[i] - bcr) * (br2[i] - bcr); }
                    bdc = Math.max(0.022f, (float) Math.sqrt(v1 / kk)) + 0.012f; bdr = Math.max(0.022f, (float) Math.sqrt(v2 / kk)) + 0.012f;
                    bgOn = Math.hypot((bcb - ec) / dc, (bcr - er) / dr) > 0.9 ? 1f : 0f;                // the two colours must really differ, else it is skin only
                    float[] ov = skin;
                    if (bgOn > 0.5f && ov.length > 10 && ov[6] > 0.5f) { float t = 0.4f; bcb = ov[7] + (bcb - ov[7]) * t; bcr = ov[8] + (bcr - ov[8]) * t; bdc = ov[9] + (bdc - ov[9]) * t; bdr = ov[10] + (bdr - ov[10]) * t; }
                }
            }
        }
        float[] pv = skin; if (pv[2] > 0) ey = pv[5] + (ey - pv[5]) * 0.3f; long now = System.currentTimeMillis();
        if (pv[2] > 0 && Math.abs(pv[0] - ec) < 0.12f) { float t = 0.3f; ec = pv[0] + (ec - pv[0]) * t; er = pv[1] + (er - pv[1]) * t; dc = pv[2] + (dc - pv[2]) * t; dr = pv[3] + (dr - pv[3]) * t; }
        skin = new float[]{ec, er, dc, dr, 1f, ey, bgOn, bcb, bcr, bdc, bdr};
        skinT = now;
    }
    public volatile long skinT = 0;
    /** the colour table of the hand against the room: 32 x 32 over (Cb, Cr), a byte per colour = how likely that colour is the hand (0..255). It is learnt from the REAL pixels
     *  of the picture: those inside the bones of the hand are "hand", those far from the hand are "room" (histograms of both, then hand / (hand + room): the Bayes skin
     *  classifier of Jones and Rehg, trained again at every look, with the hand points of the model as the teacher). */
    public volatile byte[] lut = null;
    public volatile long lutT = 0;
    private final float[] hsH = new float[1024], hbH = new float[1024];
    private static final int[][] BONE = {{0, 1}, {1, 2}, {2, 3}, {3, 4}, {0, 5}, {5, 6}, {6, 7}, {7, 8}, {9, 10}, {10, 11}, {11, 12}, {13, 14}, {14, 15}, {15, 16}, {0, 17}, {17, 18}, {18, 19}, {19, 20}, {5, 9}, {9, 13}, {13, 17}};
    private boolean lutHas = false;
    private void updateLut(Bitmap bmp, float[] res) {
        int w = bmp.getWidth(), h = bmp.getHeight(), nh = Math.min(2, (int) res[0]);
        if (nh < 1 || res.length < 1 + nh * 63) return;
        float[][] px = new float[nh][42];
        float[] sz = new float[nh];
        for (int i = 0; i < nh; i++) {
            for (int k = 0; k < 21; k++) { px[i][k * 2] = res[1 + i * 63 + k * 3] * w; px[i][k * 2 + 1] = res[1 + i * 63 + k * 3 + 1] * h; }
            sz[i] = Math.max(8f, (float) Math.hypot(px[i][18] - px[i][0], px[i][19] - px[i][1]));
        }
        float[] nsH = new float[1024], nsB = new float[1024];
        int cH = 0, cB = 0;
        int[] row = new int[w];
        for (int y = 1; y < h - 1; y += 2) {
            bmp.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 1; x < w - 1; x += 2) {
                // nearest distance to a bone of each hand, in units of that hand's size
                float best = 1e9f;
                for (int i = 0; i < nh; i++) {
                    float[] P = px[i];
                    for (int[] b : BONE) {
                        float ax = P[b[0] * 2], ay = P[b[0] * 2 + 1], bx = P[b[1] * 2] - ax, by = P[b[1] * 2 + 1] - ay;
                        float l2 = bx * bx + by * by, t = l2 < 1e-3f ? 0f : ((x - ax) * bx + (y - ay) * by) / l2;
                        t = t < 0f ? 0f : (t > 1f ? 1f : t);
                        float dx = x - (ax + bx * t), dy = y - (ay + by * t);
                        float d = (float) Math.sqrt(dx * dx + dy * dy) / sz[i];
                        if (d < best) best = d;
                    }
                    // palm: the middle of the palm is a bone of its own, fat
                    float mx = (P[0] + P[18]) * 0.5f, my = (P[1] + P[19]) * 0.5f;
                    float dp = (float) Math.hypot(x - mx, y - my) / sz[i] - 0.15f;
                    if (dp < best) best = dp;
                }
                int p = row[x];
                float r = ((p >> 16) & 255) / 255f, g = ((p >> 8) & 255) / 255f, b2 = (p & 255) / 255f;
                float yy = 0.299f * r + 0.587f * g + 0.114f * b2;
                if (yy < 0.06f) continue;
                int ib = (int) ((-0.169f * r - 0.331f * g + 0.5f * b2 + 0.5f) * 32f), ir = (int) ((0.5f * r - 0.419f * g - 0.081f * b2 + 0.5f) * 32f);
                ib = ib < 0 ? 0 : (ib > 31 ? 31 : ib); ir = ir < 0 ? 0 : (ir > 31 ? 31 : ir);
                if (best < 0.055f) { nsH[ib * 32 + ir]++; cH++; }                  // inside the bones: surely hand (fingers are about 0.08-0.1 wide in these units, so this is their middle)
                else if (best > 0.42f) { nsB[ib * 32 + ir]++; cB++; }               // far from the hand: the room
            }
        }
        if (cH < 40 || cB < 200) return;
        float a = lutHas ? 0.5f : 0f;                                              // mix with what was learnt before (steady, but follows the light)
        for (int i = 0; i < 1024; i++) { hsH[i] = hsH[i] * a + nsH[i] / cH; hbH[i] = hbH[i] * a + nsB[i] / cB; }
        lutHas = true;
        float[] pr = new float[1024];
        for (int i = 0; i < 1024; i++) { float s = hsH[i], r = hbH[i]; pr[i] = s < 2e-4f ? 0f : s / (s + r * 1.0f + 1e-5f); }
        byte[] out = new byte[1024];
        for (int ib = 0; ib < 32; ib++) for (int ir = 0; ir < 32; ir++) {                 // a light blur, so a colour that was never seen exactly is judged by its neighbours
            float sum = 0, wt = 0;
            for (int db = -1; db <= 1; db++) for (int dr = -1; dr <= 1; dr++) {
                int jb = ib + db, jr = ir + dr; if (jb < 0 || jr < 0 || jb > 31 || jr > 31) continue;
                float k = (db == 0 && dr == 0) ? 2f : 1f; sum += pr[jb * 32 + jr] * k; wt += k;
            }
            out[ib * 32 + ir] = (byte) Math.round(255f * sum / wt);
        }
        lut = out; lutT = System.currentTimeMillis();
    }

    // ---- the hand cut out of the real pixels (see NvSeg) ----
    /** what the cutting made for one hand: a small probability picture of a square area (x0, y0, side in pixels of a W x H picture), and the 21 points it was made from */
    public static final class SegOut { public byte[] p, cl, la;   // p = the cut (log-odds), cl = the colour table, la = cut + widened cut, two bytes per pixel, as the renderer takes it
         public float x0, y0, side; public int W, H; public float[] lm; public long t, born; public boolean arm;
         public float tipDx, tipDy; public boolean tipOk; }      // tipD = where the index fingertip really is in the cut, minus where the hand model puts it (in picture widths / heights)
    public volatile SegOut[] segs = new SegOut[2];
    public volatile boolean segArm = false;                       // the forearm counts as hand too (set by the renderer)
    public volatile boolean segOn = true;
    public final NvHandRig rig = new NvHandRig();                 // the steady hand skeleton (learns the bone lengths of the user's hand, then keeps them)
    public volatile boolean rigOn = true;
    public volatile boolean noCut = false;                        // the hand is drawn as a 3D model: nothing needs the cut-out from the camera's pixels (the heaviest part of the hand work)
    public volatile String segErr = "";
    public volatile int segCount = 0;
    public volatile float segMs = 0f;
    public volatile int segSkips = 0;                             // how many looks did not need a new cut because the hand had not moved
    private final java.util.concurrent.atomic.AtomicBoolean segBusy = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile ExecutorService segEx = null;
    private volatile java.util.concurrent.atomic.AtomicReference<float[]> segHoldCur = null;      // the steady index-fingertip points of the picture being cut (filled by the detect thread once the steady skeleton is made): [n, x0, y0, x1, y1] in picture pixels
    private volatile int segHoldW = 1, segHoldH = 1;
    private int[] segSrc = null;
    private void segStart(Bitmap bmp, float[] res) {
        if (!segOn) { segs = new SegOut[2]; return; }
        int w = bmp.getWidth(), h = bmp.getHeight(), nh = Math.min(2, (int) res[0]);
        if (nh < 1 || res.length < 1 + nh * 63 || segBusy.get()) return;
        final boolean arm = segArm;
        final int S = NvSeg.S;
        final float[][] lms = new float[nh][42], rois = new float[nh][];
        final float[] szs = new float[nh];
        final boolean[] need = new boolean[nh];
        final long t = System.currentTimeMillis();
        boolean any = false;
        for (int i = 0; i < nh; i++) {
            float[] lm = lms[i];
            for (int k = 0; k < 21; k++) { lm[k * 2] = res[1 + i * 63 + k * 3] * w; lm[k * 2 + 1] = res[1 + i * 63 + k * 3 + 1] * h; }
            szs[i] = Math.max(8f, (float) Math.hypot(lm[18] - lm[0], lm[19] - lm[1]));
            // a hand that has hardly moved since the last cut does not need a new cut (that is most of the time when a hand just hovers): the old one is kept, and the renderer
            // still checks it against the colours of every new camera picture. A new cut is made at least every 0.6 s, and at once when the hand moves.
            SegOut po = segPrev[i];
            boolean still = false;
            if (po != null && po.lm != null && po.arm == arm && po.W == w && po.H == h && t - po.born < SEG_REFRESH_MS && t - po.t < 400) {
                float d = 0, dmx = 0; for (int k = 0; k < 21; k++) { float dk = (float) Math.hypot(lm[k * 2] - po.lm[k * 2], lm[k * 2 + 1] - po.lm[k * 2 + 1]); d += dk; dmx = Math.max(dmx, dk); }
                still = d / 21f / szs[i] < SEG_STILL && dmx / szs[i] < SEG_STILL_MAX;      // (a pinch moves only two points, so the biggest move counts too)
            }
            need[i] = !still;
            any |= need[i];
        }
        if (!any) {                                                   // nothing moved: only say the old cuts are still good
            SegOut[] same = new SegOut[2];
            for (int i = 0; i < nh; i++) { segPrev[i].t = t; same[i] = segPrev[i]; }
            segs = same; segSkips++;
            return;
        }
        if (segSrc == null || segSrc.length != w * h) segSrc = new int[w * h];
        bmp.getPixels(segSrc, 0, w, 0, 0, w, h);
        final int[][] crops = new int[nh][];
        for (int i = 0; i < nh; i++) {
            if (!need[i]) continue;
            crops[i] = new int[S * S];
            rois[i] = NvSeg.roi(lms[i], szs[i], arm);
            NvSeg.crop(segSrc, w, h, rois[i][0], rois[i][1], rois[i][2], crops[i]);
        }
        if (!segBusy.compareAndSet(false, true)) return;
        ExecutorService ex = segEx;
        if (ex == null) { synchronized (this) { if (segEx == null) segEx = Executors.newSingleThreadExecutor(); ex = segEx; } }
        final int W = w, H = h;
        final java.util.concurrent.atomic.AtomicReference<float[]> hold = new java.util.concurrent.atomic.AtomicReference<>();
        segHoldW = w; segHoldH = h; segHoldCur = hold;
        ex.execute(() -> {
            try {
                long m0 = System.nanoTime();
                SegOut[] out = new SegOut[2];
                for (int i = 0; i < nh; i++) {
                    if (!need[i]) { SegOut keepO = segPrev[i]; keepO.t = t; out[i] = keepO; segSkips++; continue; }
                    float sc = S / rois[i][2];
                    float[] q = new float[42];
                    for (int k = 0; k < 21; k++) { q[k * 2] = (lms[i][k * 2] - rois[i][0]) * sc; q[k * 2 + 1] = (lms[i][k * 2 + 1] - rois[i][1]) * sc; }
                    SegOut o = new SegOut();
                    o.p = segWorker.run(crops[i], q, szs[i] * sc, arm);
                    try {
                        float[] tp = NvTipPix.tip(o.p, S, q, szs[i] * sc);
                        if (tp != null) {
                            // where the real fingertip is, in picture pixels, compared with the STEADY tip of the same picture (the one that is drawn and pointed with): the raw
                            // point of the hand model shakes from picture to picture, and measuring against it put that shake into the pointer every time a new cut came
                            float px = rois[i][0] + tp[0] / sc, py = rois[i][1] + tp[1] / sc;
                            float ox = lms[i][16], oy = lms[i][17];
                            float[] st = hold.get();
                            for (int wt = 0; st == null && wt < 40; wt++) { try { Thread.sleep(1); } catch (InterruptedException ie) { break; } st = hold.get(); }
                            if (st != null) {
                                float bd2 = 0.6f * szs[i];
                                for (int k = 0; k < (int) st[0]; k++) { float dd = (float) Math.hypot(st[1 + k * 2] - ox, st[2 + k * 2] - oy); if (dd < bd2) { bd2 = dd; ox = st[1 + k * 2]; oy = st[2 + k * 2]; } }
                            }
                            float fx = px - ox, fy = py - oy, lim = 0.5f * szs[i], fl = (float) Math.hypot(fx, fy);
                            if (fl > lim) { fx *= lim / fl; fy *= lim / fl; }
                            o.tipDx = fx / W; o.tipDy = fy / H; o.tipOk = true;
                        }
                    } catch (Throwable e) { segErr = "tip:" + e; }
                    o.cl = segWorker.lut.clone();
                    o.x0 = rois[i][0]; o.y0 = rois[i][1]; o.side = rois[i][2]; o.W = W; o.H = H; o.lm = lms[i]; o.t = t; o.born = t; o.arm = arm;
                    segBlend(o, segPrev[i]);
                    {   // widened cut: where the hand may be by now (the cut is ~100 ms old, the hand has moved on); the renderer decides inside it with the colours of the CURRENT picture
                        // how far the hand may have gone since the cut was made: small when the hand is slow (fewer wrong pixels beside it), larger when it is quick
                        float spd = 0.15f; SegOut po = segPrev[i];
                        if (po != null && po.lm != null && o.t - po.t < 400) { float mx = 0, my = 0; for (int k : SG_PAL) { mx += o.lm[k * 2] - po.lm[k * 2]; my += o.lm[k * 2 + 1] - po.lm[k * 2 + 1]; } spd = (float) Math.hypot(mx, my) / 5f / szs[i]; }
                        byte[] dl = NvSeg.dilate(o.p, Math.max(2, Math.round(Math.min(0.16f, 0.06f + 0.5f * spd) * szs[i] * sc)));
                        byte[] la = new byte[S * S * 2];
                        for (int k = 0; k < S * S; k++) { la[k * 2] = o.p[k]; la[k * 2 + 1] = dl[k]; }
                        o.la = la;
                    }
                    segPrev[i] = o;
                    out[i] = o;
                }
                segs = out; segCount++; segMs += ((System.nanoTime() - m0) / 1e6f - segMs) * 0.3f; segErr = "";
            } catch (Throwable e) { segErr = String.valueOf(e);
            } finally { segBusy.set(false); }
        });
    }
    static final long SEG_REFRESH_MS = 600;
    static final float SEG_STILL_MAX = 0.07f;
    static final float SEG_STILL = 0.020f;                            // mean move of the 21 points (in hand sizes) below which the old cut is kept

    private final SegOut[] segPrev = new SegOut[2];
    private static final int[] SG_PAL = {0, 5, 9, 13, 17};
    /** the cut of the last look, carried to where the hand is now, is mixed into the new cut: the edge no longer jumps from one look to the next (the log-odds are mixed, so a steady edge stays where it is) */
    private static void segBlend(SegOut n, SegOut o) {
        if (o == null || o.p == null || o.arm != n.arm || o.W != n.W || o.H != n.H || n.t - o.t > 300) return;
        float cx = 0, cy = 0, nx = 0, ny = 0;                         // o = old (c), n = new (n)
        for (int k : SG_PAL) { cx += o.lm[k * 2]; cy += o.lm[k * 2 + 1]; nx += n.lm[k * 2]; ny += n.lm[k * 2 + 1]; }
        cx /= 5f; cy /= 5f; nx /= 5f; ny /= 5f;
        float sr = 0, si = 0, den = 0;
        for (int k : SG_PAL) {
            float a = o.lm[k * 2] - cx, b = o.lm[k * 2 + 1] - cy, a2 = n.lm[k * 2] - nx, b2 = n.lm[k * 2 + 1] - ny;
            sr += a2 * a + b2 * b; si += b2 * a - a2 * b; den += a * a + b * b;
        }
        if (den < 1e-3f) return;
        sr /= den; si /= den;
        float m2 = sr * sr + si * si, sc = (float) Math.sqrt(m2);
        if (sc < 0.6f || sc > 1.6f) return;
        float dev = 0, szn = (float) Math.hypot(n.lm[18] - n.lm[0], n.lm[19] - n.lm[1]);
        for (int k = 0; k < 21; k++) {
            float a = o.lm[k * 2] - cx, b = o.lm[k * 2 + 1] - cy;
            dev += (float) Math.hypot(nx + sr * a - si * b - n.lm[k * 2], ny + si * a + sr * b - n.lm[k * 2 + 1]);
        }
        dev = dev / 21f / Math.max(4f, szn);
        if (dev > 0.12f) return;                                       // the fingers moved too much: the old cut says nothing about the new one
        final int S = NvSeg.S;
        float wOld = 0.35f * (1f - dev / 0.12f);
        byte[] res = new byte[S * S];
        for (int y = 0; y < S; y++) for (int x = 0; x < S; x++) {
            float bx = n.x0 + (x + 0.5f) * n.side / S, by = n.y0 + (y + 0.5f) * n.side / S;      // pixel of the new cut, in picture pixels
            float dx = bx - nx, dy = by - ny;
            float px = cx + (dx * sr + dy * si) / m2, py = cy + (dy * sr - dx * si) / m2;       // where it was at the old look (inverse turn)
            float u = (px - o.x0) / o.side * S - 0.5f, v = (py - o.y0) / o.side * S - 0.5f;
            float nv = (n.p[y * S + x] & 255) / 255f * 12f - 6f;
            if (u < 0f || v < 0f || u > S - 1f || v > S - 1f) { res[y * S + x] = n.p[y * S + x]; continue; }
            int u0 = (int) u, v0 = (int) v; float fu = u - u0, fv = v - v0; int u1 = Math.min(S - 1, u0 + 1), v1 = Math.min(S - 1, v0 + 1);
            float ov = (((o.p[v0 * S + u0] & 255) * (1f - fu) + (o.p[v0 * S + u1] & 255) * fu) * (1f - fv) + ((o.p[v1 * S + u0] & 255) * (1f - fu) + (o.p[v1 * S + u1] & 255) * fu) * fv) / 255f * 12f - 6f;
            float f = nv * (1f - wOld) + ov * wOld;
            float q = (f / 12f + 0.5f) * 255f;
            res[y * S + x] = (byte) Math.round(q < 0f ? 0f : (q > 255f ? 255f : q));
        }
        n.p = res;
    }
    private final NvSeg segWorker = new NvSeg();
    public volatile long resultCapT = 0;           // time (ms, System.nanoTime based) the picture behind `result` was taken
    public volatile boolean filt = true;           // steady the points: little shake when the hand is slow, almost no delay when it is quick
    private float[] fx = new float[127], fd = new float[127];
    private boolean fOk = false;
    private long fT = 0;
    private int fN = 0;
    private android.graphics.Bitmap detBmp;
    private byte[] yB = new byte[0], uB = new byte[0], vB = new byte[0];
    private int[] colX = new int[0], colU = new int[0], colV = new int[0];
    private int mapW = -1, mapOw = -1, mapUps = -1, mapVps = -1, mapT = -1, mapH = -1, mapOh = -1;
    private int[] colXs = new int[0], rowYs = new int[0];
    // the phone can be turned over (landscape the other way) while the app runs: the camera picture must then be turned 180 degrees as well
    private volatile int sensorOri = -1, prevW = 0, prevH = 0;
    private volatile boolean curRot180 = false;
    private android.hardware.display.DisplayManager.DisplayListener dispLis;

    // look at how the picture inside the hand's box moved since the last frame (see NvFlow)
    private void feedFlow(Image img, long now) {
        float[] rr = result;
        float[] pts = null, tips = null;
        int n = (rr != null && rr.length > 0 && rr[0] >= 1) ? Math.min(2, Math.min((int) rr[0], (rr.length - 1) / 63)) : 0;
        if (n > 0) {
            pts = new float[n * 42];
            if (tipsOn) { tips = new float[NvFlow.NT * 2]; java.util.Arrays.fill(tips, Float.NaN); }
            float[] tn = tipNow, rt = resTip, rs = resFl;
            for (int hnd = 0; hnd < n; hnd++) {
                int base = 1 + hnd * 63, t0 = hnd * 2;
                boolean pok = flow.valid(t0), fok = flow.valid(t0 + 1);
                float pdx = 0f, pdy = 0f, fdx = 0f, fdy = 0f;                              // what each follower has seen since the model's picture
                if (pok) { pdx = flow.cumX(t0) - rs[t0 * 2]; pdy = flow.cumY(t0) - rs[t0 * 2 + 1]; }
                if (fok) { fdx = flow.cumX(t0 + 1) - rs[(t0 + 1) * 2]; fdy = flow.cumY(t0 + 1) - rs[(t0 + 1) * 2 + 1]; }
                NvFlow.kFactors(rr, base, kfA);
                for (int k = 0; k < 21; k++) {
                    boolean has = NvFlow.shiftOf(kfA[k], pok, pdx, pdy, fok, fdx, fdy, shO);     // each point is where the model saw it plus what moved since
                    hsx[k] = has ? shO[0] : 0f; hsy[k] = has ? shO[1] : 0f;
                    pts[hnd * 42 + k * 2] = rr[base + k * 3] + hsx[k];
                    pts[hnd * 42 + k * 2 + 1] = rr[base + k * 3 + 1] + hsy[k];
                }
                if (tips != null) for (int j = 0; j < 3; j++) {
                    int slot = hnd * 3 + j, lm = TIPS[j], tb = base + lm * 3;
                    float sx = hsx[lm], sy = hsy[lm];
                    float tx = rr[tb] + sx, ty = rr[tb + 1] + sy;                      // where this fingertip was in the last frame: the model's point + what has moved since
                    if (tn != null && rt != null && tn[slot * 3 + 2] > 0.5f && rt[slot * 3 + 2] > 0.5f) {
                        float ex = tn[slot * 3] - rt[slot * 3], ey = tn[slot * 3 + 1] - rt[slot * 3 + 1];
                        if (Math.abs(ex - sx) < 0.08f && Math.abs(ey - sy) < 0.08f) { tx = rr[tb] + ex; ty = rr[tb + 1] + ey; }
                    }
                    tips[slot * 2] = tx; tips[slot * 2 + 1] = ty;
                }
            }
        }
        Image.Plane yp = img.getPlanes()[0];
        ByteBuffer yb = yp.getBuffer();
        int w = img.getWidth(), h = img.getHeight(), rs = yp.getRowStride();
        for (int gy = 0; gy < NvFlow.GH; gy++) {
            int row = Math.min(h - 1, (2 * gy + 1) * h / (2 * NvFlow.GH)) * rs;
            for (int gx = 0; gx < NvFlow.GW; gx++) gray[gy * NvFlow.GW + gx] = yb.get(row + Math.min(w - 1, (2 * gx + 1) * w / (2 * NvFlow.GW)));
        }
        flow.feed(gray, now, pts, tips);
        float[] tnw = new float[NvFlow.NT * 3];
        flow.tipNow(tnw);
        tipNow = tnw;
        float[] fn = new float[NvFlow.NTRK * 2];
        for (int k = 0; k < NvFlow.NTRK; k++) { fn[k * 2] = flow.cumX(k); fn[k * 2 + 1] = flow.cumY(k); }
        flowNow = fn;
        flowMask = flow.validMask();
        flowT = now;
        flowOk = n > 0 && flowMask != 0;
    }

    private void applyRotation() {
        try {
            if (sensorOri < 0 || prevW <= 0) return;
            int disp = act.getWindowManager().getDefaultDisplay().getRotation() * 90;
            boolean r = ((sensorOri - disp + 360) % 360) == 180;
            if (r != curRot180) {
                curRot180 = r;
                NvMotion mo = motion; if (mo != null) mo.rot180 = r;
                lis.onImageSize(prevW, prevH, r);
            }
        } catch (Throwable ignored) { }
    }
    public volatile float camFps = 0, detHz = 0, convMs = 0;
    public volatile float camZoom = 1f;            // the zoom the camera is asked for: below 1 = the wide lens group (0.6 on this phone, about 102 degrees)
    public volatile float roiMag = 1f;             // how much the part of the picture that is handed to the hand model was magnified (1 = the whole picture)
    public volatile int roiState = 0;              // 0 = whole picture, 1 = a cut-out box was used, 2 = the cut failed
    private int roiAlt = 0;                        // counts the looks, so every third one can go to the whole picture and find the second hand
    public volatile float hFov = 1.15f;           // horizontal field of view of the camera, radians
    private int arW = 0, arH = 0;                 // AR 那条腿的相机图尺寸（变了就重新告诉渲染）
    public volatile float dbgFovCam = 0f, dbgFovUse = 0f, dbgWinZoom = 0f;   // what the renderer is actually drawing with (the view it is told to use is not the same thing)
    public volatile NvMotion motion;
    /** one line per second into the app's own files folder: the phone's logcat does not show this app's lines, and the numbers are what says whether the
     *  hand is being looked at often enough (detHz / inferMs / pace) and how often the model blinks (miss). */
    private void dbgLine(String s) {
        try {
            java.io.File f = new java.io.File(act.getExternalFilesDir(null), "nvdbg.log");
            if (f.length() > 400_000L) { java.io.File o = new java.io.File(f.getParentFile(), "nvdbg.old.log"); o.delete(); f.renameTo(o); }
            try (java.io.FileWriter w = new java.io.FileWriter(f, true)) { w.write(s + "\n"); }
        } catch (Throwable ignored) { }
    }

    private long oneHandT = 0;                    // when only one of the two wanted hands was in the box
    public volatile long detPaceMs = 0;
    public volatile int ecoMode = 0;              // 0 cool, 1 warm, 2 hot (set by the activity): when warm, the hand is looked for less often WHILE IT IS STILL (it is tracked by the picture's motion in between)
    public volatile long stillPaceMs = 0;         // 0 = the hand moves; else how long the model may rest between two looks because the hand has been still for a while
    private float[] stillPrev = null; private int stillN = 0;
    private void trackStill(float[] r) {
        if (r == null || r[0] < 1 || r.length < 64) { stillN = 0; stillPrev = null; stillPaceMs = 0; return; }
        int nh = Math.min(2, (int) r[0]);
        float[] pv = stillPrev;
        if (pv != null && pv.length >= 1 + nh * 63 && (int) pv[0] == (int) r[0]) {
            float sum = 0, mx = 0;
            for (int i = 0; i < nh; i++) {
                float sz = Math.max(0.02f, (float) Math.hypot(r[1 + i * 63 + 27] - r[1 + i * 63], r[1 + i * 63 + 28] - r[1 + i * 63 + 1]));
                for (int k = 0; k < 21; k++) {
                    float d = (float) Math.hypot(r[1 + i * 63 + k * 3] - pv[1 + i * 63 + k * 3], r[1 + i * 63 + k * 3 + 1] - pv[1 + i * 63 + k * 3 + 1]) / sz;
                    sum += d; mx = Math.max(mx, d);
                }
            }
            stillN = (sum / (21f * nh) < 0.02f && mx < 0.06f) ? stillN + 1 : 0;
        } else stillN = 0;
        stillPrev = r.clone();
        stillPaceMs = stillN >= 12 ? 140 : (stillN >= 4 ? 80 : 0);
    }           // shortest time between two looks for hands
    private volatile boolean autoDown = false;       // two hands were asked for but only one is in use: look for one (faster) until the hands are lowered
    private volatile long lastTwoT = 0, sessionT = 0;
    public volatile boolean handsGpu = true;      // the hand model runs on the graphics chip (true) or on the processor (false)
    private volatile boolean openedGpu = true;
    public volatile int handsN = 2;               // how many hands to look for (1 or 2; two is slower)
    private int openedN = 1;
    public volatile int detW = 640;               // width of the picture given to the hand model (bigger = steadier points, slower conversion). 320 was too coarse: a hand at arm's length shrank to a few dozen pixels and the model only found it right in front of the lens
    private long lastSeenHand = 0, lastHandT = 0;
    private int holdMiss = 0;           // empty answers in a row since the hand was last really seen
    private int[] pxBuf;
    private long camCount = 0, camT0 = 0, detCount = 0, detT0 = 0, lastDet = 0;

    public float leftness(int i) { float[] l = hands.leftness; return i >= 0 && i < l.length ? l[i] : -1f; }
    /** the gesture model's name for that hand's pose ("", "Closed_Fist", "Open_Palm"...) and how sure it is */
    public String gestureName(int i) { String[] g = hands.gestureName; return i >= 0 && i < g.length && g[i] != null ? g[i] : ""; }
    public float gestureScore(int i) { float[] g = hands.gestureScore; return i >= 0 && i < g.length ? g[i] : 0f; }
    // ---- seeing in the dark: a longer exposure (lower frame rate allowed) and a brighter exposure target; the picture is also lifted a little when drawn (VRRenderer.lift)
    public volatile int night = 0;                          // 0 off, 1 medium, 2 high
    private volatile CaptureRequest.Builder reqB;
    private volatile Range<Integer> fpsNight, fpsDay;
    private volatile int aeMax = 0;

    private void applyNightOn(CaptureRequest.Builder b) {
        int lv = night;
        try {
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, lv == 0 ? 0 : Math.round(aeMax * (lv == 1 ? 0.6f : 1.0f)));
            Range<Integer> r = lv > 0 && fpsNight != null ? fpsNight : fpsDay;
            if (r != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, r);
        } catch (Throwable ignored) { }
    }

    /** change the night setting while the camera runs */
    public void setNight(int level) {
        night = Math.max(0, Math.min(2, level));
        CaptureRequest.Builder b = reqB; CameraCaptureSession s = sess;
        if (b == null || s == null) return;
        try {
            applyNightOn(b);
            s.setRepeatingRequest(b.build(), null, h);
        } catch (Throwable ignored) { }
    }

    public NvCam(Activity a, NvHands hh, Listener l) { act = a; hands = hh; lis = l; }

    public void start(final SurfaceTexture st) {
        stop();
        running = true;
        detEx = Executors.newSingleThreadExecutor();
        ht = new HandlerThread("nv-cam");
        ht.start();
        h = new Handler(ht.getLooper());
        h.post(() -> open(st));
        try {
            final android.hardware.display.DisplayManager dm = (android.hardware.display.DisplayManager) act.getSystemService(Context.DISPLAY_SERVICE);
            dispLis = new android.hardware.display.DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int id) { }
                @Override public void onDisplayRemoved(int id) { }
                @Override public void onDisplayChanged(int id) { applyRotation(); }
            };
            dm.registerDisplayListener(dispLis, h);
        } catch (Throwable ignored) { dispLis = null; }
    }

    public void stop() {
        running = false;
        try {
            if (dispLis != null) ((android.hardware.display.DisplayManager) act.getSystemService(Context.DISPLAY_SERVICE)).unregisterDisplayListener(dispLis);
        } catch (Throwable ignored) { }
        dispLis = null;
        try { if (sess != null) sess.close(); } catch (Throwable ignored) { }
        try { if (dev != null) dev.close(); } catch (Throwable ignored) { }
        try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
        try { if (previewSurface != null) previewSurface.release(); } catch (Throwable ignored) { }
        sess = null; dev = null; reader = null; previewSurface = null;
        if (ht != null) { ht.quitSafely(); ht = null; }
        if (detEx != null) {
            final NvHands hh = hands;
            detEx.execute(() -> { hh.close(); });         // the model is closed on the thread that made it
            detEx.shutdown();
            detEx = null;
        }
        { ExecutorService se = segEx; if (se != null) { se.shutdown(); segEx = null; } segs = new SegOut[2]; segBusy.set(false); }
        handsOpened = false;
        detBusy.set(false);
        detBmp = null; fOk = false; flow.reset(); flowOk = false; flowMask = 0;
    }

    private static Size pick(Size[] list, int tw, int th, double aspect) {
        Size best = null;
        long bestScore = Long.MAX_VALUE;
        for (Size s : list) {
            double a = (double) s.getWidth() / s.getHeight();
            if (aspect > 0 && Math.abs(a - aspect) > 0.02) continue;
            if (aspect <= 0 && Math.abs(a - (double) tw / th) > 0.02) continue;
            long score = Math.abs((long) s.getWidth() * s.getHeight() - (long) tw * th);
            if (score < bestScore) { bestScore = score; best = s; }
        }
        if (best == null && list.length > 0) best = list[0];
        return best;
    }

    /** the horizontal angle a camera really sees: focal length against the width of its sensor */
    private static float fovOf(CameraCharacteristics c) {
        try {
            float[] fl = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            android.util.SizeF ps = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            if (fl != null && fl.length > 0 && ps != null && fl[0] > 0) return (float) (2.0 * Math.atan(ps.getWidth() / (2.0 * fl[0])));
        } catch (Throwable ignored) { }
        return 1.15f;
    }

    /** the part of the picture the next look at the hands uses, relative to the whole (x, y, w, h of it). null = the whole picture */
    private static float[] roiFor(float[] r, int want) {
        if (r != null && r.length >= 64 && r[0] >= 1f) {
            float x0 = 1f, y0 = 1f, x1 = 0f, y1 = 0f;
            int n = Math.min(2, (int) r[0]);
            for (int h = 0; h < n; h++) {
                int b = 1 + h * 63;
                if (b + 62 >= r.length) break;
                for (int i = 0; i < 21; i++) {
                    float x = r[b + i * 3], y = r[b + i * 3 + 1];
                    if (x < x0) x0 = x;
                    if (x > x1) x1 = x;
                    if (y < y0) y0 = y;
                    if (y > y1) y1 = y;
                }
            }
            if (x1 > x0 && y1 > y0) {
                // a hand that was found already is followed by looking at a tight box around it: the model then sees the same hand two to four times
                // as large, which is what lets it follow a hand at arm's length at all. The box has a ceiling, so a hand that fills the picture does
                // not turn the look back into the whole picture
                // with two hands wanted the box has to be roomy enough that the second one can step into it; for a single hand it stays
                // tight, because that is where the magnification comes from
                float side = Math.max(0.32f, Math.min(want >= 2 ? 0.68f : 0.60f, Math.max(x1 - x0, y1 - y0) * 2.4f));
                return box((x0 + x1) * 0.5f, (y0 + y1) * 0.5f, side);
            }
        }
        // nothing found yet: look at the middle of the picture, magnified. Hands sit in front of the body, so this is where one shows up, and the
        // magnification is what turns a hand that was too small to be recognized into one that is
        return box(0.5f, 0.5f, want >= 2 ? 0.64f : 0.55f);
    }

    private static float[] box(float cx, float cy, float side) {
        float x = Math.max(0f, Math.min(1f - side, cx - side * 0.5f));
        float y = Math.max(0f, Math.min(1f - side, cy - side * 0.5f));
        return new float[]{x, y, side, side};
    }

    /** cut that box out of the picture and scale it to the width the hand model is given */
    private static Bitmap cut(Bitmap src, float[] r) {
        int sw = src.getWidth(), sh = src.getHeight();
        int x = Math.max(0, Math.min(sw - 16, (int) (r[0] * sw)));
        int y = Math.max(0, Math.min(sh - 16, (int) (r[1] * sh)));
        int w = Math.max(16, Math.min(sw - x, (int) (r[2] * sw)));
        int h = Math.max(16, Math.min(sh - y, (int) (r[3] * sh)));
        // 只裁不放大：模型自己会把图缩到它的固定输入尺寸，中间那次放大纯是白烧 CPU，还把手插值糊了。
        // 这块窗口的真实像素本来就只有 w 个（ROI 1.47 倍时约 269），插到 1024 是 3.8 倍上采样——信息一点没多。
        int ow = Math.max(64, Math.min(640, w));
        int oh = Math.max(36, ow * h / w);
        Bitmap sub = Bitmap.createBitmap(src, x, y, w, h);
        if (sub.getWidth() == ow && sub.getHeight() == oh) return sub;
        Bitmap sc = Bitmap.createScaledBitmap(sub, ow, oh, true);
        if (sc != sub) { try { sub.recycle(); } catch (Throwable ignored) { } }
        return sc;
    }

    /** the points come back as a share of the cut-out box: put them back where they belong in the whole picture */
    private static void mapBackRoi(float[] res, float[] r) {
        int n = Math.min(2, (int) res[0]);
        for (int h = 0; h < n; h++) {
            int b = 1 + h * 63;
            if (b + 62 >= res.length) break;
            for (int i = 0; i < 21; i++) {
                int k = b + i * 3;
                res[k] = r[0] + res[k] * r[2];
                res[k + 1] = r[1] + res[k + 1] * r[3];
            }
        }
    }

    private void open(SurfaceTexture st) {
        try {
            CameraManager cm = (CameraManager) act.getSystemService(Context.CAMERA_SERVICE);
            String id = null;
            CameraCharacteristics cc = null;
            float zoomMin = 1f;
            // the back of the phone carries several lenses. The plain one is about 73 degrees wide, which leaves a hand that the user raises
            // beside his body outside the picture. A lens group that reports a zoom below 1 (0.6 on this phone) is the wide one: 0.6x is about
            // 102 degrees. The widest one that exists is kept, and the request below asks for exactly that zoom.
            for (String s : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(s);
                Integer f = c.get(CameraCharacteristics.LENS_FACING);
                float zm = 1f;
                String zs = "?";
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        Range<Float> zr = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                        if (zr != null) { zm = zr.getLower(); zs = zr.getLower() + ".." + zr.getUpper(); }
                    }
                } catch (Throwable ignored) { }
                dbgLine("cam " + s + " facing=" + f + " zoom=" + zs);
                if (f == null || f != CameraCharacteristics.LENS_FACING_BACK) continue;
                if (id == null || zm < zoomMin - 1e-3f) { id = s; cc = c; zoomMin = zm; }
            }
            dbgLine("cam chosen=" + id + " zoomMin=" + zoomMin);
            try {   // 眼动追踪的硬前提：前置能不能与后置同时开（同时开不了，就只能二选一，方案直接判死）
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    for (java.util.Set<String> ss : cm.getConcurrentCameraIds()) dbgLine("concurrent=" + ss);
                    for (String s : cm.getCameraIdList()) {
                        CameraCharacteristics c = cm.getCameraCharacteristics(s);
                        android.hardware.camera2.params.StreamConfigurationMap m =
                                c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                        android.util.Size[] sz = m == null ? null : m.getOutputSizes(android.graphics.ImageFormat.YUV_420_888);
                        dbgLine("probe cam " + s + " facing=" + c.get(CameraCharacteristics.LENS_FACING)
                                + " fov=" + Math.round(Math.toDegrees(fovOf(c)))
                                + " yuv=" + (sz == null || sz.length == 0 ? "none" : sz[0].getWidth() + "x" + sz[0].getHeight()));
                    }
                }
            } catch (Throwable t) { dbgLine("concurrent err " + t); }
            try {                                   // the wide lens of this phone is not in the plain list: it only shows up as a physical camera behind the main one
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    for (String p : cc.getPhysicalCameraIds()) {
                        CameraCharacteristics pc = cm.getCameraCharacteristics(p);
                        float pf = fovOf(pc);
                        dbgLine("phys " + p + " fov=" + Math.round(Math.toDegrees(pf)) + " focal=" + java.util.Arrays.toString(pc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)));
                    }
                }
            } catch (Throwable t) { dbgLine("phys err " + t); }
            if (id == null) { lis.onError("no back camera"); return; }
            final float zoomF = zoomMin;
            camZoom = zoomMin;
            try {
                float[] fl = cc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                android.util.SizeF ps = cc.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                if (fl != null && fl.length > 0 && ps != null && fl[0] > 0) hFov = (float) (2.0 * Math.atan(ps.getWidth() / (2.0 * fl[0])));
                // the reported angle belongs to the plain zoom; a zoom below 1 widens the picture by 1/zoom, and everything that turns pixels
                // into angles (the palm-based distance, the head-motion tracking) has to use the widened angle or the hands read wrong
                if (zoomMin < 1f) hFov = (float) (2.0 * Math.atan(Math.tan(hFov / 2.0) / zoomMin));
            } catch (Throwable ignored) { }
            try { if (hands != null) hands.hFovDeg = (float) Math.toDegrees(hFov); } catch (Throwable ignored) { }   // palm size -> distance needs the real angle, not a guess
            StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size prev = pick(map.getOutputSizes(SurfaceTexture.class), 1920, 1080, 0);
            double asp = (double) prev.getWidth() / prev.getHeight();
            Size an = pick(map.getOutputSizes(ImageFormat.YUV_420_888), 640, (int) Math.round(640 / asp), asp);
            if (prev == null || an == null) { lis.onError("no camera size"); return; }

            Integer so = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
            int disp = act.getWindowManager().getDefaultDisplay().getRotation() * 90;
            boolean rot180 = so != null && ((so - disp + 360) % 360) == 180;
            NvMotion mo = motion; if (mo != null) { mo.rot180 = rot180; Integer tsrc = cc.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE); mo.tsReal = tsrc != null && tsrc == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME; }

            st.setDefaultBufferSize(prev.getWidth(), prev.getHeight());
            previewSurface = new Surface(st);
            reader = ImageReader.newInstance(an.getWidth(), an.getHeight(), ImageFormat.YUV_420_888, 3);
            reader.setOnImageAvailableListener(r -> onImage(r), h);
            sensorOri = so != null ? so : -1; prevW = prev.getWidth(); prevH = prev.getHeight(); curRot180 = rot180;
            lis.onImageSize(prev.getWidth(), prev.getHeight(), rot180);

            Range<Integer> aer = cc.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            aeMax = aer != null ? aer.getUpper() : 0;
            Range<Integer> lowFps = null;                                     // the range that lets the camera slow down most (longer exposure in the dark)
            Range<Integer>[] rs0 = cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (rs0 != null) for (Range<Integer> r : rs0) if (r.getUpper() >= 24 && r.getUpper() <= 30 && (lowFps == null || r.getLower() < lowFps.getLower())) lowFps = r;
            fpsNight = lowFps;
            Range<Integer> fps = null, fps30 = null;
            Range<Integer>[] rs = cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (rs != null) {
                for (Range<Integer> r : rs) {
                    if (r.getUpper() == 30 && (fps30 == null || r.getLower() > fps30.getLower())) fps30 = r;
                    // a range that reaches 60 (and may drop to 30 in dim light): the camera then gives up to 60 pictures a second, so the hand and the passthrough are fresher
                    if (r.getUpper() == 60 && r.getLower() <= 30 && (fps == null || r.getLower() < fps.getLower())) fps = r;
                }
            }
            if (fps == null) fps = fps30;
            final Range<Integer> fpsF = fps, fps30F = fps30;
            fpsDay = fpsF;
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice camera) {
                    if (!running) { camera.close(); return; }
                    dev = camera;
                    try {
                        dev.createCaptureSession(Arrays.asList(previewSurface, reader.getSurface()), new CameraCaptureSession.StateCallback() {
                            @Override public void onConfigured(CameraCaptureSession s) {
                                if (!running) return;
                                sess = s;
                                try {
                                    CaptureRequest.Builder b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                    b.addTarget(previewSurface);
                                    b.addTarget(reader.getSurface());
                                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                                    if (fpsF != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsF);
                                    if (zoomF < 1f) { try { b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomF); } catch (Throwable ignored) { } }   // ask for the wide angle itself, not for the plain view
                                    reqB = b;
                                    try {
                                        applyNightOn(b);
                                        s.setRepeatingRequest(b.build(), null, h);
                                    } catch (Throwable hi) {                  // the 60 range was refused: go back to 30
                                        if (fps30F == null || fps30F == fpsF) throw hi;
                                        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps30F);
                                        s.setRepeatingRequest(b.build(), null, h);
                                    }
                                } catch (Throwable t) { lis.onError("session: " + t); }
                            }
                            @Override public void onConfigureFailed(CameraCaptureSession s) { lis.onError("camera session failed"); }
                        }, h);
                    } catch (Throwable t) { lis.onError("session: " + t); }
                }
                @Override public void onDisconnected(CameraDevice camera) { camera.close(); }
                @Override public void onError(CameraDevice camera, int error) { camera.close(); lis.onError("camera error " + error); }
            }, h);
        } catch (Throwable t) {
            lis.onError("open: " + t);
        }
    }

    private void onImage(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            process(img, System.nanoTime() / 1000000L);
        } catch (Throwable t) {
            if (img != null) try { img.close(); } catch (Throwable ignored) { }
            detBusy.set(false);
        }
    }

    /** AR 那条腿：图是 GL 线程抓的，但转位图/跑模型很重，不能占渲染线程——丢回 nv-cam 线程 */
    public void processArAsync(Image img, long now) {
        if (img == null) return;
        Handler hh = h;
        if (hh == null) { try { img.close(); } catch (Throwable ignored) { } return; }
        try {
            int w = img.getWidth(), hgt = img.getHeight();
            if (w != arW || hgt != arH) {
                arW = w; arH = hgt;
                lis.onImageSize(w, hgt, false);       // ARCore 已经把相机图按显示方向裁切/旋正了
                if (hands != null) hands.hFovDeg = (float) Math.toDegrees(hFov);
            }
        } catch (Throwable ignored) { }
        try { hh.post(() -> processAr(img, now)); } catch (Throwable t) { try { img.close(); } catch (Throwable ignored) { } }
    }

    /** AR 那条腿：相机被 ARCore 占着，图从 acquireCameraImage 来，走同一套处理（用完由 process 关掉） */
    public void processAr(Image img, long now) {
        if (img == null) return;
        if (!running) { try { img.close(); } catch (Throwable ignored) { } return; }
        process(img, now);
    }

    /** 只准备线程：相机由 ARCore 开，这里不再 open */
    public void startAr() {
        stop();
        running = true;
        detEx = Executors.newSingleThreadExecutor();
        ht = new HandlerThread("nv-cam");
        ht.start();
        h = new Handler(ht.getLooper());
    }

    private void process(Image img, long now) {
        try {
            camCount++;
            if ((camCount & 15) == 0) applyRotation();                 // also checked now and then, in case the system did not tell us
            if (camT0 == 0) camT0 = now;
            if (now - camT0 >= 1000) { camFps = camCount * 1000f / (now - camT0); camCount = 0; camT0 = now; }
            NvMotion mo = motion;
            if (mo != null && mo.wanted()) { try { mo.hands = result; mo.feed(img, hFov); } catch (Throwable t) { mo.err = String.valueOf(t); } }
            if (flowOn) { try { feedFlow(img, now); } catch (Throwable t) { flowOk = false; } } else flowOk = false;
            float[] rr = result;
            if (rr != null && rr.length > 0 && rr[0] >= 1) lastSeenHand = now;
            long pace = detPaceMs;
            { int em = ecoMode; long sp = stillPaceMs; if (em == 1) pace = Math.max(pace, sp); else if (em >= 2) pace = Math.max(pace, Math.max(40L, sp * 3 / 2)); }
            float im = hands.inferMs;                                      // the phone slows the processor down as it heats up (the model then takes 130 -> 190 ms), and a model that never rests heats it more:
            if (im > 110f) pace = Math.max(pace, (long) (im * 0.4f));       // so once it is slow, give it a rest between two looks (about 60 % of the time busy). The hand is followed by the picture's motion in between.
            // nobody is using the hands: let the model rest. It is the most expensive thing running here, and the old line asked
            // for MORE looks exactly when there was nothing to see (min(pace,50) does nothing while pace is 0), so an empty
            // picture was being searched 28 times a second — that is what kept the phone warm with no hand anywhere near it.
            // 180 ms still finds a hand within a fifth of a second of it coming into view, which is below what the eye notices.
            long noHand = now - lastSeenHand;
            if (noHand > 3000) pace = Math.max(pace, 180);
            else if (noHand > 1200) pace = Math.max(pace, 100);
            if (handsFailed || now - lastDet < pace || !detBusy.compareAndSet(false, true)) return;
            lastDet = now;
            long c0 = System.nanoTime();
            final Bitmap bmp = yuvToBitmap(img, this);
            convMs += ((System.nanoTime() - c0) / 1e6f - convMs) * 0.2f;
            final long ts = now;
            final float arB = (float) bmp.getWidth() / Math.max(1, bmp.getHeight());     // (read now: the hand model recycles the picture)
            ExecutorService ex = detEx;
            if (ex == null) { detBusy.set(false); return; }
            ex.execute(() -> {
                try {
                    int want = (handsN >= 2 && !autoDown) ? 2 : 1;
                    if (handsOpened && (openedN != want || openedGpu != handsGpu)) { hands.close(); handsOpened = false; }      // the number of hands (or where it runs) was changed
                    if (!handsOpened) {
                        openedN = want;
                        openedGpu = handsGpu;
                        handsOpened = hands.open(act.getApplicationContext(), openedGpu, openedN);
                        if (!handsOpened) { handsFailed = true; lis.onError("hands: " + hands.error); return; }
                    }
                    // the hand model closes the picture it is given (and that recycles the bitmap), so a copy is kept for the colour learning and the cutting of the hand
                    long qa = System.nanoTime();
                    Bitmap keep = null;
                    if (!noCut) { try { keep = bmp.copy(Bitmap.Config.ARGB_8888, false); } catch (Throwable e) { segErr = "copy:" + e; } }
                    long qb = System.nanoTime();
                    // A look for things takes the same picture the hand model is about to eat: one copy, one picture fewer to make.
                    // It runs about twice a second — the room changes slowly, and this must never push the hand model aside.
                    Bitmap ko = null;
                    if (objOn && ts - lastObj >= 320) {
                        lastObj = ts;
                        try { ko = bmp.copy(Bitmap.Config.ARGB_8888, false); } catch (Throwable e) { objErr = "objcopy:" + e; }
                        if (!objOpened) { objOpened = true; try { objects.init(act.getApplicationContext(), "GPU", objects.modelName(), (ok, d) -> { }); } catch (Throwable e) { objErr = "objinit:" + e; } }
                    }
                    final Bitmap keepObj = ko;
                    // A box cut around the hand that is already known magnifies it, and that is what makes a hand at arm's length visible at all.
                    // The look stays at ONE scale: the same still hand comes back a few pixels apart when the model sees it at another
                    // magnification, and swapping between the box and the whole picture every other look is what made it shiver.
                    roiAlt++;
                    boolean had = result != null && result.length >= 64 && result[0] >= 1f;
                    int haveN = had ? Math.min(2, (int) result[0]) : 0;
                    boolean fullLook = !had || holdMiss >= 2;      // the box has lost the hand: only the whole picture can find it again
                    if (!fullLook && want >= 2 && haveN < 2) {
                        // the second hand has not stepped into the box yet: one whole-picture look every three seconds, rare enough not to be felt
                        if (oneHandT == 0) oneHandT = ts;
                        else if (ts - oneHandT > 3000) { fullLook = true; oneHandT = ts; }
                    } else oneHandT = 0;
                    float[] roi = fullLook ? null : roiFor(result, want);
                    Bitmap in = bmp;
                    if (roi != null) { try { in = cut(bmp, roi); } catch (Throwable e) { in = bmp; roi = null; segErr = "cut:" + e; } }
                    roiMag = roi == null ? 1f : 1f / Math.max(0.05f, Math.min(roi[2], roi[3]));
                    long qc = System.nanoTime();
                    roiState = roi == null ? 0 : (in != bmp ? 1 : 2);
                    float[] res;
                    float hf0 = hands.hFovDeg;
                    // the cut-out box is a narrower look at the world, so the angle that turns a hand's size into a distance has to narrow with it
                    if (roi != null) hands.hFovDeg = (float) Math.toDegrees(hFov * Math.max(roi[2], roi[3]));
                    try { res = hands.detect(in, ts); } finally { hands.hFovDeg = hf0; }
                    long qd = System.nanoTime();
                    if (roi != null && res != null) mapBackRoi(res, roi);
                    if (in != bmp) { try { if (!in.isRecycled()) in.recycle(); } catch (Throwable ignored) { } }
                    if (keepObj != null) objects.detectBmp(keepObj, ts);
                    trackStill(res);
                    if (keep != null) {
                        try {
                            if (res != null && res[0] >= 1 && res.length >= 64) {
                                // the colour tables are only needed when the cutting of the hand is not working (they are heavy: it was the reason the looks for hands became slower)
                                if (!segOn || segCount == 0 || !segErr.isEmpty()) {
                                    try { updateSkin(keep, res); } catch (Throwable e) { segErr = "skin:" + e; }
                                    try { updateLut(keep, res); } catch (Throwable e) { segErr = "lut:" + e; }
                                }
                                try { segStart(keep, res); } catch (Throwable e) { segErr = "start:" + e; }
                            }
                        } finally { try { keep.recycle(); } catch (Throwable ignored) { } }
                    }
                    if (res != null) {
                        heldFlag = false;
                        res = holdSecond(res, result, System.nanoTime() / 1000000L);
                        if (res[0] >= 1 && filt) {
                            boolean ro = rigOn;
                            rig.on = ro;
                            boolean done = false;
                            if (ro) { try { done = rig.process(res, ts, arB); } catch (Throwable e) { rig.on = false; rigOn = false; segErr = "rig:" + e; } }   // never let it break the hand
                            if (done) fOk = false;                                  // the steady skeleton (once it has learned the hand) replaces the point-by-point filter
                            else smooth(res, ts);
                        }
                        {
                            java.util.concurrent.atomic.AtomicReference<float[]> sh = segHoldCur;
                            if (sh != null) {
                                segHoldCur = null;
                                int nn = res[0] >= 1 ? Math.min(2, (int) res[0]) : 0;
                                float[] st = new float[1 + nn * 2];
                                st[0] = nn;
                                for (int k = 0; k < nn && res.length >= 1 + (k + 1) * 63; k++) { st[1 + k * 2] = res[1 + k * 63 + 24] * segHoldW; st[2 + k * 2] = res[1 + k * 63 + 25] * segHoldH; }
                                sh.set(st);
                            }
                        }
                        long tn = System.nanoTime() / 1000000L;
                        if (res[0] >= 1) {
                            if (tn - lastHandT > 1000) { sessionT = tn; lastTwoT = tn; }       // a new time with hands in view
                            if (res[0] >= 2 && !heldFlag) lastTwoT = tn;        // (a hand that is only being held for a moment does not count as seen)
                            lastHandT = tn;
                            // (it used to drop to one-hand looking after 5 s with a single hand in view. That made the second hand impossible to find
                            // until both hands were lowered, and switching needed the model to be opened again, which loses the hands for a moment. Not any more:
                            // when two hands are chosen in the settings, two are looked for all the time.)
                        } else if (tn - lastHandT > 1000 && autoDown) autoDown = false;
                        // the model blinks: a few empty answers in a row must not drop the hand — the pointer keeps the last points and is moved on by the picture's
                        // motion meanwhile, which reads as one steady hand; dropping it for a single look reads as a flicker. What counts is the misses IN A ROW,
                        // not the clock: at 5..8 looks a second the old 260 ms was one and a half looks, so every other blink broke the pointer.
                        if (res[0] >= 1) holdMiss = 0; else holdMiss++;
                        if (res[0] < 1 && result.length > 0 && result[0] >= 1 && holdMiss <= 6 && tn - lastHandT < ((rigOn && rig.isLearned()) ? 1200 : 900)) res = result;
                        else {
                            resultCapT = ts;
                            float[] rf = new float[NvFlow.NTRK * 2];                       // where the moves of every follower stood when that picture was taken (set before the points)
                            for (int k = 0; k < NvFlow.NTRK; k++) { flow.cumAt(k, ts, cat); rf[k * 2] = cat[0]; rf[k * 2 + 1] = cat[1]; }
                            resFl = rf;
                            float[] rt = new float[NvFlow.NT * 3];
                            for (int k = 0; k < NvFlow.NT; k++) { flow.tipAt(k, ts, tmp2); rt[k * 3] = tmp2[0]; rt[k * 3 + 1] = tmp2[1]; rt[k * 3 + 2] = flow.tipValid(k) ? 1f : 0f; }
                            resTip = rt;
                        }                       // when the picture the points belong to was taken (written before the points, so a reader of the new points sees this time)
                        result = res;
                        long t = System.nanoTime() / 1000000L;
                        detCount++;
                        if (detT0 == 0) detT0 = t;
                        if (t - detT0 >= 1000) { detHz = detCount * 1000f / (t - detT0); detCount = 0; detT0 = t;
                            float[] cf0 = hands.conf;
                            dbgLine(String.format(java.util.Locale.US, "%d det=%.1fHz infer=%.0fms conv=%.0fms pace=%d miss=%d hands=%.0f conf=%.2f,%.2f gest=%s(%.2f)/%s m=%s cam=%.0ffps flow=%b|%b detW=%d fov=%.0f->%.0f wz=%.2f zoom=%.2f roi=%.2f rs=%d cp=%.0f cut=%.0f post=%.0f seg=%s",
                                    t, detHz, hands.inferMs, convMs, detPaceMs, holdMiss, result != null && result.length > 0 ? result[0] : 0f,
                                    cf0 != null && cf0.length > 0 ? cf0[0] : -1f, cf0 != null && cf0.length > 1 ? cf0[1] : -1f,
                                    gestureName(0), gestureScore(0), gestureName(1), hands.model, camFps, flowOn, flowOk,
                                    detW, dbgFovCam, dbgFovUse, dbgWinZoom, camZoom, roiMag, roiState,
                                    (qb - qa) / 1e6f, (qc - qb) / 1e6f, (System.nanoTime() - qd) / 1e6f, segErr == null ? "-" : segErr));
                        }
                    }
                } catch (Throwable t) {
                    lis.onError("detect: " + t);
                } finally {
                    detBusy.set(false);
                }
            });
        } catch (Throwable t) {
            detBusy.set(false);
        } finally {
            if (img != null) img.close();
        }
    }

    /**
     * With two hands, the model now and then sees only one of them for a look or two. The other hand must not vanish (and the two hands must not swap
     * places in the list): the missing one is kept at its last points for a short moment. The hands stay ordered left to right in the picture.
     */
    private volatile boolean heldFlag = false;
    private float[] holdSecond(float[] res, float[] prev, long tn) {
        if (res == null || res[0] != 1f || res.length < 64) return res;
        if (prev == null || prev.length < 127 || prev[0] < 2f || tn - lastTwoT > 230) return res;
        // which of the two earlier hands is the one that was seen again (nearest wrist)?
        float nx = res[1], ny = res[2];
        float d0 = (prev[1] - nx) * (prev[1] - nx) + (prev[2] - ny) * (prev[2] - ny);
        float d1 = (prev[64] - nx) * (prev[64] - nx) + (prev[65] - ny) * (prev[65] - ny);
        int seen = d0 <= d1 ? 0 : 1, gone = 1 - seen;
        float[] out = new float[127];
        out[0] = 2f;
        System.arraycopy(res, 1, out, 1 + seen * 63, 63);                 // the hand that is seen (fresh points)
        System.arraycopy(prev, 1 + gone * 63, out, 1 + gone * 63, 63);   // the hand that is missing (its last points)
        heldFlag = true;
        return out;
    }

    // One Euro filter on every point: the cut-off frequency rises with the speed of the point, so a still hand is calm
    // and a moving hand is followed with almost no delay. dt comes from the real picture times, not from when we happened to look.
    // The speed is measured against the size of the hand (a palm 12 % of the picture is the reference): a far, small hand moves few picture units but just as fast
    // for its size, so it gets the same calm when still and the same quickness when moving as a near one.
    private static final float F_MIN = 2.6f, F_BETA = 7.0f, F_D = 1.5f, PALM_REF = 0.12f;
    private static float lpA(float dt, float fc) { float tau = 1f / (6.2831853f * fc); return 1f / (1f + tau / dt); }

    private void smooth(float[] res, long ts) {
        int n = (int) res[0];
        int len = 1 + n * 63;
        float dt = (ts - fT) / 1000f;
        if (!fOk || n != fN || dt <= 0f || dt > 0.25f || res.length < len || len > fx.length) {      // a new hand, or a long gap: start from the raw points
            for (int i = 1; i < len && i < fx.length; i++) { fx[i] = res[i]; fd[i] = 0f; }
            fOk = true; fN = n; fT = ts;
            return;
        }
        dt = Math.max(0.004f, dt);
        float aD = lpA(dt, F_D);
        for (int h = 0; h < n; h++) {
            int b = 1 + h * 63;
            float px = res[b + 27] - res[b], py = res[b + 28] - res[b + 1];          // wrist (point 0) to the base of the middle finger (point 9)
            float palm = (float) Math.sqrt(px * px + py * py);
            float sc = Math.max(0.5f, Math.min(2.5f, PALM_REF / Math.max(0.02f, palm)));
            for (int i = b; i < b + 63 && i < len; i++) {
                float v = (res[i] - fx[i]) / dt;
                fd[i] += (v - fd[i]) * aD;
                float fc = F_MIN + F_BETA * sc * Math.abs(fd[i]);
                fx[i] += (res[i] - fx[i]) * lpA(dt, fc);
                res[i] = fx[i];
            }
        }
        fT = ts;
    }

    // the camera gives YUV; the hand model wants colour pixels. The planes are copied in one piece and the column positions are worked out once,
    // so the loop only does array reads (much faster than reading the buffers pixel by pixel). The picture object is reused every time.
    private static Bitmap yuvToBitmap(Image img, NvCam self) {
        int w = img.getWidth(), hh = img.getHeight();
        Image.Plane[] p = img.getPlanes();
        ByteBuffer yb = p[0].getBuffer(), ub = p[1].getBuffer(), vb = p[2].getBuffer();
        int yrs = p[0].getRowStride(), urs = p[1].getRowStride(), ups = p[1].getPixelStride(), vrs = p[2].getRowStride(), vps = p[2].getPixelStride();
        int ow = Math.max(64, Math.min(w, self.detW)), oh = Math.max(36, ow * hh / w);
        int yn = yb.remaining(), un = ub.remaining(), vn = vb.remaining();
        if (self.yB.length < yn) self.yB = new byte[yn];
        if (self.uB.length < un) self.uB = new byte[un];
        if (self.vB.length < vn) self.vB = new byte[vn];
        yb.get(self.yB, 0, yn); ub.get(self.uB, 0, un); vb.get(self.vB, 0, vn);
        // Shrinking the picture by taking one pixel out of every 4 x 4 makes thin edges flicker from picture to picture (the hand model then moves its points for no
        // reason). Each small pixel is now the average of a few pixels spread over its patch of the big picture: calmer, sharper points. (up to 3 x 3 reads per pixel)
        final int t = Math.max(1, Math.min(3, Math.min(w / ow, hh / oh)));
        if (self.mapW != w || self.mapOw != ow || self.mapUps != ups || self.mapVps != vps || self.colX.length != ow || self.mapT != t || self.mapH != hh || self.mapOh != oh) {
            self.colX = new int[ow]; self.colU = new int[ow]; self.colV = new int[ow];
            self.colXs = new int[ow * t];
            self.rowYs = new int[oh * t];
            for (int ox = 0; ox < ow; ox++) {
                int sx = Math.min(w - 1, (int) ((ox + 0.5f) * w / ow));
                self.colX[ox] = sx; self.colU[ox] = (sx >> 1) * ups; self.colV[ox] = (sx >> 1) * vps;
                for (int k = 0; k < t; k++) self.colXs[ox * t + k] = Math.min(w - 1, (int) ((ox + (k + 0.5f) / t) * w / ow));
            }
            for (int oy = 0; oy < oh; oy++) for (int k = 0; k < t; k++) self.rowYs[oy * t + k] = Math.min(hh - 1, (int) ((oy + (k + 0.5f) / t) * hh / oh));
            self.mapW = w; self.mapOw = ow; self.mapUps = ups; self.mapVps = vps; self.mapT = t; self.mapH = hh; self.mapOh = oh;
        }
        final byte[] Y = self.yB, U = self.uB, V = self.vB;
        final int[] cx = self.colX, cu = self.colU, cv = self.colV, cxs = self.colXs, rys = self.rowYs;
        final int inv = 65536 / (t * t);
        int[] px = self.pxBuf;
        if (px == null || px.length != ow * oh) px = self.pxBuf = new int[ow * oh];
        for (int oy = 0; oy < oh; oy++) {
            int srcY = Math.min(hh - 1, (int) ((oy + 0.5f) * hh / oh));
            int uRow = (srcY >> 1) * urs, vRow = (srcY >> 1) * vrs, o = oy * ow;
            for (int ox = 0; ox < ow; ox++) {
                int sum = 0;
                for (int ky = 0; ky < t; ky++) {
                    int yRow = rys[oy * t + ky] * yrs;
                    for (int kx = 0; kx < t; kx++) sum += Y[yRow + cxs[ox * t + kx]] & 0xFF;
                }
                int y = (sum * inv) >> 16;
                int u = (U[uRow + cu[ox]] & 0xFF) - 128;
                int v = (V[vRow + cv[ox]] & 0xFF) - 128;
                int r = y + ((1436 * v) >> 10);
                int g = y - ((352 * u + 731 * v) >> 10);
                int b = y + ((1815 * u) >> 10);
                r = r < 0 ? 0 : (r > 255 ? 255 : r);
                g = g < 0 ? 0 : (g > 255 ? 255 : g);
                b = b < 0 ? 0 : (b > 255 ? 255 : b);
                px[o + ox] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        Bitmap bm = self.detBmp;
        if (bm == null || bm.getWidth() != ow || bm.getHeight() != oh || bm.isRecycled()) {
            bm = self.detBmp = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888);
        }
        bm.setPixels(px, 0, ow, 0, 0, ow, oh);
        return bm;
    }
}
