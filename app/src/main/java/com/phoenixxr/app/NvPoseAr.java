package com.phoenixxr.app;

import android.content.Context;
import android.media.Image;
import android.opengl.GLES20;

import com.google.ar.core.Camera;
import com.google.ar.core.Config;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.Frame;
import com.google.ar.core.Plane;
import com.google.ar.core.Pose;
import com.google.ar.core.Session;
import com.google.ar.core.TrackingFailureReason;
import com.google.ar.core.TrackingState;

import java.util.Collection;

/**
 * 真 MR 的那条腿：ARCore 的视觉惯性里程计。
 * <p>
 * 它给的位姿带真实尺度（米），所以窗口钉在墙上不会像单目估计那样越走越缩；
 * 代价是它要独占相机——相机预览改成由它写进我们自己的 GL 纹理，CPU 图靠 acquireCameraImage 拿。
 * <p>
 * 所有 ARCore 调用都包在 try 里换成一句 err：AR 服务没装、设备不支持、相机被占，都不该让 App 崩。
 * 只在 GL 线程上用（session.update 和 acquireCameraImage 都有线程要求）。
 */
public final class NvPoseAr implements NvPose {

    /** AR 拿到的相机帧和平面交给外面用（图像用完必须 close，所以直接交出去） */
    public interface Sink {
        void onArImage(Image img, long tsMs);

        void onArPlaneCount(int planes);
    }

    private Session session;
    private Sink sink;
    private volatile String err = "";
    private volatile boolean on = false, tracking = false;
    private volatile float[] pos = new float[3];
    private volatile float[] view = new float[16];
    private volatile int planes = 0;
    private volatile float[] uv = {1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f};   // 屏幕 NDC -> 纹理坐标，3x3（列主序前 8 个数 + 隐含 1）
    private int tex;
    private long lastImg = 0;
    private float fps = 0f;
    private long fpsT0 = 0;
    private int fpsN = 0;
    private int dispRot = -1, dispW = 0, dispH = 0;

    public String error() { return err; }

    public boolean isOn() { return on; }

    public float fps() { return fps; }

    public float[] uvMatrix() { return uv; }

    /**
     * 开 AR 那台发动机。必须在 GL 线程调用：cameraTexture 是渲染线程的纹理，ARCore 要往它里面写。
     *
     * @return true = 真的起来了；false 看 error()
     */
    public boolean start(Context ctx, int cameraTexture, Sink sk) {
        stop();
        sink = sk;
        tex = cameraTexture;
        try {
            session = new Session(ctx);
            Config cfg = new Config(session);
            cfg.setPlaneFindingMode(Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL);
            cfg.setLightEstimationMode(Config.LightEstimationMode.DISABLED);
            cfg.setUpdateMode(Config.UpdateMode.LATEST_CAMERA_IMAGE);
            cfg.setFocusMode(Config.FocusMode.AUTO);
            session.configure(cfg);
            session.setCameraTextureName(cameraTexture);
            session.resume();
            on = true;
            err = "";
            return true;
        } catch (Throwable t) {
            err = shortName(t);
            stop();
            return false;
        }
    }

    public void stop() {
        on = false;
        tracking = false;
        planes = 0;
        try { if (session != null) session.pause(); } catch (Throwable ignored) { }
        try { if (session != null) session.close(); } catch (Throwable ignored) { }
        session = null;
        dispRot = -1;
    }

    /**
     * 每帧一次，GL 线程。ARCore 在这里算位姿、写相机纹理，我们顺手把 CPU 图抓出来。
     * 抓图有节流：手势模型本来就限频，20 Hz 足够，多抓只是让相机缓冲区堵住。
     */
    public void update(int viewW, int viewH, int displayRotation) {
        if (!on || session == null) return;
        try {
            if (viewW != dispW || viewH != dispH || displayRotation != dispRot) {
                dispW = viewW; dispH = viewH; dispRot = displayRotation;
                session.setDisplayGeometry(displayRotation, viewW, viewH);
            }
            Frame frame = session.update();
            Camera cam = frame.getCamera();
            tracking = cam.getTrackingState() == TrackingState.TRACKING;
            if (tracking) {
                Pose p = cam.getPose();
                pos[0] = p.tx(); pos[1] = p.ty(); pos[2] = p.tz();
                cam.getViewMatrix(view, 0);
                tracking = true;
            } else {
                tracking = false;
                TrackingFailureReason why = cam.getTrackingFailureReason();
                if (why != TrackingFailureReason.NONE) err = "跟踪丢失：" + why.name();
            }
            collectPlanes(frame);
            computeUv(frame);
            grabImage(frame);
        } catch (Throwable t) {
            err = shortName(t);
        }
    }

