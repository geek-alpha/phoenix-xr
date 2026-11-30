package com.phoenixxr.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.RectF;
import android.util.Base64;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.components.containers.Detection;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.core.Delegate;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetectorResult;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Object model that runs inside the app (MediaPipe ObjectDetector + EfficientDet-Lite0, 80 COCO classes).
 * The page sends camera pictures, this answers with boxes in 0..1 of the picture.
 * Everything runs on ONE thread: the graphics delegate must be used from the thread that created it.
 */
public class NvObjects {
    public interface Cb { void done(boolean ok, Object data); }

    private final ExecutorService ex = Executors.newSingleThreadExecutor();
    private ObjectDetector det;
    private NvYolo yol;                          // set instead of det when the model file is a YOLO export
    private Context appCtx;
    private volatile String modelName = "mp/yolo11n-int8.tflite";   // 三档都能换：n 真机 110ms、s 403ms，精度差得不多，头显要先保低延迟
    private float score = 0.25f;                 // 分数低的多半是猜的：放进来只会让框乱闪
    private int maxResults = 40;                 // 先都给出来，交给跟踪去筛（同一样东西在几帧之间要能连上）
    private long lastTs = 0;

    private static final int MIN_HITS = 2;       // 连着两次看到才算「在那儿」：单帧的多半是猜的
    // 上限 6 会让第 7 个东西永远上不了屏：分数排序一变，框就在几个物体之间轮流抢位置，看着像互相排斥。
    // 交给每个框自己的分数门槛去筛，别用一个总数去砍。
    private static final int MAX_KEEP = 24;
    private static final int MAX_MISS = 3;       // 连着四次没看到：它大概走了

    public String modelName() { return modelName; }

    /** 换一档模型：下一帧就用新的（戴着头显自己比，别信别人的推荐） */
    public void setModel(String name) {
        modelName = name;
        Context c = appCtx;
        if (c != null) init(c, "GPU", name, (ok, d) -> { });
    }

    public void init(final Context ctx, final String delegate, final String model, final Cb cb) {
        ex.execute(() -> {
            String err = null;
            try {
                close();
                appCtx = ctx.getApplicationContext();
                String m = model == null || model.isEmpty() ? modelName : model;
                modelName = m;
                if (m.toLowerCase().contains("yolo")) {
                    NvYolo ny = new NvYolo();
                    ny.init(ctx, m);
                    yol = ny;
                } else try {
                    det = make(ctx, m, delegate);
                } catch (Throwable first) {           // some phones refuse the graphics delegate; the CPU path always works
                    det = make(ctx, m, "CPU");
                    err = "GPU 不可用，已用 CPU";
                }
                cb.done(true, err == null ? (Object) new JSONObject() : new JSONObject().put("warn", err));
            } catch (Throwable t) {
                close();
                cb.done(false, msg(t));
            }
        });
    }

    private ObjectDetector make(Context ctx, String model, String delegate) {
        BaseOptions.Builder bo = BaseOptions.builder().setModelAssetPath(model);
        bo.setDelegate("CPU".equals(delegate) ? Delegate.CPU : Delegate.GPU);
        ObjectDetector.ObjectDetectorOptions opt = ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(bo.build())
                .setRunningMode(RunningMode.VIDEO)
                .setScoreThreshold(score)
                .setMaxResults(maxResults)
                .build();
        return ObjectDetector.createFromOptions(ctx, opt);
    }

    /** frame: "R:w:h:" + base64 of plain RGB bytes, or base64 JPEG. Answers boxes as 0..1 of the picture. */
    public void detect(final String frame, final long ts, final Cb cb) {
        ex.execute(() -> {
            try {
                long t0 = System.nanoTime();
                Bitmap bmp = FrameBytes.decode(frame);
                if (bmp == null) { cb.done(false, "decode"); return; }
                ObjectDetector d = det;
                if (d == null) { bmp.recycle(); cb.done(false, "not ready"); return; }
                lastTs = Math.max(lastTs + 1, ts);
                MPImage img = new BitmapImageBuilder(bmp).build();
                long t1 = System.nanoTime();
                ObjectDetectorResult r = d.detectForVideo(img, lastTs);
                long t2 = System.nanoTime();
                try { img.close(); } catch (Throwable ignored) { }
                int iw = bmp.getWidth(), ih = bmp.getHeight();
                bmp.recycle();

                JSONArray arr = new JSONArray();
                List<Detection> all = r.detections();
                for (Detection dt : all) {
                    List<Category> cs = dt.categories();
                    if (cs == null || cs.isEmpty()) continue;
                    Category c = cs.get(0);
                    RectF b = dt.boundingBox();
                    if (b == null) continue;
                    float x, y, w, h;
                    if (b.right <= 1.5f && b.bottom <= 1.5f) {       // already 0..1
                        x = b.left; y = b.top; w = b.width(); h = b.height();
                    } else {                                          // pixels of the picture we sent
                        x = b.left / iw; y = b.top / ih; w = b.width() / iw; h = b.height() / ih;
                    }
                    JSONObject o = new JSONObject();
                    o.put("n", c.categoryName() == null ? "" : c.categoryName());
                    o.put("s", Math.round(c.score() * 1000) / 1000.0);
                    o.put("x", Math.round(x * 1000) / 1000.0);
                    o.put("y", Math.round(y * 1000) / 1000.0);
                    o.put("w", Math.round(w * 1000) / 1000.0);
                    o.put("h", Math.round(h * 1000) / 1000.0);
                    arr.put(o);
                }
                JSONObject out = new JSONObject();
                out.put("objs", arr);
                out.put("inf", Math.round((t2 - t1) / 1e6 * 10) / 10.0);   // model time only
                out.put("dec", Math.round((t1 - t0) / 1e6 * 10) / 10.0);
                cb.done(true, out);
            } catch (Throwable t) {
                cb.done(false, msg(t));
            }
        });
    }

