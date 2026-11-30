package com.phoenixxr.app;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;

import org.tensorflow.lite.DataType;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * YOLO11n on the phone, driven through TFLite directly.
 *
 * MediaPipe's ObjectDetector only takes its own bundled EfficientDet: 80 classes like YOLO but 26 mAP against
 * YOLO11n's 39, and it insists on a metadata block YOLO exports do not carry. So the net is run by hand —
 * letterbox the picture to the input, run it, decode the raw grid (centre/size per anchor, one score per
 * class) and thin the answers with NMS.
 *
 * Boxes come back in 0..1 of the ORIGINAL picture, so the caller cannot tell which net answered.
 */
public class NvYolo {
    /** one thing the net found, 0..1 of the picture that was handed in */
    public static final class Hit {
        public final String n;
        public final float s, x, y, w, h;
        Hit(String n, float s, float x, float y, float w, float h) {
            this.n = n; this.s = s; this.x = x; this.y = y; this.w = w; this.h = h;
        }
    }

    /** one output tensor, seen as a [channels, anchors] grid with its own quantization */
    private static final class Grid {
        ByteBuffer buf;
        int ch, na;
        boolean cn;                                  // true = [1, ch, anchors], false = [1, anchors, ch]
        DataType t;
        float sc = 1f, zp = 0f;
        int bytes;
    }

    private Interpreter it;
    private int inW = 640, inH = 640;
    private int inBytes;
    private DataType inType;
    private float inScale, inZero;
    private Grid[] outs = new Grid[0];
    private Grid boxG, clsG, allG;                   // boxes / per-class scores / both in one tensor
    private int cls = 80, na = 8400;

    private static final float NMS_IOU = 0.55f;

    private Bitmap pad;
    private int dbgN = 0;
    private Canvas padCv;
    private final Paint padPt = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Rect padDst = new Rect();
    private int[] pixels;
    private ByteBuffer inBuf;

