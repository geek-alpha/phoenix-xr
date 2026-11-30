package com.phoenixxr.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

/** Separate native VR screen: own camera, own hand model, own drawing. Tap top-left = split/full, top-right = lens strength, back = return. */
public class NativeVRActivity extends Activity implements VRRenderer.Host, NvCam.Listener {
    private GLSurfaceView gl;
    private VRRenderer rend;
    private NvCam cam;
    private NvHands hands;
    private NvEye eye;
    private volatile boolean objOn = false;
    private TextView hud;
    private TextView ghud;
    private String ghudLast = "";
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile String err = "";
    private boolean hudOn = false;
    private android.hardware.SensorManager sm;
    private android.hardware.Sensor rotSensor;
    private android.hardware.Sensor magSensor;
    public volatile boolean compass = true;                  // the compass sensor slowly corrects the turn sensor's sideways drift
    private volatile float dbgYaw = 0f, dbgAdj = 0f;          // (shown in the HUD) the sideways turn put on the sensor's picture, and the part of it from the holding of the facing
    private volatile float dbgTurn = 0f, dbgSlow = 0f; private volatile boolean dbgLock = false; private volatile int dbgAcc = 0, dbgType = 0;   // (HUD) how fast the sensor says the head turns, whether the facing is being held
    private final android.hardware.SensorEventListener sl = new android.hardware.SensorEventListener() {
        private final float[] r = new float[16], o = new float[16], gm = new float[16], out = new float[16];
        private boolean haveG = false, haveD = false;
        private double delta = 0;                            // radians: how far the turn sensor has drifted from the compass
        private long lastMagT = 0, prevT = 0;
        private double tgtF = 0, turnRate = 0, slow = 0, adj = 0, hRef = 0;
        private boolean lock = false, havePrev2 = false;
        private static final int HN = 96;                    // the last ~0.5 s of readings
        private final float[][] hm = new float[HN][16];
        private final long[] ht = new long[HN];
        private final double[] hAdj = new double[HN];
        private int hw = 0, hc = 0;
        private double catchUp = 0.0;                        // (rad) given back after a swallowed turn, fading out
        private long prevT2 = 0;
        private final float[] prev2 = new float[16];
        private final float[] prev = new float[16];
        private boolean havePrev = false;
        /** the angle between two turns (rad) from the DIFFERENCE of the matrices: ||A-B||^2 = 8 sin^2(angle/2); acos of the trace cannot see below ~0.03 deg in a float */
        private double angBetween(float[] a, float[] b) {
            double d = 0;
            for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) { double x = (double) a[j * 4 + i] - (double) b[j * 4 + i]; d += x * x; }
            return 2.0 * Math.asin(Math.min(1.0, Math.sqrt(d / 8.0)));
        }
        private float[] mapped(float[] values) {
            android.hardware.SensorManager.getRotationMatrixFromVector(r, values);
            int rot = getWindowManager().getDefaultDisplay().getRotation();
            if (rot == android.view.Surface.ROTATION_90) { android.hardware.SensorManager.remapCoordinateSystem(r, android.hardware.SensorManager.AXIS_Y, android.hardware.SensorManager.AXIS_MINUS_X, o); return o; }
            if (rot == android.view.Surface.ROTATION_270) { android.hardware.SensorManager.remapCoordinateSystem(r, android.hardware.SensorManager.AXIS_MINUS_Y, android.hardware.SensorManager.AXIS_X, o); return o; }
            return r;
        }
        private double heading(float[] m) { return Math.atan2(-m[6], -m[2]); }   // where the back camera points, turned about "up"
        @Override public void onSensorChanged(android.hardware.SensorEvent e) {
            try {
                boolean isMag = magSensor != null && e.sensor.getType() == android.hardware.Sensor.TYPE_ROTATION_VECTOR && rotSensor != null && rotSensor.getType() == android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR;
                float[] m = mapped(e.values);
                if (isMag) {
                    if (!haveG || e.accuracy < 2) return;
                    if (Math.abs(m[10]) > 0.8f || Math.abs(gm[10]) > 0.8f) return;       // looking straight up/down: the turn angle is undefined
                    double tgt = heading(m) - heading(gm);
                    while (tgt > Math.PI) tgt -= 2 * Math.PI;
                    while (tgt < -Math.PI) tgt += 2 * Math.PI;
                    long now = e.timestamp;
                    double dt = lastMagT == 0 ? 0 : Math.min(0.5, (now - lastMagT) / 1e9);
                    lastMagT = now;
                    if (!haveD) { delta = tgt; tgtF = tgt; haveD = true; }
                    else if (compass) {
                        // the compass inside a VR box is disturbed by its magnets and the phone's own parts, so its reading wanders: it is smoothed over ~4 s, and the
                        // view is only nudged while you are really turning your head (the nudge hides in the motion), never while you look at a still screen
                        double d = tgt - tgtF;
                        while (d > Math.PI) d -= 2 * Math.PI;
                        while (d < -Math.PI) d += 2 * Math.PI;
                        tgtF += d * Math.min(1.0, dt / 4.0);
                        double err = tgtF - delta;
                        while (err > Math.PI) err -= 2 * Math.PI;
                        while (err < -Math.PI) err += 2 * Math.PI;
                        if (turnRate > 0.35 && Math.abs(err) > Math.toRadians(1.5)) {
                            double step = err * dt / 8.0;
                            double mx = Math.toRadians(0.4) * dt;
                            delta += Math.max(-mx, Math.min(mx, step));
                        }
                    }
                    return;
                }
                if (havePrev) {                                                 // how fast the head turns now (rad/s), smoothed
                    double ang = angBetween(m, prev);
                    double dts = (e.timestamp - prevT) / 1e9;
                    if (dts > 0 && dts < 0.1) turnRate = turnRate * 0.9 + (ang / dts) * 0.1;
                }
                System.arraycopy(m, 0, prev, 0, 16); prevT = e.timestamp; havePrev = true;
                System.arraycopy(m, 0, gm, 0, 16);
                haveG = true;
                // when the head is still (under ~1 degree a second for a while) the picture must not creep: whatever slow turn the sensor still reports is its drift,
                // so the facing is held where it was and the creep is taken out (it is the same sideways drift for every window, whatever its cause)
                {
                    // The sensor is read 200 times a second and every reading has a little noise: measured from one reading to the next that noise looks like a turn of 3-4 degrees
                    // a second even when the head is quite still, so the "still" test never passed and the facing was never held (the pictures slid on slowly). The turn is
                    // now taken over about 0.15 s (the noise shrinks to a fraction of a degree a second), and when the head starts to turn again the little that was swallowed
                    // while that was being noticed is given back smoothly.
                    System.arraycopy(m, 0, hm[hw], 0, 16); ht[hw] = e.timestamp; hAdj[hw] = adj; hw = (hw + 1) % HN; if (hc < HN) hc++;
                    int oi = -1;
                    for (int k = 2; k <= hc; k++) {
                        int ix = (hw - k + HN) % HN;
                        if ((e.timestamp - ht[ix]) / 1e9 >= 0.15) { oi = ix; break; }
                    }
                    double dtC = prevT2 == 0 ? 0 : Math.min(0.2, (e.timestamp - prevT2) / 1e9);
                    prevT2 = e.timestamp;
                    if (catchUp != 0.0) { catchUp *= Math.exp(-dtC / 0.10); if (Math.abs(catchUp) < 1e-5) catchUp = 0.0; }
                    boolean vg = vis.good;
                    if (vg) {
                        // the picture of the room tells a drift from a slow real turn, so the facing is not held any more: what the hold had swallowed is given back slowly
                        if (lock) { lock = false; adj += catchUp; catchUp = 0.0; }
                        adj *= Math.exp(-dtC / 3.0);
                        if (Math.abs(adj) < 1e-5) adj = 0.0;
                    }
                    if (oi >= 0 && !vg) {
                        double ang2 = angBetween(m, hm[oi]);
                        slow = ang2 / Math.max(0.05, (e.timestamp - ht[oi]) / 1e9);
                        boolean flat = Math.abs(m[10]) <= 0.8f;                           // the turn angle is undefined looking straight up or down
                        if (slow < (lock ? 0.035 : 0.02) && flat) {
                            double hh = heading(m);
                            double base = compass && haveD ? delta : 0.0;
                            if (!lock) { lock = true; adj += catchUp; catchUp = 0.0; hRef = hh + base + adj; }
                            adj = hRef - hh - base;
                            while (adj > Math.PI) adj -= 2 * Math.PI;
                            while (adj < -Math.PI) adj += 2 * Math.PI;
                        } else if (lock) {
                            lock = false;                                                 // the head turns: what was swallowed in the last 0.15 s is given back over a moment
                            double back = hAdj[oi];
                            double diff = adj - back;
                            while (diff > Math.PI) diff -= 2 * Math.PI;
                            while (diff < -Math.PI) diff += 2 * Math.PI;
                            adj = back; catchUp = diff;
                        }
                    }
                }
                double visA = vis.step(motion, System.nanoTime() / 1000000L);
                double yawT = (compass && haveD ? delta : 0.0) + adj + catchUp + visA;
                dbgYaw = (float) Math.toDegrees(yawT); dbgAdj = (float) Math.toDegrees(adj);
                dbgTurn = (float) Math.toDegrees(turnRate); dbgSlow = (float) Math.toDegrees(slow); dbgLock = lock; dbgAcc = e.accuracy; dbgType = e.sensor.getType();
                if (yawT != 0.0) {
                    float c = (float) Math.cos(yawT), s = (float) Math.sin(yawT);
                    System.arraycopy(m, 0, out, 0, 16);
                    for (int k = 0; k < 4; k++) { out[k] = c * m[k] - s * m[4 + k]; out[4 + k] = s * m[k] + c * m[4 + k]; }
                    rend.setRotation(out);
                } else rend.setRotation(m);
                if (motion != null && motion.wanted()) motion.pushRot(android.os.SystemClock.elapsedRealtimeNanos(), rend.rotCopy());       // when it ARRIVED: the same time the renderer files the turn under
            } catch (Throwable ignored) { }
        }
        @Override public void onAccuracyChanged(android.hardware.Sensor s, int acc) { }
    };
    private final NvUi menu = new NvUi();
    private VRRenderer.Win wMenu, wClock, wStats, wKeys, wFruit, wSword, wSword3, wGun;
    // how far below eye level the keyboard sits (degrees below the view centre). Steps, because the right height depends on the box and on where the
    // front camera can see the hand: too low and the keys fall out of the picture, and then nothing can be pressed at all
    private static final float[] KB_STEPS = {-22f, -16f, -10f, -4f};
    private int kbIdx = 2;
    private float kbPitch = KB_STEPS[2];
    private NvSword3D sword3o;                 // the sword game (its 3D world)
    private NvGunWorld gunWorld;                // the gun game
    private NvGunWindow gunWin;
    private int gunPrevHands = -1;              // how many hands were asked for before the gun game raised it to two
    private NvKeyboard kbd;
    private NvMedia media;
    private NvSettings settings;
    private VRRenderer.Win wSet;
    private NvVideo video;
    private VRRenderer.Win wMedia, wVideo;
    private final java.util.concurrent.ExecutorService bgIo = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final NvBrowser[] brs = new NvBrowser[3];             // up to three browser windows at once
    private final VRRenderer.Win[] bws = new VRRenderer.Win[3];
    private boolean bootWebsOn = true;                            // 一进入就把常用的两个网页应用摆出来（设置里可以关）
    // 网页窗口按顺序排开：第一个在正中，第二个靠右，第三个靠左——都看得见，谁也不压住谁
    private static final float[] WEBSLOT = {0f, 36f, -36f};
    private NvMotion motion;
    private final NvVisYaw vis = new NvVisYaw();                // takes the slow sideways drift out of the turn sensor with the help of the camera picture
    private final long t0 = System.currentTimeMillis();
    private boolean swRunning = false;
    private long swStart = 0, swAcc = 0;
    // ---- heat and battery: read the battery temperature and the phone's own heat level; when it gets warm, draw / look for hands a bit less often ----
    private int eco = 1;                                    // 0 off, 1 automatic, 2 always light (45 fps), 3 always lighter (30 fps)
    private int ecoLevel = 0;                               // what is applied now: 0 none, 1 = 45 fps, 2 = 30 fps
    private float tempC = 0f;
    private int thermal = 0;
    private long ecoHotT = 0;

    private void updateEco(long nowMs) {
        try {
            android.content.Intent bi = registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) tempC = bi.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) / 10f;
        } catch (Throwable ignored) { }
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) thermal = ((android.os.PowerManager) getSystemService(POWER_SERVICE)).getCurrentThermalStatus();
        } catch (Throwable ignored) { }
        int want = (thermal >= 3 || tempC >= 44f) ? 2 : ((thermal >= 2 || tempC >= 41f) ? 1 : 0);
        int old = ecoLevel;
        if (eco == 0) ecoLevel = 0;
        else if (eco == 2) ecoLevel = 1;
        else if (eco == 3) ecoLevel = 2;
        else {
            if (want >= ecoLevel) ecoHotT = nowMs;
            if (want > ecoLevel) ecoLevel = want;
            else if (want < ecoLevel && nowMs - ecoHotT > 40000) ecoLevel = want;       // only after it has been cooler for 40 s
        }
        if (ecoLevel != old && menu != null) menu.toast(ecoLevel > old ? "设备已发热：降速以节省热量" : "恢复正常速度");
        rend.fpsCap = ecoLevel == 0 ? 0 : (ecoLevel == 1 ? 45 : 30);
    }

    private long gLogT = 0;
    // 系统会把 Activity 连续重建两次（旧实例的 onDestroy 还没来新的 onCreate 已经跑完）。
    // 旧实例的定时回调必须自己停下：不停的话它会又建一套窗口和虚拟屏，两套叠在 VR 里
    private volatile boolean dead = false;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (dead) return;
            if (cam != null && rend != null) {
                float f = rend.fps;
                long p = cam.detPaceMs;
                updateEco(System.currentTimeMillis());
                updateStatus();
                float fcap = rend.fpsCap;                                  // judge the drawing speed against what is asked of it (a 30 fps cap is not "too slow")
                float fLo = fcap > 0 ? fcap * 0.8f : 28f, fHi = fcap > 0 ? fcap * 0.95f : 40f;
                if (f >= fHi) p = Math.max(0, p - 20); else if (f > 0 && f < fLo) p = Math.min(60, p + 15);
                cam.detPaceMs = p;
                cam.ecoMode = ecoLevel;                                    // when warm the model rests only while the hand is still (see NvCam.stillPaceMs), not all the time
                for (NvBrowser b : brs) if (b != null) b.poll();
                savePrefsIfChanged();
                if (!rigSaved && cam.rig.isLearned()) saveRig();                  // the hand has just been learned: keep it
                if (motion != null && motion.enabled) menu.markDirty();      // so the numbers on the walk-around button stay fresh
                if (System.currentTimeMillis() - gLogT > 400) {      // the gesture black box: which path every pinch actually took
                    gLogT = System.currentTimeMillis();
                    try {
                        java.io.File gf = new java.io.File(getExternalFilesDir(null), "nvdbg.log");
                        if (gf.length() < 400_000L) try (java.io.FileWriter w = new java.io.FileWriter(gf, true)) {
                            w.write(rend.gDbg + (rend.zDbg.isEmpty() ? "" : " | " + rend.zDbg) + (rend.h3.dbg.isEmpty() ? "" : " | " + rend.h3.dbg) + (rend.resDbg.isEmpty() ? "" : " | " + rend.resDbg) + "\n");
                        }
                    } catch (Throwable ignored) { }
                }
                if (hudOn) {
                    hud.setText(Tr.t((System.currentTimeMillis() - t0 < 15000 ? (rend.menuGest == 0 ? "在镜头前握拳保持 = 开/关菜单\n" : rend.menuGest == 2 ? "张开手掌 (拇指折进掌心) 在镜头前保持 = 开/关菜单\n" : "拇指+中指捏合保持 = 开/关菜单\n") : "") + String.format("native v3.252 | 绘制 %.0f fps | 摄像头 %.0f | 检测 %.0f Hz | 模型 %.0f ms | 转换 %.0f ms | 间隔 %d ms | 提前 %.0f ms | 跟手 %s | 🌡 %.0f°C%s | 画面 %d%%%s",
                            f, cam.camFps, cam.detHz, hands.inferMs, cam.convMs, p, rend.predMs, cam.flowOn ? (cam.flowOk ? "✓" : "–") : "关", tempC, ecoLevel > 0 ? "（省电 " + (ecoLevel == 1 ? "45" : "30") + ")" : "", Math.round(rend.sceneScale * 100f), err.isEmpty() ? "" : "\n! " + err) + "\n" + memStr() + winStr() + (lastExit.isEmpty() || System.currentTimeMillis() - t0 > 90000 ? "" : "\n" + lastExit) + (rend.placeDbg.isEmpty() ? "" : "\n" + rend.placeDbg) + (rend.skel >= 2 ? "\n" + rend.segDbg : "") + (rend.ptDbg.isEmpty() ? "" : "\n" + rend.ptDbg) + (rend.relDbg.isEmpty() ? "" : "\n" + rend.relDbg) + (rend.scDbg.isEmpty() ? "" : "\n" + rend.scDbg) + (rend.zDbg.isEmpty() ? "" : "\n" + rend.zDbg) + (rend.mnDbg.isEmpty() ? "" : "\n" + rend.mnDbg) + (rend.swDbg.isEmpty() ? "" : "\n" + rend.swDbg) + (VirtualBrowser.dbg.isEmpty() ? "" : "\n" + VirtualBrowser.dbg) + (voice != null && voice.isOn() ? "\n🎙 " + voiceMsg + (heard.isEmpty() ? "" : "\n听到：" + heard) : "")));
                } else hud.setText("");
            }
            ui.postDelayed(this, 500);
        }
    };

    // ---- why did the app close last time? (no computer to read logcat: it is kept here and shown on the screen for a while after the next start)
    private volatile String lastExit = "";
    private void installCrashLog() {
        try {
            final android.content.SharedPreferences sp = getSharedPreferences("pxr_crash", MODE_PRIVATE);
            StringBuilder sb = new StringBuilder();
            String j = sp.getString("java", "");
            if (!j.isEmpty()) { sb.append("上次崩溃 (java)：").append(j); sp.edit().remove("java").apply(); }
            try {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
                    java.util.List<android.app.ApplicationExitInfo> l = am.getHistoricalProcessExitReasons(getPackageName(), 0, 1);
                    if (l != null && !l.isEmpty()) {
                        android.app.ApplicationExitInfo x = l.get(0);
                        long seen = sp.getLong("exitSeen", 0L);
                        if (x.getTimestamp() != seen) {
                            sp.edit().putLong("exitSeen", x.getTimestamp()).apply();
                            int r = x.getReason();
                            String nm = r == 1 ? "自行退出" : r == 2 ? "系统强制关闭 (SIGNAL)" : r == 3 ? "内存不足被系统关闭 (LOW_MEMORY)" : r == 4 ? "java crash" : r == 5 ? "native crash" : r == 6 ? "ANR（无响应）" : r == 7 ? "应用启动失败" : r == 8 ? "权限变更" : r == 9 ? "资源超限" : r == 10 ? "用户主动关闭" : r == 11 ? "用户强制停止" : r == 12 ? "依赖进程死亡" : r == 13 ? "系统其他原因关闭 (OTHER：通常是系统的内存管理器)" : r == 14 ? "被冻结 (FREEZER)" : "reason " + r;
                            if (sb.length() > 0) sb.append("\n");
                            sb.append("上次关闭原因：").append(nm).append(" | ").append(x.getDescription()).append(" | 占用内存 ").append(x.getRss() / 1048576L).append(" MB");
                        }
                    }
                }
            } catch (Throwable ignored) { }
            String stS = sp.getString("state", ""); sp.edit().remove("state").putInt("trim", 0).apply();
            if (!stS.isEmpty() && sb.length() > 0) sb.append("\n那次关闭之前：").append(stS);
            lastExit = sb.toString();
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((th, e) -> {
                try {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    e.printStackTrace(new java.io.PrintWriter(sw));
                    String st = sw.toString();
                    if (st.length() > 700) st = st.substring(0, 700);
                    sp.edit().putString("java", "thread " + th.getName() + " | " + st).commit();
                } catch (Throwable ignored) { }
                if (prev != null) prev.uncaughtException(th, e);
            });
        } catch (Throwable ignored) { }
    }
        private String visStr() {
        if (!vis.on) return "\n画面防漂移：关";
        return String.format(java.util.Locale.US, "\n画面防漂移：%s | 使用点数 %d | 剩余偏差 %+.2f°/秒 | 传感器漂移学习 %+.2f°/秒 | 总修正 %+.2f° %s", vis.good ? "生效中" : "等待画面稳定", motion.resUsed, Math.toDegrees(vis.lastRate), Math.toDegrees(vis.biasRate), Math.toDegrees(vis.adj()), vis.note);
    }
    private long lagSavedMs = 0L; private float lagSaved = 0f;
    private String rollStr() {                                 // how far the phone is tilted sideways from the true vertical (from gravity), to tell a real tilt from a wrong one
        float[] m = rend.rotCopy();
        if (m == null || m.length < 16) return "";
        double hl = Math.hypot(m[8], m[9]);
        if (hl < 0.25) return "\n机身倾斜：仰角或俯角接近极限，无法测量";
        return String.format(java.util.Locale.US, "\n相对真实垂直的倾斜 %+.1f° (+ = 世界顺时针转, − = 逆时针) | 仰角 %+.0f°", Math.toDegrees(Math.atan2(m[8], m[9])), Math.toDegrees(Math.asin(Math.max(-1.0, Math.min(1.0, -m[10])))));
    }
    private String fovStr() {                                  // (v3.231) the camera's field of view the phone reports, the scale for the windows, and what is drawn with
        float c = rend.dbgHfCam, u = rend.dbgHfUse;
        if (c <= 0f) return "";
        return String.format(java.util.Locale.US, "\n摄像头视角 %.0f° | UI 缩放 %.2f → 采用 %.0f°", c, rend.uiFov, u);
    }
    private String lagStr() {
        NvLagTune t = motion.tune;
        if (!t.on) return "\n摄像头-陀螺仪时间校准：关";
        long now = System.currentTimeMillis();
        if (now - lagSavedMs > 10000 && Math.abs(t.offMs - lagSaved) >= 1.0 && !t.isDead()) {          // keep what it found for the next time
            lagSavedMs = now; lagSaved = (float) t.offMs;
            try { getSharedPreferences("pxr_3d", MODE_PRIVATE).edit().putFloat("camOff", lagSaved).apply(); } catch (Throwable ignored) { }
        }
        return String.format(java.util.Locale.US, "\n摄像头-陀螺仪时间校准：%s | 画面比标称时间更旧 %+.0f ms | 最近偏差 %+.0f ms | 轮次 %d %s", t.isDead() ? "自动关闭" : t.good ? "生效中" : "等待转头", t.offMs, t.lastE, t.batches, t.note);
    }
    private void loadLag() {
        try { motion.tune.offMs = Math.max(-NvLagTune.MAX_OFF, Math.min(NvLagTune.MAX_OFF, getSharedPreferences("pxr_3d", MODE_PRIVATE).getFloat("camOff", 0f))); lagSaved = (float) motion.tune.offMs; } catch (Throwable ignored) { }
    }
    private String winStr() {                                  // where every window's middle is, seen from the middle of the screen (+ right, + up): to find out why a window is off to a side
        StringBuilder sb = new StringBuilder();
        try {
            for (VRRenderer.Win w : rend.wins) {
                if (!w.visible || w.rot == null) continue;
                if (sb.length() > 0) sb.append(" | ");
                String t = w.title == null || w.title.isEmpty() ? "?" : w.title;
                sb.append(t).append(String.format(java.util.Locale.US, " x%+.1f y%+.1f", w.yawA, w.pitchA)).append(w.settleUntil != 0L ? " [跟随头部]" : " [锁定]");
            }
        } catch (Throwable ignored) { }
        return sb.length() == 0 ? "" : "\n窗口(度)：" + sb + String.format(java.util.Locale.US, " | 附加旋转 %+.1f (保留朝向 %+.1f)\n传感器类型 %d 精度 %d | 头部转动 %.1f°/秒 | 慢速 %.2f°/秒 | %s", dbgYaw, dbgAdj, dbgType, dbgAcc, dbgTurn, dbgSlow, dbgLock ? "正在锁定朝向" : "未锁定朝向") + visStr() + lagStr() + fovStr() + rollStr() + h3Str();
    }
    private long memT = 0; private String memTxt = ""; private int memBase = -1; private long memBaseT = 0;
    private volatile boolean fgNow = true; private volatile int trimLvl = 0;
    @Override public void onTrimMemory(int level) {                // the system asks the app to use less memory: noted, so the next start can show it
        super.onTrimMemory(level);
        if (level > trimLvl) trimLvl = level;
        try { getSharedPreferences("pxr_crash", MODE_PRIVATE).edit().putInt("trim", trimLvl).apply(); } catch (Throwable ignored) { }
    }
    private void saveState(String mem) {                           // the state a little before the app closes (read at the next start)
        try { getSharedPreferences("pxr_crash", MODE_PRIVATE).edit().putString("state", mem + " | " + (fgNow ? "在前台" : "在后台") + " | trim " + trimLvl).apply(); } catch (Throwable ignored) { }
    }
    private String memStr() {                                      // every 10 s: how much memory the app really holds, split by kind, and how much it grew since the first minute
        long now = System.currentTimeMillis();
        if (now - memT < 10000 && !memTxt.isEmpty()) return memTxt;
        memT = now;
        try {
            android.os.Debug.MemoryInfo mi = new android.os.Debug.MemoryInfo();
            android.os.Debug.getMemoryInfo(mi);
            int tot = mi.getTotalPss() >> 10;
            int jv = parseKb(mi.getMemoryStat("summary.java-heap")) >> 10, nt = parseKb(mi.getMemoryStat("summary.native-heap")) >> 10, gr = parseKb(mi.getMemoryStat("summary.graphics")) >> 10;
            if (memBase < 0 && now - t0 > 60000) { memBase = tot; memBaseT = now; }
            String d = memBase < 0 ? " (以 1 分钟为基准)" : String.format(java.util.Locale.US, " (%+d MB / %d 分钟)", tot - memBase, (now - memBaseT) / 60000);
            memTxt = String.format(java.util.Locale.US, "总内存 %d MB | java %d 原生 %d 图形 %d%s", tot, jv, nt, gr, d);
            saveState("总内存 " + tot + " MB");
        } catch (Throwable e) { memTxt = "内存：无法读取"; }
        return memTxt;
    }
    private static int parseKb(String v) { try { return v == null ? 0 : Integer.parseInt(v.trim()); } catch (Throwable e) { return 0; } }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        installCrashLog();
        hands = new NvHands();
        cam = new NvCam(this, hands, this);
        cam.detPaceMs = 0;
        objOn = getSharedPreferences("pxr_obj", MODE_PRIVATE).getBoolean("on", true);      // 先默认开：“看到东西就框”是这台头显该有的默认样子
        cam.objOn = objOn;
        cam.objects.setModel(getSharedPreferences("pxr_obj", MODE_PRIVATE).getString("model", cam.objects.modelName()));
        eye = new NvEye(this);
        rend = new VRRenderer(this, cam);
        rend.eye = eye;
        rend.onKeysBtn = w -> {                                              // the keyboard button of the bar under every window: it types into THAT window
            if (wKeys.visible) { kbd.sink = null; rend.setVisible(wKeys, false, 0f, 0f); return; }
            if (w.c instanceof NvBrowser) { NvBrowser nb = (NvBrowser) w.c; if (nb.kbHost != null) { nb.kbHost.showKeyboard(nb.pageSink); return; } }
            if (w.c instanceof NvAppWin) { NvAppWin na = (NvAppWin) w.c; if (na.kbHost != null) { na.kbHost.showKeyboard(na.sink); return; } }
            rend.toggle(wKeys, 0f, kbPitch);
        };
        motion = new NvMotion();
        motion.rot = () -> rend.rotCopy();
        cam.motion = motion;
        rend.pose = new NvPoseMotion(motion);
        rend.motion = motion;
        loadPrefs();
        bootWebsOn = getSharedPreferences("phoenixxr_native", MODE_PRIVATE).getBoolean("bootWebs", true);
        mrOn = getSharedPreferences("phoenixxr_native", MODE_PRIVATE).getBoolean("mrOn", true);
        try { NvShizuku.init(); } catch (Throwable ignored) { }
        // Shizuku is running but this app is not allowed yet: ask once, so an app opened from the menu goes into a floating window
        ui.postDelayed(() -> { try { if (NvShizuku.alive() && !NvShizuku.granted()) NvShizuku.request(); } catch (Throwable ignored) { } }, 1500);

        rend.ui = menu;
        wMenu = rend.addWindow(menu, 1.1f);       // starts hidden: pinch thumb + middle finger and hold to bring it up
        wMenu.maxW = 1.1f;                         // the menu is the one window allowed to be wider than 0.85 m: it has to fill the view
        wMenu.noGhost = true; wMenu.anchor = true;                      // new windows prefer to sit right next to the main menu
        rend.onMenuPlace = this::saveMenuPlace;
        if (getIntent().getBooleanExtra("showMenu", false)) { wMenu.visible = true; menu.setOpen(true); rend.recenter = true; }
        loadMenuPlace();
        buildWindows();
        buildMenu();
        final NvSplash splash = new NvSplash();                          // the start-up animation: a window that shows for a few seconds and goes
        final VRRenderer.Win wSplash = rend.addWindow(splash, 0.9f); wSplash.noGhost = true; wSplash.noBar = true;
        rend.toggle(wSplash, 0f, 0f);
        ui.postDelayed(() -> { if (wSplash.visible) rend.toggle(wSplash, 0f, 0f); }, NvSplash.TOTAL_MS + 150);
        ui.postDelayed(this::restoreSession, NvSplash.TOTAL_MS + 900);    // 开场动画一结束就把上次的现场摆回来（没现场才用常用网页）
        for (int i = 0; i < 7; i++) winApply(i);
        gl = new GLSurfaceView(this);
        gl.setEGLContextClientVersion(2);
        gl.setPreserveEGLContextOnPause(false);
        gl.setRenderer(rend);
        gl.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        FrameLayout root = new FrameLayout(this);
        root.addView(gl);
        hud = new TextView(this);
        hud.setTextColor(Color.WHITE);
        hud.setTextSize(11);
        hud.setBackgroundColor(0x66000000);
        hud.setPadding(12, 4, 12, 4);
        root.addView(hud, new FrameLayout.LayoutParams(-2, -2));
        // 识读条：常驻在底下，只说一件事——系统现在认出了什么。手上没有反馈，动作就只能靠运气。
        ghud = new TextView(this);
        ghud.setTextColor(0xFFFFFFFF);
        ghud.setTextSize(13);
        ghud.setBackgroundColor(0x55000000);
        ghud.setPadding(20, 6, 20, 6);
        FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(-2, -2);
        glp.gravity = android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL;
        glp.bottomMargin = 28;
        root.addView(ghud, glp);
        ui.post(new Runnable() {
            @Override public void run() {
                String s = rend.gestShort;
                String o = objLine();
                if (o != null) s = (s == null || s.isEmpty()) ? o : s + " · " + o;
                if (s != null && !s.equals(ghudLast)) { ghudLast = s; ghud.setText(s); }
                ui.postDelayed(this, 100);
            }
        });
        setContentView(root);
        root.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                float x = e.getX() / v.getWidth(), y = e.getY() / v.getHeight();
                if (y < 0.25f) {
                    if (x < 0.33f) rend.stereo = !rend.stereo;
                    else if (x > 0.67f) rend.lens = (rend.lens + 1) % 4;
                    else hudOn = !hudOn;
                }
            }
            return true;
        });
        initVoice();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 7);
    }

    /**
     * A Bluetooth or USB keyboard types into whatever the on-screen keyboard is typing into. Every field in here is drawn by us, so
     * there is no text input the system could hand the keys to — the key events have to be carried across by hand. Without this the
     * keys land on nothing and not a single character shows up anywhere.
     */
    @Override public boolean dispatchKeyEvent(android.view.KeyEvent e) {
        if (kbd == null || wKeys == null) return super.dispatchKeyEvent(e);
        int code = e.getKeyCode();
        if (code == android.view.KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(e);      // leaving the app is not typing
        if ((code == android.view.KeyEvent.KEYCODE_SPACE && (e.isCtrlPressed() || e.isAltPressed()))
                || code == android.view.KeyEvent.KEYCODE_LANGUAGE_SWITCH) {   // the switch every desktop keyboard has
            if (e.getAction() == android.view.KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                if (!wKeys.visible) showWin(wKeys, 0f, kbPitch);
                kbd.toggleKbdCn();
                say(kbd.kbdCn() ? "中文拼音" : "英文");
            }
            return true;
        }
        int uc = e.getUnicodeChar();
        boolean typing = kbd.sink != null || wKeys.visible;
        android.util.Log.i("PhoenixXR", "key " + code + " uc=" + uc + " typing=" + typing + " act=" + e.getAction());
        if (e.getAction() == android.view.KeyEvent.ACTION_DOWN) dbg("key " + code + " uc=" + uc + " typing=" + typing + " cn=" + kbd.kbdCn());
        if (e.getAction() != android.view.KeyEvent.ACTION_DOWN) return typing && uc >= 32;
        if (!typing && uc < 32) return super.dispatchKeyEvent(e);   // arrows, function keys: they belong to the system
        if (!typing) showWin(wKeys, 0f, kbPitch);                   // a real keyboard woke up: put its text line on screen first
        if (code == android.view.KeyEvent.KEYCODE_DEL) { if (!kbd.backPy()) kbd.back(); dbg("DEL -> " + kbd.text() + " | " + kbd.candText()); return true; }
        if (code == android.view.KeyEvent.KEYCODE_ENTER || code == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (e.getRepeatCount() == 0 && !kbd.flushPy()) { if (kbd.sink != null) kbd.sink.onEnter(kbd.text()); else kbd.keyIn("\n"); }
            return true;
        }
        if (uc >= 32) {
            String s = new String(Character.toChars(uc));
            if (s.length() == 1) {
                char ch = s.charAt(0);
                if (kbd.digitKey(ch)) { dbg("pick " + ch + " -> " + kbd.text()); return true; }
                if (kbd.letterKey(ch)) { dbg("py " + kbd.candText() + " text=" + kbd.text()); return true; }
            }
            if (!kbd.flushPy()) kbd.keyIn(s);      // a space or a symbol finishes the pinyin that came before it
            dbg("in [" + s + "] -> " + kbd.text() + " | " + kbd.candText());
        }
        return true;
    }


    /** this phone writes no logcat, so the keys go to a file that can be pulled off the device */
    private static java.io.BufferedWriter dbgW;

    private void dbg(String s) {
        try {
            if (dbgW == null) {
                java.io.File f = new java.io.File(getExternalFilesDir(null), "keys.log");
                if (f.length() > 200000) f.delete();
                dbgW = new java.io.BufferedWriter(new java.io.FileWriter(f, true));
            }
            dbgW.write(new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(new java.util.Date()) + " " + s + "\n");
            dbgW.flush();
        } catch (Throwable ignored) { }
    }

    // small floating windows (start hidden; opened from the menu)
    private void buildWindows() {
        final java.text.SimpleDateFormat tf = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US);
        final java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("EEE d MMM", new java.util.Locale("th"));
        final NvPanel clock = new NvPanel(600, 300, "时钟 / 计时器");
        clock.refreshMs = 200;
        clock.body = (cv, p, w, h) -> {
            float u = h / 300f;
            p.setShader(null);
            p.setStyle(android.graphics.Paint.Style.FILL);
            p.setTextAlign(android.graphics.Paint.Align.CENTER);
            java.util.Date now = new java.util.Date();
            p.setColor(0xFFFFFFFF);
            p.setTextSize(66 * u);
            cv.drawText(tf.format(now), w / 2f, 112 * u, p);
            p.setColor(0xFFB8BEC8);
            p.setTextSize(20 * u);
            cv.drawText(df.format(now), w / 2f, 142 * u, p);
            long e = swAcc + (swRunning ? System.currentTimeMillis() - swStart : 0);
            p.setColor(0xFF9EE7F2);
            p.setTextSize(32 * u);
            cv.drawText(String.format(java.util.Locale.US, "%02d:%02d.%d", e / 60000, (e / 1000) % 60, (e / 100) % 10), w / 2f, 182 * u, p);
        };
        clock.add(new NvUi.Btn("", () -> swRunning ? "⏸ 暂停" : "▶ 开始", null, () -> swRunning, 0, 0, () -> {
            long n = System.currentTimeMillis();
            if (swRunning) { swAcc += n - swStart; swRunning = false; } else { swStart = n; swRunning = true; }
        }), 40, 198, 250, 52);
        clock.add(new NvUi.Btn("", () -> "↺ 重置", null, null, 0, 0, () -> { swRunning = false; swAcc = 0; }), 310, 198, 250, 52);
        wClock = rend.addWindow(clock, 0.55f);
        clock.onClose = () -> rend.setVisible(wClock, false, 0f, 0f);
        wClock.title = "时钟"; wClock.onClose = clock.onClose;

        final NvPanel stats = new NvPanel(560, 300, "系统状态");
        stats.refreshMs = 500;
        stats.body = (cv, p, w, h) -> {
            float u = h / 300f;
            p.setShader(null);
            p.setStyle(android.graphics.Paint.Style.FILL);
            p.setTextAlign(android.graphics.Paint.Align.LEFT);
            p.setColor(0xFFFFFFFF);
            p.setTextSize(21 * u);
            String[] ln = {
                String.format("绘制 %.0f fps   摄像头 %.0f fps", rend.fps, cam.camFps),
                String.format("手部检测 %.0f 次/秒   模型 %.0f ms", cam.detHz, hands.inferMs),
                String.format("画面转换 %.0f ms   间隔 %d ms", cam.convMs, cam.detPaceMs),
                String.format("预测提前 %.0f ms", rend.predMs),
                err.isEmpty() ? "没有错误" : "! " + err};
            for (int i = 0; i < ln.length; i++) cv.drawText(ln[i], 30 * u, (86 + i * 36) * u, p);
        };
        wStats = rend.addWindow(stats, 0.55f);
        stats.onClose = () -> rend.setVisible(wStats, false, 0f, 0f);
        wStats.title = "状态"; wStats.onClose = stats.onClose;

        final NvFruit fruitGame = new NvFruit();
        wFruit = rend.addWindow(fruitGame, 1.0f);
        fruitGame.onClose = () -> rend.setVisible(wFruit, false, 0f, 0f);
        wFruit.title = "切水果游戏"; wFruit.onClose = fruitGame.onClose;
        wFruit.game = true;

        final NvSword3D sword3 = new NvSword3D();
        wSword3 = rend.addWindow(sword3, 0.42f);
        sword3.onClose = () -> rend.setVisible(wSword3, false, 0f, 0f);
        wSword3.title = "3D 剑术游戏"; wSword3.onClose = sword3.onClose;
        rend.world3 = sword3; rend.world3Win = wSword3; wSword3.game = true;
        sword3o = sword3;

        gunWorld = new NvGunWorld();
        gunWorld.handMode = true;                                     // the gun lives in your hands (two hands are looked for while this game is open)
        gunWin = new NvGunWindow(gunWorld);
        wGun = rend.addWindow(gunWin, 0.46f);
        gunWin.onClose = () -> closeGun();
        wGun.title = "FPS 射击游戏"; wGun.onClose = gunWin.onClose; wGun.game = true;

        final NvKeyboard kb = new NvKeyboard(this);
        kb.copier = s -> runOnUiThread(() -> {
            try {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("phoenixxr", s));
            } catch (Throwable ignored) { }
        });
        wKeys = rend.addWindow(kb, 0.80f); wKeys.noGhost = true;
        kbd = kb;
        kb.onClose = () -> { kb.sink = null; rend.setVisible(wKeys, false, 0f, 0f); };
        kb.onMic = this::dictateOnce;
        wKeys.noBar = true; wKeys.lowDock = true;

        settings = new NvSettings();
        wSet = rend.addWindow(settings, 1.5f);
        rend.onPalmSettings = () -> rend.toggle(wSet, 0f, 5f);
        // a click that really landed on something: one short buzz. Inside the box you cannot see the small ripple, but the hand feels this.
        rend.onTap = () -> runOnUiThread(() -> {
            try { getWindow().getDecorView().performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); } catch (Throwable ignored) { }
        });
        wSet.showInCinema = true;
        settings.onClose = () -> rend.setVisible(wSet, false, 0f, 0f);
        wSet.title = "设置"; wSet.onClose = settings.onClose;

        // gallery, 360 viewer and cinema
        video = new NvVideo(this);
        wVideo = rend.addWindow(video, 1.7f); wVideo.noGhost = true;
        wVideo.showInCinema = true; wKeys.showInCinema = true;
        video.onClose = () -> { video.release(); rend.setVisible(wVideo, false, 0f, 0f); rend.cinema = false; };
        wVideo.noBar = true;
        media = new NvMedia(this);
        wMedia = rend.addWindow(media, 1.3f);
        wMedia.showInCinema = true;
        media.onClose = () -> { rend.setPano(null); media.panoOn = false; rend.setVisible(wMedia, false, 0f, 0f); };
        wMedia.title = "相册"; wMedia.onClose = media.onClose;
        media.host = new NvMedia.Host() {
            @Override public void onPano(final android.net.Uri u) {
                if (rend.panoActive()) { rend.setPano(null); media.panoOn = false; return; }
                media.panoOn = true;                                       // button shows "exit" while it loads
                bgIo.execute(() -> {
                    android.graphics.Bitmap b = media.decode(u, 4096);
                    if (b == null) { media.panoOn = false; return; }
                    rend.setPano(b);
                });
            }
            @Override public void onVideo(android.net.Uri u) {
                rend.setPano(null); media.panoOn = false;
                video.open(u);
                rend.cinema = true;                                       // the room goes dark: only the screen (and the menu) stay
                rend.setVisible(wVideo, true, 0f, 4f);
                rend.recenter = true;
                rend.setVisible(wMedia, false, 0f, 0f);                   // the cinema takes the place of the gallery
            }
        };
    }

    // ---- permission to read the phone's pictures and videos (asked once, with the phone in the hand) ----
    private String[] mediaPerms() {
        return android.os.Build.VERSION.SDK_INT >= 33
                ? new String[]{Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO}
                : new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
    }

    private boolean hasMediaPerm() {
        for (String s : mediaPerms()) if (checkSelfPermission(s) == PackageManager.PERMISSION_GRANTED) return true;   // "some photos only" on newer Android still counts
        return false;
    }

    private void openGallery() {
        if (!hasMediaPerm()) {
            menu.toast("摘下头显，在屏幕上点允许");
            runOnUiThread(() -> requestPermissions(mediaPerms(), 77));
            return;
        }
        if (!media.isLoaded()) media.reload();
        rend.setVisible(wMedia, true, 0f, 0f);
    }

    private NvBrowser browserSlot(final int i) {
        if (brs[i] != null) return brs[i];
        final NvBrowser b = new NvBrowser(this, ui);
        // a page on a phone is upright: the window is a tall one (width chosen so it is one comfortable column in front of the eyes)
        final VRRenderer.Win w = rend.addWindow(b, 0.46f);
        b.kbHost = s -> openKeyboardAt(s, w);
        // a video page needs the wide shape: the window grows to a screen-sized one and comes back in front of the eyes
        b.onRelayout = () -> { w.wantScale = b.landscape() ? 1.6f : 0f; if (w.visible) w.placeReq = true; };
        // 工具栏收起/亮出只是窗口矮了一截：大小是主人调好的，这里不许碰 wantScale
        // 画面高度跟着画布走（画的地方每帧读 bm 的宽高比），这里绝不能再 placeReq——那会把窗口重新摆回眼前、顺手把 scale 重置成默认大小
        b.onChrome = () -> { };
        w.showInCinema = true;
        bws[i] = w; winApply(7 + i);
        b.onClose = () -> { b.close(); rend.setVisible(w, false, 0f, 0f); if (kbd != null) kbd.sink = null; scheduleSaveSession(); };
        w.title = "浏览器"; w.titleFn = () -> b.pageTitle(); w.onClose = b.onClose; w.onBack = () -> b.nav("back");
        b.onNewWindow = () -> openBrowser(-1);
        brs[i] = b; bws[i] = w;
        return b;
    }

    /** where the next browser window goes: beside the ones already on screen, never on top of one */
    private float webSlotYaw() {
        int used = 0;
        for (int k = 0; k < brs.length; k++) if (bws[k] != null && bws[k].visible && !bws[k].placeReq) used++;
        return WEBSLOT[Math.min(used, WEBSLOT.length - 1)];
    }

    /** a web window goes up in one move: it stands there for real (no see-through trial, no second click) */
    private void showWeb(int i) {
        rend.setVisible(bws[i], true, webSlotYaw(), 4f);
    }

    /** show browser window i (or the first free one when i < 0) */
    private void openBrowser(int want) {
        int i = want;
        if (i < 0) { for (int k = 0; k < brs.length; k++) if (bws[k] == null || !bws[k].visible) { i = k; break; } }
        if (i < 0) { menu.toast("最多打开 3 个浏览器窗口"); return; }
        NvBrowser b = browserSlot(i);
        showWeb(i);
        if (!b.isOpen()) b.open("https://cn.bing.com");
        b.setActive(true); b.setShown(true);
    }

    // Android does not let a normal app put another app's screen into its own window, so for the apps that have a website version
    // the floating browser opens that website instead. (package, address, name, icon)
    private static final String[][] WEB = {
        // 家里自己的服务（大白），自签证书 + 局域网：见 VirtualBrowser 里对私网的放行
        {"pxr.dabai.web", "https://192.168.31.144:8008/", "大白", "🤖"},
        {"tv.danmaku.bili", "https://www.bilibili.com", "哔哩哔哩", "📺"},
        {"com.bilibili.app.in", "https://www.bilibili.com", "哔哩哔哩", "📺"},
    };
    private static String webFor(String pkg) { for (String[] w : WEB) if (w[0].equals(pkg)) return w[1]; return null; }

    /** open a website in a floating browser window (a free one if there is one) */
    private void openWebFloating(String url) {
        int i = -1;
        for (int k = 0; k < brs.length; k++) if (bws[k] == null || !bws[k].visible) { i = k; break; }
        if (i < 0) i = 0;
        NvBrowser b = browserSlot(i);
        showWeb(i);
        if (!b.isOpen()) b.open(url); else b.navigate(url);
        b.setActive(true); b.setShown(true);
        menu.toast("已打开悬浮窗口");
    }

    /** WEB 里名字不同的前两个，开机就各自占一格摆出来：各有各的位置，不叠在一起 */
    private void openBootWebs() {
        if (!bootWebsOn || dead) return;
        final java.util.List<String> urls = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String[] w : WEB) if (seen.add(w[2]) && urls.size() < 2) urls.add(w[1]);
        for (int i = 0; i < urls.size(); i++) {
            final int n = i, idx = i;
            ui.postDelayed(() -> openWebSlot(idx, urls.get(n)), n * 900L);     // 错开一点：两个 WebView 同时起来会卡一下
        }
    }

    // 开机摆出来的两个：左右对称，各占一边，两个都看得全
    private static final float[] BOOT_YAW = {-17f, 26f};

    private void openWebSlot(int i, String url) {
        NvBrowser b = browserSlot(i);
        VRRenderer.Win w = bws[i];
        w.hasSaved = false;                                                // 开机这一次按 BOOT_YAW 摆，不用上次拖到的地方
        w.offPitch = 4f; w.wantScale = 0f; w.placeDist = 0f;
        rend.setVisible(w, true, BOOT_YAW[Math.min(i, BOOT_YAW.length - 1)], 4f);
        if (!b.isOpen()) b.open(url); else b.navigate(url);
        b.setActive(true); b.setShown(true);
        scheduleSaveSession();
    }

    // ---- 上次离开时的现场：哪几个网页窗口、各自停在哪一页、哪几个悬浮应用、各自摆在哪 ----
    // 进来时照着摆回去，不用每次重新开一遍。开关窗口时顺手记一笔，走到后台时再完整记一次。
    private boolean saveQueued = false;
    private int shizukuWaits = 0;

    private void saveSessionNow() {
        if (!NvSession.on(this)) return;
        final java.util.List<NvSession.Item> ws = new java.util.ArrayList<>(), as = new java.util.ArrayList<>();
        for (int i = 0; i < brs.length; i++) {
            VRRenderer.Win w = bws[i];
            if (brs[i] == null || w == null || !w.visible) continue;
            String u = brs[i].currentUrl();
            if (u.isEmpty() || u.startsWith("about:")) continue;              // 还没打开、只是空白页的那格不算现场
            NvSession.Item it = brs[i].snapshot(i);                            // 连滚到哪、视频第几秒、能退回几页一并存下
            if (w.userPlaced) { it.yaw = w.svYaw; it.pitch = w.svPitch; it.scale = w.svScale; it.dist = w.svDist; }   // 他亲手摆的：sv* 才是那份
            else { it.yaw = w.offYaw; it.pitch = w.offPitch; it.scale = w.scale; it.dist = w.dist; }                  // 没动过：记默认摆位
            ws.add(it);
        }
        for (int i = 0; i < aps.length; i++) {
            VRRenderer.Win w = aws[i];
            if (aps[i] == null || w == null || !w.visible || !aps[i].isOpen()) continue;
            NvSession.Item it = new NvSession.Item();
            it.slot = i; it.pkg = aps[i].pkg(); it.comp = aps[i].component(); it.name = aps[i].appLabel();
            if (w.userPlaced) { it.yaw = w.svYaw; it.pitch = w.svPitch; it.scale = w.svScale; it.dist = w.svDist; }
            else { it.yaw = w.offYaw; it.pitch = w.offPitch; it.scale = w.scale; it.dist = w.dist; }
            as.add(it);
        }
        if (ws.isEmpty() && as.isEmpty() && !anyWindowReady()) return;     // 空手而归不动盘：留着上次的现场
        NvSession.save(this, ws, as);
    }

    /** 启动途中窗口还没建起来，这时 onPause 存的“空”不是用户把窗口关光了，别拿它抹掉上次的现场 */
    private boolean anyWindowReady() {
        for (int i = 0; i < brs.length; i++) if (brs[i] != null) return true;
        for (int i = 0; i < aps.length; i++) if (aps[i] != null) return true;
        return false;
    }

    private void dlog(String s) {
        try {
            java.io.File f = new java.io.File(getExternalFilesDir(null), "nvdbg.log");
            if (f.length() > 400_000L) return;
            try (java.io.FileWriter w = new java.io.FileWriter(f, true)) { w.write(s + "\n"); }
        } catch (Throwable ignored) { }
    }

    /** 窗口一开一关就记下，进程被系统杀掉也留得下（攒 0.7 秒再写，不每次动盘） */
    private void scheduleSaveSession() {
        if (saveQueued || dead) return;
        saveQueued = true;
        ui.postDelayed(() -> { saveQueued = false; saveSessionNow(); }, 700);
    }

    /** 启动时先看上次留了什么：有就摆回来，没有才用「常用网页」那一套 */
    private void restoreSession() {
        if (dead) return;
        dlog("会话：检查 开关=" + NvSession.on(this) + " 网页=" + NvSession.webs(this).size() + " 应用=" + NvSession.apps(this).size());
        if (!NvSession.on(this)) { openBootWebs(); return; }
        final java.util.List<NvSession.Item> ws = NvSession.webs(this), as = NvSession.apps(this);
        if (ws.isEmpty() && as.isEmpty()) { openBootWebs(); return; }
        for (int i = 0; i < ws.size(); i++) {
            final NvSession.Item it = ws.get(i);
            ui.postDelayed(() -> restoreWeb(it), i * 900L);               // 错开：几个 WebView 同时起来会卡一下
        }
        restoreApps(as, 0);
    }

    private void restoreWeb(NvSession.Item it) {
        if (dead) return;
        final int i = Math.max(0, Math.min(brs.length - 1, it.slot));
        NvBrowser b = browserSlot(i);
        VRRenderer.Win w = bws[i];
        w.hasSaved = false; w.offPitch = it.pitch;
        rend.setVisible(w, true, it.yaw, it.pitch);
        if (it.scale > 0f) w.wantScale = it.scale;          // 必须在 setVisible 之后：那次调用会把 wantScale 归零
        if (it.dist > 0f) w.placeDist = it.dist;
        w.svYaw = it.yaw; w.svPitch = it.pitch;                  // 恢复出来的就是他的布置：sv* 对齐，否则下次保存又退回旧值
        if (it.scale > 0f) w.svScale = it.scale;
        if (it.dist > 0f) w.svDist = it.dist;
        w.userPlaced = true;
        b.restore(it);                                                     // 照着现场重开：返回栈 / 滚动 / 视频进度一起摆回
        b.setActive(true); b.setShown(true);
    }

    /** 悬浮应用要等 Shizuku 起来才开得动：先等着，等不到就跳过（别为了恢复把它卡住） */
    private void restoreApps(final java.util.List<NvSession.Item> as, final int n) {
        if (dead || n >= as.size()) return;
        if (!NvShizuku.ready()) {
            if (shizukuWaits++ < 20) ui.postDelayed(() -> restoreApps(as, n), 500);
            return;
        }
        final NvSession.Item it = as.get(n);
        ui.postDelayed(() -> {
            if (dead) return;
            if (installed(it.pkg)) {
                final int i = Math.max(0, Math.min(aps.length - 1, it.slot));
                NvAppWin a = appSlot(i);
                rend.setVisible(aws[i], true, it.yaw, it.pitch);
                if (it.scale > 0f) aws[i].wantScale = it.scale;
                if (it.dist > 0f) aws[i].placeDist = it.dist;
                aws[i].svYaw = it.yaw; aws[i].svPitch = it.pitch;
                if (it.scale > 0f) aws[i].svScale = it.scale;
                if (it.dist > 0f) aws[i].svDist = it.dist;
                aws[i].userPlaced = true;
                a.open(it.pkg, it.comp, it.name);
                a.setActive(true);
            }
            restoreApps(as, n + 1);
        }, n * 900L);
    }

    private boolean installed(String pkg) {
        try { getPackageManager().getPackageInfo(pkg, 0); return true; } catch (Throwable t) { return false; }
    }

    // ---- real apps in floating windows (through Shizuku) ----
    private final NvAppWin[] aps = new NvAppWin[2];
    private final VRRenderer.Win[] aws = new VRRenderer.Win[2];
    private static final float[] AYAW = {0f, 50f};

    private NvAppWin appSlot(final int i) {
        if (aps[i] != null) return aps[i];
        final NvAppWin a = new NvAppWin(this, ui);
        final VRRenderer.Win w = rend.addWindow(a, 1.25f);
        a.kbHost = s -> openKeyboardAt(s, w);
        w.showInCinema = true;
        aws[i] = w; winApply(10 + i);
        a.onClose = () -> { a.close(); rend.setVisible(w, false, 0f, 0f); if (kbd != null) kbd.sink = null; scheduleSaveSession(); };
        w.title = "应用"; w.onClose = a.onClose;
        aps[i] = a;
        return a;
    }

    /** open an installed app inside a floating window; false = Shizuku is not ready, nothing was done */
    private boolean openRealApp(String pkg, String comp, String name) {
        if (!NvShizuku.ready()) return false;
        int i = -1;
        for (int k = 0; k < aps.length; k++) if (aps[k] != null && aps[k].isOpen() && pkg.equals(aps[k].pkg())) { i = k; break; }      // already open: bring it up again
        if (i < 0) for (int k = 0; k < aps.length; k++) if (aws[k] == null || !aws[k].visible) { i = k; break; }
        if (i < 0) { menu.toast("最多打开 2 个悬浮应用"); return true; }
        NvAppWin a = appSlot(i);
        rend.setVisible(aws[i], true, AYAW[i], 0f);
        a.open(pkg, comp, name);
        a.setActive(true);
        menu.toast("正在打开 " + name);
        scheduleSaveSession();
        return true;
    }

    private int browsersShown() { int n = 0; for (VRRenderer.Win w : bws) if (w != null && w.visible) n++; return n; }

    // ================= settings window =================
    private void refreshGlass() {
        menu.markDirty();
        for (VRRenderer.Win w : rend.wins) w.c.markDirty();
    }

    // ================= built-in guide (the app has no manual and the switches are hard to guess) =================
    private static final String GUIDE =
        "Phoenix XR 使用指南（在手机屏幕上看，先摘下盒子）\n\n" +
        "【一、五个动作，一个动作管一件事，跟刷手机一样】\n" +
        "· 移动手 → 鼠标箭头跟着走，箭头尖就是你在指的地方。\n" +
        "· 停住不动 → 点击（箭头外面那圈绿环填满就是点了一下）。\n" +
        "· 手掌摊平、四指并拢、上下滑 → 滚页面，跟手指贴在屏幕上滑一样，内容跟着手走。\n" +
        "· 两只手都伸出食指，拉开或收拢 → 窗口放大 / 缩小（就是手机上两指缩放）。\n" +
        "· 捏合（拇指碰食指）→ 只在窗口边缘 / 圆角上抓窗口，停在别处捏合什么也不会发生。\n" +
        "· 握拳（四指全收）→ 指针在窗口边上时把窗口拖走。\n" +
        "两只手都在画面里 = 你是认真的，点击等待自动缩到四分之一（约 0.3 秒），不用等一秒。\n" +
        "手上不叠任何骨架和形状，只有一个箭头，观感干净。\n" +
        "出了偏差照这个顺序改（第 6、7 条最容易碰）：\n" +
        "1. 想滚动结果窗口被拖走 → 看「抓窗口边缘」是不是「仅握拳」（默认就是）。\n" +
        "2. 一动手指就误点 → 「新版捏合点击」往大调，或直接关掉（用原来的固定阈值）。\n" +
        "3. 总是点不上 → 「用握拳/指向手势点击」改成「只需伸出（保持指向）」。别用默认的「轻点」，那个要往前推一下才算，推的时候手在动，更容易偏。\n" +
        "4. 两种点击同时开着会打架 → 要么靠捏合，要么靠指向，把另一个关掉。\n" +
        "5. 拖窗口：指针移到窗口边缘（线条会发亮）再握拳；拖窗口下方那条栏也可以，捏合即可。缩放只在窗口右下角，捏合后拉远拉近。\n" +
        "6. 手掌滑了页面不动 → 先看设置里「手掌滑动滚动」有没有开；手要摊平、四指并拢，张开五指是不算的。\n" +
        "7. 双手缩放不动 → 两只手的食指都伸出来，你正看着哪个窗口就缩放哪个（不用先把箭头指上去）；「手部识别」和「双手缩放」默认就是开的。\n" +
        "8. 缩放时被点掉东西 → 不会：两只手在拉的时候点击是关掉的。\n\n" +
        "【二、怎么点击：一个鼠标箭头，停住就算点】\n" +
        "指针就是一个鼠标箭头，箭头尖就是你指的地方。把箭头移到要点的东西上（离按钮近一点也算点到了），手停一下，箭头外面那圈绿环填满 = 点了一下（默认 0.8 秒）。\n" +
        "点完停一下就能再点，不用把箭头移开。\n" +
        "整个应用就这几件事，一个动作管一件事，不抢：停留 = 点击；捏合 = 在东西上也是点击、在窗口边和圆角上是抓窗口；手掌上下滑 = 滚动；双手食指拉开 = 缩放。\n" +
        "键盘例外：按键上捏一下立刻打，也可以停留 0.55 秒打——键盘上这两种都不会碰到别的东西。\n" +
        "想换回老办法：设置 → VR → 关掉「鼠标式点击」，点击就回到捏合。\n\n" +
        "【三、点不准 / 太快太慢，按顺序调这三项】\n" +
        "1. 「停留多久算点击」：嫌慢调 0.8 秒，嫌误点调 2.0 秒。\n" +
        "2. 「指针位置」→ 选「食指尖（由关节推算）」，比默认「按真实像素」稳。\n" +
        "3. 「挥手时防误点」→ 保持打开。\n" +
        "箭头想画成小圆点：设置 → VR → 关掉「指针画成鼠标箭头」。\n\n" +
        "【四、戴盒子晃眼、重影】\n" +
        "按这个顺序调，一次只调一项：\n" +
        "1. 「修正重影（向鼻梁方向靠）」← 重影的主要开关。左右两个画面叠不成一个就往同一个方向继续加，一档 0.03。\n" +
        "2. 「镜片（曲率补偿）」轻/中/强，配合你盒子的镜片曲率。\n" +
        "3. 「单眼视场角」默认 80 度，视野边缘变形就调小，画面太窄就调大。\n" +
        "4. 「修正红/蓝边缘」画面边缘有彩边时微调。\n" +
        "5. 「摄像头画面延迟」转头时画面跟不上就加，超前了就减。\n\n" +
        "【五、手识别丢了 / 抖】\n" +
        "「稳定手骨架」保持打开，并做一次学习：张开手掌朝向镜头保持一秒，让它记住你的手指长度。\n" +
        "手太远识别不到就调大「手部识别距离」；画面里有人乱入就打开「只识别使用者本人的手」。\n" +
        "天暗时打开「暗光增强」。\n\n" +
        "【六、屏幕上那堆数字是什么】\n" +
        "那是调试信息，已经默认关掉了。想开：点屏幕顶部正中间，或设置里的「屏幕上的数字」。\n" +
        "绘制 = 每秒画多少帧；检测 Hz = 每秒做多少次手部识别；模型 ms = 一次识别花多少毫秒。\n\n" +
        "【七、菜单怎么开】\n" +
        "默认手势：张开手掌、把拇指折进掌心，保持一下。想换就在「菜单手势」里改。\n" +
        "设置窗口在菜单里，每一项都是点一下切换，两侧箭头是微调。\n\n" +
        "【八、打字：中文九键 + 说话】\n" +
        "九键：键上大字是字母（abc=2、def=3…），右下角小数字是它的号。按完拼音，最上面一行出候选，捏候选上屏。\n" +
        "⌫ 先删拼音，拼音删完才删正文；0 是空格。「中/EN」在候选行最右边：点一次英文，再点泰语，再点回中文。\n" +
        "不想打字就捏底行红色的 🎤「说话」：直接说一句，说完自己上屏，不用唤醒词。识中文/英文在设置「识别语言」里。\n" +
        "整块键盘看不见/点不到：设置 →「键盘高低」调一档看一次，调到整个键盘都在画面里为止（太低的话手也不在摄像头画面里，那就完全按不了）。";

    private void showGuide() {
        runOnUiThread(() -> {
            try {
                android.widget.ScrollView sv = new android.widget.ScrollView(this);
                android.widget.TextView tv = new android.widget.TextView(this);
                tv.setText(GUIDE);
                tv.setTextSize(13f);
                tv.setTextColor(0xFFFFFFFF);
                tv.setBackgroundColor(0xFF101418);
                tv.setPadding(40, 32, 40, 32);
                tv.setTextIsSelectable(true);
                sv.setBackgroundColor(0xFF101418);
                sv.addView(tv);
                new android.app.AlertDialog.Builder(this)
                        .setTitle("Phoenix XR 使用指南")
                        .setView(sv)
                        .setPositiveButton("知道了", null)
                        .show();
            } catch (Throwable t) { menu.toast("打不开指南：" + t); }
        });
    }

    private void buildSettings() {
        final NvSettings s = settings;
        s.cat("","开始");
        s.cycle("📖", "使用指南（不知道怎么用就点这里）", () -> "点我打开", () -> showGuide());
        s.toggle("🌐", "启动就打开常用网页应用（大白 + 哔哩哔哩，直接摆在眼前）", () -> bootWebsOn, () -> {
            bootWebsOn = !bootWebsOn;
            getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit().putBoolean("bootWebs", bootWebsOn).apply();
        });
        s.toggle("🕘", "记住离开时的窗口（网页 + 悬浮应用，下次进来自动摆回原处）", () -> NvSession.on(this), () -> {
            NvSession.setOn(this, !NvSession.on(this));
            NvSession.save(this, new java.util.ArrayList<NvSession.Item>(), new java.util.ArrayList<NvSession.Item>());
        });
        s.cat("","Hands");
        s.toggle("✋", "手势预测（跟得上手）", () -> rend.predict, () -> rend.predict = !rend.predict);
        s.cycle("🔍", "手部识别分辨率", () -> cam.detW + " px" + (cam.detW <= 320 ? "（快）" : cam.detW >= 640 ? "（最精确）" : ""), () -> cam.detW = cam.detW <= 320 ? 480 : (cam.detW <= 480 ? 640 : 320));
        s.cycle("🙌", "识别手数", () -> cam.handsN == 2 ? "双手（推荐：能缩放、点击更快）" : "单手（省性能）", () -> cam.handsN = cam.handsN == 2 ? 1 : 2);
        s.toggle("🎞", "模型间隔中跟随手（减少延迟）", () -> cam.flowOn, () -> cam.flowOn = !cam.flowOn);
        s.toggle("🤏", "模型间隔中跟随指尖（捏合响应更快）", () -> cam.tipsOn, () -> cam.tipsOn = !cam.tipsOn);
        s.toggle("🙋", "只识别使用者本人的手（忽略远处别人的手）", () -> hands.onlyMine, () -> hands.onlyMine = !hands.onlyMine);
        s.cycle("", "手部识别距离", () -> String.format("%.1f 米", hands.maxDistM), () -> hands.maxDistM = hands.maxDistM < 0.7f ? 0.85f : hands.maxDistM < 0.9f ? 1.1f : hands.maxDistM < 1.2f ? 1.5f : 0.6f);
        s.toggle("", "锁定使用者本人的手（画面中持续 1 秒后才算，别处新出现的手不接收）", () -> hands.lockMine, () -> hands.lockMine = !hands.lockMine);
        s.toggle("🖐", "左手掌菜单（张开左手掌，用右手食指点击图标）", () -> rend.palmMenu, () -> rend.palmMenu = !rend.palmMenu);
        s.toggle("🦴", "稳定手骨架（学习你的手指长度：不拉伸、抖动小、不易丢失）", () -> cam.rigOn, () -> { cam.rigOn = !cam.rigOn; saveRig(); });
        s.cycle("📏", "手骨架：学习中", () -> cam.rig.isLearned() ? "已学习（点击重新学习）" : "张开手掌朝向镜头保持 " + Math.round(cam.rig.progress() * 100f) + "%", () -> { cam.rig.resetLearning(); rigSaved = false; saveRig(); });
        s.cycle("🎯", "指针位置", () -> rend.curAnchor == 0 ? "拇指与食指之间" : rend.curAnchor == 1 ? "食指尖（原始）" : rend.curAnchor == 2 ? "食指尖（由关节推算）" : "食指尖（按真实像素）", () -> rend.curAnchor = (rend.curAnchor + 1) % 4);
        s.cycle("📋", "菜单手势", () -> rend.menuGest == 0 ? "在镜头前握拳保持" : rend.menuGest == 2 ? "张开手掌、拇指折进掌心，保持" : "拇指+中指捏合保持", () -> rend.menuGest = (rend.menuGest + 1) % 3);
        s.cycle("🤏", "新版捏合点击 (指针在按钮上时，拇指和食指稍微靠近就点击，不用捏到贴住)", () -> rend.relShrink < 0.01f ? "关 (用原来的固定阈值)" : "收缩仅 " + Math.round(rend.relShrink * 100f) + "% 即点击 (越小越灵敏)", () -> rend.relShrink = rend.relShrink < 0.01f ? 0.20f : rend.relShrink < 0.25f ? 0.30f : rend.relShrink < 0.35f ? 0.40f : rend.relShrink < 0.45f ? 0.50f : 0f);
        s.toggle("✋", "手掌滑动滚动 (四指并拢摊平、手上下滑 = 滚页面，跟刷手机一样)", () -> rend.scrollPose, () -> rend.scrollPose = !rend.scrollPose);
        s.toggle("🔍", "双手手势 (两食指分合 = 放大/缩小；两手同向一起挪 = 搬动窗口)", () -> rend.twoHandZoom, () -> { rend.twoHandZoom = !rend.twoHandZoom; rend.twoHandDrag = rend.twoHandZoom; });
        s.toggle("🎯", "靠近窗口下方栏：指针自动移到拇指与食指之间 (更容易点栏上的按钮)", () -> rend.barAnchor, () -> rend.barAnchor = !rend.barAnchor);
        s.toggle("🧊", "启动即用 3D 手（替代摄像头抠像，更省热）", () -> boot3d, () -> { boot3d = !boot3d; save3d(); });
        s.cycle("🫱", "主手（举起双手时）", () -> rend.mainHand == 0 ? "左手" : "右手", () -> rend.mainHand = rend.mainHand == 0 ? 1 : 0);
        s.toggle("✋", "伸手触摸（实验：手要伸到板面才点得到，手累。关着 = Vision Pro 那样隔空点，手放哪都行）", () -> rend.touchMode, () -> { rend.touchMode = !rend.touchMode; rend.resetPlace(); });
        s.step("📐", "窗口挂在身前多远（只在「伸手触摸」打开时有用）", () -> Math.round(rend.panelDist * 100f) + " cm",
                () -> { rend.panelDist = Math.max(0.32f, Math.round((rend.panelDist - 0.03f) * 100f) / 100f); rend.resetPlace(); },
                () -> { rend.panelDist = Math.min(0.65f, Math.round((rend.panelDist + 0.03f) * 100f) / 100f); rend.resetPlace(); });
        s.cycle("📏", "伸手检测（实时：你手在多远 / 板面多远 / 够不够到）", () -> rend.reachDbg, () -> { });
        s.action("🎯", "校准伸手距离（把手伸到窗口表面停一下，再点这里）", "校准", () -> { rend.calibrateReach(); menu.toast(rend.reachDbg); });
        s.cycle("🖐", "3D 手模型：样式", () -> Nv3DHands.STYLE_N[Math.max(0, Math.min(Nv3DHands.STYLE_N.length - 1, rend.h3.style))], () -> { rend.h3.style = (rend.h3.style + 1) % Nv3DHands.STYLE_N.length; save3d(); });
        s.cycle("🎨", "3D 手模型：颜色", () -> Nv3DHands.COLOR_N[Math.max(0, Math.min(Nv3DHands.COLOR_N.length - 1, rend.h3.color))], () -> { rend.h3.color = (rend.h3.color + 1) % Nv3DHands.COLOR_N.length; save3d(); });
        s.step("🔆", "3D 手模型：不透明度", () -> Math.round(rend.h3.opacity * 100f) + "%",
                () -> { rend.h3.opacity = Math.max(0.3f, Math.round((rend.h3.opacity - 0.1f) * 10f) / 10f); save3d(); },
                () -> { rend.h3.opacity = Math.min(1f, Math.round((rend.h3.opacity + 0.1f) * 10f) / 10f); save3d(); });
        s.step("☝", "3D 手模型：手指粗细", () -> Math.round(rend.h3.thick * 100f) + "%",
                () -> { rend.h3.thick = Math.max(0.7f, Math.round((rend.h3.thick - 0.1f) * 10f) / 10f); save3d(); },
                () -> { rend.h3.thick = Math.min(1.4f, Math.round((rend.h3.thick + 0.1f) * 10f) / 10f); save3d(); });
        s.toggle("🙈", "3D 手模型：开 3D 模式时隐藏摄像头的手部轮廓", () -> rend.h3.hideCam, () -> { rend.h3.hideCam = !rend.h3.hideCam; save3d(); });

        s.cat("","Performance");
        s.cycle("🌡", "发热 / 省电", () -> (eco == 0 ? "关" : eco == 1 ? "自动" : eco == 2 ? "省电 45 fps" : "省电优先 30 fps") + " • " + Math.round(tempC) + "°C" + (ecoLevel > 0 ? "（正在降速）" : ""), () -> eco = (eco + 1) % 4);
        s.toggle("🖼", "自动调整画面分辨率（更流畅）", () -> rend.autoRes, () -> rend.autoRes = !rend.autoRes);
        s.cycle("⚡", "快捷预设（流畅 / 发热）", () -> perfName(), () -> perfNext());
        s.cycle("🧠", "手部识别处理器", () -> cam.handsGpu ? "GPU（默认值）" : "CPU（画面卡就试这个）", () -> cam.handsGpu = !cam.handsGpu);

        s.cat("","Display");
        s.cycle("", "暗光增强", () -> cam.night == 0 ? "关" : cam.night == 1 ? "中" : "高", () -> { cam.setNight((cam.night + 1) % 3); rend.lift = cam.night == 0 ? 0f : cam.night == 1 ? 0.6f : 1.0f; });
        s.step("🪟", "面板不透明度", () -> Math.round(NvUi.glass * 100f / 255f) + " %",
                () -> { NvUi.glass = Math.max(0x40, NvUi.glass - 0x10); refreshGlass(); },
                () -> { NvUi.glass = Math.min(0xFF, NvUi.glass + 0x10); refreshGlass(); });
        s.cycle("🖱", "指针", () -> rend.cursorSz == 0 ? "小、淡" : rend.cursorSz == 1 ? "中" : "大", () -> rend.cursorSz = (rend.cursorSz + 1) % 3);
        s.cycle("🦴", "手骨架", () -> rend.skel == 0 ? "关" : rend.skel == 1 ? "骨架线" : rend.skel == 2 ? "玻璃手（描边 + 薄膜）" : rend.skel == 3 ? "边缘发光描边" : rend.skel == 4 ? "真实的手穿过窗口" : rend.skel == 5 ? "蓝色霓虹线，来自模型节点 (不抓像素)" : "柔和透明手，来自模型节点 (不抓像素)", () -> rend.skel = (rend.skel + 1) % 7);
        s.toggle("📊", "屏幕上的数字", () -> hudOn, () -> hudOn = !hudOn);
        s.step("✨", "摄像头画面锐度", () -> rend.sharpen <= 0.01f ? "关（最快）" : Math.round(rend.sharpen * 100f) + " %",
                () -> rend.sharpen = Math.max(0f, Math.round((rend.sharpen - 0.1f) * 10f) / 10f),
                () -> rend.sharpen = Math.min(1f, Math.round((rend.sharpen + 0.1f) * 10f) / 10f));
        s.toggle("📐", "窗口正对屏幕 (关 = 像在真实房间里)", () -> rend.flatWins, () -> rend.flatWins = !rend.flatWins);
        s.toggle("🎈", "悬浮窗口轻微浮动", () -> rend.floaty, () -> rend.floaty = !rend.floaty);

        s.cat("","VR");
        s.toggle("☝", "直接触摸：手指到哪儿，指针就在哪儿（1:1，像摸真实界面）；关 = 手当鼠标，小幅移动扫全屏", () -> !rend.relAim, () -> rend.relAim = !rend.relAim);
        s.toggle("👁", "凝视瞬准（指针钉在视野正中，转头去对目标 — 默认开）", () -> rend.gazeAim, () -> { rend.gazeAim = !rend.gazeAim; if (rend.gazeAim) rend.eyeAim = false; });
        // v4.7 眼睛当鼠标：这就是 Vision Pro 的做法——眼睛选目标，手捏一下确认。
        // 手放在哪里、抬不抬、伸不伸都不参与指向，所以手不用伸、不用抬。
        s.toggle("👀", "眼睛当鼠标：看向哪里指针就在哪里，捏一下就点（虹膜会漂，和凝视瞬准互斥）", () -> rend.eyeAim, () -> { rend.eyeAim = !rend.eyeAim; if (rend.eyeAim) rend.gazeAim = false; });
        s.step("🎚", "眼睛灵敏度（指针跑不到屏幕边就调大，一瞄就飞就调小）",
                () -> String.format(java.util.Locale.US, "%.1f%s", rend.eyeGainX, rend.eye != null && rend.eye.faceOk ? "" : "（没看到脸）"),
                () -> rend.eyeGainX = rend.eyeGainY = Math.max(2.0f, Math.round((rend.eyeGainX - 0.3f) * 10f) / 10f),
                () -> rend.eyeGainX = rend.eyeGainY = Math.min(8.0f, Math.round((rend.eyeGainX + 0.3f) * 10f) / 10f));
        s.toggle("↔", "眼睛左右翻一面（指针反着跑就打开）", () -> rend.eyeFlipX, () -> rend.eyeFlipX = !rend.eyeFlipX);
        s.toggle("↕", "眼睛上下翻一面（上下反着跑就打开）", () -> rend.eyeFlipY, () -> rend.eyeFlipY = !rend.eyeFlipY);
        s.action("🎯", "看向屏幕正中再按——把「中间」定到你的眼睛上", "归零",
                () -> { if (rend.eye != null) rend.eye.calibCenter(); });
        s.toggle("➡", "指针画成鼠标箭头 (关 = 小圆点)", () -> rend.cursorLook == 1, () -> rend.cursorLook = rend.cursorLook == 1 ? 0 : 1);
        s.toggle("🥽", "左右分屏", () -> rend.stereo, () -> rend.stereo = !rend.stereo);
        s.cycle("👓", "镜片（曲率补偿）", () -> rend.lens == 0 ? "关" : rend.lens == 1 ? "轻" : rend.lens == 2 ? "中" : "强", () -> rend.lens = (rend.lens + 1) % 4);
        s.step("🔭", "单眼视场角（对齐你的镜片）", () -> Math.round(rend.vrFov) + " °",
                () -> rend.vrFov = Math.max(50f, rend.vrFov - 5f),
                () -> rend.vrFov = Math.min(110f, rend.vrFov + 5f));
        s.step("🌈", "修正红/蓝边缘（镜片色散）", () -> String.format("%+.3f", rend.chroma),
                () -> rend.chroma = Math.max(-0.06f, Math.round((rend.chroma - 0.005f) * 1000f) / 1000f),
                () -> rend.chroma = Math.min(0.06f, Math.round((rend.chroma + 0.005f) * 1000f) / 1000f));
        s.toggle("🦴", "模拟绕脖子旋转（转头时窗口有纵深感）", () -> rend.neck, () -> rend.neck = !rend.neck);
        s.toggle("🎯", "按转头补偿摄像头画面（减少延迟）", () -> rend.reproj, () -> rend.reproj = !rend.reproj);
        s.step("🕐", "摄像头画面延迟（调到转头时画面不晃）", () -> rend.camLagMeasured > 0f ? "自动 " + Math.round(rend.camLagMeasured) + " ms" : rend.camLagMs + " ms",
                () -> rend.camLagMs = Math.max(0, rend.camLagMs - 10),
                () -> rend.camLagMs = Math.min(250, rend.camLagMs + 10));
        s.toggle("📌", "合指时固定指针 (捏合时指针停在手指开始收拢的位置，不跟着指尖晃)", () -> rend.pinchLatch, () -> rend.pinchLatch = !rend.pinchLatch);
        s.toggle("🌀", "挥手时防误点 (手在旋转或快速摆动时不重新开始点击)", () -> rend.swayGate, () -> rend.swayGate = !rend.swayGate);
        s.toggle("📍", "手腕固定在掌心 (手腕跟随手掌转动，挥手时不单独乱晃)", () -> rend.wristPin, () -> rend.wristPin = !rend.wristPin);
        s.step("📏", "新打开窗口的初始大小 (1.0 = v3.236 之前的原大小)", () -> String.format(java.util.Locale.US, "%.1f 倍", rend.winSize),
                 () -> rend.winSize = Math.max(0.6f, Math.round((rend.winSize - 0.2f) * 10f) / 10f),
                 () -> rend.winSize = Math.min(3.0f, Math.round((rend.winSize + 0.2f) * 10f) / 10f));
        s.step("📐", "窗口视角缩放 (让窗口转头时跟着房间：1.00 = 跟摄像头，数值越小窗口越贴房间)", () -> String.format(java.util.Locale.US, "%.2f", rend.uiFov),
                () -> rend.uiFov = Math.max(0.5f, Math.round((rend.uiFov - 0.03f) * 100f) / 100f),
                () -> rend.uiFov = Math.min(1.2f, Math.round((rend.uiFov + 0.03f) * 100f) / 100f));
        s.toggle("⏲", "自动校准摄像头-陀螺仪时间 (试验功能 — 默认关闭：真机上还不稳)", () -> motion.tune.on, () -> { motion.tune.on = !motion.tune.on; if (motion.tune.on) motion.tune.reset(); else motion.offMs = 0f; });
        s.step("👁", "修正重影（向鼻梁方向靠）", () -> String.format("%.2f", rend.eyeShift),
                () -> rend.eyeShift = Math.max(-0.20f, Math.round((rend.eyeShift - 0.03f) * 100f) / 100f),
                () -> rend.eyeShift = Math.min(0.40f, Math.round((rend.eyeShift + 0.03f) * 100f) / 100f));

        s.cat("","Position");
        s.toggle("👁", "摄像头辅助防横向漂移 (试验功能 — 默认关闭：近景会把手抖误判成旋转)", () -> vis.on, () -> { vis.on = !vis.on; motion.visOn = vis.on; });
        s.toggle("🧭", "指南针辅助修正朝向（防止画面漂移）", () -> compass, () -> compass = !compass);
        s.action("📍", "把窗口摆到面前", "重新居中", () -> rend.recenter = true);
        s.cycle("🛰", "MR 核心（真 6DoF 位姿）", () -> mrOn ? (ar != null ? "开 · " + ar.describe() : "开 · 未启动" + (arErr.isEmpty() ? "" : "：" + arErr)) : "关（单目估计，会漂）"
                + (NvArProbe.usable(NativeVRActivity.this) ? "" : " | 本机不支持"), () -> { });
        s.action("🛰", "切换 MR 核心", mrOn ? "当前：开（要重启 App 生效）" : "当前：关（要重启 App 生效）", () -> {
            mrOn = !mrOn;
            getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit().putBoolean("mrOn", mrOn).apply();
        });
        s.cycle("🚶", "可绕场行走", () -> motion.enabled ? (motion.err.isEmpty() ? String.format("开 %.1f,%.1f 米", motion.px, motion.py) : "错误") : "关", () -> {
            motion.enabled = !motion.enabled;
            motion.reset();
            for (VRRenderer.Win w : rend.wins) w.placeReq = true;
        });
        s.step("📏", "房间大小（行走灵敏度）", () -> String.format("约 %.1f 米", motion.depthM),
                () -> motion.depthM = Math.max(1.5f, motion.depthM - 0.5f),
                () -> motion.depthM = Math.min(8f, motion.depthM + 0.5f));
        s.cycle("📐", "校准行走", () -> motion.calibrating ? String.format("测得 %.2f 米", motion.calWalked()) : "走 1 米后按", () -> {
            if (!motion.enabled) return;
            if (!motion.calibrating) motion.calStart(); else motion.calEnd(1.0f);
        });
        s.step("⏱", "行走时摄像头延迟", () -> motion.tsReal ? "使用画面时间" : motion.lagMs + " ms",
                () -> motion.lagMs = Math.max(20, motion.lagMs - 20),
                () -> motion.lagMs = Math.min(200, motion.lagMs + 20));

        s.cat("","System");
        s.toggle("🎙", "语音指令（嘿 Pocket）", () -> voice != null && voice.isOn(), () -> toggleVoice());
        s.cycle("🌐", "识别语言", () -> voiceLangMode == 0 ? "跟随应用（中文）" : voiceLangMode == 1 ? "中文" : voiceLangMode == 2 ? "泰语" : voiceLangMode == 3 ? "英语" : "中文+英语（交替）", () -> { voiceLangMode = (voiceLangMode + 1) % 5; if (voice != null && voice.isOn()) { voice.stop(); voice.start(); } });
        s.cycle("⌨", "键盘高低（看不到键盘就往上调）", () -> kbIdx >= 3 ? "高" : kbIdx == 2 ? "中上" : kbIdx == 1 ? "中" : "低", () -> {
            kbIdx = (kbIdx + 1) % KB_STEPS.length; kbPitch = KB_STEPS[kbIdx];
            getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit().putInt("kbIdx", kbIdx).apply();
            if (wKeys != null && wKeys.visible) { wKeys.offPitch = kbPitch; wKeys.defPitch = kbPitch; wKeys.placeReq = true; }
        });
        s.cycle("", "语言", () -> Tr.thai ? "泰" : "English", () -> { Tr.setThai(!Tr.thai); refreshGlass(); settings.markDirty(); });
        s.cycle("🔌", "Shizuku（以悬浮方式运行真实应用）", () -> NvShizuku.statusText() + (NvShizuku.ready() ? " | " + NvShizuku.inputInfo() : ""), () -> {
            NvShizuku.request();
            if (NvShizuku.ready()) { NvShizuku.restartInput(getPackageCodePath()); menu.toast("快速触摸助手：重启"); }
            else menu.toast("Shizuku: " + NvShizuku.statusText());
        });
        s.action("♻", "恢复全部默认设置", "重置", () -> { applyPrefs(defaults); resetWins(); refreshGlass(); savePrefsNow(); menu.toast("设置已恢复默认"); });
        s.action("🕸", "网页版（备用）", "开", () -> runOnUiThread(() -> {
            try { startActivity(new android.content.Intent(this, MainActivity.class)); } catch (Throwable t) { err = "web: " + t; }
            finish();
        }));
        s.action("⏻", "退出应用", "退出", () -> runOnUiThread(() -> finishAffinity()));

        s.build();
    }

    // ---- quick sets for speed / heat (they only set the ordinary switches that are also in the list: heat setting, picture size, sharpening) ----
    private static final float[] PERF_SHARP = {0.5f, 0.2f, 0f};
    private static final int[] PERF_ECO = {1, 1, 3};
    private int perfIdx() {
        for (int i = 0; i < 3; i++) if (eco == PERF_ECO[i] && rend.autoRes && Math.abs(rend.sharpen - PERF_SHARP[i]) < 0.02f) return i;
        return -1;
    }
    private String perfName() {
        int i = perfIdx();
        return i == 0 ? "画质优先（锐化 50%）" : i == 1 ? "平衡（锐化 20%）" : i == 2 ? "最凉/最流畅（不锐化，降到 30 fps）" : "自定义";
    }
    private void perfNext() {
        int n = (perfIdx() + 1) % 3;
        eco = PERF_ECO[n]; rend.autoRes = true; rend.sharpen = PERF_SHARP[n];
    }

    // ================= saved settings (kept when the app is closed) =================
    private static final String[] PK = {"ptMode", "ptGrip", "predict", "detW", "floaty", "glass", "cursorSz", "skel", "hud", "sharpen", "stereo", "lens", "eyeShift", "compass", "depthM", "lagMs", "handsN", "vrFov", "reproj", "camLagMs", "mainHand", "chroma", "handsGpu", "neck4", "flow", "eco", "autoRes", "tips", "pmenu", "lang", "lock", "range", "night", "scene", "anchor2", "menuG", "uiFov", "relShrink", "scrollPose", "barAnchor", "menuG2", "edgeG", "winSizeOld", "winSize", "pinchLatch", "skelV2", "skelV3", "wristPin", "edgeFist", "swayGate", "dwell", "dwellS", "cursorLook", "twoHandZoom", "stackNew", "touchMode", "panelDist", "palmRef"};
    private boolean boot3d = false, rigSaved = false;
    /** the learned bone lengths and the switch of the steady skeleton are kept, so the hand is learned once */
    private void saveRig() {
        try {
            getSharedPreferences("pxr_rig", MODE_PRIVATE).edit().putString("p", cam.rig.isLearned() ? cam.rig.save() : "").putBoolean("on", cam.rigOn).apply();
            if (cam.rig.isLearned()) rigSaved = true;
        } catch (Throwable ignored) { }
    }
    private void loadRig() {
        try {
            android.content.SharedPreferences sp = getSharedPreferences("pxr_rig", MODE_PRIVATE);
            cam.rigOn = sp.getBoolean("on", true);
            rigSaved = cam.rig.load(sp.getString("p", ""));
        } catch (Throwable ignored) { }
    }
    private void save3d() {
        try {
            Nv3DHands h = rend.h3;
            getSharedPreferences("pxr_3d", MODE_PRIVATE).edit().putInt("style", h.style).putInt("color", h.color).putFloat("op", h.opacity).putFloat("th", h.thick)
                    .putBoolean("ges", h.gesture).putBoolean("both", h.gestureBoth).putBoolean("hide", h.hideCam).putInt("last", h.lastMode).putBoolean("boot2", boot3d).apply();
        } catch (Throwable ignored) { }
    }
    private void load3d() {
        try {
            android.content.SharedPreferences sp = getSharedPreferences("pxr_3d", MODE_PRIVATE);
            Nv3DHands h = rend.h3;
            h.style = Math.max(0, Math.min(Nv3DHands.STYLE_N.length - 1, sp.getInt("style", 0))); h.color = Math.max(0, Math.min(Nv3DHands.COLORS.length - 1, sp.getInt("color", 0)));
            h.opacity = Math.max(0.3f, Math.min(1f, sp.getFloat("op", 0.9f))); h.thick = Math.max(0.7f, Math.min(1.4f, sp.getFloat("th", 1f)));
            h.gesture = sp.getBoolean("ges", true); h.gestureBoth = sp.getBoolean("both", false); h.hideCam = sp.getBoolean("hide", true);
            h.lastMode = sp.getInt("last", 1) == 3 ? 3 : 1;
            boot3d = sp.getBoolean("boot2", false);
            // v4.4: 3D 手改成默认打开。摄像头抠像既重又飘，而且手在画面里没有体积——看不出自己到底举到哪、捏到没捏到。
            if (!sp.getBoolean("hand3dOnce", false)) { boot3d = true; sp.edit().putBoolean("hand3dOnce", true).putBoolean("boot2", true).apply(); }
            // 发光玻璃那一档和窗口的重影叠在一起，根本分不出哪是手。要「确定自己在干什么」，手得是实心的一条东西。
            // 这里必须自己把值写回去：save3d() 只在设置面板点按的时候才跑，迁移出来的样式从来没被存过，于是每次启动又读回发光玻璃。
            if (!sp.getBoolean("handSolid2Once", false)) {
                h.style = 1; h.color = 1; h.opacity = 0.96f;
                sp.edit().putBoolean("handSolid2Once", true).putInt("style", 1).putInt("color", 1).putFloat("op", 0.96f).apply();
            }
            // 钢铁侠装甲：真手是血肉色的一条管子，永远分不出「我捏住了没」；装甲手有明确的关节节点和发光缝，捏合一眼就看出来。
            if (!sp.getBoolean("handArmor3Once", false)) {
                h.style = 3; h.color = 0; h.opacity = 1f;
                sp.edit().putBoolean("handArmor3Once", true).putInt("style", 3).putInt("color", 0).putFloat("op", 1f).apply();
            }
            // 装甲那档太丑，主人一句话否掉：回到发光玻璃的透明手。装甲留在样式列表里，想再看一眼随时切。
            if (!sp.getBoolean("handGlass5Once", false)) {
                h.style = 0; h.color = 0; h.opacity = 0.82f;
                sp.edit().putBoolean("handGlass5Once", true).putInt("style", 0).putInt("color", 0).putFloat("op", 0.82f).apply();
            }
            if (boot3d) h.mode = 1;                                    // the 3D hand is the hand of the app (the camera-pixel cut-out is the heavy, flickery one)
        } catch (Throwable ignored) { }
    }
    private String h3Str() { return rend.h3.mode > 0 ? "\n" + rend.h3.dbg : ""; }
    private double[] defaults;
    private double[] lastSaved;

    private double[] snapPrefs() {
        return new double[]{rend.pointMode, rend.pointGrip, rend.predict ? 1 : 0, cam.detW, rend.floaty ? 1 : 0, NvUi.glass, rend.cursorSz, rend.skel, hudOn ? 1 : 0,
                rend.sharpen, rend.stereo ? 1 : 0, rend.lens, rend.eyeShift, compass ? 1 : 0, motion.depthM, motion.lagMs, cam.handsN, rend.vrFov, rend.reproj ? 1 : 0, rend.camLagMs, rend.mainHand, rend.chroma, cam.handsGpu ? 1 : 0, rend.neck ? 1 : 0, cam.flowOn ? 1 : 0, eco, rend.autoRes ? 1 : 0, cam.tipsOn ? 1 : 0, rend.palmMenu ? 1 : 0, Tr.thai ? 1 : 0, hands.lockMine ? 1 : 0, hands.maxDistM, cam.night, rend.envScene, rend.curAnchor, rend.menuGest, rend.uiFov, rend.relShrink, rend.scrollPose ? 1 : 0, rend.barAnchor ? 1 : 0, rend.menuGest, rend.edgeGrab, 1.4f, rend.winSize, rend.pinchLatch ? 1 : 0, 1, 1, rend.wristPin ? 1 : 0, 1, rend.swayGate ? 1 : 0, rend.dwellClick ? 1 : 0, rend.dwellS, rend.cursorLook, rend.twoHandZoom ? 1 : 0, rend.stackNew ? 1 : 0, rend.touchMode ? 1 : 0, rend.panelDist, rend.palmRef};
    }

    private void applyPrefs(double[] v) {
        load3d(); loadLag(); loadRig();
        rend.pointMode = 0; rend.pointGrip = Math.max(0, Math.min(2, (int) v[1])); rend.predict = v[2] > 0.5; cam.detW = (int) v[3]; rend.floaty = v[4] > 0.5;
        NvUi.glass = (int) v[5]; rend.cursorSz = (int) v[6]; rend.skel = (int) v[7]; hudOn = v[8] > 0.5;
        rend.sharpen = (float) v[9]; rend.stereo = v[10] > 0.5; rend.lens = (int) v[11]; rend.eyeShift = (float) v[12]; compass = v[13] > 0.5;
        motion.depthM = (float) v[14]; motion.lagMs = (int) v[15]; cam.handsN = Math.max(1, Math.min(2, (int) v[16])); rend.vrFov = (float) Math.max(50, Math.min(110, v[17]));
        rend.reproj = v[18] > 0.5; rend.camLagMs = Math.max(0, Math.min(250, (int) v[19])); rend.mainHand = v[20] > 0.5 ? 1 : 0; rend.chroma = (float) Math.max(-0.06, Math.min(0.06, v[21])); cam.handsGpu = v[22] > 0.5; rend.neck = v[23] > 0.5; cam.flowOn = v[24] > 0.5; eco = Math.max(0, Math.min(3, (int) v[25])); rend.autoRes = v[26] > 0.5; cam.tipsOn = v[27] > 0.5; rend.palmMenu = v[28] > 0.5; Tr.setThai(v.length > 29 && v[29] > 0.5); if (v.length > 31) { hands.lockMine = v[30] > 0.5; hands.maxDistM = (float) Math.max(0.4, Math.min(2.0, v[31])); } if (v.length > 32) { cam.night = Math.max(0, Math.min(2, (int) v[32])); rend.lift = cam.night == 0 ? 0f : cam.night == 1 ? 0.6f : 1.0f; } if (v.length > 33) rend.envScene = Math.max(0, Math.min(1, (int) v[33])); if (v.length > 34) rend.curAnchor = Math.max(0, Math.min(3, (int) v[34])); if (v.length > 35) rend.menuGest = Math.max(0, Math.min(1, (int) v[35])); if (v.length > 36) rend.uiFov = Math.max(0.5f, Math.min(1.2f, (float) v[36])); if (v.length > 37) rend.relShrink = (float) Math.max(0.0, Math.min(0.6, v[37])); if (v.length > 38) rend.scrollPose = v[38] > 0.5; if (v.length > 39) rend.barAnchor = v[39] > 0.5; rend.menuGest = v.length > 40 ? Math.max(0, Math.min(2, (int) v[40])) : 2; rend.edgeGrab = 1; if (v.length > 43) rend.winSize = Math.max(0.6f, Math.min(3.0f, (float) v[43])); if (v.length > 44) rend.pinchLatch = v[44] > 0.5; rend.skel = Math.max(0, Math.min(6, rend.skel)); rend.wristPin = v[47] > 0.5; rend.swayGate = v[49] > 0.5; if (v.length > 52) { rend.dwellClick = false; rend.dwellS = (float) Math.max(0.5, Math.min(3.0, v[51])); rend.cursorLook = Math.max(0, Math.min(1, (int) v[52])); } if (v.length > 53) rend.twoHandZoom = v[53] > 0.5; if (v.length > 54) rend.stackNew = v[54] > 0.5;
        if (v.length > 57) { rend.touchMode = v[55] > 0.5; rend.panelDist = (float) Math.max(0.32, Math.min(0.65, v[56])); rend.palmRef = (float) Math.max(0f, v[57]); }
    }

    // ----- where the windows were left (turn, height, size, distance) -----
    private final float[][] winSv = new float[12][5];
    private double[] lastWin;
    private VRRenderer.Win winAt(int i) {
        switch (i) { case 0: return wMenu; case 1: return wClock; case 2: return wStats; case 3: return wKeys; case 4: return wSet; case 5: return wVideo; case 6: return wMedia; case 10: return aws[0]; case 11: return aws[1]; default: return i - 7 < bws.length ? bws[i - 7] : null; }
    }
    private void winApply(int i) {
        // window places are not kept any more: every window that opens slides in next to the others (settings are still kept)
    }
    private double[] winSnap() {
        return new double[60];                                                        // nothing about window places is kept
    }
    private void resetWins() {
        for (int i = 0; i < 12; i++) {
            java.util.Arrays.fill(winSv[i], 0f);
            VRRenderer.Win w = winAt(i);
            if (w != null) { w.hasSaved = false; w.placeDist = 0f; w.wantScale = 0f; }
        }
    }

    private void loadPrefs() {
        defaults = snapPrefs();
        try {
            android.content.SharedPreferences.Editor ed0 = getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit();      // forget the places saved by older versions
            for (int i = 0; i < 12; i++) for (int k = 0; k < 5; k++) ed0.remove("w" + i + "_" + k);
            ed0.apply();
        } catch (Throwable ignored) { }
        lastWin = winSnap();
        try {
            android.content.SharedPreferences sp = getSharedPreferences("phoenixxr_native", MODE_PRIVATE);
            double[] v = defaults.clone();
            for (int i = 0; i < PK.length; i++) if (sp.contains(PK[i])) v[i] = sp.getFloat(PK[i], (float) v[i]);
            boolean mig = false;
            if (!sp.contains("quickClickOnce")) { if (v[51] > 0.85) v[51] = 0.8; mig = true; getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit().putBoolean("quickClickOnce", true).apply(); }   // v3.28x: resting to click used to be a second and more; that was asked to be quicker
            if (!sp.contains("edgeFist") && (int) v[41] != 0) v[41] = 1;       // v3.246: grabbing the rim of a window is by fist only; a value saved before means something else
            if (!sp.contains("skelV3")) { int k = (int) v[7]; if (k == 2) v[7] = 5; else if (k == 3) v[7] = 6; mig = true; }       // saved before v3.242: the two camera-pixel outlines become the new ones made from the model points only (v3.240 already wrote "skelV2" without changing the mode, so a new key is used)
            if (!sp.contains("hudOffOnce")) { v[8] = 0; mig = true; getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit().putBoolean("hudOffOnce", true).apply(); }   // the debug numbers opened on every start and nobody knew what they were: off by default from now on, once
            if (!sp.contains("handOffOnce") && (int) v[7] != 0) { v[7] = 0; mig = true; getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit().putBoolean("handOffOnce", true).apply(); }   // v3.26x: the hand shape over the real hand bothered people: off by default with a mouse pointer instead, once
            if (!sp.contains("handsDualOnce")) { v[16] = 2; mig = true; getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit().putBoolean("handsDualOnce", true).apply(); }   // v3.27x: two hands are the default (they zoom and they make the click quick); a single hand was saved before
            if (!sp.contains("zoomOnce") && v.length > 53) { v[53] = 1; mig = true; getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit().putBoolean("zoomOnce", true).apply(); }
            if (!sp.contains("viewOnce")) { if (v.length > 17 && v[17] < 75) v[17] = 80; if (v.length > 31 && v[31] <= 0.95) v[31] = 1.2; mig = true; getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit().putBoolean("viewOnce", true).apply(); }   // the view used to be saveable narrower than the camera, which cut the hands off at the edges; and the hand range started too short
            if (!sp.contains("detWOnce") && (int) v[3] <= 320) { v[3] = 640; mig = true; getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit().putBoolean("detWOnce", true).apply(); }   // the hand model was fed a 320 px picture: a hand at arm's length was a few dozen pixels and only found right against the lens
            // v4.5: the pointer used to ride the index fingertip. Closing the fingers bends that tip inwards and its pixel fix is frozen while pinching,
            // so the cursor sat in the middle of the finger instead of where you were actually pinching. The middle of thumb and index is the pinch itself.
            if (!sp.contains("anchorPinchOnce")) { v[34] = 0; mig = true; getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit().putBoolean("anchorPinchOnce", true).apply(); }
            // v4.6：跟 Vision Pro 对齐，隔空点成为默认。旧存档里存着的"伸手触摸=开"作废——那正是嫌手累的那一版。
            if (!sp.contains("aimOnce")) { v[55] = 0; mig = true; getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit().putBoolean("aimOnce", true).apply(); }
            if (!sp.contains("wzOnce") && v.length > 43 && v[43] > 1.2) { v[43] = 1.2; mig = true; getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit().putBoolean("wzOnce", true).apply(); }   // windows were being drawn ~2.3x their real size
            kbIdx = Math.max(0, Math.min(KB_STEPS.length - 1, sp.getInt("kbIdx", kbIdx))); kbPitch = KB_STEPS[kbIdx];
            applyPrefs(v);
            if (mig) { lastSaved = snapPrefs(); savePrefsNow(); }
        } catch (Throwable ignored) { }
        lastSaved = snapPrefs();
    }

    private NvPoseAr ar;
    private boolean mrOn = true;
    private volatile String arErr = "";
    private volatile int arPlanes = 0;

    private void savePrefsNow() {
        try {
            double[] v = snapPrefs();
            android.content.SharedPreferences.Editor ed = getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit();
            for (int i = 0; i < PK.length; i++) ed.putFloat(PK[i], (float) v[i]);
            ed.apply();
            lastSaved = v; lastWin = winSnap();
        } catch (Throwable ignored) { }
    }

    private void savePrefsIfChanged() {
        if (lastSaved == null || !java.util.Arrays.equals(lastSaved, snapPrefs()) || lastWin == null || !java.util.Arrays.equals(lastWin, winSnap())) savePrefsNow();
    }


    // ---- voice commands ("嘿 Pocket ...") ----
    private NvVoice voice;
    private int voiceLangMode = 0;                                   // 0 follows the app language, 1 Thai, 2 English, 3 both (switches each time)
    private boolean voiceResume = false, voiceAfterPerm = false;
    private int lastTyped = 0;

    private boolean micOk() { return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED; }

    private void initVoice() {
        voice = new NvVoice(this, new NvVoice.Out() {
            @Override public void onCommand(String t) { try { runVoice(t); } catch (Throwable x) { say("指令出错：" + x.getClass().getSimpleName()); } }
            @Override public void onDictate(String t) { try { dictate(t); } catch (Throwable x) { say("无法输入：" + x.getClass().getSimpleName()); } }
            @Override public void onState(String s) { voiceMsg = s; if (!s.isEmpty()) menu.toast(s); }
            @Override public void onHeard(String s) { heard = s; }
            @Override public void onChat(String t) { chatHeard(t); }
        });
        voice.langSrc = c -> voiceLangMode == 1 ? "zh-CN" : voiceLangMode == 2 ? "th-TH" : voiceLangMode == 3 ? "en-US" : voiceLangMode == 4 ? (c % 2 == 0 ? "zh-CN" : "en-US") : (Tr.thai ? "th-TH" : "zh-CN");
    }

    private volatile String voiceMsg = "", heard = "";
    private void say(String s) { voiceMsg = s; menu.toast(s); try { settings.markDirty(); menu.markDirty(); } catch (Throwable ignored) { } }

    /** 物体识别开关：模型只在开了之后才会被加载，关掉它相机就恢复成以前那样 */
    private void setObjOn(boolean on) {
        objOn = on;
        if (cam != null) cam.objOn = on;
        getSharedPreferences("pxr_obj", MODE_PRIVATE).edit().putBoolean("on", on).apply();
        try { menu.markDirty(); } catch (Throwable ignored) { }
    }

    /** 一行话：现在画面里认得的东西。没东西就不占地方。 */
    private String objLine() {
        if (cam == null || !cam.objOn) return null;
        NvObjects o = cam.objects;
        if (System.currentTimeMillis() - o.foundT > 1600) return null;
        NvObjects.Obj[] l = o.found;
        if (l == null || l.length == 0) return null;
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        for (NvObjects.Obj b : l) {
            if (b == null || b.s < 0.25f) continue;
            seen.add(NvObjects.cn(b.n) + " " + Math.round(b.s * 100) + "%");
            if (seen.size() >= 5) break;                 // found 已按确定程度排过，最前的就是最可信的
        }
        if (seen.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (String s : seen) { if (sb.length() > 0) sb.append('、'); sb.append(s); }
        sb.append("  ").append(Math.round(o.lastMs)).append("ms");
        return sb.toString();
    }

    /** 让大白看一眼眼前：识别到的东西拼成一句话问过去，答案落在聊天窗口里 */
    private void askAiWhatISee() {
        NvObjects o = cam == null ? null : cam.objects;
        if (o == null || System.currentTimeMillis() - o.foundT > 2500 || o.found.length == 0) { menu.toast("还没认出东西，先对着它们停一下"); return; }
        StringBuilder d = new StringBuilder();
        int n = 0;
        for (NvObjects.Obj b : o.found) {
            if (b == null || b.s < 0.25f || n >= 10) continue;
            if (n++ > 0) d.append('、');
            d.append(NvObjects.cn(b.n)).append(where(b)).append("（").append(Math.round(b.s * 100)).append("%）");
        }
        if (n == 0) { menu.toast("看到的都不太确定"); return; }
        openChat();
        final String q = "我在头显里正看着这些东西：" + d + "。用两三句话说这是个什么场景、我在干什么、有什么值得注意的。";
        ui.postDelayed(() -> { if (brain == null || !brain.say(q)) menu.toast("没连上电脑（大白）"); }, 1600);   // 连接是异步的，给它一点时间
    }

    /** 东西在画面的哪个位置：大白听得懂「正中间」和「左边」的差别，这句话就具体了 */
    private static String where(NvObjects.Obj b) {
        if (b == null) return "";
        final float cx = b.x + b.w / 2f, cy = b.y + b.h / 2f;
        String h = cx < 0.34f ? "在左边" : cx > 0.66f ? "在右边" : "";
        String v = cy < 0.34f ? "偏上" : cy > 0.66f ? "偏下" : "";
        if (h.isEmpty() && v.isEmpty()) return "在正中间";
        return h + v;
    }

    // ---- the agent: the big computer's brain reached over its own WebSocket ----
    private NvChat chat;
    private NvEars ears;
    private NvWake wake;
    private VRRenderer.Win wChat;
    private NvBrain brain;
    private NvSpeak speak;



    private NvChat chatWin() {
        if (chat != null) return chat;
        final NvChat c = new NvChat(new NvChat.Host() {
            @Override public void onTalk() { chatListen(); }
            @Override public void onNewTalk() {
                if (brain != null) brain.newSession();
                NvChat c = chat;
                if (c != null) { c.clearTalk(); c.status = "新话题"; c.markDirty(); }
            }
            @Override public void onStopTalk() { chatStop(); }
        });
        wChat = rend.addWindow(c, 1.25f);
        wChat.showInCinema = true;
        wChat.title = "大白";
        wChat.onClose = () -> { rend.setVisible(wChat, false, 0f, 0f); if (speak != null) speak.stop(); };
        chat = c;
        return c;
    }

    /** show the agent's window and make sure it is talking to the computer */
    private void openChat() {
        NvChat c = chatWin();
        if (brain == null) {
            brain = new NvBrain(this, new NvBrain.Out() {
                @Override public void onState(String s) { if (chat != null) { chat.status = s; if (s != null && (s.startsWith("断开") || s.startsWith("未连上"))) chat.busy = false; chat.markDirty(); } }
                @Override public void onUser(String t) { if (chat != null) { chat.addUser(t); chat.busy = true; chat.markDirty(); } }
                @Override public void onReply(String t) { if (chat != null) { chat.addReply(t); chat.busy = true; chat.markDirty(); } }
                @Override public void onAudio(String b64, String mime, String text) { if (speak != null) speak.push(b64, mime); }
                @Override public void onTurnEnd(String full) { if (chat != null) { chat.busy = false; chat.tool = ""; chat.markDirty(); } }
                @Override public void onTool(String n) { if (chat != null) { chat.tool = n; chat.busy = true; chat.markDirty(); } }
            });
        }
        if (speak == null) speak = new NvSpeak(this, on -> { if (chat != null) { chat.status = on ? "在说…" : brainStatus(); chat.markDirty(); } });
        if (!brain.isOn()) brain.connect();
        rend.setVisible(wChat, true, 0f, 6f);
        ensureWake();
    }

    /** 常驻的本地唤醒词：听到「你好大白」才开麦录一句 */
    private void ensureWake() {
        if (!micOk()) return;
        if (pageMic) return;                                 // 网页在录音，麦克风不归我们
        if (voice != null && voice.isOn()) return;           // 那套在线识别正占着麦克风
        if (wake == null) {
            wake = new NvWake(this, new NvWake.Out() {
                @Override public void onWake(String k) { onWakeWord(k); }
                @Override public void onFail(String why) { say(why); }
            });
        }
        if (!wake.isOn()) wake.start();
    }

    private void onWakeWord(String k) {
        android.util.Log.e("NVDBG", "wake hit -> " + k);
        if (chat == null) openChat();                        // 第一次唤醒就把大白的窗口拉起来
        if (ears != null && ears.isOn()) return;            // 已经在录，别叠加
        if (speak != null && speak.isPlaying()) speak.stop();
        if (voice != null && voice.isOn()) voice.stop();
        if (wake != null) wake.suspend();                    // 麦克风让给录音
        if (ears == null) initEars();
        ears.host = NvBrain.host(this);
        if (!ears.start()) {
            if (wake != null) wake.resume();
            chat.talking = false; chat.status = brainStatus(); chat.markDirty();
            return;
        }
        chat.talking = true; chat.hint = "听到了，说你的"; chat.status = "在听…";
        chat.markDirty();
        android.util.Log.e("NVDBG", "wake -> recording");
    }

    private String brainStatus() {
        if (brain == null) return "未连接";
        return brain.isOn() ? "已连接" : "断开";
    }

    /** the big button under the conversation: record one sentence, let the computer transcribe it */
    private void chatListen() {
        android.util.Log.d("NVDBG", "tap: chat=" + (chat != null) + " brain=" + (brain == null ? "null" : brain.isOn()) + " mic=" + micOk() + " pageMic=" + pageMic);
        if (chat == null) return;
        if (speak != null && speak.isPlaying()) speak.stop();
        if (ears == null) initEars();
        if (ears.isOn()) {
            // 第二下 ＝ 说完了：停录，把这段 wav 送去电脑 /api/asr 转写
            chat.talking = false; chat.hint = ""; chat.status = "正在识别…"; chat.markDirty();
            ears.stop();
            return;
        }
        if (brain == null || !brain.isOn()) {
            chat.hint = "没连上电脑 " + NvBrain.host(this) + "  —  点这里重试";
            chat.markDirty();
            if (brain != null) brain.connect();
            return;
        }
        if (!micOk()) {
            chat.hint = "摘下头显，在屏幕上允许麦克风";
            chat.markDirty();
            runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 78));
            return;
        }
        if (pageMic) { chat.hint = "网页占着麦克风，先关掉那个网页的录音"; chat.markDirty(); return; }
        if (voice != null && voice.isOn()) voice.stop();    // 唤醒词和这里抢同一个麦克风，先让开
        if (wake != null) wake.suspend();
        ears.host = NvBrain.host(this);
        if (!ears.start()) { chat.talking = false; chat.status = brainStatus(); chat.markDirty(); return; }
        chat.talking = true; chat.hint = "说完再点一下"; chat.status = "在听…";
        chat.markDirty();
    }

    private void initEars() {
        ears = new NvEars(new NvEars.Out() {
            @Override public void onHeard(String t) { chatHeard(t); }
            @Override public void onFail(String why) {
                if (wake != null) wake.resume();
                if (chat != null) { chat.talking = false; chat.status = brainStatus(); chat.hint = why; chat.markDirty(); }
            }
            @Override public void onLevel(float rms) { if (chat != null && chat.talking) chat.markDirty(); }
        });
        ears.host = NvBrain.host(this);
    }

    /** a sentence was recognised for the agent */
    private void chatHeard(String t) {
        if (voice != null) { voice.chat = false; voice.stop(); }
        if (wake != null) wake.resume();                      // 录完了，唤醒词重新监听
        if (chat != null) { chat.talking = false; chat.hint = ""; chat.status = brainStatus(); chat.markDirty(); }
        String s = t == null ? "" : t.trim();
        android.util.Log.e("NVDBG", "asr -> [" + s + "]");
        if (s.isEmpty()) return;
        if (brain == null || !brain.say(s)) { if (chat != null) { chat.hint = "没连上电脑，这句没发出去"; chat.markDirty(); } }
    }

    /** cut the answer short and close the microphone */
    private void chatStop() {
        if (ears != null && ears.isOn()) ears.stop();
        if (wake != null) wake.resume();
        if (speak != null) speak.stop();
        if (brain != null) brain.interrupt();
        if (voice != null) { voice.chat = false; voice.stop(); }
        if (chat != null) { chat.talking = false; chat.busy = false; chat.tool = ""; chat.status = brainStatus(); chat.markDirty(); }
    }

    private void voiceAsk(final boolean once) {
        if (pageMic) { say("网页在用麦克风：先关掉那个网页的录音，再开唤醒词"); return; }
        if (!micOk()) { voiceAfterPerm = true; voiceOnce = once; menu.toast("摘下头显，在屏幕上允许麦克风"); runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 78)); return; }
        if (once) voice.listenOnce(); else voice.start();
        menu.markDirty(); settings.markDirty();
    }
    private boolean voiceOnce = false;

    // Android 的麦克风一次只给一个客户端：页面在录音时唤醒词必须停手，不然页面那边就会报“麦克风已被其他应用占用”
    private boolean pageMic = false;
    /** a page inside a browser window takes the microphone / gives it back */
    public void pageMic(boolean on) {
        if (pageMic == on) return;
        pageMic = on;
        if (voice == null) return;
        if (on) voice.suspend(); else voice.resume();
        try { menu.markDirty(); settings.markDirty(); } catch (Throwable ignored) { }
    }

    private void toggleVoice() {
        if (voice.isOn()) { voice.stop(); say("语音指令已关闭"); } else voiceAsk(false);
        menu.markDirty(); settings.markDirty();
    }

    private static boolean has(String n, String... ks) { for (String k : ks) if (n.contains(NvVoice.norm(k))) return true; return false; }
    private static boolean startsWith(String n, String... ks) { for (String k : ks) if (n.startsWith(NvVoice.norm(k))) return true; return false; }
    private static String after(String raw, String... ks) {
        String low = raw.toLowerCase(java.util.Locale.ROOT).trim();
        for (String k : ks) { int i = low.indexOf(k); if (i >= 0) return raw.trim().substring(Math.min(raw.trim().length(), i + k.length())).trim(); }
        return "";
    }

    private int firstBrowser() { for (int k = 0; k < brs.length; k++) if (brs[k] != null && bws[k] != null && bws[k].visible) return k; return -1; }

    /** the renderer draws one 3D game at a time (rend.world3): opening one closes the other */
    private void openGame(boolean gun) {
        if (gun) {
            if (wSword3 != null && wSword3.visible) rend.setVisible(wSword3, false, 0f, 0f);
            rend.world3 = gunWorld; rend.world3Win = wGun;
            if (cam.handsN < 2) { gunPrevHands = cam.handsN; cam.handsN = 2; }           // the gun needs both hands: one holds it, the other pulls the trigger
            showWin(wGun, 0f, 15f);
        } else {
            closeGun();
            rend.world3 = sword3o; rend.world3Win = wSword3;
            showWin(wSword3, 0f, 30f);
        }
    }
    private void closeGun() {
        if (gunWin != null) gunWin.stop();
        hideWin(wGun);
        if (gunPrevHands > 0) { cam.handsN = gunPrevHands; gunPrevHands = -1; }
    }

    private void hideWin(VRRenderer.Win w) { if (w != null && w.visible) rend.setVisible(w, false, 0f, 0f); }
    private void showWin(VRRenderer.Win w, float yaw, float pitch) { if (w != null && !w.visible) rend.setVisible(w, true, yaw, pitch); }

    /**
     * Brings the keyboard up level with the window being typed into, the way a phone's keyboard sits under its field. Asked twice for the same
     * window (a page fires its focus more than once) it does nothing, so words already typed are not wiped.
     */
    private void openKeyboardAt(NvKeyboard.Sink s, VRRenderer.Win w) {
        if (kbd == null || wKeys == null) return;
        if (kbd.sink == s && wKeys.visible) return;
        kbd.sink = s; kbd.clear();
        rend.setVisible(wKeys, true, 0f, kbPitch);
        // only sideways: its height stays where the owner tuned it, because lower than that and the hand leaves the camera's picture
        if (w != null) { wKeys.offYaw = w.yawA; wKeys.defYaw = w.yawA; }
    }

    /** web app names the way people say them (Thai and English), matched to the WEB list by name */
    private static final String[][] WEBSAY = {
        {"大白", "大白", "大白助手", "dabai", "da bai", "ดาไป้"},
        {"哔哩哔哩", "哔哩哔哩", "哔哩", "b站", "B站", "บีลิบีลี", "บิลิบิลี", "บิลิบิลิ", "bilibili", "bili"},
    };

    private String webUrlFor(String n) {
        for (String[] a : WEBSAY) {
            boolean hit = false;
            for (int i = 1; i < a.length; i++) if (n.contains(NvVoice.norm(a[i]))) { hit = true; break; }
            if (!hit) continue;
            for (String[] w : WEB) if (w[2].equals(a[0])) return w[1];
        }
        return null;
    }

    private void closeAllWindows() {
        for (int k = 0; k < brs.length; k++) if (brs[k] != null && bws[k] != null && bws[k].visible) { brs[k].setShown(false); rend.setVisible(bws[k], false, 0f, 0f); }
        hideWin(wKeys); hideWin(wSet); hideWin(wFruit); hideWin(wSword3); closeGun(); hideWin(wClock); hideWin(wStats); hideWin(wMedia);
        if (wVideo.visible) video.onClose.run();
    }

    private boolean dictateOnceMode = false;

    /** the 🎤 key on the keyboard: listen for one sentence and put it in. No wake word, no typing. */
    private void dictateOnce() {
        if (voice == null) return;
        if (!micOk()) {
            voiceAfterPerm = true; voiceOnce = true;
            menu.toast("请允许麦克风");
            runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 78));
            return;
        }
        if (voice.isOn()) voice.stop();
        dictateOnceMode = true;
        voice.dictating = true;
        lastTyped = 0;
        voice.listenOnce();
        say("🎤 说话… 说完自动上屏");
    }

    private void dictate(String t) {
        String n = NvVoice.norm(t);
        if (startsWith(n, "เสร็จ", "จบ", "หยุดพิมพ์", "พอ", "ยกเลิก", "stop", "done")) { voice.dictating = false; dictateOnceMode = false; voice.stop(); say("已停止语音输入"); return; }
        if (kbd == null) { voice.dictating = false; dictateOnceMode = false; say("键盘没打开"); return; }
        NvKeyboard.Sink sk = kbd.sink;
        if (startsWith(n, "ลบ", "delete", "undo")) { for (int i = 0; i < Math.max(1, lastTyped); i++) kbd.back(); lastTyped = 0; say("已删除"); return; }
        if (sk != null && (n.equals(NvVoice.norm("ส่ง")) || n.equals(NvVoice.norm("搜索")) || n.equals(NvVoice.norm("เอนเตอร์")) || n.equals(NvVoice.norm("ตกลง")) || n.equals("enter") || n.equals("search") || n.equals("send"))) {
            sk.onEnter(kbd.text()); lastTyped = 0; say("已按 Enter"); return;
        }
        String s = t.trim();
        kbd.type(s); lastTyped = s.length();
        say("输入：" + s);
        if (dictateOnceMode) { dictateOnceMode = false; voice.dictating = false; voice.stop(); }
    }


    private static final String[] FILLER = {"เปิดให้หน่อย", "ให้หน่อย", "หน่อย", "ให้ที", "เปิดแอป", "เปิดหน้าต่าง", "开", "关", "แอปพลิเคชัน", "应用", "หน้าต่าง", "ขอ", "ช่วย", "ไปที่", "ไปยัง", "ไป", "open", "launch", "start", "run", "show", "close", "the", "app", "please", "window", "go to"};
    /** last resort: the spoken words are compared by sound with the name of EVERY button / app / tool in the menu; the best (clear) match is pressed */
    private boolean fuzzyOpen(String raw, boolean close) {
        java.util.List<String> heard = new java.util.ArrayList<>();
        heard.add(raw);
        for (String s : voice.alts) if (s != null && !s.trim().isEmpty() && !heard.contains(s.trim())) heard.add(s.trim());
        NvUi.Btn best = null; float bs = 0f, second = 0f;
        for (NvUi.Btn b : menu.allButtons()) {
            if (b.act == null) continue;
            String nm; try { nm = b.label.get(); } catch (Throwable t) { continue; }
            if (nm == null || nm.isEmpty()) continue;
            String nm2 = Tr.t(nm);
            float sc = 0f;
            for (String h : heard) {
                String hh = h.toLowerCase(java.util.Locale.ROOT);
                for (String f : FILLER) hh = hh.replace(f, " ");
                sc = Math.max(sc, Math.max(NvVoice.similar(hh, nm), nm2.equals(nm) ? 0f : NvVoice.similar(hh, nm2)));
                sc = Math.max(sc, NvVoice.similar(h, nm) * 0.96f);
            }
            if (sc > bs) { second = bs; bs = sc; best = b; } else if (sc > second) second = sc;
        }
        if (best == null || bs < 0.72f || (second > bs - 0.04f && bs < 1f)) return false;
        final NvUi.Btn hit = best;
        boolean isOn = hit.on != null && hit.on.get();
        if (close && hit.on != null && !isOn) { say("已经是关闭状态：" + hit.label.get()); return true; }
        if (!close && hit.on != null && isOn) { say("已经是开启状态：" + hit.label.get()); return true; }
        if (close && hit.on == null) { say("这个没法用语音关闭：" + hit.label.get()); return true; }
        say((close ? "关闭 " : "打开 ") + hit.label.get());
        runOnUiThread(() -> { try { hit.act.run(); } catch (Throwable t) { say("做不到：" + t.getClass().getSimpleName()); } });
        return true;
    }

    private void runVoice(String raw) {
        final String n = NvVoice.norm(raw);
        if (n.isEmpty()) return;
        // stop listening
        if (has(n, "หยุดฟัง", "ปิดสั่งเสียง", "เลิกฟัง", "stop listening")) { voice.stop(); say("语音指令已关闭"); return; }
        // dictation
        if (startsWith(n, "พิมพ์", "type ", "dictate")) {
            String rest = after(raw, "พิมพ์", "type", "dictate");
            if (kbd == null || kbd.sink == null) { say("先点一下输入框，然后说 \"输入\""); return; }
            if (!rest.isEmpty()) { dictate(rest); return; }
            voice.dictating = true; lastTyped = 0; say("直接说内容 — 以 \"完成\" / \"发送\" 结束");
            return;
        }
        // search
        if (startsWith(n, "搜索", "search", "เสิร์ช", "หาใน", "google") || (startsWith(n, "หา") && n.length() > 3)) {
            String q = after(raw, "搜索", "search", "เสิร์ช", "google");
            if (q.isEmpty() && raw.trim().startsWith("หา")) q = raw.trim().substring(2).trim();
            if (q.toLowerCase(java.util.Locale.ROOT).startsWith("for ")) q = q.substring(4).trim();
            if (q.isEmpty()) { say("要搜索什么？"); return; }
            int b = firstBrowser();
            if (b >= 0) { brs[b].navigate(q); say("搜索：" + q); }
            else { try { openWebFloating("https://cn.bing.com/search?q=" + java.net.URLEncoder.encode(q, "UTF-8")); } catch (Throwable t) { openWebFloating("https://cn.bing.com"); } say("搜索：" + q); }
            return;
        }
        // browser navigation
        if (has(n, "ย้อนกลับ", "ถอยหลัง", "goback", "pageback") || n.equals("กลับ") || n.equals("back")) { int b = firstBrowser(); if (b >= 0) { brs[b].nav("back"); say("ย้อนกลับ"); } else say("没有打开着的浏览器"); return; }
        if (has(n, "ไปข้างหน้า", "ถัดไป", "forward", "goforward")) { int b = firstBrowser(); if (b >= 0) { brs[b].nav("forward"); say("ไปข้างหน้า"); } return; }
        if (has(n, "รีเฟรช", "โหลดใหม่", "refresh", "reload")) { int b = firstBrowser(); if (b >= 0) { brs[b].nav("reload"); say("โหลดใหม่"); } return; }
        // video
        if (wVideo.visible && has(n, "หยุดวิดีโอ", "พักวิดีโอ", "เล่นต่อ", "เล่นวิดีโอ", "หยุดชั่วคราว", "pause", "play", "resume")) { video.playPause(); say(video.isPlaying() ? "เล่นต่อ" : "หยุดชั่วคราว"); return; }
        if (wVideo.visible && (n.equals("暂停") || n.equals("เล่น") || n.equals("พัก"))) { video.playPause(); say(video.isPlaying() ? "เล่นต่อ" : "หยุดชั่วคราว"); return; }
        // controls
        if (has(n, "จัดกลาง", "รีเซ็ตกลาง", "รีเซนเตอร์", "recenter", "recentre", "re-center", "centerthe", "กลางจอ", "จัดใหม่", "resetview")) { rend.recenter = true; say("已重新居中"); return; }
        if (has(n, "ภาษาอังกฤษ", "english")) { Tr.setThai(false); refreshGlass(); settings.markDirty(); say("English"); return; }
        if (has(n, "ภาษาไทย", "thai")) { Tr.setThai(true); refreshGlass(); settings.markDirty(); say("ภาษาไทย"); return; }
        if (has(n, "ช่วยด้วย", "ทำอะไรได้", "คำสั่ง", "help", "whatcanyou", "commands")) {
            say("试试：打开浏览器 · 打开哔哩哔哩 · 打开大白 · 搜索 … · 全部关闭 · 输入 · 居中 · 影院模式 · 打开水果游戏");
            return;
        }
        boolean close = startsWith(n, "关", "close", "เก็บ", "ซ่อน", "hide", "turnoff", "shutdown", "exit", "dismiss") || has(n, "关");
        boolean open = !close;
        if (close && (has(n, "ทั้งหมด", "ทุกอัน", "ทุกหน้าต่าง", "closeall", "allwindows", "everything", "allapps"))) { closeAllWindows(); say("已关闭全部窗口"); return; }
        // web apps
        String url = webUrlFor(n);
        if (url != null) {
            if (close) { int b = firstBrowser(); if (b >= 0) { brs[b].setShown(false); rend.setVisible(bws[b], false, 0f, 0f); say("已关闭"); } return; }
            openWebFloating(url); return;
        }
        if (has(n, "浏览器", "เบราเซอร์", "เว็บ", "browser", "chrome", "โครม", "internet", "webpage")) {
            if (close) { for (int k = 0; k < brs.length; k++) if (brs[k] != null && bws[k] != null && bws[k].visible) { brs[k].setShown(false); rend.setVisible(bws[k], false, 0f, 0f); } say("浏览器已关闭"); }
            else { openBrowser(-1); say("เปิดเบราว์เซอร์"); }
            return;
        }
        if (has(n, "แป้นพิมพ์", "键盘", "keyboard")) { if (close) hideWin(wKeys); else showWin(wKeys, 0f, kbPitch); say(close ? "ปิดคีย์บอร์ด" : "เปิดคีย์บอร์ด"); return; }
        if (has(n, "设置", "settings")) { if (close) hideWin(wSet); else showWin(wSet, 0f, 5f); say(close ? "ปิดตั้งค่า" : "เปิดตั้งค่า"); return; }
        if (has(n, "切水果", "เกมผลไม้", "ผลไม้", "fruit", "slicing")) { if (close) hideWin(wFruit); else showWin(wFruit, 0f, 2f); say(close ? "关闭水果游戏" : "打开水果游戏"); return; }
        if (has(n, "เกมปืน", "ยิงปืน", "ยิงมอนสเตอร์", "ปืน", "fps", "gun", "shooter")) { if (close) closeGun(); else openGame(true); say(close ? "关闭射击游戏" : "打开射击游戏"); return; }
        if (has(n, "ฟันดาบ", "เกมดาบ", "ดาบ", "มอนสเตอร์", "sword", "monster")) { if (close) hideWin(wSword3); else openGame(false); say(close ? "关闭剑术游戏" : "打开剑术游戏"); return; }
        if (has(n, "时钟", "จับเวลา", "clock", "timer")) { if (close) hideWin(wClock); else showWin(wClock, 18f, 0f); say(close ? "关闭时钟" : "打开时钟"); return; }
        if (has(n, "สถานะ", "status")) { if (close) hideWin(wStats); else showWin(wStats, -18f, 0f); say(close ? "关闭状态窗口" : "打开状态窗口"); return; }
        if (has(n, "ฉากเมือง", "ฉากเสมือน", "โลกเสมือน", "virtualscene", "virtualworld", "citysc", "virtualroom")) { rend.envScene = close ? 0 : 1; say(close ? "切回摄像头画面" : "打开虚拟城市场景"); return; }
        if (has(n, "โรงหนัง", "cinema", "theater")) { rend.cinema = !close; rend.recenter = true; say(close ? "关闭影院模式" : "打开影院模式"); return; }
        if (has(n, "相册", "แกลลอรี่", "图片", "画面", "视频", "gallery", "photos", "pictures", "videos")) {
            if (close) { if (wMedia.visible) media.onClose.run(); if (wVideo.visible) video.onClose.run(); say("已关闭"); }
            else { openGallery(); say("打开相册"); }
            return;
        }
        if (has(n, "กอริลลา", "กอริลล่า", "gorilla")) {
            if (close) return;
            try {
                Intent gi = getPackageManager().getLaunchIntentForPackage("com.htmltoapk.gorillaworld");
                if (gi == null) say("还没安装 Gorilla World"); else { gi.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(gi); }
            } catch (Throwable t) { say("打不开 Gorilla World"); }
            return;
        }
        if (has(n, "菜单", "menu")) { menu.setOpen(open); say(open ? "开菜单" : "关菜单"); return; }
        if (fuzzyOpen(raw, close)) return;
        say("没听懂：" + raw.trim() + "  (可以说 \"救命\")");
    }


    // ---- status shown on the menu dock (clock is drawn by the menu itself) ----
    private long statT = 0;
    private void updateStatus() {
        long now = System.currentTimeMillis();
        if (now - statT < 4000 || menu == null) return;
        statT = now;
        boolean ch = false;
        try {
            android.content.Intent bi = registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int lv = bi.getIntExtra("level", -1), sc = bi.getIntExtra("scale", 100), st = bi.getIntExtra("status", -1);
                int pct = sc > 0 && lv >= 0 ? lv * 100 / sc : -1;
                boolean cg = st == 2 || st == 5;
                if (pct != menu.battery || cg != menu.charging) { menu.battery = pct; menu.charging = cg; ch = true; }
            }
        } catch (Throwable ignored) { }
        try {
            int bars = -1; String kind = "";
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            android.net.NetworkInfo ni = cm == null ? null : cm.getActiveNetworkInfo();
            if (ni != null && ni.isConnected()) {
                if (ni.getType() == android.net.ConnectivityManager.TYPE_WIFI) {
                    kind = "Wi-Fi"; bars = 3;
                    try {
                        android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                        bars = Math.max(1, Math.min(4, android.net.wifi.WifiManager.calculateSignalLevel(wm.getConnectionInfo().getRssi(), 5)));
                    } catch (Throwable ignored) { }
                } else { kind = "手机"; bars = 3; }
            }
            if (bars != menu.net || !kind.equals(menu.netKind)) { menu.net = bars; menu.netKind = kind; ch = true; }
        } catch (Throwable ignored) { }
        boolean mo = voice != null && voice.isOn();
        if (mo != menu.micOn) { menu.micOn = mo; ch = true; }
        if (ch) menu.markDirty();
    }

    /** the search field of the menu: the on-screen keyboard types into the filter */
    private void startMenuSearch() {
        runOnUiThread(() -> {
            if (kbd == null) return;
            kbd.sink = new NvKeyboard.Sink() {
                @Override public void onText(String t) { menu.filter = menu.filter + t; menu.relayout(); }
                @Override public void onBackspace() { String f = menu.filter; if (!f.isEmpty()) { menu.filter = f.substring(0, f.length() - 1); menu.relayout(); } }
                @Override public void onEnter(String all) { hideWin(wKeys); kbd.sink = null; }
            };
            showWin(wKeys, 0f, kbPitch);
        });
    }

    private void buildMenu() {
        buildSettings();
        final int GA = 0xFF5A5A63, GB = 0xFF38383E;
        final java.util.List<NvUi.Btn> tools = menu.addTab("⚙", "系统", "系统与工具");
        tools.add(new NvUi.Btn("⌨", () -> "键盘", () -> wKeys.visible ? "已打开" : "关", () -> wKeys.visible, GA, GB, () -> rend.toggle(wKeys, 0f, kbPitch)));
        tools.add(new NvUi.Btn("🌐", () -> "浏览器", () -> browsersShown() > 0 ? browsersShown() + " 个窗口" : "关", () -> browsersShown() > 0, GA, GB, () -> {
            if (browsersShown() > 0) {                                     // hide them all (they keep their pages and rest quietly)
                for (int k = 0; k < brs.length; k++) if (brs[k] != null && bws[k].visible) { brs[k].setShown(false); rend.setVisible(bws[k], false, 0f, 0f); }
            } else {
                boolean any = false;                                         // bring back the ones that were open
                int back = 0;
                for (int k = 0; k < brs.length; k++) if (brs[k] != null && brs[k].isOpen()) { rend.setVisible(bws[k], true, WEBSLOT[Math.min(back++, WEBSLOT.length - 1)], 4f); brs[k].setActive(true); brs[k].setShown(true); any = true; }
                if (!any) openBrowser(0);
            }
        }));
        tools.add(new NvUi.Btn("🖼", () -> "相册/影院", () -> rend.panoActive() ? "正在看 360° 图" : (wVideo.visible ? "正在播放视频" : (wMedia.visible ? "已开启" : "图片、视频、360°")), () -> wMedia.visible || wVideo.visible || rend.panoActive(), GA, GB, () -> {
            if (wMedia.visible) { media.onClose.run(); }
            else if (wVideo.visible) { video.onClose.run(); }
            else openGallery();
        }));
        tools.add(new NvUi.Btn("🎬", () -> "影院模式", () -> rend.cinema ? "暗室，只看到屏幕" : "关（看到真实房间）", () -> rend.cinema, GA, GB, () -> { rend.cinema = !rend.cinema; rend.recenter = true; }));
        tools.add(new NvUi.Btn("📍", () -> "重新居中", () -> "把菜单放到面前", null, GA, GB, () -> rend.recenter = true));
        menu.home.add(new NvUi.Btn("🌐", () -> "大白（网页版）", () -> "网页版：功能全，需连家里的服务", null, 0xFF2F86B8, 0xFF1A5470, () -> openWebFloating(WEB[0][1])));
        menu.home.add(new NvUi.Btn("🤖", () -> "大白（本机）", () -> chat == null ? "连电脑上的智能体" : (brain != null && brain.isOn() ? "已连接 — 点一下说话" : "未连接（点重试）"), () -> wChat != null && wChat.visible, 0xFF2FA8B8, 0xFF1A6470, () -> {
            if (wChat != null && wChat.visible) { rend.setVisible(wChat, false, 0f, 0f); if (speak != null) speak.stop(); }
            else openChat();
        }));
        menu.home.add(new NvUi.Btn("👁", () -> "物体识别", () -> cam.objOn ? (objLine() == null ? "开 — 看不到东西" : "开 — " + objLine()) : "关", () -> cam.objOn, 0xFF1D7F92, 0xFF0B3C48, () -> setObjOn(!cam.objOn)));
        menu.home.add(new NvUi.Btn("🌆", () -> "背景 AR / VR", () -> rend.envScene == 1 ? "VR 虚拟城市（遮住房间）" : "AR 真实房间（摄像头）", () -> rend.envScene == 1, 0xFF8A5AE0, 0xFF5A32A8, () -> rend.envScene = rend.envScene == 1 ? 0 : 1));
        menu.home.add(new NvUi.Btn("📺", () -> "哔哩哔哩", () -> "网页版 B 站", null, 0xFFF25C7C, 0xFFB02448, () -> openWebFloating("https://www.bilibili.com")));
        menu.home.add(new NvUi.Btn("⚙", () -> "设置", () -> wSet.visible ? "已开启" : "控制、显示、VR、实验", () -> wSet.visible, GA, GB, () -> rend.toggle(wSet, 0f, 5f)));
        tools.add(new NvUi.Btn("🌆", () -> "虚拟城市场景", () -> rend.envScene == 1 ? "开（替代摄像头画面）" : "关（看到真实房间）", () -> rend.envScene == 1, 0xFF8A5AE0, 0xFF5A32A8, () -> rend.envScene = rend.envScene == 1 ? 0 : 1));
        tools.add(new NvUi.Btn("🧊", () -> "3D 模式", () -> Nv3DHands.MODE_N[Math.max(0, Math.min(3, rend.h3.mode))] + " — 点击切换", () -> rend.h3.mode > 0, 0xFF3FA7D6, 0xFF2A6C99, () -> {
            Nv3DHands h = rend.h3;
            h.mode = h.mode == 0 ? 1 : h.mode == 1 ? 3 : 0;               // off -> hands only -> full 3D scene -> off
            if (h.mode > 0) h.lastMode = h.mode;
            save3d();
        }));
        tools.add(new NvUi.Btn("🤟", () -> "左手手势 🤟🏻 切换 3D 模式", () -> rend.h3.gesture ? "开 (保持手势 1 秒)" : "关", () -> rend.h3.gesture, GA, GB, () -> { rend.h3.gesture = !rend.h3.gesture; save3d(); }));
        tools.add(new NvUi.Btn("🙌", () -> "🤟 手势两只手都可以", () -> rend.h3.gestureBoth ? "开 (左手识别不稳时用)" : "关 (仅左手)", () -> rend.h3.gestureBoth, GA, GB, () -> { rend.h3.gestureBoth = !rend.h3.gestureBoth; save3d(); }));
        tools.add(new NvUi.Btn("🎙", () -> "语音指令", () -> voice.isOn() ? "正在听 — 说 \"嘿 Pocket\" 然后下指令" : "关（点击开启）", () -> voice.isOn(), 0xFFE0506A, 0xFFA02A42, () -> toggleVoice()));
        tools.add(new NvUi.Btn("🗣", () -> "现在说指令", () -> "无需唤醒词，8 秒内说话", null, GA, GB, () -> voiceAsk(true)));
        tools.add(new NvUi.Btn("👁", () -> "物体识别", () -> cam.objOn ? (objLine() == null ? "开 — 看不到东西" : "开 — " + objLine()) : "关", () -> cam.objOn, 0xFF1D7F92, 0xFF0B3C48, () -> setObjOn(!cam.objOn)));
        tools.add(new NvUi.Btn("🧠", () -> "识别模型", () -> {
            String mn = cam.objects.modelName();
            return mn.contains("11n") ? "n 小档 — 最快 ~110ms（默认）" : mn.contains("11m") ? "m 中档 — 分最高但 ~460ms" : "s 中档 — 召回多但 ~400ms";
        }, null, 0xFF3A2F7A, 0xFF1E1848, () -> {
            // 三档都在包里：戴着头显自己比，哪个认得清就用哪个
            String[] all = {"mp/yolo11s-int8.tflite", "mp/yolo11m-int8.tflite", "mp/yolo11n-int8.tflite"};
            String cur = cam.objects.modelName();
            int nx = 0;
            for (int k = 0; k < all.length; k++) if (all[k].equals(cur)) { nx = (k + 1) % all.length; break; }
            cam.objects.setModel(all[nx]);
            getSharedPreferences("pxr_obj", MODE_PRIVATE).edit().putString("model", all[nx]).apply();
            err = "识别模型 → " + all[nx].replace("mp/yolo11", "").replace("-int8.tflite", "");
        }));
        tools.add(new NvUi.Btn("🤖", () -> "让 AI 分析眼前", () -> objLine() == null ? "先对着东西" : "问大白这是什么场景", null, GA, GB, () -> askAiWhatISee()));
        tools.add(new NvUi.Btn("⏱", () -> "时钟/计时器", () -> wClock.visible ? "已开启" : "关", () -> wClock.visible, GA, GB, () -> rend.toggle(wClock, 18f, 0f)));
        tools.add(new NvUi.Btn("📈", () -> "系统状态", () -> wStats.visible ? "已开启" : "关", () -> wStats.visible, GA, GB, () -> rend.toggle(wStats, -18f, 0f)));
        tools.add(new NvUi.Btn("🕸", () -> "网页版（备用）", () -> "打开原来的网页", null, 0xFF8D6BFF, 0xFF4A2FB8, () -> runOnUiThread(() -> {
            try { startActivity(new android.content.Intent(this, MainActivity.class)); } catch (Throwable t) { err = "web: " + t; }
            finish();
        })));
        tools.add(new NvUi.Btn("⏻", () -> "退出应用", () -> "退出 Phoenix XR", null, 0xFF6A3036, 0xFF4A2024, () -> runOnUiThread(() -> finishAffinity())));

        menu.onMic = () -> toggleVoice();
        menu.onSearch = () -> startMenuSearch();
        menu.dock.add(new NvUi.Btn("🏠", () -> "菜单", null, () -> menu.open, 0, 0, () -> menu.toggleOpen()));
        tools.add(new NvUi.Btn("🥽", () -> "分屏", () -> rend.stereo ? "开（两只眼各一块画面）" : "关", () -> rend.stereo, GA, GB, () -> rend.stereo = !rend.stereo));
        tools.add(new NvUi.Btn("👓", () -> "镜片", () -> "第 " + (rend.lens + 1) + " 档 — 点一下换一档", () -> rend.lens > 0, GA, GB, () -> rend.lens = (rend.lens + 1) % 4));
        tools.add(new NvUi.Btn("✋", () -> "预测", () -> rend.predict ? "开（手跟得更紧）" : "关", () -> rend.predict, GA, GB, () -> rend.predict = !rend.predict));
        // the menu comes back on the category and the place it was last left on; the web apps are only the first-run default
        try {
            android.content.SharedPreferences sp = getSharedPreferences("phoenixxr_native", MODE_PRIVATE);
            int savedTab = sp.contains("menuVer2") ? sp.getInt("menuTab", 0) : -1;      // the side bar lost two categories: once after that change the menu opens on the home cards again
            if (savedTab >= 0 && savedTab < menu.tabCount()) menu.restoreSnap(savedTab, 0, 0f);
            else menu.startAt(0);
            sp.edit().putInt("menuVer2", 2).apply();
        } catch (Throwable t) { menu.startAt(0); }
        menu.relayout();
    }

    /** the real logo of a website for its card: kept on the phone after the first time (so it also shows offline), fetched in the background */
    private void loadLogo(final NvUi.Btn b, final String url) {
        new Thread(() -> {
            try {
                String host = android.net.Uri.parse(url).getHost();
                if (host == null) return;
                java.io.File f = new java.io.File(getCacheDir(), "logo_" + host.replaceAll("[^a-z0-9.]", "_") + ".png");
                android.graphics.Bitmap src = f.exists() ? android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath()) : null;
                if (src == null) {
                    android.graphics.Bitmap got = null;
                    for (String u : new String[]{"https://icons.duckduckgo.com/ip3/" + host + ".ico",
                                                 "https://www.google.com/s2/favicons?domain=" + host + "&sz=128"}) {
                        try {
                            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
                            c.setConnectTimeout(3500); c.setReadTimeout(3500);
                            try (java.io.InputStream in = c.getInputStream()) { got = android.graphics.BitmapFactory.decodeStream(in); }
                            if (got != null) break;
                        } catch (Throwable ignored) { }
                    }
                    src = got;
                    if (src == null) return;
                    try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) { src.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o); } catch (Throwable ignored) { }
                }
                // on a light rounded plate, so a dark or white logo is seen on the dark card
                android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(160, 160, android.graphics.Bitmap.Config.ARGB_8888);
                android.graphics.Canvas cv = new android.graphics.Canvas(bm);
                android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);
                p.setColor(0xFFF4F6FA);
                cv.drawRoundRect(new android.graphics.RectF(0, 0, 160, 160), 36, 36, p);
                cv.drawBitmap(src, null, new android.graphics.RectF(30, 30, 130, 130), p);
                b.icon = bm;
                runOnUiThread(() -> menu.relayout());
            } catch (Throwable ignored) { }
        }, "logo").start();
    }

    private static android.graphics.Bitmap iconOf(android.graphics.drawable.Drawable d) {
        android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(96, 96, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(bm);
        d.setBounds(0, 0, 96, 96);
        d.draw(c);
        return bm;
    }

    @Override public void onRequestPermissionsResult(int rc, String[] p, int[] r) {
        if (rc == 78) {
            if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) { if (voiceAfterPerm) { if (voiceOnce) voice.listenOnce(); else voice.start(); } }
            else menu.toast("还没获得麦克风授权");
            voiceAfterPerm = false;
            return;
        }
        if (rc == 79 || rc == 80) {                                     // a page inside a browser window wants the microphone / the camera
            boolean ok = r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED;
            for (NvBrowser b : brs) if (b != null) b.onPermissionResult(rc, ok);
            if (!ok) menu.toast(rc == 79 ? "还没获得麦克风授权" : "还没获得摄像头授权");
            return;
        }
        if (rc == 77) {                                                  // pictures / videos permission (the app keeps running if it is refused)
            if (hasMediaPerm()) { media.reload(); rend.setVisible(wMedia, true, 0f, 0f); }
            else menu.toast("还没获得读取图片的授权");
            return;
        }
        if (r.length == 0 || r[0] != PackageManager.PERMISSION_GRANTED) finish();
        else { gl.onPause(); gl.onResume(); }
    }

    private void immersive() {
        try {                                                  // the picture also under the camera hole / notch (on the side of the front camera), so the app is really full screen
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.layoutInDisplayCutoutMode = android.os.Build.VERSION.SDK_INT >= 30 ? 3 : 1;    // ALWAYS (30+) / SHORT_EDGES
                getWindow().setAttributes(lp);
            }
        } catch (Throwable ignored) { }
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    /** is the VR screen in front? (a floating app that jumps onto the phone's own screen makes this false) */
    public static volatile boolean resumed = false;

    @Override protected void onResume() {
        fgNow = true;
        super.onResume();
        resumed = true;
        immersive();
        ensureWake();                                            // 唤醒词常驻：只要在大白里就一直听着
        if (voiceResume && voice != null && micOk()) { voiceResume = false; voice.start(); }
        gl.onResume();
        try {
            sm = (android.hardware.SensorManager) getSystemService(SENSOR_SERVICE);
            rotSensor = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR);
            if (rotSensor == null) rotSensor = sm.getDefaultSensor(android.hardware.Sensor.TYPE_ROTATION_VECTOR);
            magSensor = rotSensor != null && rotSensor.getType() == android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR ? sm.getDefaultSensor(android.hardware.Sensor.TYPE_ROTATION_VECTOR) : null;
            if (rotSensor != null) {                                 // fast readings (200 per second) so turning the head looks smooth
                boolean okFast = false;
                try { okFast = sm.registerListener(sl, rotSensor, 5000); } catch (Throwable ignored) { }
                if (!okFast) sm.registerListener(sl, rotSensor, android.hardware.SensorManager.SENSOR_DELAY_GAME);
            }
            if (magSensor != null) sm.registerListener(sl, magSensor, android.hardware.SensorManager.SENSOR_DELAY_UI);
            else err = "no turn sensor";
        } catch (Throwable t) { err = "sensor: " + t; }
        rend.recenter = true;
        ui.post(tick);
    }

    /** the main menu is the one window the user keeps reaching for: it comes back where it was left, also after a restart */
    private void saveMenuPlace() {
        if (wMenu == null || !wMenu.hasSaved) return;
        try {
            getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit()
                    .putBoolean("menuSaved", true).putFloat("menuYaw", wMenu.svYaw).putFloat("menuPitch", wMenu.svPitch)
                    .putFloat("menuScale", wMenu.svScale).putFloat("menuDist", wMenu.svDist).apply();
        } catch (Throwable ignored) { }
    }

    private void loadMenuPlace() {
        if (wMenu == null) return;
        try {
            android.content.SharedPreferences sp = getSharedPreferences("phoenixxr_native", MODE_PRIVATE);
            boolean fresh = sp.getInt("menuSize2", 0) == 2;      // 面板宽度改过一版：旧的大小/位置是按小面板拖的，照搬只会把它又变回去
            sp.edit().putInt("menuSize2", 2).apply();
            if (!fresh || !sp.getBoolean("menuSaved", false)) return;
            wMenu.svYaw = sp.getFloat("menuYaw", 0f); wMenu.svPitch = sp.getFloat("menuPitch", 0f);
            wMenu.svScale = sp.getFloat("menuScale", 1f); wMenu.svDist = sp.getFloat("menuDist", 1.5f);
            wMenu.hasSaved = true;
        } catch (Throwable ignored) { }
    }

    @Override protected void onPause() {
        fgNow = false;
        resumed = false;
        saveMenuPlace();
        try {
            getSharedPreferences("phoenixxr_native", MODE_PRIVATE).edit()
                    .putInt("menuTab", menu.tabSnap()).putInt("menuPage", menu.pageSnap()).putFloat("menuScroll", menu.scrollSnap()).apply();
        } catch (Throwable ignored) { }
        saveSessionNow();                                                 // 走之前把现场存下来：下次进去照原样摆回
        savePrefsNow();
        ui.removeCallbacks(tick);
        try { if (sm != null) sm.unregisterListener(sl); } catch (Throwable ignored) { }
        voiceResume = voice != null && voice.isOn() && !voice.once();
        if (voice != null) voice.stop();
        cam.stop();
        try { if (ar != null) ar.stop(); } catch (Throwable ignored) { }
        ar = null; if (rend != null) rend.ar = null;
        if (eye != null) eye.stop();
        gl.onPause();
        super.onPause();
    }

    @Override protected void onDestroy() {
        dead = true;
        try { if (wake != null) wake.release(); } catch (Throwable ignored) { }
        try { if (speak != null) speak.release(); } catch (Throwable ignored) { }
        try { if (brain != null) brain.close(); } catch (Throwable ignored) { }
        try { if (video != null) video.release(); } catch (Throwable ignored) { }
        bgIo.shutdown();
        for (NvBrowser b : brs) { try { if (b != null) b.close(); } catch (Throwable ignored) { } }
        super.onDestroy();
    }

    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (f) immersive(); }

    // called on the drawing thread when a new camera texture exists
    @Override public void onCamSurface(SurfaceTexture st) {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        try { rend.dispRot = getWindowManager().getDefaultDisplay().getRotation(); } catch (Throwable ignored) { }
        if (eye != null) eye.start();
        if (mrOn && startAr()) return;
        cam.start(st);
    }

    /** 开 AR 那条腿；起不来就当场退回单目，绝不空转 */
    private boolean startAr() {
        try {
            NvPoseAr a = new NvPoseAr();
            boolean ok = a.start(this, rend.camTexId, new NvPoseAr.Sink() {
                @Override public void onArImage(android.media.Image img, long ts) { cam.processArAsync(img, ts); }
                @Override public void onArPlaneCount(int n) { arPlanes = n; }
            });
            if (!ok) { arErr = a.error(); ar = null; rend.ar = null; return false; }
            ar = a; rend.ar = a; rend.pose = a; cam.startAr(); arErr = "";
            return true;
        } catch (Throwable t) {
            arErr = String.valueOf(t); ar = null; rend.ar = null;
            return false;
        }
    }

    @Override public void onImageSize(int w, int h, boolean rot180) { rend.setImage(w, h, rot180); }

    @Override public void onError(String msg) { err = msg; }
}