    /** one thing the model found, in 0..1 of the picture it was given (x, y = top left, w, h = size) */
    public static final class Obj {
        public final String n;
        public final float s, x, y, w, h;
        Obj(String n, float s, float x, float y, float w, float h) { this.n = n; this.s = s; this.x = x; this.y = y; this.w = w; this.h = h; }
    }

    /** what the last look found: the renderer reads this straight from its own thread */
    public volatile Obj[] found = new Obj[0];
    public volatile long foundT = 0;
    public volatile float lastMs = 0;

    /** 同一件东西在几次「看一眼」之间连起来的那根线。只在这条线程上动，外面只读 found */
    private static final class Track {
        String n; float s, x, y, w, h;
        int hits, miss;
    }

    private final java.util.ArrayList<Track> trk = new java.util.ArrayList<>();

    /**
     * 模型的框每次都会差几个像素，一帧一帧直接画出来就是抖的，看着像「认不准」。这里把前后几次看到的东西连成一条轨迹再画：
     * 位置做平滑、分数做平均，新出现的东西要先连着看到两次才算数——所以画面上不会满屏闪现又消失。
     */
    private void fold(List<Detection> all, int iw, int ih) {
        final int n0 = trk.size();
        final boolean[] used = new boolean[n0];
        for (Detection dt : all) {
            List<Category> cs = dt.categories();
            RectF b = dt.boundingBox();
            if (cs == null || cs.isEmpty() || b == null) continue;
            Category c = cs.get(0);
            float x, y, w, h;
            if (b.right <= 1.5f && b.bottom <= 1.5f) { x = b.left; y = b.top; w = b.width(); h = b.height(); }
            else { x = b.left / iw; y = b.top / ih; w = b.width() / iw; h = b.height() / ih; }
            one(c.categoryName() == null ? "" : c.categoryName(), c.score(), x, y, w, h, used);
        }
        prune(used, n0);
    }

    /** the YOLO path answers in the same 0..1 boxes, so it feeds the very same tracker */
    private void foldHits(java.util.List<NvYolo.Hit> all) {
        final int n0 = trk.size();
        final boolean[] used = new boolean[n0];
        for (NvYolo.Hit h : all) one(h.n, h.s, h.x, h.y, h.w, h.h, used);
        prune(used, n0);
    }

    private void one(final String name, final float sc0, final float x, final float y, final float w, final float h, boolean[] used) {
        if (sc0 < score * 0.8f) return;                           // 差得太远的连候选都不算
        int best = -1;
        float bestV = 0.25f;
        for (int i = 0; i < trk.size(); i++) {
            if (i < used.length && used[i]) continue;
            Track t = trk.get(i);
            if (!t.n.equals(name)) continue;
            float v = iou(t.x, t.y, t.w, t.h, x, y, w, h);
            if (v > bestV) { bestV = v; best = i; }
        }
        if (best >= 0) {
            Track t = trk.get(best);
            if (best < used.length) used[best] = true;
            float a = Math.min(0.72f, 0.40f + 0.10f * t.hits);   // 稳了就更信新的一帧；刚出现时多留一点旧位置
            t.x += (x - t.x) * a; t.y += (y - t.y) * a;
            t.w += (w - t.w) * a; t.h += (h - t.h) * a;
            t.s += (sc0 - t.s) * 0.55f;
            if (t.hits < 999) t.hits++;
            t.miss = 0;
        } else {
            Track t = new Track();
            t.n = name; t.s = sc0; t.x = x; t.y = y; t.w = w; t.h = h;
            t.hits = 1;
            trk.add(t);
        }
    }

    private void prune(boolean[] used, int n0) {
        for (int i = n0 - 1; i >= 0; i--) {
            if (i < used.length && used[i]) continue;
            if (++trk.get(i).miss > MAX_MISS) trk.remove(i);
        }
        publish();
    }