    public void init(Context ctx, String asset) throws Exception {
        close();
        byte[] raw = read(ctx.getAssets(), asset);
        ByteBuffer mb = ByteBuffer.allocateDirect(raw.length).order(ByteOrder.nativeOrder());
        mb.put(raw);
        mb.rewind();
        Interpreter.Options o = new Interpreter.Options();
        o.setNumThreads(Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() - 1)));
        o.setUseXNNPACK(true);
        it = new Interpreter(mb, o);

        Tensor in = it.getInputTensor(0);
        int[] is = in.shape();                       // [1,h,w,3] or [1,3,h,w] — both exist in the wild
        if (is.length != 4) throw new IllegalStateException("input shape " + java.util.Arrays.toString(is));
        if (is[3] == 3) { inH = is[1]; inW = is[2]; }
        else if (is[1] == 3) { inH = is[2]; inW = is[3]; }
        else throw new IllegalStateException("input not 3-channel: " + java.util.Arrays.toString(is));
        inType = in.dataType();
        inScale = in.quantizationParams().getScale();
        inZero = in.quantizationParams().getZeroPoint();
        inBytes = inW * inH * 3 * bytesOf(inType);
        inBuf = ByteBuffer.allocateDirect(inBytes).order(ByteOrder.nativeOrder());   // must be EXACTLY the tensor size

        int n = it.getOutputTensorCount();
        outs = new Grid[n];
        StringBuilder log = new StringBuilder();
        for (int i = 0; i < n; i++) {
            Tensor t = it.getOutputTensor(i);
            Grid g = new Grid();
            int[] s = t.shape();
            g.t = t.dataType();
            g.sc = t.quantizationParams().getScale();
            g.zp = t.quantizationParams().getZeroPoint();
            int last = s[s.length - 1], mid = s.length >= 3 ? s[s.length - 2] : 1;
            // anchors are always the big dimension; which side of the grid it sits on tells the layout
            if (s.length == 3 && s[1] < s[2]) { g.ch = s[1]; g.na = s[2]; g.cn = true; }
            else if (s.length == 3) { g.ch = s[2]; g.na = s[1]; g.cn = false; }
            else if (s.length == 2) { g.ch = s[0]; g.na = s[1]; g.cn = true; }
            else { g.ch = mid * last; g.na = 1; g.cn = true; }
            g.bytes = g.ch * g.na * bytesOf(g.t);
            g.buf = ByteBuffer.allocateDirect(g.bytes).order(ByteOrder.nativeOrder());
            outs[i] = g;
            log.append(" out").append(i).append("=[").append(s[0]);
            for (int k = 1; k < s.length; k++) log.append(",").append(s[k]);
            log.append("] ").append(g.t).append(" ch=").append(g.ch).append(" na=").append(g.na)
                    .append(" sc=").append(g.sc).append(" zp=").append(g.zp);
        }

        // two shapes turn up: one tensor carrying [4 boxes + classes] together, or boxes and scores split
        boxG = null; clsG = null; allG = null;
        for (Grid g : outs) if (g.ch == 4) { boxG = g; break; }
        for (Grid g : outs) if (g.ch > 4) { clsG = g; break; }
        if (boxG == null) {
            allG = clsG;                             // [4 + classes, anchors] — the usual Ultralytics export
            clsG = null;
            if (allG != null) clsG = allG;
        }
        if (clsG == null) throw new IllegalStateException("no class tensor in " + log);
        cls = clsG.ch - (clsG == allG ? 4 : 0);
        na = clsG.na;
        if (boxG != null && boxG.na != na) throw new IllegalStateException("anchor mismatch " + boxG.na + "/" + na);

        pixels = new int[inW * inH];
        pad = Bitmap.createBitmap(inW, inH, Bitmap.Config.ARGB_8888);
        padCv = new Canvas(pad);
        android.util.Log.i("NVYOLO", "ready in=" + inW + "x" + inH + " " + inType + " shape="
                + java.util.Arrays.toString(is) + " sc=" + inScale + " zp=" + inZero + " classes=" + cls
                + " anchors=" + na + (allG != null ? " single-tensor" : " split") + log);
    }

    public List<Hit> detect(Bitmap bmp, float minScore) {
        Interpreter in = it;
        if (in == null) return new ArrayList<>();
        final int bw = bmp.getWidth(), bh = bmp.getHeight();
        if (bw <= 0 || bh <= 0) return new ArrayList<>();

        // letterbox: keep the shape of the world and fill the rest with grey. Squashing the picture to a
        // square makes every box slide; a sliding box is what "认不准" looks like to the eye.
        float sc = Math.min((float) inW / bw, (float) inH / bh);
        int dw = Math.max(1, Math.round(bw * sc)), dh = Math.max(1, Math.round(bh * sc));
        int dx = (inW - dw) / 2, dy = (inH - dh) / 2;
        padDst.set(dx, dy, dx + dw, dy + dh);
        padCv.drawColor(0xFF727272);                 // 114 grey: what YOLO was trained to ignore
        padCv.drawBitmap(bmp, null, padDst, padPt);
        pad.getPixels(pixels, 0, inW, 0, 0, inW, inH);

        inBuf.rewind();
        final float isc = inScale <= 0f ? 1f / 255f : inScale;
        if (inType == DataType.FLOAT32) {
            java.nio.FloatBuffer fb = inBuf.asFloatBuffer();
            for (int p : pixels) {
                fb.put(((p >> 16) & 255) * isc);
                fb.put(((p >> 8) & 255) * isc);
                fb.put((p & 255) * isc);
            }
        } else {
            for (int p : pixels) {
                inBuf.put((byte) (Math.round(((p >> 16) & 255) / 255f / isc) + inZero));
                inBuf.put((byte) (Math.round(((p >> 8) & 255) / 255f / isc) + inZero));
                inBuf.put((byte) (Math.round((p & 255) / 255f / isc) + inZero));
            }
        }
        inBuf.rewind();
        for (Grid g : outs) g.buf.rewind();
        ByteBuffer[] bo = new ByteBuffer[outs.length];
        for (int i = 0; i < outs.length; i++) bo[i] = outs[i].buf;
        in.runForMultipleInputsOutputs(new Object[]{inBuf}, map(bo));
        return decode(minScore, dw, dh, dx, dy);
    }

    private java.util.Map<Integer, Object> map(ByteBuffer[] bo) {
        java.util.HashMap<Integer, Object> m = new java.util.HashMap<>();
        for (int i = 0; i < bo.length; i++) m.put(i, bo[i]);
        return m;
    }

    private List<Hit> decode(float minScore, int dw, int dh, int dx, int dy) {
        final float pdx = (float) dx / inW, pdy = (float) dy / inH;   // letterbox 拼上来的灰边
        final float pdw = (float) dw / inW, pdh = (float) dh / inH;
        // 两种导出都有：EdgeFirst 把 box 归一化成 0..1，Ultralytics 原生给 640 像素。按实际值域认，不猜。
        final Grid bg0 = boxG != null ? boxG : allG;
        float boxMax = 0f;
        for (int a = 0; a < bg0.na; a++) { float v = at(bg0, 2, a); if (v > boxMax) boxMax = v; }
        final boolean norm = boxMax <= 1.5f;
        final ArrayList<Hit> raw = new ArrayList<>();
        for (int a = 0; a < na; a++) {
            int bc = -1;
            float bs = -1f;
            for (int c = 0; c < cls; c++) {
                float v = (clsG == allG) ? at(clsG, 4 + c, a) : at(clsG, c, a);
                if (v > bs) { bs = v; bc = c; }
            }
            if (bc < 0 || bs < minScore) continue;
            Grid bg = boxG != null ? boxG : allG;
            float cx = at(bg, 0, a), cy = at(bg, 1, a), w = at(bg, 2, a), h = at(bg, 3, a);
            if (w <= 0f || h <= 0f) continue;
            if (!norm) { cx /= inW; cy /= inH; w /= inW; h /= inH; }
            // back through the letterbox into 0..1 of the picture the caller gave us
            float x0 = clamp((cx - w * 0.5f - pdx) / pdw);
            float y0 = clamp((cy - h * 0.5f - pdy) / pdh);
            float x1 = clamp((cx + w * 0.5f - pdx) / pdw);
            float y1 = clamp((cy + h * 0.5f - pdy) / pdh);
            float w01 = x1 - x0, h01 = y1 - y0;
            if (w01 < 0.01f || h01 < 0.01f) continue;
            raw.add(new Hit(nameOf(bc), bs, x0, y0, w01, h01));
        }
        raw.sort((p, q) -> Float.compare(q.s, p.s));
        // NMS per class: two boxes on one thing are one thing, and the net always fires a few
        ArrayList<Hit> keep = new ArrayList<>();
        for (Hit c : raw) {
            boolean dup = false;
            for (Hit k : keep) {
                if (k.n.equals(c.n) && iou(c, k) > NMS_IOU && !apart(c, k)) { dup = true; break; }
            }
            if (!dup) keep.add(c);
            if (keep.size() >= 40) break;
        }
        if ((dbgN++ % 10) == 0) {
            StringBuilder t = new StringBuilder();
            for (int i = 0; i < keep.size() && i < 4; i++) t.append(" ").append(keep.get(i).n).append("@")
                    .append(Math.round(keep.get(i).s * 100)).append("%");
            android.util.Log.i("NVYOLO", "norm=" + norm + " boxMax=" + boxMax + " raw=" + raw.size()
                    + " keep=" + keep.size() + t + probe());
        }
        return keep;
    }

    private int cnt = 0;

    /** what the grids actually hold this frame: highest and lowest number in each one */
    private String probe() {
        StringBuilder b = new StringBuilder();
        for (Grid g : outs) {
            float mn = Float.MAX_VALUE, mx = -Float.MAX_VALUE;
            for (int i = 0; i < g.ch * g.na; i++) {
                int u = g.buf.get(i);
                if (g.t == DataType.UINT8) u &= 0xFF;
                float v = (u - g.zp) * g.sc;
                if (v < mn) mn = v;
                if (v > mx) mx = v;
            }
            b.append(" grid[ch=").append(g.ch).append(" min=").append(mn).append(" max=").append(mx).append("]");
        }
        return b.toString();
    }

    /** one number out of a grid, dequantized to the model's own units */
    private static float at(Grid g, int c, int a) {
        int i = g.cn ? c * g.na + a : a * g.ch + c;
        if (g.t == DataType.FLOAT32) return g.buf.getFloat(i * 4);
        int u = g.buf.get(i);
        if (g.t == DataType.UINT8) u &= 0xFF;
        return (u - g.zp) * g.sc;
    }

    /** two boxes that overlap but sit in different places are two things, not one: a row of bottles must not eat itself */
    private static boolean apart(Hit a, Hit b) {
        float dx = (a.x + a.w * 0.5f) - (b.x + b.w * 0.5f);
        float dy = (a.y + a.h * 0.5f) - (b.y + b.h * 0.5f);
        float r = Math.min(Math.min(a.w, a.h), Math.min(b.w, b.h)) * 0.5f;
        return dx * dx + dy * dy > r * r;
    }

    private static float iou(Hit a, Hit b) {
        float x0 = Math.max(a.x, b.x), y0 = Math.max(a.y, b.y);
        float x1 = Math.min(a.x + a.w, b.x + b.w), y1 = Math.min(a.y + a.h, b.y + b.h);
        float in = Math.max(0f, x1 - x0) * Math.max(0f, y1 - y0);
        float un = a.w * a.h + b.w * b.h - in;
        return un <= 0f ? 0f : in / un;
    }

    private static String nameOf(int i) {
        String[] en = NvObjects.EN;
        return i >= 0 && i < en.length ? en[i] : ("c" + i);
    }

    private static float clamp(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }

    private static int bytesOf(DataType t) {
        if (t == DataType.FLOAT32 || t == DataType.INT32) return 4;
        if (t == DataType.INT8 || t == DataType.UINT8) return 1;
        return 4;
    }

    private static byte[] read(AssetManager am, String path) throws Exception {
        InputStream is = am.open(path);
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(Math.max(4096, is.available()));
        byte[] b = new byte[65536];
        int n;
        while ((n = is.read(b)) > 0) bos.write(b, 0, n);
        try { is.close(); } catch (Throwable ignored) { }
        return bos.toByteArray();
    }

    public void close() {
        try { if (it != null) it.close(); } catch (Throwable ignored) { }
        it = null;
        outs = new Grid[0];
        boxG = clsG = allG = null;
        inBuf = null;
        pixels = null;
        if (pad != null && !pad.isRecycled()) { try { pad.recycle(); } catch (Throwable ignored) { } }
        pad = null;
        padCv = null;
    }
}
