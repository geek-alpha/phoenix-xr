package com.phoenixxr.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.core.Delegate;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

/**
 * 眼睛当鼠标（照 Vision Pro 的做法）：前置摄像头一直看着脸，虹膜位置换算成屏幕上的指针。
 * 眼睛只负责「瞄准」，捏合负责「确认」——手放在哪儿都不参与指向，所以不用伸手。
 *
 * 这颗前置摄像头与手部用的后置摄像头同时开着（系统报 getConcurrentCameraIds 含 {0,1}）。
 * 前置 78° / 3264x2448：40 厘米处一个虹膜约七十像素，够 MediaPipe 的虹膜四点定中心。
 */
public class NvEye {
    private final NativeVRActivity act;
    private HandlerThread th;
    private Handler h;
    private CameraDevice dev;
    private CameraCaptureSession sess;
    private ImageReader reader;
    private FaceLandmarker fl;

    public volatile boolean running = false, camOk = false, modelOk = false;
    public volatile String state = "未启动", err = "";
    public volatile float fps = 0f;
    public volatile int camW = 0, camH = 0, sensorOri = 0;
    public volatile long lastFaceT = 0;

    // 两眼虹膜在眼眶里的归一化位置（0..1，0.5 ≈ 看正前方），以及头部姿态（度）
    public volatile float gx = 0.5f, gy = 0.5f, yaw = 0f, pitch = 0f, roll = 0f;
    // 归零点：正视屏幕中心时虹膜在眼眶里的位置。每个人的眼球位置都不一样，
    // 而 0.5 只是解剖学上的平均值——不归零，指针就会一直偏向一边。
    public volatile float gx0 = 0.5f, gy0 = 0.5f;
    private float gxS = 0.5f, gyS = 0.5f;          // 眯了眼的平滑值，归零用它取，别把一帧噪声当成零点
    public volatile boolean faceOk = false;
    public volatile int px = 0;                   // 虹膜直径（像素）——判断"够不够清楚"的实测值
    public volatile String dbg = "";

    private long cnt = 0, t0 = 0, lastInfer = 0, lastLog = 0;
    private boolean dumped = false;
    private boolean matLogged = false;
    private int[] pxBuf;
    private Bitmap bmp;
    private final int detW = 960;                 // 分析用宽度：480 宽时一个虹膜只有六个像素，垂直方向全是噪声

    public NvEye(NativeVRActivity a) { act = a; }

    public void start() {
        if (running) return;
        readZero();
        running = true;
        th = new HandlerThread("nveye");
        th.start();
        h = new Handler(th.getLooper());
        h.post(() -> { try { openModel(); openCam(); } catch (Throwable t) { err = "start " + t; state = "启动失败"; dbgLine("eye err " + t); } });
    }

    public void stop() {
        running = false;
        // 没 start 过就被 stop（切后台、或启动完就被杀）时 h 还是 null，直接 post 就把进程带崩了。
        if (h != null) h.post(() -> {
            try { if (sess != null) sess.close(); } catch (Throwable ignored) { }
            try { if (dev != null) dev.close(); } catch (Throwable ignored) { }
            try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
            sess = null; dev = null; reader = null; camOk = false;
        });
        try { if (th != null) th.quitSafely(); } catch (Throwable ignored) { }
        th = null;
        state = "已停止";
    }

    /** 看向屏幕正中按一下：把这个点存成零点，以后指针就以它为原点。 */
    public void calibCenter() {
        if (!faceOk) return;
        gx0 = gxS; gy0 = gyS;
        try {
            act.getSharedPreferences("phoenixxr_native", Context.MODE_PRIVATE).edit()
                    .putFloat("eye0x", gx0).putFloat("eye0y", gy0).apply();
        } catch (Throwable ignored) { }
        dbgLine(String.format(java.util.Locale.US, "eye zero %.4f %.4f", gx0, gy0));
        dbg = "已归零";
    }

    private void readZero() {
        try {
            android.content.SharedPreferences sp = act.getSharedPreferences("phoenixxr_native", Context.MODE_PRIVATE);
            gx0 = sp.getFloat("eye0x", 0.5f);
            gy0 = sp.getFloat("eye0y", 0.5f);
        } catch (Throwable ignored) { }
    }