    private void collectPlanes(Frame frame) {
        int n = 0;
        try {
            Collection<Plane> ps = frame.getUpdatedTrackables(Plane.class);
            for (Plane p : ps) if (p.getTrackingState() == TrackingState.TRACKING) n++;
        } catch (Throwable ignored) { }
        if (n != 0 || planes == 0) planes = n;
        Sink s = sink;
        if (s != null) try { s.onArPlaneCount(planes); } catch (Throwable ignored) { }
    }

    /**
     * 屏幕 NDC -> 相机纹理坐标。ARCore 的相机图方向和 Camera2 给的不一样（它是按当前显示方向裁剪/旋转的），
     * 所以不能照旧当成贴满屏幕：用 transformCoordinates2d 采三个点，拟合出仿射矩阵喂给 shader。
     */
    private void computeUv(Frame frame) {
        try {
            float[] ndc = {-1f, -1f, 3f, -1f, -1f, 3f};
            float[] t = new float[6];
            frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, ndc,
                    Coordinates2d.TEXTURE_NORMALIZED, t);
            // 解 2x2 + 平移：dt = M * dndc
            float d1x = t[2] - t[0], d1y = t[3] - t[1];
            float d2x = t[4] - t[0], d2y = t[5] - t[1];
            float a = (d1x * 1f + d2x * 1f) / 4f, b = (d1x - d2x) / 4f;
            float c = (d1y * 1f + d2y * 1f) / 4f, d = (d1y - d2y) / 4f;
            float tx = t[0] - (a * -1f + b * -1f);
            float ty = t[1] - (c * -1f + d * -1f);
            uv = new float[]{a, c, b, d, tx, ty, 0f, 0f};
        } catch (Throwable ignored) { }
    }

    private void grabImage(Frame frame) {
        Sink s = sink;
        if (s == null) return;
        long now = System.nanoTime() / 1000000L;
        if (now - lastImg < 50) return;             // 20 Hz 够了
        lastImg = now;
        Image img = null;
        try {
            img = frame.acquireCameraImage();
            if (img == null) return;
            fpsN++;
            if (fpsT0 == 0) fpsT0 = now;
            if (now - fpsT0 >= 1000) { fps = fpsN * 1000f / (now - fpsT0); fpsN = 0; fpsT0 = now; }
            s.onArImage(img, now);
        } catch (Throwable t) {
            if (img != null) try { img.close(); } catch (Throwable ignored) { }
            err = shortName(t);
        }
    }

    private static String shortName(Throwable t) {
        String n = t.getClass().getSimpleName();
        String m = t.getMessage();
        return m == null || m.isEmpty() ? n : n + "：" + (m.length() > 60 ? m.substring(0, 60) : m);
    }

    // ---- NvPose ----

    @Override public boolean tracked() { return on && tracking; }

    @Override public float[] pos() { return pos; }

    @Override public float[] view() { return tracking ? view : null; }

    @Override public int quality() { return on ? (tracking ? 100 : 0) : 0; }

    @Override public boolean metric() { return true; }

    @Override public String name() { return "ARCore"; }

    /** 设置页那一行字 */
    public String describe() {
        if (!on) return err.isEmpty() ? "未启动" : "启动失败：" + err;
        StringBuilder b = new StringBuilder();
        b.append(tracking ? "跟踪中" : "还没定位住");
        b.append(String.format(java.util.Locale.US, " | 相机 %.0f Hz", fps));
        b.append(" | 平面 ").append(planes);
        b.append(String.format(java.util.Locale.US, " | 位置 %.2f,%.2f,%.2f m", pos[0], pos[1], pos[2]));
        if (!err.isEmpty()) b.append("\n! ").append(err);
        return b.toString();
    }
}