    /** 交出去的那份：够确定的、按确定程度从高到低排，最多几个 */
    private void publish() {
        java.util.ArrayList<Obj> out = new java.util.ArrayList<>();
        for (Track t : trk) {
            if (t.s < score || t.hits < MIN_HITS) continue;
            out.add(new Obj(t.n, t.s, t.x, t.y, t.w, t.h));
        }
        if (out.isEmpty()) {                                    // 刚开机 / 画面才刚变：先给最像的那一个，别让人对着屏幕干等
            Track b = null;
            for (Track t : trk) if (b == null || t.s > b.s) b = t;
            if (b != null && b.s >= score * 0.9f) out.add(new Obj(b.n, b.s, b.x, b.y, b.w, b.h));
        }
        out.sort((p, q) -> Float.compare(q.s, p.s));
        if (out.size() > MAX_KEEP) out = new java.util.ArrayList<>(out.subList(0, MAX_KEEP));
        found = out.toArray(new Obj[0]);
        foundT = System.currentTimeMillis();
    }

    private static float iou(float ax, float ay, float aw, float ah, float bx, float by, float bw, float bh) {
        float x0 = Math.max(ax, bx), y0 = Math.max(ay, by);
        float x1 = Math.min(ax + aw, bx + bw), y1 = Math.min(ay + ah, by + bh);
        float in = Math.max(0f, x1 - x0) * Math.max(0f, y1 - y0);
        float un = aw * ah + bw * bh - in;
        return un <= 0f ? 0f : in / un;
    }

    /**
     * A picture that is already in memory. The caller hands over a private copy: both the model and this method
     * recycle it (the frame behind it in the camera is reused, so the copy is the only way to hold one here).
     */
    public void detectBmp(final Bitmap bmp, final long ts) {
        ex.execute(() -> {
            if (bmp == null) return;
            NvYolo y = yol;
            if (y != null) {
                try {
                    long t1 = System.nanoTime();
                    java.util.List<NvYolo.Hit> hits = y.detect(bmp, score * 0.8f);
                    lastMs = (System.nanoTime() - t1) / 1e6f;
                    if (!bmp.isRecycled()) bmp.recycle();
                    foldHits(hits);
                } catch (Throwable t) {
                    android.util.Log.e("NVOBJ", "yolo failed: " + msg(t));
                    if (!bmp.isRecycled()) bmp.recycle();
                }
                return;
            }
            ObjectDetector d = det;
            if (d == null) { if (!bmp.isRecycled()) bmp.recycle(); return; }
            int iw = bmp.getWidth(), ih = bmp.getHeight();
            try {
                lastTs = Math.max(lastTs + 1, ts);
                MPImage img = new BitmapImageBuilder(bmp).build();
                long t1 = System.nanoTime();
                ObjectDetectorResult r = d.detectForVideo(img, lastTs);
                lastMs = (System.nanoTime() - t1) / 1e6f;
                try { img.close(); } catch (Throwable ignored) { }
                if (!bmp.isRecycled()) bmp.recycle();

                fold(r.detections(), iw, ih);
            } catch (Throwable t) {
                android.util.Log.e("NVOBJ", "detect failed: " + msg(t));
                if (!bmp.isRecycled()) bmp.recycle();
            }
        });
    }

    public static final String[] EN = {"person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat", "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat", "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack", "umbrella", "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball", "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket", "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch", "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse", "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink", "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush"};
    private static final String[] CN = {"人", "自行车", "汽车", "摩托", "飞机", "公交", "火车", "卡车", "船", "红绿灯", "消防栓", "停车牌", "停车计时器", "长椅", "鸟", "猫", "狗", "马", "羊", "牛", "大象", "熊", "斑马", "长颈鹿", "背包", "伞", "手提包", "领带", "行李箱", "飞盘", "滑雪板", "单板滑雪", "球", "风筝", "球棒", "棒球手套", "滑板", "冲浪板", "网球拍", "瓶子", "酒杯", "杯子", "叉子", "刀", "勺子", "碗", "香蕉", "苹果", "三明治", "橙子", "西兰花", "胡萝卜", "热狗", "披萨", "甜甜圈", "蛋糕", "椅子", "沙发", "盆栽", "床", "餐桌", "马桶", "电视", "笔记本电脑", "鼠标", "遥控器", "键盘", "手机", "微波炉", "烤箱", "烤面包机", "水槽", "冰箱", "书", "时钟", "花瓶", "剪刀", "玩偶熊", "吹风机", "牙刷"};

    /** the model speaks COCO's English names; these are the words that read right on the screen */
    public static String cn(String n) {
        if (n == null) return "";
        for (int i = 0; i < EN.length; i++) if (EN[i].equalsIgnoreCase(n)) return CN[i];
        return n;
    }

    private static String msg(Throwable t) {
        String s = t.getMessage();
        return s != null ? s : t.getClass().getSimpleName();
    }

    public void close() {
        try { if (det != null) det.close(); } catch (Throwable ignored) { }
        try { if (yol != null) yol.close(); } catch (Throwable ignored) { }
        det = null;
        yol = null;
        lastTs = 0;
        found = new Obj[0];
    }
}