    private void openModel() {
        try {
            BaseOptions.Builder bo = BaseOptions.builder().setModelAssetPath("mp/face_landmarker.task");
            bo.setDelegate(Delegate.CPU);              // GPU 让给手部模型：两副 GPU 上下文一起吃显存，实测会互相拖慢
            FaceLandmarker.FaceLandmarkerOptions o = FaceLandmarker.FaceLandmarkerOptions.builder()
                    .setBaseOptions(bo.build())
                    .setRunningMode(RunningMode.VIDEO)
                    .setNumFaces(1)
                    .setMinFaceDetectionConfidence(0.4f)
                    .setMinFacePresenceConfidence(0.4f)
                    .setMinTrackingConfidence(0.4f)
                    .setOutputFacialTransformationMatrixes(true)
                    .build();
            fl = FaceLandmarker.createFromOptions(act, o);
            modelOk = true;
            state = "模型就绪";
            dbgLine("eye model ok");
        } catch (Throwable t) { err = "model " + t; modelOk = false; state = "模型失败"; dbgLine("eye model err " + t); }
    }

    private void openCam() {
        try {
            CameraManager cm = (CameraManager) act.getSystemService(Context.CAMERA_SERVICE);
            String id = null;
            CameraCharacteristics cc = null;
            for (String s : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(s);
                Integer f = c.get(CameraCharacteristics.LENS_FACING);
                dbgLine("eye cam " + s + " facing=" + f);
                if (f != null && f == CameraCharacteristics.LENS_FACING_FRONT) { id = s; cc = c; break; }
            }
            if (id == null) { state = "没有前置摄像头"; return; }
            Integer so = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOri = so == null ? 0 : so;
            StreamConfigurationMap m = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size pick = null;
            if (m != null) {
                Size[] all = m.getOutputSizes(ImageFormat.YUV_420_888);
                if (all != null) for (Size s : all) {
                    long pa = (long) s.getWidth() * s.getHeight();
                    if (pa > 4096L * 3072L) continue;                       // 12MP 太慢，720p/1080p 足够
                    if (pick == null || pa > (long) pick.getWidth() * pick.getHeight()) pick = s;
                }
            }
            if (pick == null) pick = new Size(640, 480);
            camW = pick.getWidth(); camH = pick.getHeight();
            final String cid = id;
            reader = ImageReader.newInstance(camW, camH, ImageFormat.YUV_420_888, 3);
            reader.setOnImageAvailableListener(r -> onImage(r), h);
            dbgLine("eye open " + cid + " " + camW + "x" + camH + " sensorOri=" + sensorOri);
            cm.openCamera(cid, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice c) {
                    if (!running) { c.close(); return; }
                    dev = c;
                    try {
                        dev.createCaptureSession(Arrays.asList(reader.getSurface()), new CameraCaptureSession.StateCallback() {
                            @Override public void onConfigured(CameraCaptureSession s) {
                                if (!running) return;
                                sess = s;
                                try {
                                    CaptureRequest.Builder b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                    b.addTarget(reader.getSurface());
                                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                                    b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                                    s.setRepeatingRequest(b.build(), null, h);
                                    camOk = true; state = "看着你";
                                    dbgLine("eye cam live");
                                } catch (Throwable t) { err = "req " + t; state = "请求失败"; dbgLine("eye req err " + t); }
                            }
                            @Override public void onConfigureFailed(CameraCaptureSession s) { err = "configure"; state = "配置失败"; dbgLine("eye configure failed"); }
                        }, h);
                    } catch (Throwable t) { err = "session " + t; dbgLine("eye session err " + t); }
                }
                @Override public void onDisconnected(CameraDevice c) { c.close(); }
                @Override public void onError(CameraDevice c, int e) {
                    c.close();
                    err = "cam " + e; state = "相机失败";
                    // 105 = MAX_CAMERAS_IN_USE：后置占着、系统不给并发的那个组合
                    dbgLine("eye cam error " + e);
                }
            }, h);
        } catch (Throwable t) { err = "open " + t; state = "打开失败"; dbgLine("eye open err " + t); }
    }

    private void onImage(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            long now = System.currentTimeMillis();
            cnt++;
            if (t0 == 0) t0 = now;
            if (now - t0 >= 1000) { fps = cnt * 1000f / (now - t0); cnt = 0; t0 = now; }
            if (now - lastInfer < 55) return;          // 约 18 次/秒：眼睛不需要 30 次，省电也省热
            lastInfer = now;
            final Bitmap b = yuvToBitmap(img);
            if (b == null) return;
            if (!dumped || now - lastLog > 4000) {     // 留着原始帧看一眼眼睛到底有多少像素
                dumped = true;
                dump(b, "eye.jpg");
            }
            runModel(b, now);
        } catch (Throwable t) {
            err = "image " + t;
        } finally {
            try { if (img != null) img.close(); } catch (Throwable ignored) { }
        }
    }
    private void runModel(Bitmap b, long now) {
        if (fl == null) return;
        try {
            MPImage mi = new BitmapImageBuilder(b).build();
            FaceLandmarkerResult res = fl.detectForVideo(mi, now);
            List<List<NormalizedLandmark>> faces = res == null ? null : res.faceLandmarks();
            if (faces == null || faces.isEmpty() || faces.get(0) == null || faces.get(0).size() < 478) {
                faceOk = false;
                return;
            }
            List<NormalizedLandmark> f = faces.get(0);
            faceOk = true;
            lastFaceT = now;

            // 虹膜中心相对眼眶的位置：0 = 外眼角，1 = 内眼角。两眼取平均，抵消一点头歪。
            float lx = ratioX(f, 468, 33, 133), rx = ratioX(f, 473, 263, 362);
            float ly = ratioY(f, 468, 159, 145), ry = ratioY(f, 473, 386, 374);
            gx = avg(lx, rx);
            gy = avg(ly, ry);
            if (gxS == 0.5f && gyS == 0.5f) { gxS = gx; gyS = gy; }
            gxS += (gx - gxS) * 0.2f; gyS += (gy - gyS) * 0.2f;

            // 虹膜直径（原始分辨率像素）：这就是"够不够清楚"的硬指标，低于约 8 像素就没有眼动可言
            float span = Math.max(dist(f, 468, 469), dist(f, 473, 474));
            px = Math.round(span * camW * 2f);

            float[] mat = null;
            try {
                java.util.Optional<List<float[]>> mats = res.facialTransformationMatrixes();
                if (mats != null && mats.isPresent() && !mats.get().isEmpty()) mat = mats.get().get(0);
            } catch (Throwable ignored) { }
            if (mat != null && mat.length >= 16) {
                if (!matLogged) { matLogged = true; dbgLine("eye mat " + Arrays.toString(mat)); }
                yaw = (float) Math.toDegrees(Math.atan2(mat[8], mat[10]));
                pitch = (float) Math.toDegrees(Math.atan2(-mat[9], Math.hypot(mat[8], mat[10])));
                roll = (float) Math.toDegrees(Math.atan2(mat[1], mat[0]));
            }
            if (now - lastLog > 500) {
                lastLog = now;
                dbg = String.format(java.util.Locale.US, "眼 x%.3f y%.3f 虹膜%dpx 头%.0f/%.0f/%.0f",
                        gx, gy, px, yaw, pitch, roll);
                dbgLine(String.format(java.util.Locale.US, "eye gx=%.3f gy=%.3f irisPx=%d yaw=%.1f pitch=%.1f roll=%.1f fps=%.1f %dx%d",
                        gx, gy, px, yaw, pitch, roll, fps, camW, camH));
            }
        } catch (Throwable t) {
            err = "model run " + t;
            if (System.currentTimeMillis() - lastLog > 2000) { lastLog = System.currentTimeMillis(); dbgLine("eye run err " + t); }
        }
    }

    private static float ratioX(List<NormalizedLandmark> f, int a, int from, int to) {
        float d = f.get(to).x() - f.get(from).x();
        if (Math.abs(d) < 1e-4f) return 0.5f;
        float v = (f.get(a).x() - f.get(from).x()) / d;
        return Math.max(-0.5f, Math.min(1.5f, v));
    }

    private static float ratioY(List<NormalizedLandmark> f, int a, int from, int to) {
        float d = f.get(to).y() - f.get(from).y();
        if (Math.abs(d) < 1e-4f) return 0.5f;
        float v = (f.get(a).y() - f.get(from).y()) / d;
        return Math.max(-0.5f, Math.min(1.5f, v));
    }

    private static float avg(float a, float b) { return (a + b) * 0.5f; }

    private static float dist(List<NormalizedLandmark> f, int a, int b) {
        return (float) Math.hypot(f.get(a).x() - f.get(b).x(), f.get(a).y() - f.get(b).y());
    }

    /** 原始分辨率的眼部裁图：亲眼看一眼虹膜有多少像素，比任何参数都可靠。 */
    private void dump(Bitmap b, String name) {
        try {
            File dir = act.getExternalFilesDir(null);
            if (dir == null) return;
            try (FileOutputStream o = new FileOutputStream(new File(dir, name))) {
                b.compress(Bitmap.CompressFormat.JPEG, 80, o);
            }
        } catch (Throwable t) { dbgLine("eye dump err " + t); }
    }

    private Bitmap yuvToBitmap(Image img) {
        int w = img.getWidth(), hh = img.getHeight();
        Image.Plane[] p = img.getPlanes();
        ByteBuffer yb = p[0].getBuffer(), ub = p[1].getBuffer(), vb = p[2].getBuffer();
        int yrs = p[0].getRowStride(), urs = p[1].getRowStride(), ups = p[1].getPixelStride(), vrs = p[2].getRowStride(), vps = p[2].getPixelStride();
        int ow = detW, oh = Math.max(36, ow * hh / Math.max(1, w));
        int yn = yb.remaining(), un = ub.remaining(), vn = vb.remaining();
        byte[] Y = new byte[yn], U = new byte[un], V = new byte[vn];
        yb.get(Y, 0, yn); ub.get(U, 0, un); vb.get(V, 0, vn);
        int[] pxb = pxBuf;
        if (pxb == null || pxb.length != ow * oh) pxb = pxBuf = new int[ow * oh];
        for (int oy = 0; oy < oh; oy++) {
            // 这台机器的前置出来的画面是上下颠倒的（sensorOri=270，实测倒立）：在这里转过来，
            // 模型才有正立的脸可看——倒着的脸能检测到，但虹膜位置会飘。转过来不花额外代价。
            int sy = Math.min(hh - 1, (int) ((oh - 1 - oy + 0.5f) * hh / oh));
            int yRow = sy * yrs, uRow = (sy >> 1) * urs, vRow = (sy >> 1) * vrs, o = oy * ow;
            for (int ox = 0; ox < ow; ox++) {
                int sx = Math.min(w - 1, (int) ((ow - 1 - ox + 0.5f) * w / ow));
                int y = Y[yRow + sx] & 0xFF;
                int u = (U[uRow + (sx >> 1) * ups] & 0xFF) - 128;
                int v = (V[vRow + (sx >> 1) * vps] & 0xFF) - 128;
                int r = y + ((1436 * v) >> 10);
                int g = y - ((352 * u + 731 * v) >> 10);
                int bl = y + ((1815 * u) >> 10);
                r = r < 0 ? 0 : (r > 255 ? 255 : r);
                g = g < 0 ? 0 : (g > 255 ? 255 : g);
                bl = bl < 0 ? 0 : (bl > 255 ? 255 : bl);
                pxb[o + ox] = 0xFF000000 | (r << 16) | (g << 8) | bl;
            }
        }
        Bitmap bm = bmp;
        if (bm == null || bm.getWidth() != ow || bm.getHeight() != oh) bm = bmp = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888);
        bm.setPixels(pxb, 0, ow, 0, 0, ow, oh);
        return bm;
    }

    private void dbgLine(String s) {
        try {
            File dir = act.getExternalFilesDir(null);
            if (dir == null) return;
            File f = new File(dir, "nvdbg.log");
            if (f.length() > 600_000L) { File o = new File(dir, "nvdbg.old.log"); o.delete(); f.renameTo(o); }
            try (FileWriter w = new FileWriter(f, true)) { w.write(s + "\n"); }
        } catch (Throwable ignored) { }
    }
}
