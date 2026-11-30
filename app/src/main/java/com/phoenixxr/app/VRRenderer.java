package com.phoenixxr.app;

import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/** Draws camera -> small scene picture (+ hand skeleton) -> screen, mono or split (VR box) with optional lens warp. */
public class VRRenderer implements GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {
    public interface Host { void onCamSurface(SurfaceTexture st); }

    private static final float[] LENS_K = {0f, 0.12f, 0.22f, 0.35f};
    private static final int[] BONES = {0,1,1,2,2,3,3,4, 0,5,5,6,6,7,7,8, 5,9,9,10,10,11,11,12, 9,13,13,14,14,15,15,16, 13,17,17,18,18,19,19,20, 0,17};

    private final Host host;
    private final NvCam cam;
    public volatile boolean stereo = true;
    public volatile NvGameWorld world3 = null;              // the 3D game in the room (the sword monsters or the gun game, one at a time), drawn while its window is shown
    public volatile Win world3Win = null;
    public final Nv3DHands h3 = new Nv3DHands();         // 3D mode: hands as 3D models, 3D things in the room, the left-hand 🤟 sign that switches it
    private float ilyProg = 0f, ilyNx = 0f, ilyNy = 0f;
    private final int[] depthRb = new int[1];
    public volatile int lens = 1;
    public volatile float chroma = 0f;                    // lens colour fringes (red / blue edges): the three colours are drawn a hair apart at the edges, the other way round
    public volatile float fps = 0;
    public volatile int fpsCap = 0;                        // 0 = as fast as the screen allows; 30 / 45 = slow down to save heat and battery
    public volatile boolean autoRes = true;                // lower the size of the picture when the frame rate cannot be kept, and raise it again when there is room
    public volatile float sceneScale = 1f;                 // 0.6 .. 1
    private long lastScaleT = 0, lastFrameNs = 0;
    public volatile boolean predict = true;
    public volatile int envScene = 0;       // 0 = the camera picture, 1 = a made-up dusk city instead (a virtual room around you)
    public volatile int skel = 0;           // 0 off, 1 skeleton, 2 glass hand (camera cut-out), 3 glowing outline (camera cut-out), 4 real hand through, 5 glass hand from the model points only (no camera pixels), 6 glowing outline from the model points only
    public volatile float predMs = 0;
    public NvUi ui;
    private int progUi, uiTex = 0;
    private volatile float[] rotNow = new float[]{1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
    public volatile boolean recenter = false;
    public volatile boolean cinema = false;                // dark room: no camera picture, only the windows marked showInCinema
    public volatile float eyeShift = 0.12f;                // VR split view: how far each eye's picture is moved towards the nose (fixes a doubled picture)
    public volatile float lift = 0f;                      // brightens a dark camera picture (0 = off)
    public volatile float sharpen = 0.5f;                  // camera picture sharpening 0..1
    private boolean shown(Win w) { return w.visible && (!cinema || w.showInCinema); }
    private final float[] mP = new float[16], mM = new float[16];
    private float tanH = 0.65f, tanV = 0.37f;           // what the windows are drawn with (the field of view you see)
    private float tanHc = 0.65f, tanVc = 0.37f;         // what the camera picture covers (hands, pointer)
    private float winZoom = 1f;                          // windows are drawn this much bigger in the VR split view
    private float camScale = 1f;                        // camera picture size relative to the scene (below 1 = smaller, with a dark border)
    public volatile float uiFov = 0.64f;                // v3.231: scale of the field of view the windows are drawn with over the camera picture (1 = as the camera says; measured on the phone: 0.67 -> windows move ~0.8x the room, 0.55 -> ~1.3x, 0.64 -> ~0.94x)
    public volatile float dbgHfCam = 0f, dbgHfUse = 0f; // (HUD) the camera's field of view the app reads from the phone, and the one it draws with
    public volatile float vrFov = 80f;                 // VR split view: how wide each eye's view is in degrees; should match the headset lenses
    private static final float PANEL_D = 1.5f;
    private int progPanel, progVid, progPano, progEnv;
    // ---- 360 picture around the user (replaces the camera picture while it is on) ----
    private volatile android.graphics.Bitmap panoBmp = null;
    private volatile int panoCmd = 0;                       // 1 = show panoBmp, 2 = switch off
    private volatile boolean panoOn = false;
    private int panoTex = 0;
    private float panoLon0 = 0f;
    private final float[] rm3 = new float[9];
    public boolean panoActive() { return panoOn || panoCmd == 1; }
    /** a whole-sky (equirectangular) picture to look around in; null = back to the camera */
    public void setPano(android.graphics.Bitmap b) { panoBmp = b; panoCmd = b == null ? 2 : 1; }
    private float cnx = 0, cny = 0;
    // One Euro filter state for the pointer (the raw fingertip in, the steady one out)
    private float oeVx = 0f, oeVy = 0f, oePx = 0f, oePy = 0f; private long oeT = 0;
    /** the filter's smoothing for a given cut-off frequency (Hz) at this frame length: 1 = no smoothing, 0 = frozen */
    private static float oneEAlpha(float cut, float dt) {
        float tau = 1f / (2f * (float) Math.PI * Math.max(0.01f, cut));
        return 1f / (1f + tau / Math.max(1e-4f, dt));
    }
    private volatile float[] rotPrev = null;
    private volatile long tPrev = 0, tLast = 0;
    private volatile float[] rotView = new float[]{1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};   // what the picture is drawn with (the turn, carried on to this very moment)
    public void setRotation(float[] m) {
        float[] c = m.clone();
        rotPrev = rotNow; tPrev = tLast; tLast = System.nanoTime();
        rotNow = c;
        synchronized (rhLock) { rhT[rhI] = System.nanoTime(); rhM[rhI] = c; rhI = (rhI + 1) % rhT.length; }
    }
    // camera picture timewarp: the picture is ~100 ms old when it is shown, so it is turned by how far the head has turned since it was taken
    public volatile boolean reproj = true;
    public volatile int camLagMs = 80;                    // used when the picture's own time cannot be trusted
    public volatile float camLagMeasured = 0f;            // how old the picture really is when shown (ms); 0 = not known
    private final Object rhLock = new Object();
    private final long[] rhT = new long[160];
    private final float[][] rhM = new float[160][];
    private int rhI = 0;
    private float[] frameRot = null;
    private final float[] dm3 = new float[9];
    /** keep the turn a clean rotation (columns of length 1, at right angles) */
    private static void ortho(float[] m) {
        float a0 = m[0], a1 = m[1], a2 = m[2];
        float l = (float) Math.sqrt(a0 * a0 + a1 * a1 + a2 * a2); if (l < 1e-6f) return;
        a0 /= l; a1 /= l; a2 /= l;
        float b0 = m[4], b1 = m[5], b2 = m[6];
        float d = a0 * b0 + a1 * b1 + a2 * b2;
        b0 -= d * a0; b1 -= d * a1; b2 -= d * a2;
        l = (float) Math.sqrt(b0 * b0 + b1 * b1 + b2 * b2); if (l < 1e-6f) return;
        b0 /= l; b1 /= l; b2 /= l;
        m[0] = a0; m[1] = a1; m[2] = a2; m[4] = b0; m[5] = b1; m[6] = b2;
        m[8] = a1 * b2 - a2 * b1; m[9] = a2 * b0 - a0 * b2; m[10] = a0 * b1 - a1 * b0;
        m[3] = m[7] = m[11] = m[12] = m[13] = m[14] = 0f; m[15] = 1f;
    }

    /** the head's turn at a moment in the past, in between the two readings around it (smooth even when the sensor is slow) */
    private float[] rotBefore(long t) {
        synchronized (rhLock) {
            float[] a = null, b = null; long ta = Long.MIN_VALUE, tb = Long.MAX_VALUE;
            for (int i = 0; i < rhT.length; i++) {
                if (rhM[i] == null) continue;
                if (rhT[i] <= t && rhT[i] > ta) { ta = rhT[i]; a = rhM[i]; }
                if (rhT[i] > t && rhT[i] < tb) { tb = rhT[i]; b = rhM[i]; }
            }
            if (a == null || b == null || tb - ta > 100_000_000L) return a;
            float f = (float) (t - ta) / (float) (tb - ta);
            float[] o = new float[16];
            for (int i = 0; i < 16; i++) o[i] = a[i] + (b[i] - a[i]) * f;
            ortho(o);
            return o;
        }
    }

    /** once per picture: carry the last two readings on to this moment, so the view turns smoothly even if the sensor is slower than the screen */
    private float[] rvSm = null;
    private void updateView() {
        NvPoseAr a = ar;
        if (a != null && a.isOn() && a.tracked()) {
            float[] v = a.view();
            if (v != null) { float[] c = v.clone(); rotView = c; rvSm = c; return; }   // ARCore 给的就是真位姿：不再预测、不再平滑
        }
        float[] r1 = rotNow; long t1 = tLast;
        long now = System.nanoTime();
        if (r1 == null) return;
        // the turning speed is measured over about 40 ms, not between the last two readings: the readings reach the app in bunches, so two neighbours can be
        // 0.3 ms or 9 ms apart in arrival time, and a speed taken from them jumps about (the windows then sway while you turn)
        float[] r0 = null; long t0 = 0;
        synchronized (rhLock) {
            int n = rhT.length;
            for (int k = 1; k < n; k++) {
                int idx = ((rhI - 1 - k) % n + n) % n;
                if (rhM[idx] == null || rhT[idx] == 0 || rhT[idx] > t1) break;
                r0 = rhM[idx]; t0 = rhT[idx];
                if (t1 - rhT[idx] >= 40_000_000L) break;
            }
        }
        float span = (t1 - t0) / 1e9f, dt = (now - t1) / 1e9f;
        if (r0 == null || span < 0.012f || span > 0.25f || dt <= 0f) { rotView = r1; rvSm = r1.clone(); return; }
        // how fast the head is turning (rad/s): the angle of R1 * R0^T over the time between the two readings
        float tr = 0f;
        for (int r = 0; r < 3; r++) for (int j = 0; j < 3; j++) tr += r1[j * 4 + r] * r0[j * 4 + r];
        float ang = (float) Math.acos(Math.max(-1f, Math.min(1f, (tr - 1f) * 0.5f)));
        float speed = ang / span;
        // sticky when still: the sensor's tiny noise must not make the windows tremble, so below a slow turn the view is not carried forward and is eased heavily;
        // from a calm turn upwards it follows at once (no lag while you really move your head)
        float f = Math.max(0f, Math.min(1f, (speed - 0.02f) / 0.05f));        // 1 deg/s and slower: held still; 4.6 deg/s and faster: follows at once      // (it was 0.04 .. 0.34 rad/s: a slow turn was eased more than a quicker one, and the windows swayed while turning)
        float k = Math.min(dt, 0.004f) / span * f;             // never look further ahead than 12 ms (25 ms made the windows swing past when the head stopped)
        float[] e = new float[9];
        for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) {
            float dl = 0f;
            for (int j = 0; j < 3; j++) dl += r1[j * 4 + r] * r0[j * 4 + c];          // R1 * R0^T
            e[r * 3 + c] = (r == c ? 1f : 0f) + k * (dl - (r == c ? 1f : 0f));
        }
        float[] o = new float[16];
        for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) {
            float sm = 0f;
            for (int j = 0; j < 3; j++) sm += e[r * 3 + j] * r1[c * 4 + j];
            o[c * 4 + r] = sm;
        }
        ortho(o);
        float[] pv = rvSm;
        if (pv != null) {
            float tq = 0f;
            for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) tq += o[c * 4 + r] * pv[c * 4 + r];
            float dev = (float) Math.acos(Math.max(-1f, Math.min(1f, (tq - 1f) * 0.5f)));     // how far the new turn is from what is shown now (rad)
            float al = 0.15f + 0.85f * f;                                // turning slowly must not lag behind the room (the windows then seem to swim and tilt against the camera picture)
            if (f < 0.3f && dev < 0.0012f) al = 0f;                    // still and less than ~0.07 deg off: it does not move at all (no trembling)
                                  // held still: only 8 % of the way each picture, so hand tremor and sensor noise do not show                      // still: 10 % of the way each picture; turning: all the way
            for (int i = 0; i < 16; i++) o[i] = pv[i] + (o[i] - pv[i]) * al;
            ortho(o);
        }
        rvSm = o.clone();
        rotView = o;
    }
    public float[] rotCopy() { return rotNow; }
    public volatile NvMotion motion;
    /** 位姿源（真 MR 的地基）。现在挂的是单目估计那条腿，ARCore 那条腿接上后换实现即可，渲染不用改。 */
    public volatile NvPose pose;
    /** AR 那条腿。非空且在跑时，位姿/相机图/贴图坐标全走它 */
    public volatile NvPoseAr ar;
    /** 相机纹理 id（AR 那条腿要把图像写进这张纹理，而不是走 SurfaceTexture） */
    public volatile int camTexId = 0;
    /** display rotation（Surface.ROTATION_*），ARCore 要它才能把相机图摆正 */
    public volatile int dispRot = 0;
    private final float[] arM3 = new float[9];
    /** NvPoseAr 给的 6 个数（列主序的 2x3：两列 + 平移）补成 shader 要的 mat3 */
    private float[] arMatrix(float[] u) {
        if (u == null || u.length < 6) {
            arM3[0] = 1f; arM3[1] = 0f; arM3[2] = 0f;
            arM3[3] = 0f; arM3[4] = 1f; arM3[5] = 0f;
            arM3[6] = 0f; arM3[7] = 0f; arM3[8] = 1f;
            return arM3;
        }
        arM3[0] = u[0]; arM3[1] = u[1]; arM3[2] = 0f;
        arM3[3] = u[2]; arM3[4] = u[3]; arM3[5] = 0f;
        arM3[6] = u[4]; arM3[7] = u[5]; arM3[8] = 1f;
        return arM3;
    }
    private final float[] tE = new float[16], tF = new float[16];
    private void shiftBy(Win w, float[] m, float ux, float uy, float uz) {   // the user is at (ux,uy,uz); the window was set up at its base
        android.opengl.Matrix.setIdentityM(tE, 0);
        android.opengl.Matrix.translateM(tE, 0, w.wx - ux, w.wy - uy, w.wz - uz);
        android.opengl.Matrix.multiplyMM(tF, 0, tE, 0, m, 0);
        System.arraycopy(tF, 0, m, 0, 16);
    }
    public volatile boolean flatWins = false;             // off (default): every window is a real flat thing in the room, seen in true perspective (no roll correction of any kind). On: it is turned square to the screen instead (top edge level with the screen, no perspective)
    public volatile boolean floaty = false;               // windows stay perfectly still unless this is switched on
    public volatile int cursorSz = 0;                     // 0 small and faint, 1 medium, 2 large
    // ---- v4.2 伸手触摸（空间点按）：窗口是一块挂在手臂够得到的距离上的板子，指尖真的伸到板面上才点得到 ----
    // v4.6 默认关。查了 Apple HIG：visionOS 的 tap 是 indirect gesture——眼睛指出目标，捏合只是"是"，
    // 手放在哪里（甚至腿上）都算数，从来没有"伸到目标那里"这回事。伸手够到是我们自己加的门槛，删掉。
    // 这一段代码留着：想试"摸板子"的人可以在设置里打开。
    public volatile boolean touchMode = false;             // 关（默认）= Vision Pro 式隔空点；开 = 手要伸到板面
    public volatile float panelDist = 0.38f;               // 只给伸手模式用：窗口挂多远（米）
    public volatile float reachTol = 0.14f;                // 指尖离板面多近算碰到（米）
    public volatile float touchCal = 1f;                   // 手掌长度的个体差异
    public volatile float palmRef = 0f;                    // 校准：指尖碰到板面时手掌占图片的比例（0 = 没校准，用几何换算）
    private static final float PALM_M = 0.095f;            // 手掌真实长度（腕 -> 中指根）约 9.5 厘米
    private static final float TIP_M = 0.06f;              // 掌心到指尖还有这么长：指尖比掌心靠前这一截
    private float handPalm = 0f;                           // 手掌占图片宽度的比例（平滑后）
    private float handM = 0f;                              // 手到眼睛的估计距离（米）
    private float reachGap = 0f;                           // 指尖到窗口平面的差（米，+ = 已经穿过去）
    private Win reachWin = null, nearWin = null;            // 够到的窗口 / 正对着但够不到的窗口
    private Win lastTarget = null;                         // 上一帧真正的目标：目标在边界上闪的时候靠它把“按着”的状态接住
    private long lastTargetT = 0;
    // v4.6 hover 落定：指针在同一个目标上停住这么久，捏合才算点它。Vision Pro 的防误触来自"眼睛看着才 hover"，
    // 我们用"手停稳才算指着"，效果一样，而且不靠任何距离——换多大的屏幕都成立。
    private Win hoverWin = null;
    private long hoverT0 = 0;
    private static final long HOVER_MS = 100;
    private boolean reachFar = false;                      // 正对着一块板子但还没够到（光标画成橙色）
    private long reachT = 0;                               // 刚够到的那一刻（绿色涟漪）
    // v4.3 比例判定：绝对米数不可用——相机焦距、FOV 映射、手掌多长，三个假设的误差叠起来能差一倍，
    // 于是“要伸到笔直才够到”。只用手掌在画面里的比例：它只跟手离镜头多远有关，
    // 跟屏幕多大、镜头焦距多少、窗口挂在多远一点关系都没有。
    public volatile float reachPct = 0f, reachNeed = 0f;   // 此刻的手掌比例 / 够到板面需要降到多少（显示用）
    // v4.3 点击冷却：一次点击之后，手指在阈值边上抖出来的“松开又捏上”不算第二次点击。
    // 一秒抖出好几次点击是误触的最大来源，而人的点击节奏本来就在 300ms 以上。
    private static final long CLICK_GAP = 420;
    private static final long PINCH_OPEN_MS = 220;   // 手要张开这么久才算真松手（一帧的抖动不算）
    private long lastClickT = 0;

    public volatile String reachDbg = "";
    private long reachDbgT = 0;
    // v3.26x: a mouse pointer instead of a hand: an arrow that follows the fingertip, and a click is simply RESTING on a thing
    public volatile boolean dwellClick = false;           // off, and it stays off: resting the pointer clicks nothing. The pinch is the only yes.
    public volatile float dwellS = 0.8f;                  // how long the pointer has to rest before it clicks
    public volatile int cursorLook = 1;                   // 0 the old ring + dot, 1 an arrow like a mouse pointer, 2 a gaze reticle (the eye's own aim: a ring that breathes on what it rests on)
    // v4.0 GAZE AIM: the two jobs of a pointer are split across two channels that cannot be confused with each other.
    // The head says WHERE (a 200 Hz gyro, never lost, never shaky: the reticle is the middle of the view, so it does not move at all),
    // the hand says ONLY "yes" (one pinch, a yes/no, no shape to tell apart from another shape). Every pose-shaped click
    // (poking, resting, palm-slide scrolling) is off while this is on: with one channel doing one job there is nothing left to guess.
    public volatile boolean gazeAim = true;   // 指针钉在视野正中，只转头去对目标。默认开：这是唯一做不到“指针自己跑”的模式
    // v4.7 眼睛当鼠标：照 Vision Pro 的分工——眼睛只负责「瞄准」，手只负责「确认」。
    // 手放在哪儿、抬不抬、伸不伸都不参与指向，盯着目标捏一下就成。
    public volatile boolean eyeAim = false;   // 眼睛瞄准（虹膜会漂，尤其手进了前置画面；手动开）
    // 虹膜偏 1 眼宽，指针走多少。整只眼球能转的幅度大约 ±15% 眼宽，放大约 4 倍就够覆盖屏幕；
    // 再大就不是放大了，是把生理抖动放大给人看。
    public volatile float eyeGainX = 4.2f;
    public volatile float eyeGainY = 3.9f;
    public volatile boolean eyeFlipX = false, eyeFlipY = false;   // 前置镜头的方向因机器而异，反了一眼就能看出来
    private float eyePx = 0f, eyePy = 0f;
    // One Euro Filter（Casiez 2012）：眼睛停住时狠平滑吃掉生理抖动，一动起来立刻降延迟跟上。
    // 固定系数做不到这件事——系数大了静止就抖，系数小了动起来就黏。
    private float euX = 0f, euY = 0f, euVX = 0f, euVY = 0f;
    private boolean euInit = false;
    private long eyeLastMs = 0, eyeMoveT = 0, eyeLogT = 0;
    private static final float EU_MINCUT = 0.9f;    // 静止截止频率 Hz：越低越稳
    private static final float EU_BETA = 0.010f;    // 速度系数：动得越快，截止频率抬得越高
    private static final float EU_DCUT = 1.0f;      // 求速度用的截止频率
    private Win eyeHover = null, eyeCand = null;
    private long eyeCandT = 0, eyeHoverT = 0;
    public NvEye eye = null;                               // 眼睛当鼠标：前置摄像头看着虹膜，指针跟着视线走（Vision Pro 的做法）
    // v4.1 SPACE MOUSE: the hand is a mouse, not a laser pointer. A laser pointer has to be held up and aimed, its shake is the shake of the hand,
    // and hitting anything means holding the arm out — which is the one thing nobody wants to do for an hour. So the hand only supplies MOVEMENT:
    // a fingertip that travels a third of the picture walks the pointer across the whole room. Inside the dead zone the pointer does not move at all
    // (a still hand is a still pointer: the shake is not filtered, it is never read), and every pinch freezes it where it stands, so closing the
    // fingers cannot drag the aim off the thing that was aimed at. Turning the head no longer has any part in pointing.
    public volatile boolean relAim = true;                 // 默认开：手只出移动量、不出距离。这是替 Vision Pro 那对眼睛补的"指向"通道
    public volatile float relGain = 4.6f;                  // how far the pointer travels for the fingertip's travel when the hand is moving slowly
    public volatile float relAcc = 1.5f;                   // and how much faster it gets when the hand is thrown (a mouse's pointer acceleration)
    public volatile float relDead = 0.0085f;               // fingertip travel below this is noise and is read as nothing at all
    private float relPx = 0f, relPy = 0f, relLastX = 0f, relLastY = 0f;
    private boolean relOk = false;
    private long noHandT = 0;                              // 手不在画面里多久了（相对指向靠它做“抬起鼠标回中”）
    // the comet tail: where the cursor has just been. Speed becomes a streak, a held hand leaves one clean point.
    private final float[] trX = new float[14], trY = new float[14];
    private int trI = 0, trN = 0;
    private float trLastX = 0f, trLastY = 0f;
    public volatile float gazeScrollSpd = 2.8f;              // how fast a page follows the hand while it is pinched on it
    public volatile int curAnchor = 0;        // where the pointer sits: 0 between thumb tip and index tip (that is the pinch), 1 on the index fingertip, 2 on the index fingertip worked out from its joints, 3 on the real fingertip seen in the camera pixels
    public volatile int menuGest = 2;         // how the menu is opened / closed: 0 hold a fist in front of the camera, 1 hold thumb + middle finger together, 2 (v3.235) an open hand with the thumb tucked across the palm
    public volatile int pointMode = 0;        // off, and it stays off: poking (the index finger pushed forward) no longer clicks anything
    public volatile int pointGrip = 1;        // how tightly the other fingers must be folded: 0 loose, 1 medium, 2 tight
    private final NvPoint pt = new NvPoint();
    private float idxLr = 0.9f, idxLf = 0f, tfx = 0f, tfy = 0f;
    private long idxLfT = 0;
    public volatile String ptDbg = "";
    private long ptDbgT = 0, lastPtClickT = 0, gDbgT = 0;
    private float pkProg = 0;
    public volatile boolean swayGate = true; public volatile float swayRate = 2.2f, swaySpd = 1.5f; public String swDbg = "";
    private float swAng = 0f, swRate = 0f; private long swLastT = 0, swayT = 0;
    // v3.249: the pointer's own animation (before / while / after a click)
    private boolean cWasPress = false; private long cPressT = 0, cRelT = 0; private float cHov = 0f, cAppr = 0f;
    private boolean pkOn = false;
    private long dwellT0 = 0, dwellFireT = 0;
    private float dwellProg = 0f, dwellAx = 0f, dwellAy = 0f;             // where the pointer stood when the count began
    private boolean dwellFire = false, dwellNowF = false;
    private float handSpd = 0, lastTx = 0, lastTy = 0;
    private float[] lastRef = null;
    private final float[] tA = new float[16], tB = new float[16], tC = new float[16], tD = new float[16];

    /** A floating window in the room: it keeps its place when the phone turns, can float a little, be grabbed by its bar, and be pulled bigger or smaller. */
    public static class Win {
        public boolean lowDock = false;                    // the keyboard: rises up from below at the bottom, and no other window has to slide away for it
        public boolean anchor = false;                      // the main menu: new windows prefer to sit right next to it
        public final NvContent c;
        public final float widthM;
        public volatile boolean visible = false, placeReq = false, showInCinema = false;
        long settleUntil = 0, sStart = 0, sCalm = 0, sLast = 0; float[] sFwd = new float[3];   // settling: until the head has been still for a moment (or a limit), the window keeps being put in front of the eyes
        public volatile boolean hasSaved = false;            // the user moved / resized it once: remember where, and put it back there next time
        /** 主人亲手拖过/缩过这块窗口：sv* 里才是他摆的那份，offYaw 这时候已经过期（拖动只改 rot，不回写 offYaw） */
        public volatile boolean userPlaced = false;
        public volatile long actT = 0;                       // 最后一次动它的时刻：闲上几秒，标题栏和它自己的工具栏一起收起来
        public volatile float defYaw = 0, defPitch = 0;      // where it appears by default (before the user moved it)
        public volatile float svYaw = 0, svPitch = 0, svScale = 1f, svDist = 1.5f, placeDist = 0f;
        /** 这块窗口自己的最大宽度（米），0 = 用全局 OPEN_MAXW：主菜单要占满视野，不能被 0.85 米夹住 */
        public volatile float maxW = 0f;
        public volatile float wantScale = 0;                 // size to take when (re)placed in front of the user; 0 = normal
        public volatile boolean newOpen = false;             // just opened (not just re-centred): it comes in with a slide
        float slideDegP = 0f;                                // the same, upwards
        float slideDeg = 0f;                                 // at the start of the slide the window is this many degrees to the right of where it ends up (it starts behind its neighbour)
        float animA = 1f, animS = 1f;                        // fade and size while it comes in
        boolean animOn = false;
        long animT0 = 0;
        public volatile boolean ghost = false;             // just chosen from the menu: shown see-through in front of you, one more click opens it for real
        public boolean game = false;                       // a game window: while one is up the thumb + middle finger menu gesture and its double tap are off (a fast swipe looks like them)
        public boolean noGhost = false;                    // opens at once (the menu itself, keyboard, cinema screen ...)
        public String title = "";                          // shown on the little bar under the window
        public NvUi.Txt titleFn = null;                    // (or worked out each time)
        public Runnable onClose = null, onBack = null;     // the bar's close and back buttons
        public boolean noBar = false;                      // no title bar under this window
        int btex = 0, barHov = -1, barDrawnHov = -2; String barDrawnTitle = "";
        android.graphics.Bitmap bbmp = null;
        long confT0 = 0;                                   // when the ghost was confirmed (it fades up from see-through)
        float pendYaw = 0f;                                // degrees it still has to slide sideways (+ = to the right) to make room for a new window
        int texW = 0, texH = 0;
        public volatile float offYaw = 0, offPitch = 0;      // where it appears, relative to the view centre (degrees)
        float[] rot = null;
        float scale = 1f;
        int tex = 0;
        final float[] mv = new float[16], mvp = new float[16], inv = new float[16];
        float[] aimV = null;                               // where (a direction in the phone's view) it is to be put when it is placed next to others
        boolean shrunk = false;                            // it was made smaller to fit beside the others (back to the usual size next time it opens)
        float wx, wy, wz;                                  // where the user stood when this window was put up (walk-around)
        float yawA, pitchA, dragYawOff, dragPitchOff, dragS0 = 1f, dragSize0 = 1f, dist = 1.5f, dragD0 = 1.5f;
        final float phase = (float) (Math.random() * 6.28);
        Win(NvContent c, float w) { this.c = c; this.widthM = w; }
    }
    public final java.util.concurrent.CopyOnWriteArrayList<Win> wins = new java.util.concurrent.CopyOnWriteArrayList<>();
    private Win menuWin = null, dragWin = null;
    public Runnable onMenuPlace = null;                      // the menu was just moved: the app writes its place to disk
    // A pinch that lands on a window is a tap until the hand has really travelled. Closing the fingers on their own moves the pointer a
    // couple of degrees, and grabbing on that very frame is what turned every attempt to click into a drag of the whole window.
    private Win pendWin = null;
    private float pendYaw = 0f, pendPitch = 0f;
    private float pendHX = 0f, pendHY = 0f;                    // where the hand was when the pinch landed (the drag trigger when the aim is locked)
    private static final float GRAB_SLOP = 6.0f;      // degrees the hand has to travel before the window is handed over to it
    // 实测：手揉开手指时指针自身就会抽 2~4°，2.4° 的 slop 等于没有 slop——每一次想点按都会先抽过阈值，窗口就被抱走了。
    // 6° 才是“人真的在移动手”的量级（Vision Pro 的拖动 slop 同样是明显大于手揉噪声的）
    private float rayYaw = 0, rayPitch = 0;
    private boolean prevPinch = false;

    public Win addWindow(NvContent c, float widthM) {
        Win w = new Win(c, widthM);
        wins.add(w);
        if (c instanceof NvUi) { menuWin = w; w.showInCinema = true; }
        return w;
    }

    /** 换了窗口距离：所有窗口按新距离重新摆一遍 */
    public void resetPlace() { resetLayoutReq = true; }

    /** 校准：此刻把手伸到窗口表面点一下，记下手掌在图片里的大小。以后就用它换算，手大小和视场角的个体差异全部抵消 */
    public void calibrateReach() {
        if (handPalm <= 1e-3f || handM <= 1e-3f) { reachDbg = "没看见手：先把手举到镜头前"; return; }
        // 此刻手就贴在板面上：把当前尺度记下来，以后按比例换算（手掌真实尺寸的个体差异就抵消了）
        palmRef = handPalm;
        reachDbg = String.format(java.util.Locale.US, "已校准：手此刻在 %.0f 厘米（板面 %.0f 厘米）",
                handM * 100f, panelD() * 100f);
    }

    /** show / hide a window (it appears in front of you, shifted by the given angles) */
    public void setVisible(Win w, boolean v, float offYaw, float offPitch) {
        w.offYaw = offYaw; w.offPitch = offPitch; w.defYaw = offYaw; w.defPitch = offPitch;
        if (stalePlace(w)) { w.hasSaved = false; w.wantScale = 0f; w.placeDist = 0f; }
        if (v && !w.visible && w.hasSaved && (w.c == null || !w.c.locked())) { w.offYaw = w.svYaw; w.offPitch = w.svPitch; w.wantScale = w.svScale; w.placeDist = w.svDist; }
        if (v && !w.visible) {
            w.placeReq = true; w.newOpen = true; w.pendYaw = 0f; w.confT0 = 0;
            w.actT = System.currentTimeMillis();                                        // 刚开出来：工具栏先亮一会儿，不用去找它
            NvUi u = ui;
            if (u != null && u.open && w != menuWin && !w.noGhost) { w.ghost = true; }       // picked from the menu: the new window waits for one more click, the menu stays open (picking two things in a row is normal)
            else w.ghost = false;
        }
        if (!v) { w.ghost = false; w.pendYaw = 0f; }
        w.visible = v;
    }
    public void toggle(Win w, float offYaw, float offPitch) { setVisible(w, !w.visible, offYaw, offPitch); }
    public void hideMenu() { if (menuWin != null) menuWin.visible = false; }

    private void toggleMenuGL() {
        if (menuWin == null) return;
        if (menuWin.visible) { menuWin.visible = false; if (dragWin == menuWin) endDrag(); }
        else {
            // 主菜单只摆一次：之后它就在你上次放的地方原样回来（只有它已经跑到视野外时才重新摆到眼前）
            if (menuWin.rot == null || Math.abs(menuWin.yawA) > 75f) {
                menuWin.offYaw = menuWin.hasSaved ? menuWin.svYaw : 0; menuWin.offPitch = menuWin.hasSaved ? menuWin.svPitch : 0;
                if (menuWin.hasSaved) { menuWin.wantScale = menuWin.svScale; menuWin.placeDist = menuWin.svDist; }
                menuWin.placeReq = true; menuWin.newOpen = true;
            }
            menuWin.visible = true; if (ui != null) ui.setOpen(true); }
    }

    private boolean anyVisible() { for (Win w : wins) if (shown(w)) return true; return false; }
    private static final float SCALE_MAX = 6.0f;                 // 放大上限：观影要能凑到眼前，3.0 太憋
    public void setWinScale(Win w, float s) { w.scale = Math.max(0.5f, Math.min(SCALE_MAX, s)); w.svScale = w.scale; w.userPlaced = true; }
    /** 这块窗口是不是已经跑出视野（或者从来没定过位）：只有这种才该在回中时被搬回来 */
    private boolean needsRescue(Win w) {
        if (w.rot == null) return true;
        if (dragWin == w) return false;
        return Math.abs(w.yawA) > 75f || Math.abs(w.pitchA) > 55f;
    }

    private void computeProj() {
        float aspect = (float) sceneW / Math.max(1, sceneH);
        float hf = Math.max(0.8f, Math.min(1.9f, cam.hFov));
        tanH = (float) Math.tan(hf / 2f);
        tanV = tanH / aspect;
        winZoom = 1f;
        dbgHfCam = (float) Math.toDegrees(hf);
        {   // v3.231: measured on the phone, a window moved only ~0.67 of what the room (camera picture) moved when the head turned. The camera picture and the windows share one
            // field of view (this one), so the scale of the windows is trimmed here: a narrower view makes the windows turn faster against the screen (as the room does);
            // they are made smaller in the world by the same amount so on the screen they keep the size they had. Only with the camera picture in a single (not split) view.
            boolean camBg = !(stereo && vw > 1 && vh > 1) && !cinema && !panoOn && envScene == 0 && h3.mode != 3;
            float us = Math.max(0.5f, Math.min(1.2f, uiFov));
            if (camBg && us != 1f) { tanH *= us; tanV = tanH / aspect; winZoom = us; }
        }
        dbgHfUse = (float) Math.toDegrees(2.0 * Math.atan(tanH));
        tanHc = tanH; tanVc = tanV;
        float tanBase = tanH;
        if (stereo && vw > 1 && vh > 1) {
            // in the VR box every eye looks through a lens with its own field of view. If the picture is drawn with a different one,
            // the world turns faster or slower than your head (that is what makes you dizzy). So the scene is drawn with the lens' field of view,
            // and the camera picture is shown at its true angular size inside it.
            float fv = Math.max(40f, Math.min(120f, vrFov));
            // the camera picture is drawn at its true angular size inside this view. If the view is narrower than the camera, the edges of
            // the picture (and the hands in them) are cut off and everything looks like through binoculars: never go below the camera's own width.
            fv = Math.max(fv, (float) Math.toDegrees(hf));
            // v4.5: the eye/scene aspect ratio (scx) used to be divided into the view here, which pushed the drawn view out to ~107 degrees while the
            // camera sees 73. The picture then filled that wide view, so everything sat ~1.5x too close and the outer sixth on each side (where the hands
            // are) fell outside what the lens shows. The view the phone draws with is the view the lenses see: no aspect widening.
            tanH = (float) Math.tan(Math.toRadians(fv) / 2.0);
            tanV = tanH / aspect;
            // 1.2 was a blanket fudge on top of a ratio that already carried the eye/scene aspect correction (scx), so windows ended up ~2.3x
            // their real size: everything looked close up like through a telescope. The ratio alone is the honest compensation.
            winZoom = Math.max(1f, Math.min(1.7f, tanH / tanBase));
        }
        // the camera picture always fills the whole eye (a small picture with black borders is worse than a slight zoom),
        // so hands, cursor and pointer use the same mapping as the picture
        tanHc = tanH; tanVc = tanV;
        camScale = 1f;
        cam.dbgFovCam = dbgHfCam; cam.dbgFovUse = dbgHfUse; cam.dbgWinZoom = winZoom;
        float fovy = (float) Math.toDegrees(2.0 * Math.atan(tanV));
        android.opengl.Matrix.perspectiveM(mP, 0, fovy, aspect, 0.05f, 20f);
    }

    // turn a window about the phone's own view axes (yaw about the vertical view axis, pitch about the horizontal one)
    private void turnWin(Win w, float[] rn, float th, float ph) {
        // the sideways turn is about the world's UP (not the phone's own vertical axis): when the head is tilted down or up while a window is put up or moved,
        // a turn about the phone's axis would put the window on a slanted circle, and it would slide up or down on screen as you turn your head to it
        float gx = rn[8], gy = rn[9], gz = rn[10], gl = (float) Math.sqrt(gx * gx + gy * gy + gz * gz);
        if (gl < 0.5f) { gx = 0f; gy = 1f; gz = 0f; } else { gx /= gl; gy /= gl; gz /= gl; }
        android.opengl.Matrix.setRotateM(tA, 0, th, gx, gy, gz);
        android.opengl.Matrix.setRotateM(tB, 0, ph, 1f, 0f, 0f);
        android.opengl.Matrix.multiplyMM(tC, 0, tA, 0, tB, 0);
        android.opengl.Matrix.multiplyMM(tD, 0, tC, 0, rn, 0);
        android.opengl.Matrix.transposeM(tA, 0, rn, 0);                    // rn is a pure turn: its transpose is its inverse
        android.opengl.Matrix.multiplyMM(tB, 0, tA, 0, tD, 0);
        android.opengl.Matrix.multiplyMM(tC, 0, tB, 0, w.rot, 0);
        w.rot = tC.clone();
    }

    // put a window at the exact place yaw/pitch degrees (right / up) from where the phone looks, facing the viewer.
    // The neighbours' places (yawA / pitchA) are measured this way, so the new window lands right beside them even when the head is tilted up or down
    // (a turn about the world's vertical would put it on a slanted circle and it would not line up with its neighbour)
    private void aimWin(Win w, float yawDeg, float pitchDeg) { aimDir(w, viewDir(yawDeg, pitchDeg)); }

    // turn the window (which faces straight ahead) by the smallest turn so that its middle is in the direction d (unit vector in the phone's view)
    private void aimDir(Win w, float[] d) {
        float ang = (float) Math.toDegrees(Math.acos(Math.max(-1f, Math.min(1f, -d[2]))));
        if (ang < 0.01f || Float.isNaN(ang)) return;
        float ax = d[1], ay = -d[0], al = (float) Math.sqrt(ax * ax + ay * ay);
        if (al < 1e-4f) { ax = 0f; ay = 1f; } else { ax /= al; ay /= al; }
        android.opengl.Matrix.setRotateM(tE, 0, ang, ax, ay, 0f);
        android.opengl.Matrix.multiplyMM(tF, 0, w.rot, 0, tE, 0);
        w.rot = tF.clone();
    }

    // Like the windows of a Quest: the window stands like a wall (top edge level with the floor, no sideways tilt) and its face looks at the eyes:
    // below eye level it tilts its face up, above eye level it tilts down, by the angle it sits below / above (TILT_K = 1: looking exactly at the eyes; at most TILT_MAX).
    // It turns about its own centre, so it does not move.
    private static final float TILT_K = 1.0f, TILT_MAX = 55f;   // below eye level the face tilts up, above it tilts down (towards the eyes)
    private void uprightAboutCentre(Win w) {
        float[] r = w.rot;
        if (r == null) return;
        float bx = r[8], by = r[9], bz = r[10];
        float hl = (float) Math.sqrt(bx * bx + by * by);
        if (hl < 0.2f) { levelRoll(r); return; }                       // facing almost straight up or down: only the sideways tilt is taken out
        float cx = w.wx - bx * w.dist - sux, cy = w.wy - by * w.dist - suy, cz = w.wz - bz * w.dist - suz;     // where its middle is, seen from the eyes
        float hc = (float) Math.sqrt(cx * cx + cy * cy);
        float nx, ny;
        if (hc < 0.05f) { nx = bx / hl; ny = by / hl; }                // right above / below the eyes: there is no sideways direction to face
        else { nx = -cx / hc; ny = -cy / hc; }                         // the face is turned at the eyes themselves (keeping the old heading left it looking askew)
        float el = (float) Math.toDegrees(Math.atan2(cz, hc));                      // + above eye level, - below
        float t = Math.max(-TILT_MAX, Math.min(TILT_MAX, -TILT_K * el));                                       // + = face tilted up
        float ct = (float) Math.cos(Math.toRadians(t)), st = (float) Math.sin(Math.toRadians(t));
        float mx = nx * ct, my = ny * ct, mz = st;                                                             // the new back axis (points to the eyes)
        w.wx += w.dist * (mx - bx); w.wy += w.dist * (my - by); w.wz += w.dist * (mz - bz);                    // the middle stays where it is: the origin moves with the turn
        float rx = -ny, ry = nx;                                                                              // right (level)
        float ux = -st * nx, uy = -st * ny, uz = ct;                                                          // up (level)
        r[0] = rx; r[1] = ry; r[2] = 0f;                                                                      // top edge level with the floor: no sideways tilt at all
        r[4] = ux; r[5] = uy; r[6] = uz;
        r[8] = mx; r[9] = my; r[10] = mz;
    }

    // remove the sideways tilt (roll) from a window turn: keep where it faces, make its top edge point up (world up = +Z of the rotation sensor)
    private static void levelRoll(float[] r) {
        float bx = r[8], by = r[9], bz = r[10];                       // the window's back axis in the room
        if (Math.abs(bz) > 0.97f) return;                              // facing straight up or down: no sideways direction to level against
        float rx = -by, ry = bx;                                       // right = up x back, with up = (0,0,1)
        float rl = (float) Math.sqrt(rx * rx + ry * ry);
        if (rl < 1e-4f) return;
        rx /= rl; ry /= rl;
        float ux = by * 0f - bz * ry, uy = bz * rx - bx * 0f, uz = bx * ry - by * rx;   // up = back x right
        r[0] = rx; r[1] = ry; r[2] = 0f;
        r[4] = ux; r[5] = uy; r[6] = uz;
    }

    private final float[] lvl = new float[16];
    private float sux = 0, suy = 0, suz = 0;          // smoothed user position, so the estimate arriving in small steps looks smooth
    // When you have walked away from the spot where a window was put up, turning/pushing it "about that old spot" goes the wrong way.
    // So at the moment of grabbing, the window is re-based on where you stand now: same place in the room, now measured from you,
    // and turned to face you (the smallest turn that does it).
    private void rebase(Win w, float ux, float uy, float uz) {
        if (w.rot == null) return;
        float[] r = w.rot;
        float ax = -r[8], ay = -r[9], az = -r[10];
        float cx = w.wx + ax * w.dist, cy = w.wy + ay * w.dist, cz = w.wz + az * w.dist;
        float vx = cx - ux, vy = cy - uy, vz = cz - uz;
        float L = (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (!(L > 0.2f) || Float.isNaN(L)) return;
        float nx = vx / L, ny = vy / L, nz = vz / L;
        float kx = ay * nz - az * ny, ky = az * nx - ax * nz, kz = ax * ny - ay * nx;
        float s = (float) Math.sqrt(kx * kx + ky * ky + kz * kz), c = ax * nx + ay * ny + az * nz;
        if (c > -0.99f && s > 1e-4f) {
            android.opengl.Matrix.setRotateM(tE, 0, (float) Math.toDegrees(Math.atan2(s, c)), kx / s, ky / s, kz / s);
            android.opengl.Matrix.multiplyMM(tF, 0, tE, 0, w.rot, 0);
            w.rot = tF.clone();
        }
        w.wx = ux; w.wy = uy; w.wz = uz;
        w.dist = L; w.dragD0 = L;
    }

    public volatile boolean neck = false;                   // the eyes sit in front of the neck: turning the head also moves the eyes a little (gives depth to the windows)
    private float mux = 0, muy = 0, muz = 0, hpx = 0, hpy = 0, hpz = 0;
    private void smoothUser() {
        NvPoseAr pa = ar;
        NvMotion mo = motion;
        if (pa != null && pa.isOn() && pa.tracked()) {
            float[] p = pa.pos();
            mux = hpx = p[0]; muy = hpy = p[1]; muz = hpz = p[2];
        } else if (mo != null && mo.enabled) {
            // dead zone: the held position only follows when the tracked position is more than 2.5 cm away from it, so small jitter in the tracking never moves the windows
            float dx = mo.px - hpx, dy = mo.py - hpy, dz = mo.pz - hpz, dl = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (dl > 0.025f) { float g = (1f - 0.025f / dl) * 0.2f; hpx += dx * g; hpy += dy * g; hpz += dz * g; }
            mux += (hpx - mux) * 0.12f; muy += (hpy - muy) * 0.12f; muz += (hpz - muz) * 0.12f;
        }
        else { mux = muy = muz = hpx = hpy = hpz = 0f; }
        float nx = 0f, ny = 0f, nz = 0f;
        float[] rn = rotView;
        if (neck && rn != null) {
            // the eyes are 9 cm above and 10 cm in front of the point the head turns around (the neck): where they are in the room = that offset turned by the head's turn
            final float ey = 0.09f, ez = -0.10f;
            nx = rn[1] * ey + rn[2] * ez; ny = rn[5] * ey + rn[6] * ez; nz = rn[9] * ey + rn[10] * ez;
        }
        sux = mux + nx; suy = muy + ny; suz = muz + nz;
    }

    /**
     * A window that comes up on its standard place (the user has not moved it yet) sits right next to the windows that are already up:
     * flush against the side of one of them (nearest to the standard place, the right side first), so the windows form a row and never lie on top of each other.
     * It then slides out from behind that neighbour into its place (see updateWin). Angles: positive yaw = to the right, positive pitch = up.
     */
    public volatile String placeDbg = "";                          // what the last placement did (shown in the HUD, to find out why a window did not land beside another)
    private float rowUx = 0f, rowUy = 1f, rowUz = 0f;                // the 'up' of the row of windows being built (the main menu's own up, in the phone's view): beside = along its own horizontal
    private float hitPw = 0.5f, hitPh = 0.4f, hitD = 1.5f;
    // a window tilted towards the eyes has its near edge closer than its middle, so it looks wider there: the distance (horizontal, m) of that near edge
    private static float nearD(float dh, float halfH, float sinTilt) { return Math.max(0.3f * dh, dh - halfH * Math.abs(sinTilt)); }
    private static float tiltSinOfEl(float elDeg) { return (float) Math.sin(Math.toRadians(Math.min(TILT_MAX, Math.abs(TILT_K * elDeg)))); }                      // the window being placed: its drawn width (m) and distance (m)
    // does a window put in the direction n (unit vector in the phone's view) land on another window? Measured along the row's horizontal (the same as where it is put),
    // so a window right beside its neighbour is not counted as overlapping it when the head is tilted up or down
    private boolean hitsAt(Win w, float[] nc, float hw, float hh) {
        float ux = rowUx, uy = rowUy, uz = rowUz;
        float fx = 0f, fy = 0f, fz = -1f, dp = fz * uz;
        fx -= dp * ux; fy -= dp * uy; fz -= dp * uz;                // straight ahead, flattened onto the row's horizontal
        float fl = (float) Math.sqrt(fx * fx + fy * fy + fz * fz);
        boolean flat = fl > 0.2f;
        float hx = 0f, hy = 0f, hz = 0f;
        if (flat) { fx /= fl; fy /= fl; fz /= fl; hx = uy * fz - uz * fy; hy = uz * fx - ux * fz; hz = ux * fy - uy * fx; }
        float elC = (float) Math.asin(Math.max(-1f, Math.min(1f, nc[0] * ux + nc[1] * uy + nc[2] * uz)));
        float azC = flat ? (float) Math.atan2(nc[0] * hx + nc[1] * hy + nc[2] * hz, nc[0] * fx + nc[1] * fy + nc[2] * fz) : 0f;
        float hwC = flat ? (float) Math.toDegrees(Math.atan(hitPw / 2f / nearD(hitD * Math.max(0.3f, (float) Math.cos(elC)), hitPh / 2f, tiltSinOfEl((float) Math.toDegrees(elC))))) : hw;
        float cyaw = (float) Math.toDegrees(Math.atan2(nc[0], -nc[2])), cpit = (float) Math.toDegrees(Math.asin(Math.max(-1f, Math.min(1f, nc[1]))));
        for (Win o : wins) {
            if (o == w || !shown(o) || o.rot == null || o.placeReq || o.showInCinema && cinema) continue;
            android.graphics.Bitmap ob = o.c.bitmap();
            if (ob == null || ob.getWidth() <= 0) continue;
            float opw0 = o.widthM * o.scale * winZoom, oph = opw0 * ob.getHeight() / ob.getWidth(), opw = opw0 * o.c.visFrac();
            float od = Math.max(0.3f, o.dist);
            float ohh = (float) Math.toDegrees(Math.atan(oph / 2f / od));
            float ohwView = (float) Math.toDegrees(Math.atan(opw / 2f / od));
            if (ohwView > 45f) continue;                       // something huge (the cinema screen): do not dodge it
            if (!flat) {
                float dy = Math.abs(cyaw - o.yawA); if (dy > 180f) dy = 360f - dy;
                if (dy < hw + ohwView + 0.3f && Math.abs(cpit - o.pitchA) < hh + ohh + 0.3f) return true;
                continue;
            }
            float[] no = viewDir(o.yawA, o.pitchA);
            if (Math.abs(o.yawA) > 90f) { no[0] = (float) (Math.sin(Math.toRadians(o.yawA)) * Math.cos(Math.toRadians(o.pitchA))); no[1] = (float) Math.sin(Math.toRadians(o.pitchA)); no[2] = (float) (-Math.cos(Math.toRadians(o.yawA)) * Math.cos(Math.toRadians(o.pitchA))); }
            float elO = (float) Math.asin(Math.max(-1f, Math.min(1f, no[0] * ux + no[1] * uy + no[2] * uz)));
            float azO = (float) Math.atan2(no[0] * hx + no[1] * hy + no[2] * hz, no[0] * fx + no[1] * fy + no[2] * fz);
            float dAz = Math.abs(azC - azO); if (dAz > Math.PI) dAz = (float) (2 * Math.PI) - dAz;
            float ohwAz = (float) Math.toDegrees(Math.atan(opw / 2f / nearD(od * Math.max(0.3f, (float) Math.cos(elO)), oph / 2f, o.rot[10])));
            float dEl = (float) Math.toDegrees(Math.abs(elC - elO));
            if (Math.toDegrees(dAz) < hwC + ohwAz + 0.3f && dEl < hh + ohh + 0.3f) return true;
        }
        return false;
    }

    private static final float OPEN_MAXW = 0.85f;               // a window opens at most this wide (metres at the standard distance): not too big for the view
    private static final float MAX_FRONT_YAW = 65f;              // a new window never goes further round than this: never to the side of you or behind you
    // 窗口按距离同比缩放：挂得近，物理尺寸就小，看上去的角度和挂在一米半时一模一样（否则一米内它会占满整个视野）
    private float openScale(Win w) { return Math.min(1f, (w.maxW > 0f ? w.maxW : OPEN_MAXW) / Math.max(0.1f, w.widthM)) * Math.max(0.5f, Math.min(3.5f, winSize)) * (panelD() / PANEL_D); }
    /** 窗口挂多远（米）：伸手触摸时约一臂，否则用老距离 */
    private float panelD() { return touchMode ? Math.max(0.30f, Math.min(1.40f, panelDist)) : PANEL_D; }
    /** 旧布局挂在够不到的地方（或换了触摸距离）：不再恢复老位置，按新距离重新摆 */
    private boolean stalePlace(Win w) { return w.hasSaved && w.svDist > 0f && touchMode && w.svDist > panelD() * 1.3f; }

    /**
     * A new window sits right next to the windows that are already up (not next to your body): flush against the right or left side of one of them,
     * or just above / below it, never on top of another one. Of all the free places beside the open windows it takes the one nearest to where you look,
     * so the group grows outwards from the middle. It never goes round to the side or behind you, and it slides out from behind its neighbour (see updateWin).
     * Angles: positive yaw = to the right, positive pitch = up.
     */
    // direction (unit vector in the phone's view) of a spot yaw / pitch degrees to the right / up of straight ahead
    private static float[] viewDir(float yawDeg, float pitchDeg) {
        float x = (float) Math.tan(Math.toRadians(yawDeg)), y = (float) Math.tan(Math.toRadians(pitchDeg)), z = -1f;
        float l = (float) Math.sqrt(x * x + y * y + 1f);
        return new float[]{x / l, y / l, z / l};
    }
    // turn a direction about the room's up axis (k = up, in view coords) by deg degrees (positive = to the left seen from above)
    private static float[] turnAboutUp(float[] n, float deg, float kx, float ky, float kz) {
        float c = (float) Math.cos(Math.toRadians(deg)), s = (float) Math.sin(Math.toRadians(deg));
        float dot = kx * n[0] + ky * n[1] + kz * n[2];
        float cx = ky * n[2] - kz * n[1], cy = kz * n[0] - kx * n[2], cz = kx * n[1] - ky * n[0];
        return new float[]{n[0] * c + cx * s + kx * dot * (1 - c), n[1] * c + cy * s + ky * dot * (1 - c), n[2] * c + cz * s + kz * dot * (1 - c)};
    }

    // a window's own 'up' axis, seen from the phone (the main menu may be a little tilted, and windows beside it are lined up along its own horizontal)
    private static float[] upInView(Win o, float[] rn) {
        float x = o.rot[4], y = o.rot[5], z = o.rot[6];
        float vx = rn[0] * x + rn[4] * y + rn[8] * z, vy = rn[1] * x + rn[5] * y + rn[9] * z, vz = rn[2] * x + rn[6] * y + rn[10] * z;
        float l = (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
        return l > 1e-4f ? new float[]{vx / l, vy / l, vz / l} : new float[]{rn[8], rn[9], rn[10]};
    }
    private void avoidOverlap(Win w) {
        w.slideDeg = 0f; w.slideDegP = 0f; w.aimV = null;
        if (w.hasSaved) return;
        if (w.anchor || w.lowDock) return;                        // the main menu always opens straight in front of you, other windows make room by sitting beside it
        if (stackNew) return;                                     // v3.31x: dead ahead and on top, like a dialog: nothing is pushed to the side or stacked below
        if (w.shrunk) { w.wantScale = 0f; w.shrunk = false; }
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null || bm.getWidth() <= 0) { placeDbg = "place: no picture yet"; return; }
        // it must join the others: first beside the main menu in front of you, then smaller, then further and further round the side (a row around you: turn your head to it)
        if (tryPlace(w, bm, 1f, MAX_FRONT_YAW, false)) return;
        if (tryPlace(w, bm, 0.8f, MAX_FRONT_YAW, false)) return;
        if (tryPlace(w, bm, 0.65f, MAX_FRONT_YAW, false)) return;
        if (tryPlace(w, bm, 1f, 120f, false)) return;
        if (tryPlace(w, bm, 1f, 175f, false)) return;
        tryPlace(w, bm, 0.65f, 175f, true);                       // the last resort (not joined to the menu): stacked above / below the standard place
    }

    private static float asinDeg(float x) { return (float) Math.toDegrees(Math.asin(Math.max(-1f, Math.min(1f, x)))); }

    private boolean tryPlace(Win w, android.graphics.Bitmap bm, float f, float maxYaw, boolean stack) {
        float sc = (w.wantScale > 0 ? w.wantScale : openScale(w)) * f, d = w.placeDist > 0f ? w.placeDist : panelD();
        float pw = w.widthM * sc * winZoom * w.c.visFrac(), ph = w.widthM * sc * winZoom * bm.getHeight() / bm.getWidth();
        float hw = (float) Math.toDegrees(Math.atan(pw / 2f / d)), hh = (float) Math.toDegrees(Math.atan(ph / 2f / d));
        float baseY = w.offYaw, baseP = w.offPitch;
        hitPw = pw; hitPh = ph; hitD = d;
        float[] rv = rotView; float wux = rv[8], wuy = rv[9], wuz = rv[10];            // the room's up, seen from the phone
        rowUx = wux; rowUy = wuy; rowUz = wuz;
        for (Win an : wins) if (an != w && an.anchor && shown(an) && an.rot != null && !an.placeReq) { float[] ua = upInView(an, rv); rowUx = ua[0]; rowUy = ua[1]; rowUz = ua[2]; break; }
        final float gap = 1.4f;                                   // degrees between two windows
        int cap = 4 * wins.size() + 4;
        float[][] cv = new float[cap][];
        float[] cy = new float[cap], cp = new float[cap], sY = new float[cap], sP = new float[cap];
        boolean[] isAnchor = new boolean[cap], isVert = new boolean[cap];
        int nc = 0;
        for (Win o : wins) {
            if (o == w || !shown(o) || o.rot == null || o.placeReq || o.showInCinema && cinema) continue;
            android.graphics.Bitmap ob = o.c.bitmap();
            if (ob == null || ob.getWidth() <= 0) continue;
            float opw0 = o.widthM * o.scale * winZoom, oph = opw0 * ob.getHeight() / ob.getWidth(), opw = opw0 * o.c.visFrac();
            float od = Math.max(0.3f, o.dist);
            float ohw = (float) Math.toDegrees(Math.atan(opw / 2f / od)), ohh = (float) Math.toDegrees(Math.atan(oph / 2f / od));
            if (ohw > 50f) continue;                                  // the cinema screen: not one to sit next to
            float[] nv = viewDir(o.yawA, o.pitchA);
            if (Math.abs(o.yawA) > 90f) { double ya = Math.toRadians(o.yawA), pa = Math.toRadians(o.pitchA); nv = new float[]{(float) (Math.sin(ya) * Math.cos(pa)), (float) Math.sin(pa), (float) (-Math.cos(ya) * Math.cos(pa))}; }
            float[] ko = upInView(o, rv);                                                                   // beside = along that window's own horizontal
            float kx = o.rot[0], ky = o.rot[1], kz = o.rot[2];                                              // its own right axis (room) -> view
            float[] kr = {rv[0] * kx + rv[4] * ky + rv[8] * kz, rv[1] * kx + rv[5] * ky + rv[9] * kz, rv[2] * kx + rv[6] * ky + rv[10] * kz};
            float sinEl = nv[0] * ko[0] + nv[1] * ko[1] + nv[2] * ko[2];
            float cosEl = Math.max(0.3f, (float) Math.sqrt(Math.max(0f, 1f - sinEl * sinEl)));
            float elNb = asinDeg(nv[0] * wux + nv[1] * wuy + nv[2] * wuz);                                  // the neighbour's height above eye level: both windows lean by about this much
            float wo = (float) Math.toDegrees(Math.atan(opw / 2f / nearD(od * cosEl, oph / 2f, o.rot[10])));
            float wn = (float) Math.toDegrees(Math.atan(pw / 2f / nearD(d * cosEl, ph / 2f, tiltSinOfEl(elNb))));
            float dA = wo + wn + gap, ev = ohh + hh + gap;
            for (int v4 = 0; v4 < 4; v4++) {
                float[] q; float slY = 0f, slP = 0f;
                if (v4 < 2) { int sd = v4 == 0 ? 1 : -1; q = turnAboutUp(nv, -sd * dA, ko[0], ko[1], ko[2]); slY = -sd * dA; }       // right of it / left of it
                else { int sg = v4 == 2 ? 1 : -1; q = turnAboutUp(nv, sg * ev, kr[0], kr[1], kr[2]); slP = -sg * ev; }               // above it / below it
                cv[nc] = q; cy[nc] = (float) Math.toDegrees(Math.atan2(q[0], -q[2])); cp[nc] = asinDeg(q[1]);
                sY[nc] = slY; sP[nc] = slP; isAnchor[nc] = o.anchor; isVert[nc] = v4 >= 2; nc++;
            }
        }
        if (nc == 0) { placeDbg = "place: nothing to sit next to (menu shown=" + (menuWin != null && shown(menuWin)) + ")"; return true; }      // nothing to sit next to: the standard place
        int best = -1; float bestC = 1e9f;
        boolean anchorOnly = false;                                // a free place next to the main menu beats every other place
        for (int i = 0; i < nc; i++) if (isAnchor[i] && (stack || !isVert[i]) && Math.abs(cy[i]) <= maxYaw && Math.abs(cp[i]) <= 50f && !hitsAt(w, cv[i], hw, hh)) { anchorOnly = true; break; }
        for (int i = 0; i < nc; i++) {
            if (anchorOnly && !isAnchor[i]) continue;
            if (Math.abs(cy[i]) > maxYaw || Math.abs(cp[i]) > 50f) continue;
            if (isVert[i] && !stack) continue;                        // above / below only as the very last resort: windows must line up beside each other
            if (hitsAt(w, cv[i], hw, hh)) continue;
            float c = 0.75f * Math.abs(cy[i]) + 0.25f * Math.abs(cy[i] - baseY) + Math.abs(cp[i] - baseP) + (isVert[i] ? 30f : 0f) + (isAnchor[i] ? -25f : 0f) + (sY[i] > 0f ? 0.01f : 0f);     // the right side wins a tie
            if (c < bestC) { bestC = c; best = i; }
        }
        if (best < 0) {
            placeDbg = "place: no free spot beside anything (" + nc + " tried, size " + Math.round(f * 100) + "%, to " + Math.round(maxYaw) + " deg)";
            if (stack) for (int k = 1; k <= 4; k++) for (int sg = -1; sg <= 1; sg += 2) {
                float p = baseP + sg * k * (hh * 2f + gap);
                if (Math.abs(p) <= 50f && !hitsAt(w, viewDir(baseY, p), hw, hh)) { w.offPitch = p; if (f < 1f) { w.wantScale = sc; w.shrunk = true; } return true; }
            }
            return false;
        }
        placeDbg = String.format(java.util.Locale.US, "place: %d spots, menu-first=%b, pick %d at yaw %.0f pitch %.0f (half-width %.0f deg, size %d%%)", nc, anchorOnly, best, cy[best], cp[best], hw, Math.round(f * 100));
        w.aimV = cv[best]; w.offYaw = cy[best]; w.offPitch = cp[best];
        w.slideDeg = sY[best];                                    // it starts at the middle of its neighbour and slides out to its place
        w.slideDegP = sP[best];
        if (f < 1f) { w.wantScale = sc; w.shrunk = true; }          // it came in smaller to fit
        return true;
    }

    private boolean pushRightNext = true;                           // a window exactly in the middle gives way to the right first, then to the left, and so on
    private boolean prevUiOpen = false;

    /**
     * A window that is opened comes up straight in front of you. The windows already there that would lie under it slide sideways (to the right or the left,
     * taking turns) and stay in a row beside it: each one only moves as far as it needs to, and the ones next to it move on in turn.
     */
    private void placeCentre(Win w) {
        w.slideDeg = 0f; w.slideDegP = 0f; w.aimV = null;
        if (w.shrunk) { w.wantScale = 0f; w.shrunk = false; }
        if (w == menuWin && w.newOpen) w.slideDegP = -16f;           // the main menu rises up out of the navigation bar
        if (w.lowDock) w.slideDegP = -14f;                           // the keyboard rises up from the bottom
        float yc = w.offYaw;                                        // where it comes up: straight ahead (0), or the slot it was handed (the browsers stand in a row)
        android.graphics.Bitmap bm = w.c.bitmap();
        float aspect = (bm == null || bm.getWidth() <= 0) ? 0.62f : (float) bm.getHeight() / bm.getWidth();      // no picture yet (a browser still loading): a usual window shape
        float sc = w.wantScale > 0 ? w.wantScale : openScale(w), d = w.placeDist > 0f ? w.placeDist : panelD();
        float pw = w.widthM * sc * winZoom * w.c.visFrac(), ph = pw * aspect / Math.max(0.2f, w.c.visFrac());
        float elN = w.offPitch;
        float hwN = (float) Math.toDegrees(Math.atan(pw / 2f / nearD(d, ph / 4f, tiltSinOfEl(elN))));      // half the lean allowance: windows touch in the middle, hardly any gap
        float hhN = (float) Math.toDegrees(Math.atan(ph / 2f / d));
        if (w.lowDock) { placeDbg = "place: keyboard at the bottom (nothing slides away)"; return; }
        if (w.hasSaved) { placeDbg = "place: 回到主人摆好的位置（不参与让位）"; return; }      // 主人摆过的窗口原样立在那儿，谁来打开都别挪它
        final float gap = 0.0f;                                   // flush: the edges touch
        java.util.ArrayList<Win> right = new java.util.ArrayList<>(), left = new java.util.ArrayList<>();
        float[] hwO = new float[wins.size()], yf = new float[wins.size()];
        java.util.HashMap<Win, Integer> idx = new java.util.HashMap<>();
        int n = 0;
        for (Win o : wins) {
            if (o == w || o == menuWin || !shown(o) || o.rot == null || o.placeReq || o.ghost || !o.c.occupies() || o.showInCinema && cinema) continue;      // 主菜单永远不让位：它被挤走，你就没地方点设置了
            android.graphics.Bitmap ob = o.c.bitmap();
            float oasp = (ob == null || ob.getWidth() <= 0) ? 0.62f : (float) ob.getHeight() / ob.getWidth();
            float opw = o.widthM * o.scale * winZoom * o.c.visFrac(), oph = opw * oasp / Math.max(0.2f, o.c.visFrac());
            float od = Math.max(0.3f, o.dist);
            float ohh = (float) Math.toDegrees(Math.atan(oph / 2f / od));
            if (Math.abs(o.pitchA - elN) >= ohh + hhN) continue;                      // above or below: no need to give way
            float cosE = Math.max(0.3f, (float) Math.cos(Math.toRadians(o.pitchA)));
            float ohw = (float) Math.toDegrees(Math.atan(opw / 2f / nearD(od * cosE, oph / 4f, o.rot[10])));
            if (ohw > 50f) continue;                                                   // the cinema screen
            float y = o.yawA + o.pendYaw - yc;                                         // seen from the new window's own middle
            while (y > 180f) y -= 360f; while (y < -180f) y += 360f;
            idx.put(o, n); hwO[n] = ohw; yf[n] = y; n++;
            if (Math.abs(y) < 1.5f) { if (pushRightNext) right.add(o); else left.add(o); pushRightNext = !pushRightNext; }
            else if (y > 0f) right.add(o); else left.add(o);
        }
        if (n == 0) { placeDbg = "place: in the middle (nothing to move)"; return; }
        final float[] yfF = yf;
        right.sort((a, b) -> Float.compare(yfF[idx.get(a)], yfF[idx.get(b)]));
        left.sort((a, b) -> Float.compare(yfF[idx.get(b)], yfF[idx.get(a)]));
        // 已有窗口一个都不许被推：它们站在主人亲手给的位置上。要让位就是新窗口自己往旁边找空角度。
        final float stepD = hwN * 2f + Math.max(1f, gap);
        float put = Float.NaN;
        for (int k = 0; k < 40 && Float.isNaN(put); k++) {
            for (int sgi = 0; sgi < (k == 0 ? 1 : 2); sgi++) {
                int sg = sgi == 0 ? 1 : -1;
                if (k > 0 && !pushRightNext) sg = -sg;
                float c = yc + (k == 0 ? 0f : sg * k * stepD);
                boolean free = true;
                for (int i = 0; i < n; i++) if (Math.abs(yf[i] + yc - c) < hwO[i] + hwN + gap) { free = false; break; }
                if (free) { put = c; break; }
            }
        }
        if (Float.isNaN(put)) { placeDbg = "place: 找不到空位，就摆在正中"; return; }
        if (Math.abs(put - yc) > 0.05f) { w.offYaw = put; w.aimV = null; placeDbg = "place: 新窗口自己让到 " + Math.round(put) + "°（谁都没动）"; }
        else placeDbg = "place: in the middle (nobody moves)";
    }

    private static final long SETTLE_MAX_MS = 1500L, SETTLE_MIN_MS = 300L, SETTLE_CALM_MS = 400L;   // longest follow, shortest follow, how long the head must be still (v3.231: was 3.5 s: a window ran away from a finger that was reaching for it)
    private static final float SETTLE_CALM_DEG = 8f;                 // (deg per second) slower than this counts as still (was 14)
    private volatile long actMs = 0L;                                // last time a hand was pointing / poking / pinching: a window that is being used stops following the head at once
    private static final float ANIM_MS = 520f;                     // how long a window takes to slide in

    private void updateWin(Win w, float[] rn, float t) {
        float ux = sux, uy = suy, uz = suz;
        if (w.placeReq || w.rot == null) {
            placeCentre(w);
            if (w.newOpen) { w.newOpen = false; w.animOn = true; w.animT0 = System.nanoTime(); }     // a window that is opened (not just re-centred) slides in
            else w.animOn = false;
            android.opengl.Matrix.transposeM(tA, 0, rn, 0);
            w.rot = tA.clone();
            if (w.aimV != null) aimDir(w, w.aimV);
            else if (w.offYaw != 0f || w.offPitch != 0f) aimWin(w, w.offYaw, w.offPitch);
            w.scale = w.wantScale > 0 ? w.wantScale : openScale(w);
            // 主菜单随时要用：它永远不小于标准尺寸（自动缩小、旧存档里的脏值都会把它压成看不清的一小块）
            if (w == menuWin) { float base = openScale(w); if (w.scale < base) { w.scale = base; w.wantScale = base; } }
            w.dist = w.placeDist > 0f ? w.placeDist : panelD();
            w.wx = ux; w.wy = uy; w.wz = uz;
            uprightAboutCentre(w);                                     // a wall standing straight up in the room, wherever the head was pitched when it was put up
            w.placeReq = false;
            // 只有「第一次出现、主人还没给它位置」的窗口才跟着头走一小会儿，把自己放到视野正中。
            // 手拖过 / 存过位置 / 重新打开的窗口一律原地立住，绝不再滑那 1.5 秒。
            { long nowS = System.nanoTime() / 1000000L;
              w.settleUntil = (!w.hasSaved && !w.userPlaced) ? nowS + SETTLE_MAX_MS : 0L;
              w.sStart = nowS; w.sCalm = 0L; w.sLast = nowS; w.sFwd[0] = -rn[2]; w.sFwd[1] = -rn[6]; w.sFwd[2] = -rn[10]; }
        } else if (w.settleUntil != 0L) {
            // for a short while after it came up it is put in front of the eyes again every picture, so it is in the middle of the screen when the head has settled
            // (the phone's turn is still being corrected for a moment after a start / re-centre, and a head moves a little after the press)
            long nowS = System.nanoTime() / 1000000L;
            float fx = -rn[2], fy = -rn[6], fz = -rn[10];                // where the phone looks now (room), and how fast that turns
            float dotF = Math.max(-1f, Math.min(1f, fx * w.sFwd[0] + fy * w.sFwd[1] + fz * w.sFwd[2]));
            float dtS = Math.max(1f, nowS - w.sLast) / 1000f;
            float degPerS = (float) Math.toDegrees(Math.acos(dotF)) / dtS;
            w.sFwd[0] = fx; w.sFwd[1] = fy; w.sFwd[2] = fz; w.sLast = nowS;
            if (degPerS < SETTLE_CALM_DEG) w.sCalm += (long) (dtS * 1000f); else w.sCalm = 0L;
            boolean settled = w.sCalm >= SETTLE_CALM_MS && nowS - w.sStart >= SETTLE_MIN_MS;     // the head has been still for a moment: this is its place now
            boolean used = System.currentTimeMillis() - actMs < 300L;
            if (settled || used || nowS >= w.settleUntil || dragWin == w || w.pendYaw != 0f || w.placeReq) w.settleUntil = 0L;
            else {
                android.opengl.Matrix.transposeM(tA, 0, rn, 0);
                w.rot = tA.clone();
                if (w.aimV != null) aimDir(w, w.aimV);
                else if (w.offYaw != 0f || w.offPitch != 0f) aimWin(w, w.offYaw, w.offPitch);
                w.wx = ux; w.wy = uy; w.wz = uz;
                uprightAboutCentre(w);
            }
        }
        if (w.pendYaw != 0f && dragWin != w) {                        // sliding sideways to make room for a window that was just opened
            float st = Math.abs(w.pendYaw) < 0.1f ? w.pendYaw : w.pendYaw * 0.12f;
            turnWin(w, rn, -st, 0f);
            uprightAboutCentre(w);
            w.pendYaw -= st;
            if (Math.abs(w.pendYaw) < 1e-3f) w.pendYaw = 0f;
        } else if (dragWin == w) w.pendYaw = 0f;
        // where the window centre is now, seen from the phone: angle to the right and angle upwards
        android.opengl.Matrix.translateM(mM, 0, w.rot, 0, 0f, 0f, -w.dist);
        shiftBy(w, mM, ux, uy, uz);
        android.opengl.Matrix.multiplyMM(w.mv, 0, rn, 0, mM, 0);
        w.yawA = (float) Math.toDegrees(Math.atan2(w.mv[12], -w.mv[14]));
        w.pitchA = (float) Math.toDegrees(Math.atan2(w.mv[13], -w.mv[14]));
        if (dragWin == w && !resizing) {
            float th = (w.yawA - (deadband(rayYaw, dgYaw0) + w.dragYawOff)) * 0.95f;
            float ph = ((deadband(rayPitch, dgPitch0) + w.dragPitchOff) - w.pitchA) * 0.95f;
            th = Math.max(-20f, Math.min(20f, th));            // (a window in the hand does not lag behind it)
            ph = Math.max(-20f, Math.min(20f, ph));
            if (th != 0f || ph != 0f) turnWin(w, rn, th, ph);
            uprightAboutCentre(w);                             // and it stays standing straight while it is carried up or down
        }
        // (a window that is carried is kept standing straight in the room by uprightAboutCentre above: no turn to the phone's own horizontal, which would roll it when the head is tilted)
        float bx = 0f, by = 0f, bz = 0f;
        if (floaty && dragWin != w) {
            bx = 0.006f * (float) Math.sin(t * 0.6f + 1f + w.phase);
            by = 0.008f * (float) Math.sin(t * 0.9f + w.phase);
            bz = 0.010f * (float) Math.sin(t * 0.4f + 2f + w.phase);
        }
        // coming in: it starts behind its neighbour (a bit further away, a bit small, see-through, turned towards the middle) and slides out to its place
        float sx = 0f, sy = 0f, sz = 0f, tilt = 0f;
        w.animA = 1f; w.animS = 1f;
        if (w.animOn) {
            float x = (System.nanoTime() - w.animT0) / 1e6f / ANIM_MS;
            if (x >= 1f) w.animOn = false;
            else {
                float rest = 1f - x, e = 1f - rest * rest * rest, left = 1f - e;                 // ease out: quick at first, settles softly
                sx = w.dist * 2f * (float) Math.sin(Math.toRadians(w.slideDeg) / 2.0) * left;               // sideways, along the window's own right
                sy = w.dist * 2f * (float) Math.sin(Math.toRadians(w.slideDegP) / 2.0) * left;              // and upwards / downwards
                sz = -0.16f * left;                                                              // further away at first, comes forward
                tilt = Math.signum(w.slideDeg) * 14f * left;
                w.animA = Math.min(1f, x * 2.6f);
                w.animS = 0.9f + 0.1f * e;
            }
        }
        if (w.ghost) w.animA *= 0.38f;                                  // waiting for the confirming click: see-through
        else if (w.confT0 != 0) {
            float cx = (System.nanoTime() - w.confT0) / 1e6f / 420f;
            if (cx >= 1f) w.confT0 = 0; else { float cr = 1f - cx; w.animA *= 0.38f + 0.62f * (1f - cr * cr * cr); }
        }
        // a window is a thing in the room: its top edge is made level with the floor here every picture (whatever tilt its stored turn may still carry)
        float[] rl = lvl; System.arraycopy(w.rot, 0, rl, 0, 16); levelRoll(rl);
        android.opengl.Matrix.translateM(mM, 0, rl, 0, bx + sx, by + sy, -w.dist + bz + sz);
        if (tilt != 0f) android.opengl.Matrix.rotateM(mM, 0, tilt, 0f, 1f, 0f);
        shiftBy(w, mM, ux, uy, uz);
        android.opengl.Matrix.multiplyMM(w.mv, 0, rn, 0, mM, 0);
        if (flatWins) {                                                // optional: the place stays, the turn goes: square to the view axis, top edge level with the screen
            float fx = w.mv[12], fy = w.mv[13], fz = w.mv[14];
            java.util.Arrays.fill(w.mv, 0f);
            w.mv[0] = 1f; w.mv[5] = 1f; w.mv[10] = 1f; w.mv[15] = 1f;
            w.mv[12] = fx; w.mv[13] = fy; w.mv[14] = fz;
        }
        android.opengl.Matrix.multiplyMM(w.mvp, 0, mP, 0, w.mv, 0);
        android.opengl.Matrix.invertM(w.inv, 0, w.mv, 0);
    }

    private void computePanel() {
        { NvUi u0 = ui; boolean uo = u0 != null && u0.open;
           if (uo && !prevUiOpen && menuWin != null && menuWin.visible && menuWin.rot == null) { menuWin.placeReq = true; menuWin.newOpen = true; menuWin.offYaw = 0f; }
          prevUiOpen = uo; }
        float[] rn = rotView;                                        // windows are fixed in the room: they do not follow the phone's tilt
        if (recenter) {
            recenter = false;
            // 复原/回中只负责把「跑出视野的窗口」拉回来。已经摆在你眼前的窗口一个都不碰：位置、大小、远近
            // 全是主人亲手调的，一个手势或一次误触把它们重排一遍就是毁掉他的布置。
            boolean all = resetLayoutReq; resetLayoutReq = false;
            for (Win w : wins) if (w.visible && (all || needsRescue(w))) w.placeReq = true;
            if (ui != null) ui.toast(all ? "已按新距离重排（大小不变）" : "已把跑丢的窗口拉回来");
        }
        computeProj();
        float t = (System.nanoTime() / 1e9f) % 600f;
        smoothUser();
        for (Win w : wins) if (shown(w)) updateWin(w, rn, t);
        // 屏幕自己的工具栏跟窗口的标题栏同一时刻收放（就是下面那条：闲下来世界只剩那块屏幕）
        long cnow = System.currentTimeMillis();
        for (Win w : wins) {
            if (w.actT == 0) w.actT = cnow;
            if (w.visible && w.c instanceof NvBrowser) ((NvBrowser) w.c).setChrome(cnow - w.actT < BAR_IDLE_MS);
        }
    }

    /** hand a window over to the hand that is holding it: from this moment the window follows the aim, measured from here */
    private void startGrab(Win gwin, int kind, boolean fromEdge, float tnx0, float tny0, long now0) {
        if (gwin == null || (gwin.c != null && gwin.c.locked())) return;                 // a pinned window (the keyboard) never comes off its place
        if (motion != null && motion.enabled) rebase(gwin, sux, suy, suz);
        dragWin = gwin; dragEdgeKind = fromEdge ? kind : 0; dragMoveOnly = fistGrabOn;
        dnx = tnx0; dny = tny0;
        float gy = (float) Math.toDegrees(Math.atan(dnx * tanHc)), gp = (float) Math.toDegrees(Math.atan(dny * tanVc));
        rayYaw = gy; rayPitch = gp;
        dgYaw0 = gy; dgPitch0 = gp;
        gwin.dragYawOff = gwin.yawA - gy;
        gwin.dragPitchOff = gwin.pitchA - gp;
        gwin.dragS0 = gwin.scale;
        gwin.dragSize0 = Math.max(1e-3f, sizeEma);
        gwin.dragD0 = gwin.dist;
        dragT0 = now0;
        gwin.c.setDragging(true);
        wins.remove(gwin);                                          // bring to the front
        wins.add(gwin);
    }

    private final float[] hitUV = new float[2];

    // where the ray meets the window's plane, in 0..1 of its picture — handed back even when the point falls
    // outside the picture. A scroll must not end the moment the hand crosses the rim: that cut every slide short
    // and the page, let go of, threw itself back.
    private boolean hitWinUV(Win w, float nx, float ny, float[] out) {
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null) return false;
        float dx = nx * tanHc, dy = ny * tanVc, dz = -1f;
        float[] mInv = w.inv;
        float ox = mInv[12], oy = mInv[13], oz = mInv[14];
        float Dz = mInv[2] * dx + mInv[6] * dy + mInv[10] * dz;
        float Dx = mInv[0] * dx + mInv[4] * dy + mInv[8] * dz;
        float Dy = mInv[1] * dx + mInv[5] * dy + mInv[9] * dz;
        if (Math.abs(Dz) < 1e-5f) return false;
        float t = -oz / Dz;
        if (t <= 0) return false;
        float lx = ox + t * Dx, ly = oy + t * Dy;
        float pw = w.widthM * w.scale * winZoom;
        float ph = pw * bm.getHeight() / bm.getWidth();
        out[0] = lx / pw + 0.5f;
        out[1] = 0.5f - ly / ph;
        return true;
    }

    // A pinch that lands and lets go is a click. Until the hand has really travelled, the window stays put: the first 1.1°
    // of a twitch is thrown away and everything beyond it follows continuously, so there is no jump when it starts to move.
    private static final float DG_DEAD = 1.1f;
    private float deadband(float a, float a0) {
        float d = a - a0;
        if (d > DG_DEAD) return a0 + d - DG_DEAD;
        if (d < -DG_DEAD) return a0 + d + DG_DEAD;
        return a0;
    }

    // where the pointing finger meets the window, in that window's picture pixels
    private boolean hitWin(Win w, float nx, float ny, float[] out) {
        if (!hitWinUV(w, nx, ny, hitUV)) return false;
        if (hitUV[0] < -0.05f || hitUV[0] > 1.05f || hitUV[1] < -0.05f || hitUV[1] > 1.05f) return false;
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null) return false;
        out[0] = hitUV[0] * bm.getWidth();
        out[1] = hitUV[1] * bm.getHeight();
        return true;
    }

    /** the same point in picture pixels, held to a stretch around the picture: the page keeps following the hand after it has left the window */
    /** the keyboard window, if one is on screen */
    private Win kbWinOf() {
        for (int i = 0; i < wins.size(); i++) { Win w = wins.get(i); if (w.lowDock && shown(w)) return w; }
        return null;
    }

    private final float[] kbPt = new float[2];

    /**
     * v4.2 指尖真的伸到这块板子上了吗。手离眼睛的距离减去掌心到指尖的那一截，就是指尖到板面的差；
     * 差在容差里才算碰到（已经穿过去一点、或还差一点都算：单目估深本身有误差，两边都得留余量）。
     */
    private boolean reachAt(Win w) {
        if (!touchMode || handM <= 1e-3f) { reachGap = 0f; return true; }
        // 指尖到板面的差：手到眼睛的距离减去掌心到指尖那一截，再减板面距离。
        // handM 现在用相机的真实视角算（见 update），所以这个差就是真的厘米数。
        reachGap = (handM - TIP_M) - w.dist;
        // 单边：伸得够远就是碰到了（手不会穿过板子，所以“伸过头”不该取消）；
        // 容差 6 厘米：单目估深本身就有土几点误差，但 6 厘米已经能分出新“伸了”和“没伸”。够到之后放宽，不在边绿上闪。
        final float tol = (w == reachWin) ? 0.11f : 0.06f;
        reachNeed = w.dist + TIP_M; reachPct = handM;
        final boolean ok = reachGap >= -tol;
        if (ok) { if (reachWin != w) reachT = System.currentTimeMillis(); reachWin = w; }
        else if (reachWin == w) reachWin = null;
        return ok;
    }

    /** a pointing finger is over this window */
    private boolean fingerOn(Win w, float nx, float ny) {
        return w != null && hitWin(w, nx, ny, kbPt);
    }

    private boolean hitWinFree(Win w, float nx, float ny, float[] out) {
        if (!hitWinUV(w, nx, ny, hitUV)) return false;
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null) return false;
        out[0] = Math.max(-0.15f, Math.min(1.15f, hitUV[0])) * bm.getWidth();
        out[1] = Math.max(-0.15f, Math.min(1.15f, hitUV[1])) * bm.getHeight();
        return true;
    }

    private void endDrag() {
        if (dragWin != null) {
            Win dw = dragWin;
            if (dw.rot != null && !Float.isNaN(dw.yawA) && !Float.isNaN(dw.pitchA)) {
                dw.svYaw = dw.yawA; dw.svPitch = dw.pitchA; dw.svScale = dw.scale; dw.svDist = dw.dist;      // (no longer remembered for next time: a window that is opened always slides in next to the others)
                dw.userPlaced = true;
                if (dw == menuWin) { dw.hasSaved = true; if (onMenuPlace != null) onMenuPlace.run(); }        // the main menu is the one window that must come back where it was left
            }
            if (dw.rot != null) { rebase(dw, sux, suy, suz); uprightAboutCentre(dw); }      // let go: it turns to look at where the eyes are now (same place in the room), and stays exactly like that
            dw.c.setDragging(false);
        }
        dragWin = null; dragEdgeKind = 0; dragMoveOnly = false;
        resizing = false; twoDrag = false; zMove = false;
    }

    private float[] lastRes, vel = new float[1];
    private long handT = 0;
    private float[] disp = new float[]{0};
    private float curX = 0, curY = 0;
    private boolean curOk = false;

    private volatile int imgW = 0, imgH = 0;
    private volatile boolean rot180 = false;
    private int sceneW = 0, sceneH = 0;
    private int[] fbo = new int[1], sceneTex = new int[1], camTex = new int[1];
    private SurfaceTexture st;
    private final Object lock = new Object();
    private boolean newFrame = false;
    private final float[] stm = new float[16];
    private int vw = 1, vh = 1;
    private int progCam, progCol, progFin, progRing, progCity;
    private int lutTex = 0; private long lutUp = 0;
    private float segTr = 3f; private int segLutTex = 0, segLutUse = 0; private NvCam.SegOut segLutFor = null; private int progSeg = 0; private final int[] segTex = new int[2]; private final NvCam.SegOut[] segUp = new NvCam.SegOut[2]; private boolean segDraw = false;
    private final NvWarp sgWarp = new NvWarp(); private final float[] sgNow = new float[42], sgPos = new float[NvWarp.NV * 2], sgMesh = new float[NvWarp.G * NvWarp.G * 6 * 4];
    private final java.nio.FloatBuffer sgBuf = java.nio.ByteBuffer.allocateDirect(NvWarp.G * NvWarp.G * 6 * 4 * 4).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
    private int[] maskFbo = new int[1], maskTex = new int[1], refFbo = new int[1], refTex = new int[1];   // maskTex: the hand shape from the model; refTex: the same, checked against the skin colour of the camera picture
    private int maskW = 0, maskH = 0;
    private FloatBuffer triBuf;
    private FloatBuffer quad, lineBuf, ptBuf;
    private long fc = 0, ft0 = 0;

    public VRRenderer(Host h, NvCam c) { host = h; cam = c; }

    public void setImage(int w, int h, boolean r180) { rot180 = r180; imgH = h; imgW = w; }

    @Override public void onFrameAvailable(SurfaceTexture s) { synchronized (lock) { newFrame = true; } }

    private static int sh(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        return s;
    }
    private static int prog(String vs, String fs) {
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, sh(GLES20.GL_VERTEX_SHADER, vs));
        GLES20.glAttachShader(p, sh(GLES20.GL_FRAGMENT_SHADER, fs));
        GLES20.glLinkProgram(p);
        return p;
    }
    private static FloatBuffer fb(int n) {
        return ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    // uniform places are looked up once per program (asking the driver by name every frame is wasted work)
    private final java.util.HashMap<Integer, java.util.HashMap<String, Integer>> ulc = new java.util.HashMap<>();
    private int ul(int prog, String n) {
        java.util.HashMap<String, Integer> m = ulc.get(prog);
        if (m == null) { m = new java.util.HashMap<>(); ulc.put(prog, m); }
        Integer v = m.get(n);
        if (v == null) { v = GLES20.glGetUniformLocation(prog, n); m.put(n, v); }
        return v;
    }

    @Override public void onSurfaceCreated(GL10 gl, EGLConfig cfg) {
        ulc.clear();
        java.util.Arrays.fill(alc, 0);
        depthRb[0] = 0;
        { NvGameWorld w3 = world3; if (w3 != null) w3.glLost(); }
        h3.lost();
        GLES20.glDisable(GLES20.GL_DITHER);                // no dithering: a little less work for every pixel
        panoTex = 0; panoOn = false;
        for (Win w : wins) if (w.c instanceof NvVideo) ((NvVideo) w.c).glLost();
        progCam = prog(
            "attribute vec2 p; uniform float zs; varying vec2 pp; void main(){ gl_Position=vec4(p*zs,0.,1.); pp=p; }",
            "#extension GL_OES_EGL_image_external : require\n#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n" +
            "uniform samplerExternalOES tex; uniform mat3 cuv; uniform float cuvOn; uniform vec2 px; uniform float amt; uniform float lift; uniform float rf; uniform float wp; uniform mat3 dm; uniform vec2 tn; uniform sampler2D mk; uniform float ha; uniform float dpt; uniform vec2 mpx; uniform float mz; uniform float mkOn; uniform vec4 sm; uniform float smOn; uniform float sy; uniform vec4 sb; uniform float sbOn; uniform sampler2D lut; uniform float lutOn; uniform float geo; uniform float so; uniform float tr; uniform sampler2D cl; varying vec2 pp;" +
            "float clog(vec3 c){ vec3 u=clamp(c*16.-0.5,0.,15.); float b0=floor(u.b), fb=u.b-b0, b1=min(b0+1.,15.);" +
            " vec2 x0=vec2(mod(b0,4.)*16.+u.r+0.5, floor(b0/4.)*16.+u.g+0.5)*(1./64.), x1=vec2(mod(b1,4.)*16.+u.r+0.5, floor(b1/4.)*16.+u.g+0.5)*(1./64.);" +
            " return (mix(texture2D(cl,x0).r,texture2D(cl,x1).r,fb)-0.5)*10.; }" +
            "float skinAt(vec3 c){ float cb=-0.169*c.r-0.331*c.g+0.5*c.b+0.5, cr=0.5*c.r-0.419*c.g-0.081*c.b+0.5, yy=0.299*c.r+0.587*c.g+0.114*c.b;" +
            " vec2 d=smOn>0.5 ? vec2(cb-sm.x,cr-sm.y)/(sm.zw*2.4) : vec2(cb-0.41,cr-0.60)/vec2(0.11,0.09);" +        // learnt skin colour of this person (Gaussian in Cb/Cr, brightness left out so shade does not matter), or a general one until it is learnt
            " float lum=smOn>0.5 ? 1.-smoothstep(0.30,0.48,abs(yy-sy)) : 1.;" +                                      // wood / furniture of a similar colour is usually darker or lighter than the palm
            " float bgk=1.;" +
            " if(smOn>0.5 && sbOn>0.5){ vec2 ds=vec2(cb-sm.x,cr-sm.y)/sm.zw, db=vec2(cb-sb.x,cr-sb.y)/sb.zw; float gs=exp(-0.5*dot(ds,ds)), gb=exp(-0.5*dot(db,db)); bgk=smoothstep(0.30,0.70,gs/(gs+gb+0.001)); }" +   // closer to the hand's colour than to the background's colour (floor, table)
            " if(lutOn>0.5){ float pr=texture2D(lut,clamp(vec2(cb,cr),0.,1.)).r; return smoothstep(0.35,0.70,pr)*smoothstep(0.02,0.10,yy); }" +                    // the colour table learnt from the real pixels of this hand and of the room round it
            " return (1.-smoothstep(0.7,1.15,length(d)))*lum*bgk*smoothstep(0.02,0.10,yy); }" +
            "void main(){ vec2 q=pp; if(wp>0.5){ vec3 d=dm*vec3(pp.x*tn.x,pp.y*tn.y,-1.); if(d.z>-0.02){ gl_FragColor=vec4(0.,0.,0.,1.-mkOn); return; } q=vec2(d.x/(-d.z)/tn.x, d.y/(-d.z)/tn.y); }" +
            " if(abs(q.x)>1.||abs(q.y)>1.){ gl_FragColor=vec4(0.,0.,0.,1.-mkOn); return; }" +
            " vec2 t=q*0.5+0.5; t=mix(t,1.-t,rf); vec2 uv=vec2(t.x,1.-t.y); if(cuvOn>0.5){ uv=(cuv*vec3(q,1.)).xy; } vec4 c=texture2D(tex,uv); vec4 c0=c;" +
            " if(amt>0.&&mkOn<1.5){ vec4 b=(texture2D(tex,uv+vec2(px.x,0.))+texture2D(tex,uv-vec2(px.x,0.))+texture2D(tex,uv+vec2(0.,px.y))+texture2D(tex,uv-vec2(0.,px.y)))*0.25; c=clamp(c+(c-b)*amt,0.,1.); }" +
            " if(lift>0.){ c.rgb=min(pow(c.rgb,vec3(1./(1.+lift*0.8)))*(1.+lift*0.5),vec3(1.)); }" +
            // masked pass ("see the real hand through the windows"): the camera picture is drawn again, only where the hand is
            " if(mkOn>0.5){ vec2 mu=pp*mz*0.5+0.5;" +
            "  if(mkOn>1.5){" +                                               // refine: the model's hand shape (R = band, G = sure core) checked against the skin colour of THIS camera picture
            "   float gt=1.; if(so>0.5){ gt=texture2D(mk,mu).a; if(gt<0.04){ gl_FragColor=vec4(0.); return; } }" +                // outside the wide area round the current skeleton nothing can be hand (and nothing more is worked out there)
            "   float m=texture2D(mk,mu).r*0.25+(texture2D(mk,mu+vec2(mpx.x,0.)).r+texture2D(mk,mu-vec2(mpx.x,0.)).r+texture2D(mk,mu+vec2(0.,mpx.y)).r+texture2D(mk,mu-vec2(0.,mpx.y)).r)*0.125" +
            "    +(texture2D(mk,mu+mpx).r+texture2D(mk,mu-mpx).r+texture2D(mk,mu+vec2(mpx.x,-mpx.y)).r+texture2D(mk,mu+vec2(-mpx.x,mpx.y)).r)*0.0625;" +
            "   float gc=texture2D(mk,mu).g*0.4+(texture2D(mk,mu+vec2(mpx.x,0.)).g+texture2D(mk,mu-vec2(mpx.x,0.)).g+texture2D(mk,mu+vec2(0.,mpx.y)).g+texture2D(mk,mu-vec2(0.,mpx.y)).g)*0.15;" +
            "   float core=smoothstep(0.35,0.65,gc);" +
            "   if(so>0.5){ float g=texture2D(mk,mu).b*0.4+(texture2D(mk,mu+vec2(mpx.x,0.)).b+texture2D(mk,mu-vec2(mpx.x,0.)).b+texture2D(mk,mu+vec2(0.,mpx.y)).b+texture2D(mk,mu-vec2(0.,mpx.y)).b)*0.15; float segA=smoothstep(0.40,0.60,g); float a2=max(segA,core);" +
            "    if(so>1.5){ if(m<0.03&&g<0.05&&core<0.05){ gl_FragColor=vec4(0.); return; } vec2 o1=vec2(px.x*tr,0.), o2=vec2(0.,px.y*tr), o3=o1+o2, o4=o1-o2;" +                                        // the colours of THIS camera picture (not of the picture the cut was made from) decide inside the widened cut
            "     float lg=(clog(c0.rgb)*4.+(clog(texture2D(tex,uv+o1).rgb)+clog(texture2D(tex,uv-o1).rgb)+clog(texture2D(tex,uv+o2).rgb)+clog(texture2D(tex,uv-o2).rgb))*2.+clog(texture2D(tex,uv+o3).rgb)+clog(texture2D(tex,uv-o3).rgb)+clog(texture2D(tex,uv+o4).rgb)+clog(texture2D(tex,uv-o4).rgb))/16.;" +
            "     float cp=1./(1.+exp(-lg)); float dilA=smoothstep(0.30,0.55,m);" +                                  // m = the widened cut (R)
            "     a2=max(max(smoothstep(0.62,0.85,cp)*dilA, segA*smoothstep(0.15,0.45,cp)), core*smoothstep(0.05,0.20,cp)); a2=max(a2,smoothstep(0.78,0.90,g)*dpt); }" +
            "    a2*=smoothstep(0.10,0.45,gt); gl_FragColor=vec4(a2,a2,a2,a2)*ha; return; }" +   // the hand cut out of the real pixels (NvSeg), carried to where the hand is now
            "   float a=smoothstep(0.30,0.60,m); if(a<0.01&&core<0.01){ gl_FragColor=vec4(0.); return; }" +
            "   if(geo>0.5){ a=max(a,core); gl_FragColor=vec4(a,a,a,a)*ha; return; }" +                            // outline modes: the shape alone (steady, no flowing from the colour test)
            "   float sk=skinAt(c0.rgb);" +
            "   vec2 o1=vec2(px.x*2.,0.), o2=vec2(0.,px.y*2.), o3=vec2(px.x*2.,px.y*2.), o4=vec2(px.x*2.,-px.y*2.);" +
            "   float sa=(sk*2.+skinAt(texture2D(tex,uv+o1).rgb)+skinAt(texture2D(tex,uv-o1).rgb)+skinAt(texture2D(tex,uv+o2).rgb)+skinAt(texture2D(tex,uv-o2).rgb)" +
            "    +skinAt(texture2D(tex,uv+o3).rgb)+skinAt(texture2D(tex,uv-o3).rgb)+skinAt(texture2D(tex,uv+o4).rgb)+skinAt(texture2D(tex,uv-o4).rgb))*0.1;" +        // averaged over 9 taps: no speckles, smooth edge
            "   sk=sa;" +
            "   a=max(a*smoothstep(0.30,0.62,sk),core); gl_FragColor=vec4(a,a,a,a)*ha; return; }" +
            "  float m=texture2D(mk,mu).r*0.25+(texture2D(mk,mu+vec2(mpx.x,0.)).r+texture2D(mk,mu-vec2(mpx.x,0.)).r+texture2D(mk,mu+vec2(0.,mpx.y)).r+texture2D(mk,mu-vec2(0.,mpx.y)).r)*0.125" +
            "   +(texture2D(mk,mu+mpx).r+texture2D(mk,mu-mpx).r+texture2D(mk,mu+vec2(mpx.x,-mpx.y)).r+texture2D(mk,mu+vec2(-mpx.x,mpx.y)).r)*0.0625;" +
            "  float a=smoothstep(0.35,0.65,m); gl_FragColor=vec4(c.rgb*a,a); } else gl_FragColor=c; }");
        progCol = prog(
            "attribute vec2 p; uniform float ps; void main(){ gl_Position=vec4(p,0.,1.); gl_PointSize=ps; }",
            "precision mediump float; uniform vec4 col; uniform float rnd; void main(){ if (rnd>0.5 && length(gl_PointCoord-0.5)>0.5) discard; gl_FragColor=col; }");
        progSeg = prog(
            "attribute vec2 p; attribute vec2 t; varying vec2 uv; void main(){ gl_Position=vec4(p,0.,1.); uv=t; }",
            "precision mediump float; uniform sampler2D tex; uniform float w; varying vec2 uv; void main(){ vec4 t=texture2D(tex,uv); gl_FragColor=vec4(t.a,0.,t.r,w); }");
        segTex[0] = 0; segTex[1] = 0; segUp[0] = null; segUp[1] = null; segLutTex = 0; segLutFor = null;
        progFin = prog(
            "attribute vec2 p; varying vec2 c; void main(){ gl_Position=vec4(p,0.,1.); c=p; }",
            "precision mediump float; uniform sampler2D tex; uniform vec2 sc; uniform float k; uniform float sh; uniform float ca; varying vec2 c;" +
            "void main(){ vec2 q=c; q.x+=sh; float r2=dot(q,q); q*=1.+k*r2; vec2 uv=0.5+0.5*q*sc;" +
            " if(uv.x<0.||uv.x>1.||uv.y<0.||uv.y>1.){ gl_FragColor=vec4(0.,0.,0.,1.); return; }" +
            " if(abs(ca)<0.0005){ gl_FragColor=vec4(texture2D(tex,uv).rgb,1.); return; }" +
            " vec2 ur=0.5+0.5*q*(1.+ca*r2)*sc, ub=0.5+0.5*q*(1.-ca*r2)*sc;" +
            " gl_FragColor=vec4(texture2D(tex,clamp(ur,0.,1.)).r, texture2D(tex,uv).g, texture2D(tex,clamp(ub,0.,1.)).b, 1.); }");
        progUi = prog(
            "attribute vec2 p; varying vec2 uv; void main(){ gl_Position=vec4(p,0.,1.); uv=vec2(p.x*0.5+0.5, 0.5-p.y*0.5); }",
            "precision mediump float; uniform sampler2D tex; varying vec2 uv; void main(){ gl_FragColor=texture2D(tex,uv); }");
        // 2D 贴图程序：p 已经是 clip 空间，t 是这张图自己的 uv（所以能只贴一张大图里的一小块）
        progTxt = prog(
            "attribute vec2 p; attribute vec2 t; varying vec2 uv; void main(){ gl_Position=vec4(p,0.,1.); uv=t; }",
            "precision mediump float; uniform sampler2D tex; uniform float al; varying vec2 uv; void main(){ gl_FragColor=texture2D(tex,uv)*al; }");
        lblTex = 0; lblCv = null; lblKey = "\u0000";
        uiTex = 0;
        for (Win w : wins) { w.tex = 0; w.texW = 0; w.texH = 0; w.btex = 0; w.barDrawnHov = -2; w.barDrawnTitle = ""; }      // a new graphics context: every window picture AND every title bar picture must be uploaded again in full (v3.232: the bar's was forgotten -> a black bar under the windows after screen lock / app switch)
        progRing = prog(
            "attribute vec2 p; varying vec2 uv; void main(){ gl_Position=vec4(p,0.,1.); uv=p*0.5+0.5; }",
            "precision mediump float; uniform sampler2D tex; uniform vec2 px; uniform float rad; uniform vec4 h0; uniform vec4 h1; uniform vec3 hs; uniform float gl; uniform float ha; varying vec2 uv;" +
            "float s(float x, float y){ return texture2D(tex,uv+vec2(x,y)*px*rad).r; }" +
            // how much of this spot belongs to the hand and not to the forearm: full over the palm and fingers, melting away from the wrist down the arm
            "float hf(vec4 h, vec2 q){ vec2 d=q-h.xy; float t=dot(d,h.zw); float L=hs.x; return smoothstep(-0.30*L,0.40*L,t)*(1.0-smoothstep(2.2*L,3.4*L,length(d))); }" +
            // the same for the neon line: the forearm is kept (the line runs on down the arm, and melts away only about one palm below the wrist)
            "float hf2(vec4 h, vec2 q){ vec2 d=q-h.xy; float t=dot(d,h.zw); float L=hs.x; return smoothstep(-1.15*L,-0.75*L,t)*(1.0-smoothstep(2.2*L,3.4*L,length(d))); }" +
            "void main(){" +
            " float m = s(0.,0.)*0.25 + (s(1.,0.)+s(-1.,0.)+s(0.,1.)+s(0.,-1.))*0.125 + (s(1.,1.)+s(-1.,1.)+s(1.,-1.)+s(-1.,-1.))*0.0625;" +
            " float w = (s(3.,0.)+s(-3.,0.)+s(0.,3.)+s(0.,-3.))*0.25;" +
            " float line = 1.0 - smoothstep(0.07, 0.34, abs(m-0.5));" +
            " float glow = 0.45*smoothstep(0.0,0.6,w)*(1.0-smoothstep(0.30,0.50,m));" +
            " float e = max(line, glow);" +
            " float dk = 0.40*(1.0 - smoothstep(0.0, 0.16, abs(m-0.28)));" +
            " float fl = 0.0;" +
            " if (gl > 2.5) {" +                                              // v3.247: the neon hand: a thin white core, a cyan line round it and a soft cyan halo (the look of the example the user sent)
            "  float mwn = texture2D(tex,uv).r*0.2 + (texture2D(tex,uv+vec2(7.,0.)*px).r + texture2D(tex,uv+vec2(-7.,0.)*px).r + texture2D(tex,uv+vec2(0.,7.)*px).r + texture2D(tex,uv+vec2(0.,-7.)*px).r + texture2D(tex,uv+vec2(5.,5.)*px).r + texture2D(tex,uv+vec2(-5.,5.)*px).r + texture2D(tex,uv+vec2(5.,-5.)*px).r + texture2D(tex,uv+vec2(-5.,-5.)*px).r)*0.1;" +
            "  vec2 q3 = vec2(uv.x*hs.y, uv.y);" +
            "  float f3 = hf2(h0, q3); if (hs.z > 1.5) f3 = max(f3, hf2(h1, q3));" +
            "  float core = 1.0 - smoothstep(0.03, 0.16, abs(m-0.5));" +
            "  float l2 = 1.0 - smoothstep(0.08, 0.30, abs(m-0.5));" +
            "  float halo = 1.0 - smoothstep(0.05, 0.50, abs(mwn-0.5));" +
            "  float a3 = max(max(halo*0.65, l2*0.92), core)*f3;" +
            "  vec3 c3 = mix(vec3(0.30,0.92,0.95), vec3(1.0), core*0.9);" +
            "  gl_FragColor = vec4(c3*a3, a3)*ha; return;" +
            " }" +
            " if (gl > 1.5) {" +                                              // the soft ghost hand (as Meta advises: a light, slightly see-through fill that is brighter at the rim, a thin light outline, both melting away at the wrist)
            "  float mw = texture2D(tex,uv).r*0.2 + (texture2D(tex,uv+vec2(7.,0.)*px).r + texture2D(tex,uv+vec2(-7.,0.)*px).r + texture2D(tex,uv+vec2(0.,7.)*px).r + texture2D(tex,uv+vec2(0.,-7.)*px).r + texture2D(tex,uv+vec2(5.,5.)*px).r + texture2D(tex,uv+vec2(-5.,5.)*px).r + texture2D(tex,uv+vec2(5.,-5.)*px).r + texture2D(tex,uv+vec2(-5.,-5.)*px).r)*0.1;" +
            "  vec2 q2 = vec2(uv.x*hs.y, uv.y);" +
            "  float f2 = hf(h0, q2); if (hs.z > 1.5) f2 = max(f2, hf(h1, q2));" +
            "  float edge = 1.0 - smoothstep(0.55, 0.95, mw);" +
            "  float ins2 = smoothstep(0.40, 0.62, m);" +
            "  float fill = ins2*(0.10 + 0.24*edge);" +
            "  float ln = (1.0 - smoothstep(0.04, 0.26, abs(m-0.5)))*0.85;" +
            "  float outer = 0.22*smoothstep(0.0, 0.5, mw)*(1.0 - smoothstep(0.30, 0.50, m));" +
            "  float a2 = max(max(fill, ln), outer)*(0.30 + 0.70*f2);" +
            "  gl_FragColor = vec4(vec3(0.92,0.97,1.0)*a2, a2)*ha; return;" +
            " }" +
            " if (gl > 0.5) {" +
            "  vec2 q = vec2(uv.x*hs.y, uv.y);" +
            "  float f = hf(h0, q); if (hs.z > 1.5) f = max(f, hf(h1, q));" +
            "  float ins = smoothstep(0.40, 0.62, m);" +
            "  fl = 0.24*ins*f;" +                                           // a thin clear white film over the hand, like frosted glass
            "  e *= 0.35 + 0.65*f; dk *= f;" +
            " }" +
            " float a = max(max(e, dk), fl);" +
            " gl_FragColor = vec4(vec3(0.92,0.97,1.0)*max(e, fl), a)*ha; }");
        progAA = prog(
            "attribute vec2 p; attribute vec4 q; varying vec4 vq; void main(){ gl_Position=vec4(p,0.,1.); vq=q; }",
            "precision mediump float; uniform vec3 col; uniform float sf; uniform float fade; varying vec4 vq;" +
            "void main(){ float t=clamp(vq.x,0.,vq.z); float d=length(vec2(vq.x-t,vq.y)); float al=clamp((1.-d)*vq.w/sf,0.,1.); gl_FragColor=vec4(col*al,al)*fade; }");
        aaBuf = fb(6 * 6 * 100);
        triBuf = fb(4096);
        lutTex = 0; maskW = 0; maskFbo[0] = 0; maskTex[0] = 0; refFbo[0] = 0; refTex[0] = 0;
        progPanel = prog(
            "attribute vec2 p; uniform mat4 mvp; uniform vec2 hs; varying vec2 uv; void main(){ gl_Position=mvp*vec4(p*hs,0.,1.); uv=vec2(p.x*0.5+0.5, 0.5-p.y*0.5); }",
            "precision mediump float; uniform sampler2D tex; uniform float al; varying vec2 uv; void main(){ gl_FragColor=texture2D(tex,uv)*al; }");
        progVid = prog(
            "attribute vec2 p; uniform mat4 mvp; uniform vec2 hs; uniform vec2 off; uniform vec2 fit; uniform mat4 stm; varying vec2 uv; varying vec2 c;" +
            "void main(){ gl_Position=mvp*vec4(p*hs+off,0.,1.); c=p*0.5*fit+0.5; uv=(stm*vec4(c,0.,1.)).xy; }",
            "#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES tex; varying vec2 uv; varying vec2 c;" +
            "void main(){ if(c.x<0.||c.x>1.||c.y<0.||c.y>1.) gl_FragColor=vec4(0.,0.,0.,1.); else gl_FragColor=texture2D(tex,uv); }");
        progPano = prog(
            "attribute vec2 p; uniform vec2 tn; varying vec2 ray; void main(){ gl_Position=vec4(p,0.,1.); ray=p*tn; }",
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n" +
            "uniform sampler2D tex; uniform mat3 rm; uniform float lon0; varying vec2 ray;" +
            "void main(){ vec3 d=normalize(vec3(ray,-1.)); vec3 w=d*rm; float lon=atan(w.x,w.y)+lon0; float lat=asin(clamp(w.z,-1.,1.));" +
            " gl_FragColor=texture2D(tex,vec2(fract(lon/6.2831853+0.5),0.5-lat/3.1415927)); }");
        progEnv = prog(                                  // the night scene of the 3D game: sky, moon, stars, far hills and a stone floor, all worked out per pixel from the way you look
            "attribute vec2 p; uniform vec2 tn; varying vec2 ray; void main(){ gl_Position=vec4(p,0.,1.); ray=p*tn; }",
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n" +
            "uniform mat3 rm; uniform vec3 eo; varying vec2 ray;" +
            "float h21(vec2 p){ return fract(sin(dot(p,vec2(127.1,311.7)))*43758.5453); }" +
            "void main(){ vec3 d=normalize(vec3(ray,-1.)); vec3 w=d*rm; vec3 hor=vec3(0.40,0.15,0.20); vec3 col;" +
            " if(w.z<-0.004){ float t=eo.z/(-w.z); vec2 g=eo.xy+w.xy*t; vec2 c=g*0.8; vec2 f=fract(c); vec2 id=floor(c);" +
            "  float ln=step(0.05,f.x)*step(0.05,f.y); float sh=0.10+0.10*h21(id); vec3 gc=mix(vec3(0.02,0.02,0.03),vec3(sh*0.95,sh*0.9,sh*1.05),ln);" +
            "  float ring=smoothstep(0.0,1.0,1.0-clamp(t/9.,0.,1.)); gc+=vec3(0.10,0.05,0.02)*ring*0.5;" +
            "  float fog=clamp(t/26.,0.,1.); fog=fog*fog*(3.-2.*fog); col=mix(gc,hor,fog); }" +
            " else { float e=max(w.z,0.); col=mix(hor,vec3(0.02,0.02,0.10),pow(min(e*1.3,1.),0.55));" +
            "  vec3 md=normalize(vec3(0.5,0.8,0.42)); float m=dot(w,md); col+=vec3(1.,0.95,0.78)*smoothstep(0.9965,0.9985,m)+vec3(0.35,0.30,0.25)*pow(max(m,0.),70.);" +
            "  vec3 q=floor(w*110.); float st=step(0.9935,h21(q.xy+q.z*13.7)); col+=vec3(st*0.85)*smoothstep(0.12,0.5,e);" +
            "  float az=atan(w.y,w.x); float ridge=0.035+0.030*sin(az*4.+1.)+0.018*sin(az*11.+2.)+0.010*sin(az*27.);" +
            "  if(w.z<ridge) col=mix(vec3(0.035,0.025,0.05),hor*0.5,clamp(w.z/ridge,0.,1.)*0.5); }" +
            " gl_FragColor=vec4(col,1.); }");
        progCity = prog(                                 // an invented dusk city: sky, sun, layers of lit towers, a glowing round plaza and a mirror-like water floor, all worked out per pixel from the way you look
            "attribute vec2 p; uniform vec2 tn; varying vec2 ray; void main(){ gl_Position=vec4(p,0.,1.); ray=p*tn; }",
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n" +
            "uniform mat3 rm; uniform vec3 eo; varying vec2 ray;" +
            "float h21(vec2 p){ return fract(sin(dot(p,vec2(127.1,311.7)))*43758.5453); }" +
            "vec3 sky(vec3 w){ float e=clamp(w.z,0.,1.); vec3 c=mix(vec3(1.0,0.68,0.74),vec3(0.62,0.38,0.80),smoothstep(0.0,0.32,e)); c=mix(c,vec3(0.09,0.10,0.34),smoothstep(0.28,0.95,e));" +
            " vec3 sd=normalize(vec3(0.62,-0.45,0.20)); float m=max(dot(w,sd),0.); c+=vec3(1.0,0.84,0.68)*(pow(m,36.)*0.55+smoothstep(0.9972,0.9988,m)); return c; }" +
            "vec4 tower(float az,float e,float K,float seed,float hmax,vec3 base){ float x=az*K; float col=floor(x); float fx=fract(x);" +
            " float hh=0.04+hmax*h21(vec2(col,seed)); if(e<0.||e>hh||fx<0.10||fx>0.90) return vec4(0.); float fy=e/hh;" +
            " vec2 wc=vec2(fx*7.,e*70.); vec2 cid=floor(wc)+vec2(col*3.1,seed); vec2 cf=fract(wc);" +
            " float lit=step(0.60,h21(cid))*step(0.2,cf.x)*step(cf.x,0.8)*step(0.2,cf.y)*step(cf.y,0.75);" +
            " vec3 c=base*(0.65+0.55*fy)+lit*vec3(1.0,0.84,0.52)*0.9; c+=vec3(0.35,0.9,1.0)*smoothstep(0.93,1.0,fy)*0.9; return vec4(c,1.); }" +
            "void main(){ vec3 d=normalize(vec3(ray,-1.)); vec3 w=d*rm; vec3 col;" +
            " if(w.z<-0.004){ float t=eo.z/(-w.z); vec2 g=eo.xy+w.xy*t; float r=length(g);" +
            "  vec3 rf=vec3(w.x,w.y,-w.z); vec3 wat=sky(rf)*0.55+vec3(0.02,0.04,0.10);" +
            "  float rip=0.5+0.5*sin(r*3.+h21(floor(g*2.))*6.); wat+=vec3(0.05,0.03,0.08)*rip;" +
            "  float R=7.0; float inside=1.0-smoothstep(R-0.12,R+0.12,r);" +
            "  float ring=smoothstep(0.43,0.5,abs(fract(r*0.9)-0.5)); vec3 pl=mix(vec3(0.07,0.06,0.17),vec3(0.18,0.11,0.36),0.5+0.5*sin(r*1.7));" +
            "  pl+=vec3(0.30,0.85,1.0)*ring*0.75*(1.0-smoothstep(0.,R,r)*0.45); pl+=sky(rf)*0.18;" +
            "  float edge=1.0-smoothstep(0.0,0.35,abs(r-R)); pl+=vec3(1.0,0.45,0.85)*edge*0.9;" +
            "  col=mix(wat,pl,inside); col+=vec3(1.0,0.45,0.85)*edge*(1.0-inside)*0.5;" +
            "  float fog=clamp(t/60.,0.,1.); col=mix(col,vec3(1.0,0.68,0.74)*0.9,fog*fog); }" +
            " else { col=sky(w); float az=atan(w.y,w.x); float e=asin(clamp(w.z,-1.,1.));" +
            "  vec4 a=tower(az,e,9.0,1.0,0.20,vec3(0.34,0.26,0.52)); col=mix(col,mix(a.rgb,vec3(0.95,0.62,0.72),0.45),a.a);" +
            "  vec4 b=tower(az,e,6.0,7.0,0.28,vec3(0.22,0.18,0.42)); col=mix(col,mix(b.rgb,vec3(0.95,0.62,0.72),0.22),b.a);" +
            "  vec4 c=tower(az,e,3.7,13.0,0.36,vec3(0.12,0.10,0.28)); col=mix(col,c.rgb,c.a); }" +
            " gl_FragColor=vec4(col,1.); }");
        quad = fb(8);
        quad.put(new float[]{-1,-1, 1,-1, -1,1, 1,1}).position(0);
        lineBuf = fb(BONES.length * 2 * 2 * 2);
        ptBuf = fb(21 * 2 * 2);

        GLES20.glGenTextures(1, camTex, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex[0]);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        sceneW = 0; sceneH = 0; fbo[0] = 0; sceneTex[0] = 0;
        android.opengl.Matrix.setIdentityM(stm, 0);
        st = new SurfaceTexture(camTex[0]);
        st.setOnFrameAvailableListener(this);
        camTexId = camTex[0];
        host.onCamSurface(st);
    }

    @Override public void onSurfaceChanged(GL10 gl, int w, int h) { vw = w; vh = h; }

    private void makeScene(int iw, int ih) {
        // the scene is drawn once and then stretched over the whole screen (each eye gets half of it in the VR box): if it is smaller than
        // the screen, everything is magnified and soft. So the picture is never smaller than the screen, and never bigger than the camera.
        int cap = Math.max(1280, Math.min(2048, Math.max(vw, vh)));
        int w = Math.max(320, Math.round(Math.min(iw, cap) * Math.max(0.7f, Math.min(1f, sceneScale))) & ~1);
        int h = Math.max(2, Math.round(w * (float) ih / iw));
        if (sceneTex[0] != 0) { GLES20.glDeleteTextures(1, sceneTex, 0); GLES20.glDeleteFramebuffers(1, fbo, 0); }
        GLES20.glGenTextures(1, sceneTex, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sceneTex[0]);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glGenFramebuffers(1, fbo, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, sceneTex[0], 0);
        if (depthRb[0] != 0) GLES20.glDeleteRenderbuffers(1, depthRb, 0);                    // depth, so 3D things in the room hide each other properly
        GLES20.glGenRenderbuffers(1, depthRb, 0);
        GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, depthRb[0]);
        GLES20.glRenderbufferStorage(GLES20.GL_RENDERBUFFER, GLES20.GL_DEPTH_COMPONENT16, w, h);
        GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT, GLES20.GL_RENDERBUFFER, depthRb[0]);
        sceneW = w; sceneH = h;
        maskW = 0;
        if (ui != null) { ui.resize(1024, 576); ui.markDirty(); }
        if (uiTex != 0) { GLES20.glDeleteTextures(1, new int[]{uiTex}, 0); uiTex = 0; }
    }

    // the hand model answers 20-30 times a second but the screen is drawn 60 times a second: between answers the points are moved on
    // by their measured speed. Times are the moments the pictures were TAKEN (from the camera thread), not the moments this loop noticed
    // them, so the speed is not shaken by the 16 ms steps of the draw loop and the lead covers the real delay of the picture.
    private float[] rfl = new float[NvFlow.NTRK * 2];          // the followers' moves at the time of the model's picture
    private final float[] hsx = new float[42], hsy = new float[42], kfR = new float[21], shO = new float[2];     // per hand, per point: how far it has moved since that picture
    private final boolean[] foh = new boolean[2];              // per hand: is it followed at the camera rate right now
    private float[] rTip = null;
    private final float[] tsx = new float[6], tsy = new float[6];
    private final boolean[] tuse = new boolean[6];
    private float[] dispDraw = new float[]{0}, corr = new float[1];
    private float[] drawRes = null;
    private long lastPredT = 0;
    private float handLoT = 0f;                // how long the model has been unsure about the hand it reports
    private float handAlpha = 1f, handConfNow = 1f;
    /** speed with a dead zone: noise of the model while the hand rests must not become a guessed movement */
    private static float dz(float v) { float a = Math.abs(v) - 0.08f; return a <= 0f ? 0f : (v < 0f ? -a : a); }
    // ---- the wrist is held to the palm (v3.243): the model's wrist point and the move of the wrist that the follower guesses both wander on their own when the hand is waved;
    //      the wrist of a real hand does not wander away from the palm: it sits at a fixed place in the frame of the knuckles. That place is learnt slowly from the model's own answers,
    //      and the drawn wrist is put there, so it turns with the palm instead of swinging. Wherever the model's wrist clearly disagrees (hand turned edge-on, a different hand), the model's point is kept. ----
    public volatile boolean wristPin = true;
    private final float[] wpA = new float[2], wpB = new float[2], wpMax = new float[2];
    private final boolean[] wpOk = new boolean[2];
    private long wpT = 0;
    private static float sstep(float a, float b, float x) { float t = Math.max(0f, Math.min(1f, (x - a) / (b - a))); return t * t * (3f - 2f * t); }
    private static final int[] KN = {5, 9, 13, 17};

    private void wristPinStep(float[] r, long now) {
        int nh = r[0] >= 1 ? Math.min(2, Math.min((int) r[0], (r.length - 1) / 63)) : 0;
        if (nh <= 0 || dispDraw.length < r.length || imgH <= 0) { wpOk[0] = wpOk[1] = false; wpT = now; return; }
        float ar = (float) imgW / imgH;
        long dtm = wpT == 0 ? 16 : now - wpT; wpT = now;
        if (dtm > 300) { wpOk[0] = wpOk[1] = false; dtm = 16; }
        float al = 1f - (float) Math.exp(-Math.min(dtm, 100) / 800f);
        for (int h = 0; h < nh; h++) {
            int o = 1 + h * 63;
            // the picture's own (model) points: measure where the wrist sits in the frame of the knuckles
            float rkx = 0f, rky = 0f, dkx = 0f, dky = 0f;
            for (int k : KN) { rkx += r[o + k * 3]; rky += r[o + k * 3 + 1]; dkx += dispDraw[o + k * 3]; dky += dispDraw[o + k * 3 + 1]; }
            rkx /= 4f; rky /= 4f; dkx /= 4f; dky /= 4f;
            float rux = (r[o + 17 * 3] - r[o + 5 * 3]) * ar, ruy = r[o + 17 * 3 + 1] - r[o + 5 * 3 + 1], rwk = (float) Math.hypot(rux, ruy);
            float dux = (dispDraw[o + 17 * 3] - dispDraw[o + 5 * 3]) * ar, duy = dispDraw[o + 17 * 3 + 1] - dispDraw[o + 5 * 3 + 1], dwk = (float) Math.hypot(dux, duy);
            if (rwk < 1e-3f || dwk < 1e-3f) continue;
            rux /= rwk; ruy /= rwk; dux /= dwk; duy /= dwk;
            float rnx = -ruy, rny = rux, dnx = -duy, dny = dux;
            float mx = (r[o] - rkx) * ar, my = r[o + 1] - rky;
            float ma = Math.abs(mx * rnx + my * rny) / rwk, mb = (mx * rux + my * ruy) / rwk;     // behind the knuckle line / along it, in knuckle widths
            wpMax[h] = wpOk[h] ? Math.max(dwk, wpMax[h] * (1f - dtm / 30000f)) : dwk;
            float face = sstep(0.55f, 0.80f, dwk / wpMax[h]);                    // the palm is seen from the front: the knuckle line is as long as it ever gets
            float cons;
            if (!wpOk[h]) { wpA[h] = ma; wpB[h] = mb; wpOk[h] = true; cons = 1f; }
            else {
                cons = 1f - sstep(0.4f, 0.9f, (float) Math.hypot(ma - wpA[h], mb - wpB[h]));
                if (face > 0.5f) { float k2 = al * (0.15f + 0.85f * cons); wpA[h] += (ma - wpA[h]) * k2; wpB[h] += (mb - wpB[h]) * k2; }
            }
            float wgt = face * cons;
            if (wgt <= 0.01f) continue;
            float dx = (dispDraw[o] - dkx) * ar, dy = dispDraw[o + 1] - dky;
            float sg = (dx * dnx + dy * dny) >= 0f ? 1f : -1f;                      // the wrist is on the wrist side of the knuckle line
            float wx = dkx + (sg * wpA[h] * dnx + wpB[h] * dux) * dwk / ar, wy = dky + (sg * wpA[h] * dny + wpB[h] * duy) * dwk;
            dispDraw[o] += (wx - dispDraw[o]) * wgt; dispDraw[o + 1] += (wy - dispDraw[o + 1]) * wgt;
        }
    }

    private void predictNow(long now) {
        float[] r = cam.result;
        if (r != lastRes) {
            float[] prev = lastRes;
            long tPrev = handT;
            long tc = cam.resultCapT;
            if (tc <= 0 || tc > now) tc = now;
            lastRes = r; handT = tc;
            rfl = cam.resFl; rTip = cam.resTip;
            if (vel.length != r.length) vel = new float[r.length];
            if (prev != null && prev.length == r.length && r[0] >= 1 && tc - tPrev >= 8 && tc - tPrev < 350) {
                float dt = (tc - tPrev) / 1000f;
                for (int i = 1; i < r.length; i++) {
                    if ((i - 1) % 3 == 2) continue;
                    float v = (r[i] - prev[i]) / dt;
                    v = Math.max(-3f, Math.min(3f, v));
                    vel[i] = vel[i] * 0.4f + v * 0.6f;
                }
            } else if (prev == null || prev.length != r.length || r[0] < 1 || tc - tPrev >= 350) {
                java.util.Arrays.fill(vel, 0f);
            }
        }
        if (disp.length != r.length) disp = new float[r.length];
        // how far the whole hand has moved since the picture the model answered about (seen by the camera-rate follower): the points are moved on by that,
        // so the hand is drawn where it is now, not where it was ~100 ms ago
        // every hand has its own followers (palm and fingers): two hands moving in different ways do not pull on each other, and a hand that
        // turns or rolls has its fingers moved more than its palm (NvFlow.kFactors / shiftOf give the move of every single point)
        int nh = r[0] >= 1 ? Math.min(2, Math.min((int) r[0], (r.length - 1) / 63)) : 0;
        foh[0] = foh[1] = false;
        boolean fo = false;
        float[] fnow = cam.flowNow; int fmask = cam.flowMask;
        if (cam.flowOn && nh > 0 && now - cam.flowT < 150 && fnow != null && rfl != null && fnow.length >= 8 && rfl.length >= 8) {
            for (int hnd = 0; hnd < nh; hnd++) {
                int t0 = hnd * 2;
                boolean pok = (fmask & (1 << t0)) != 0, fok = (fmask & (2 << t0)) != 0;
                if (!pok && !fok) continue;
                float pdx = 0f, pdy = 0f, fdx = 0f, fdy = 0f;
                if (pok) { pdx = fnow[t0 * 2] - rfl[t0 * 2]; pdy = fnow[t0 * 2 + 1] - rfl[t0 * 2 + 1]; }
                if (fok) { fdx = fnow[(t0 + 1) * 2] - rfl[(t0 + 1) * 2]; fdy = fnow[(t0 + 1) * 2 + 1] - rfl[(t0 + 1) * 2 + 1]; }
                NvFlow.kFactors(r, 1 + hnd * 63, kfR);
                for (int lm = 0; lm < 21; lm++) {
                    boolean has = NvFlow.shiftOf(kfR[lm], pok, pdx, pdy, fok, fdx, fdy, shO);
                    hsx[hnd * 21 + lm] = has ? shO[0] : 0f; hsy[hnd * 21 + lm] = has ? shO[1] : 0f;
                }
                foh[hnd] = true; fo = true;
            }
        }
        boolean newAns = r != drawRes;                       // a new answer of the model arrived since the last frame
        float[] prevDraw = null;
        // each thumb / index / middle fingertip that is followed on its own is moved by its own amount (so a closing pinch shows up at the camera rate)
        java.util.Arrays.fill(tuse, false);
        if (fo && cam.tipsOn) {
            float[] tn = cam.tipNow; float[] rt = rTip;
            if (tn != null && rt != null && tn.length >= 18 && rt.length >= 18) {
                for (int hnd = 0; hnd < nh; hnd++) {
                    if (!foh[hnd]) continue;
                    for (int j = 0; j < 3; j++) {
                        int sl = hnd * 3 + j, lm = NvCam.TIPS[j];
                        if (tn[sl * 3 + 2] > 0.5f && rt[sl * 3 + 2] > 0.5f) {
                            float ex = tn[sl * 3] - rt[sl * 3], ey = tn[sl * 3 + 1] - rt[sl * 3 + 1];
                            if (Math.abs(ex - hsx[hnd * 21 + lm]) < 0.08f && Math.abs(ey - hsy[hnd * 21 + lm]) < 0.08f) { tsx[sl] = ex; tsy[sl] = ey; tuse[sl] = true; }
                        }
                    }
                }
            }
        }
        if (dispDraw.length != r.length) { dispDraw = new float[r.length]; corr = new float[r.length]; newAns = false; }
        else if (newAns && dispDraw.length > 0 && dispDraw[0] >= 1 && r[0] >= 1) prevDraw = dispDraw.clone();
        drawRes = r;
        long fdt = lastPredT == 0 ? 16 : Math.max(1, Math.min(60, now - lastPredT));
        lastPredT = now;
        {   // the model's confidence is its handedness score: how sure it is that this is the LEFT or the RIGHT hand, not that there is a hand at all. Measured
            // on the phone it swings between 0.5 and 1.0 from pose to pose, so driving the solidity of the hand with it made the whole overlay breathe: that is
            // the flicker. A real hand is drawn solid; only a hand the model stays unsure about for half a second (a ghost seen through a table) is faded out.
            float[] cf = cam.handConf(); float mx = 0f;
            for (int hi = 0; hi < nh; hi++) mx = Math.max(mx, cf != null && hi < cf.length ? cf[hi] : 1f);
            if (nh > 0 && mx > 0.001f && mx < 0.20f) handLoT += fdt; else handLoT = Math.max(0f, handLoT - fdt * 2f);
            handConfNow = mx;
            float tg = (nh == 0 || handLoT < 800f) ? 1f : 0f;
            handAlpha += (tg - handAlpha) * Math.min(1f, fdt / (tg < handAlpha ? 150f : 60f));
        }
        float decay = (float) Math.exp(-fdt / 45f);
        for (int i = 0; i < r.length; i++) {
            float v = r[i], vt = r[i];
            if (i > 0) {
                int m = (i - 1) % 3;
                int hnd = (i - 1) / 63, lm = ((i - 1) % 63) / 3;
                float ax = 0f, ay = 0f;                         // the outline / skeleton moves with the palm + fingers followers only: the single fingertips jitter a little and made it bounce
                if (m != 2 && hnd < 2 && foh[hnd]) { ax = hsx[hnd * 21 + lm]; ay = hsy[hnd * 21 + lm]; }
                float bx = ax, by = ay;                         // the pointer and the pinch look at the fingertips' own movement
                if (m != 2 && hnd < 2) {
                    int j = lm == 4 ? 0 : (lm == 8 ? 1 : (lm == 12 ? 2 : -1));
                    if (j >= 0 && tuse[hnd * 3 + j]) { bx = tsx[hnd * 3 + j]; by = tsy[hnd * 3 + j]; }
                }
                if (m == 0) { v += ax; vt += bx; } else if (m == 1) { v += ay; vt += by; }
            }
            disp[i] = vt;
            if (i == 0 || (i - 1) % 3 == 2) { dispDraw[i] = v; continue; }
            // a new model answer corrects the points a little (the follower drifts a bit): instead of a jump, the difference melts away over ~100 ms. The allowance
            // has to cover the drift of a whole miss (the pointer is moved on by the picture's motion while the model blinks), otherwise every answer that came
            // after a blink snapped the hand back by a fingertip width: that snap is what read as flickering.
            if (prevDraw != null && prevDraw.length == r.length) {
                float c = prevDraw[i] - v;
                // a small drift melts away in ~100 ms. A big one used to be dropped outright (corr = 0), which left the drawn hand
                // permanently offset from the real one once the picture's motion had added up past 0.30 — that is the "the fake hand
                // is not on my hand". Now every drift is pulled home, a big one in steps, so it always lines up again.
                corr[i] = Math.abs(c) < 0.30f ? c : (c > 0f ? 0.30f : -0.30f);
            }
            corr[i] *= decay;
            dispDraw[i] = v + corr[i];
        }
        // the hand outline / skeleton is drawn where the hand is in the camera picture that is on screen right now (that picture is already a bit old),
        // so it sticks to the real hand; the pointer below looks ahead instead, to feel quick
        if (r[0] >= 1) {                                    // a hand that is not followed by the camera is drawn from its speed instead
            float dl = Math.max(0, Math.min(now - handT - 16, skel >= 2 ? 140 : 90)) / 1000f;       // drawn where the hand really is in the picture on screen: only a short, careful step on from the model's answer (a long guess made the outline float away from the hand)
            for (int i = 1; i < r.length; i++) {
                if ((i - 1) % 3 == 2) continue;
                int hnd = (i - 1) / 63;
                if (hnd >= 2 || !foh[hnd]) dispDraw[i] += dz(vel[i]) * dl * (skel >= 2 ? 0.95f : 0.7f);
            }
        }
        if (wristPin) { try { wristPinStep(r, now); } catch (Throwable ignored) { } }
        if (predict && r[0] >= 1) {
            // from the moment of the newest picture that was followed (or of the model's picture) to the moment this frame is shown
            float leadF = Math.max(0, Math.min(now - cam.flowT + 18, 90)) / 1000f, leadM = Math.max(0, Math.min(now - handT + 18, 140)) / 1000f;
            predMs = (fo ? leadF : leadM) * 1000f;
            for (int i = 1; i < r.length; i++) {
                if ((i - 1) % 3 == 2) continue;
                int hnd = (i - 1) / 63;
                disp[i] += dz(vel[i]) * ((hnd < 2 && foh[hnd]) ? leadF : leadM) * 0.9f;
            }
        } else predMs = 0;
        resDbg = String.format(java.util.Locale.US, "链路 r=%d/%.2f disp=%d/%.2f draw=%d/%.2f nh=%d alpha=%.2f",
                r.length, r.length > 0 ? r[0] : -1f, disp.length, disp.length > 0 ? disp[0] : -1f,
                dispDraw.length, dispDraw.length > 0 ? dispDraw[0] : -1f, nh, handAlpha);
    }

    /** the video picture, straight from the player's texture, in the top part of the window (the control bar is drawn over the rest) */
    private void drawVideo(Win w, NvVideo v, android.graphics.Bitmap bm) {
        if (v.st == null) {
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0]);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            v.glReady(new SurfaceTexture(t[0]), t[0]);
        }
        if (v.st == null) return;
        if (v.frameAvail) {
            v.frameAvail = false;
            try { v.st.updateTexImage(); v.st.getTransformMatrix(v.stm); } catch (Throwable ignored) { }
        }
        if (v.vw <= 0 || v.vh <= 0) return;
        float wa = (float) NvVideo.W / NvVideo.VH, va = (float) v.vw / v.vh;
        float fx = va > wa ? 1f : wa / va, fy = va > wa ? va / wa : 1f;
        float pw = w.widthM * w.scale * winZoom * w.animS;
        float hh = pw * bm.getHeight() / bm.getWidth() / 2f;
        float fr = (float) NvVideo.VH / bm.getHeight();
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glUseProgram(progVid);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, v.oes);
        GLES20.glUniform1i(ul(progVid, "tex"), 0);
        GLES20.glUniformMatrix4fv(ul(progVid, "mvp"), 1, false, w.mvp, 0);
        GLES20.glUniformMatrix4fv(ul(progVid, "stm"), 1, false, v.stm, 0);
        GLES20.glUniform2f(ul(progVid, "hs"), pw / 2f, hh * fr);
        GLES20.glUniform2f(ul(progVid, "off"), 0f, hh - hh * fr);
        GLES20.glUniform2f(ul(progVid, "fit"), fx, fy);
        drawQuad(progVid);
    }

    /** the camera picture, full screen; or (thru) only where the hand mask is, on top of what is already drawn (the real hand seen through the windows) */
    private void drawCamera(boolean thru) { drawCamera(thru ? 1 : 0); }
    private void drawCamera(int mode) {
        boolean thru = mode > 0;
        GLES20.glUseProgram(progCam);
        GLES20.glUniform1f(ul(progCam, "zs"), camScale);
        GLES20.glUniform1f(ul(progCam, "mkOn"), mode == 2 ? 2f : (mode == 1 ? 1f : 0f));
        GLES20.glUniform1i(ul(progCam, "mk"), 1);                // the mask sampler never shares unit 0 with the camera (two sampler types on one unit is an error)
        if (thru) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mode == 2 ? maskTex[0] : refTex[0]);
            GLES20.glUniform1i(ul(progCam, "mk"), 1);
            GLES20.glUniform2f(ul(progCam, "mpx"), 1f / maskW, 1f / maskH);
            GLES20.glUniform1f(ul(progCam, "mz"), camScale);
            if (mode == 1) { GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA); } else GLES20.glDisable(GLES20.GL_BLEND);
        }
        float[] fr = frameRot, rn0 = rotView;
        boolean wp = reproj && fr != null && rn0 != null;
        if (wp) {
            for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) {
                float sum = 0f;
                for (int k = 0; k < 3; k++) sum += fr[k * 4 + i] * rn0[k * 4 + j];
                dm3[j * 3 + i] = sum;
            }
            GLES20.glUniformMatrix3fv(ul(progCam, "dm"), 1, false, dm3, 0);
            GLES20.glUniform2f(ul(progCam, "tn"), tanH, tanV);
        }
        GLES20.glUniform1f(ul(progCam, "wp"), wp ? 1f : 0f);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex[0]);
        GLES20.glUniform1i(ul(progCam, "tex"), 0);
        GLES20.glUniformMatrix4fv(ul(progCam, "stm"), 1, false, stm, 0);
        GLES20.glUniform1f(ul(progCam, "rf"), rot180 ? 1f : 0f);
        {   // AR 那条腿：相机图由 ARCore 按当前显示方向写进纹理，贴图坐标得用它给的映射
            NvPoseAr a2 = ar;
            boolean ao = a2 != null && a2.isOn();
            GLES20.glUniform1f(ul(progCam, "cuvOn"), ao ? 1f : 0f);
            if (ao) GLES20.glUniformMatrix3fv(ul(progCam, "cuv"), 1, false, arMatrix(a2.uvMatrix()), 0);
        }
        GLES20.glUniform2f(ul(progCam, "px"), 1f / Math.max(1, imgW), 1f / Math.max(1, imgH));
        {   // the learnt colour table (32 x 32 over Cb / Cr): a probability of "hand" for every colour
            byte[] lt = cam.lut; long ltT = cam.lutT;
            boolean lo = mode == 2 && lt != null && lt.length == 1024 && System.currentTimeMillis() - ltT < 3000;
            GLES20.glUniform1i(ul(progCam, "lut"), 2);
            GLES20.glUniform1f(ul(progCam, "geo"), (mode == 2 && skel != 4) ? 1f : 0f);
            GLES20.glUniform1f(ul(progCam, "so"), (mode == 2 && segDraw) ? (segLutUse != 0 ? 2f : 1f) : 0f);
            GLES20.glUniform1i(ul(progCam, "cl"), 3);
            GLES20.glUniform1f(ul(progCam, "tr"), segTr);
            GLES20.glUniform1f(ul(progCam, "ha"), handAlpha);
            {   float st = Math.min(1f, Math.max(0f, (handSpd - 0.10f) / 0.35f));   // a slow hand: deep inside the cut no colour check is needed (no holes); a fast one: every pixel is checked against the current colours
                GLES20.glUniform1f(ul(progCam, "dpt"), (mode == 2 && segDraw) ? 1f - st * st * (3f - 2f * st) : 0f); }
            if (mode == 2 && segDraw && segLutUse != 0) { GLES20.glActiveTexture(GLES20.GL_TEXTURE3); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segLutUse); GLES20.glActiveTexture(GLES20.GL_TEXTURE0); }
            GLES20.glUniform1f(ul(progCam, "lutOn"), lo ? 1f : 0f);
            if (lo) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
                if (lutTex == 0) {
                    int[] t = new int[1]; GLES20.glGenTextures(1, t, 0); lutTex = t[0]; lutUp = 0;
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                } else GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex);
                if (lutUp != ltT) {
                    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
                    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, 32, 32, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(lt));
                    lutUp = ltT;
                }
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            }
        }
        { float[] sk = cam.skin; boolean ok = mode == 2 && sk != null && sk[2] > 0f && System.currentTimeMillis() - cam.skinT < 3000;
          GLES20.glUniform1f(ul(progCam, "smOn"), ok ? 1f : 0f);
          GLES20.glUniform1f(ul(progCam, "sy"), ok && sk.length > 5 ? sk[5] : 0.5f);
          boolean bo = ok && sk.length > 10 && sk[6] > 0.5f;
          GLES20.glUniform1f(ul(progCam, "sbOn"), bo ? 1f : 0f);
          GLES20.glUniform4f(ul(progCam, "sb"), bo ? sk[7] : 0f, bo ? sk[8] : 0f, bo ? sk[9] : 1f, bo ? sk[10] : 1f);
          GLES20.glUniform4f(ul(progCam, "sm"), ok ? sk[0] : 0f, ok ? sk[1] : 0f, ok ? sk[2] : 1f, ok ? sk[3] : 1f); }
        GLES20.glUniform1f(ul(progCam, "amt"), sharpen);
        GLES20.glUniform1f(ul(progCam, "lift"), lift);
        drawQuad(progCam);
        if (thru) { GLES20.glDisable(GLES20.GL_BLEND); GLES20.glActiveTexture(GLES20.GL_TEXTURE0); }
    }

    private void draw3D() {
        NvGameWorld wd = world3; Win ww = world3Win;
        if (wd == null || ww == null || !shown(ww) || cinema) return;
        try {
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glClear(GLES20.GL_DEPTH_BUFFER_BIT);
            if (wd.envActive()) {                                          // the room is swapped for the night scene
                float[] m = rotView;
                rm3[0] = m[0]; rm3[1] = m[1]; rm3[2] = m[2]; rm3[3] = m[4]; rm3[4] = m[5]; rm3[5] = m[6]; rm3[6] = m[8]; rm3[7] = m[9]; rm3[8] = m[10];
                GLES20.glUseProgram(progEnv);
                GLES20.glUniform2f(ul(progEnv, "tn"), tanH, tanV);
                GLES20.glUniformMatrix3fv(ul(progEnv, "rm"), 1, false, rm3, 0);
                GLES20.glUniform3f(ul(progEnv, "eo"), sux, suy, 1.15f);
                drawQuad(progEnv);
            }
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glDepthFunc(GLES20.GL_LEQUAL);
            wd.drawWorld(mP, rotView, sux, suy, suz);
        } catch (Throwable ignored) { }
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
    }


    // ---- the title bar that floats under every window: back, name, more, bigger, smaller, close ----
    private static final int BAR_W = 900, BAR_H = 100, NBTN = 6;
    private static final float[] BAR_X = {56f, 770f, 640f, 570f, 842f, 500f};     // centres of the round buttons: 0 back, 1 more, 2 bigger (+), 3 smaller (-), 4 close, 5 keyboard
    public volatile java.util.function.Consumer<Win> onKeysBtn;                                            // the keyboard button of the bar (set by the activity)
    private Win barHovWin = null; private int barHovIdx = -1;
    private final float[] bg = new float[3], barMv = new float[16], barMvp = new float[16];

    private static final long BAR_IDLE_MS = 5000;
    // 标题栏闲下来就收起来：空间里只剩那块屏幕。手靠回它下面、或者点它一下，它再亮。
    private boolean barOn(Win w) {
        if (!(shown(w) && w != menuWin && !w.noBar && !w.ghost && w.animA > 0.9f && !cinemaHidesBar(w))) return false;
        if (w.actT == 0) w.actT = System.currentTimeMillis();
        return System.currentTimeMillis() - w.actT < BAR_IDLE_MS;
    }
    private boolean cinemaHidesBar(Win w) { return w.c instanceof NvVideo; }

    /** width, height and how far down (metres, in the window's own plane) the bar is */
    private void barGeom(Win w, android.graphics.Bitmap bm) {
        float pw = w.widthM * w.scale * winZoom, ph = pw * bm.getHeight() / bm.getWidth();
        float dk = Math.max(1f, Math.min(5f, Math.max(0.3f, w.dist) / Math.max(0.25f, panelD())));                       // a window far away (or very big) gets a bar of the same size to the eye
        float bw = Math.max(0.62f * dk, Math.min(pw * 0.75f, 3.2f * dk)), bh = bw * BAR_H / BAR_W;     // grows with the window when it is made bigger           // always a big, easy bar, whatever the window's size
        bg[0] = bw; bg[1] = bh; bg[2] = -(ph / 2f + bh / 2f + 0.012f);                                  // stuck right under the window: one piece with it
    }

    private String barTitle(Win w) { try { return w.titleFn != null ? w.titleFn.get() : w.title; } catch (Throwable t) { return w.title; } }

    private void paintBar(Win w) {
        if (w.bbmp == null) w.bbmp = android.graphics.Bitmap.createBitmap(BAR_W, BAR_H, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas cv = new android.graphics.Canvas(w.bbmp);
        cv.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        android.graphics.RectF pill = new android.graphics.RectF(2, 2, BAR_W - 2, BAR_H - 2);
        int ga = Math.min(255, NvUi.glass + 6);
        NvGlass.fill(cv, p, pill, (ga << 24) | 0x0F1628, pill.height() / 2f);
        NvGlass.ring(cv, p, pill, 0x33FFFFFF, 1.8f, pill.height() / 2f);
        float cy = BAR_H / 2f;
        for (int i = 0; i < NBTN; i++) {
            float cx = BAR_X[i], rr = 34f;
            boolean hot = w.barHov == i, dim = i == 0 && w.onBack == null;
            if (hot) NvGlass.fill(cv, p, new android.graphics.RectF(cx - rr, cy - rr, cx + rr, cy + rr), i == 4 ? 0xFFE5484D : 0x55FFFFFF, rr);
            cv.save(); cv.translate(cx, cy); cv.scale(1.35f, 1.35f); cv.translate(-cx, -cy);
            p.setShader(null); p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(3.2f); p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            p.setColor(dim ? 0x55FFFFFF : 0xFFFFFFFF);
            switch (i) {
                case 0: cv.drawLine(cx + 4, cy - 10, cx - 6, cy, p); cv.drawLine(cx - 6, cy, cx + 4, cy + 10, p); break;
                case 1: p.setStyle(android.graphics.Paint.Style.FILL); for (int k = -1; k <= 1; k++) cv.drawCircle(cx + k * 9, cy, 2.8f, p); break;
                case 2: cv.drawLine(cx - 9, cy, cx + 9, cy, p); cv.drawLine(cx, cy - 9, cx, cy + 9, p); break;
                case 20: cv.drawLine(cx - 9, cy - 3, cx - 9, cy - 9, p); cv.drawLine(cx - 9, cy - 9, cx - 3, cy - 9, p); cv.drawLine(cx + 9, cy + 3, cx + 9, cy + 9, p); cv.drawLine(cx + 9, cy + 9, cx + 3, cy + 9, p); cv.drawLine(cx + 9, cy - 3, cx + 9, cy - 9, p); cv.drawLine(cx + 9, cy - 9, cx + 3, cy - 9, p); cv.drawLine(cx - 9, cy + 3, cx - 9, cy + 9, p); cv.drawLine(cx - 9, cy + 9, cx - 3, cy + 9, p); break;
                case 3: cv.drawLine(cx - 9, cy, cx + 9, cy, p); break;
                case 5: { android.graphics.RectF kr = new android.graphics.RectF(cx - 11, cy - 7, cx + 11, cy + 7); cv.drawRoundRect(kr, 3, 3, p); p.setStyle(android.graphics.Paint.Style.FILL); for (int a = -1; a <= 1; a++) { cv.drawCircle(cx + a * 6, cy - 2.5f, 1.3f, p); cv.drawCircle(cx + a * 6, cy + 2f, 1.3f, p); } break; }
                default: cv.drawLine(cx - 8, cy - 8, cx + 8, cy + 8, p); cv.drawLine(cx + 8, cy - 8, cx - 8, cy + 8, p); break;
            }
            cv.restore();
            p.setStyle(android.graphics.Paint.Style.FILL);
        }
        String t = Tr.t(barTitle(w));
        NvGlass.font(p, true);
        p.setColor(0xFFFFFFFF); p.setTextAlign(android.graphics.Paint.Align.LEFT);
        float size = 36f, maxW = 340f;
        p.setTextSize(size);
        while (p.measureText(t) > maxW && size > 12) { size -= 1; p.setTextSize(size); }
        cv.drawText(t, 112f, cy + size * 0.35f, p);
        w.barDrawnHov = w.barHov; w.barDrawnTitle = barTitle(w);
    }

    private void drawBars() {
        for (Win w : wins) {
            if (!barOn(w)) continue;
            android.graphics.Bitmap bm = w.c.bitmap();
            if (bm == null) continue;
            w.barHov = (barHovWin == w) ? barHovIdx : -1;
            boolean fresh = w.btex == 0;
            if (fresh) {
                int[] t = new int[1];
                GLES20.glGenTextures(1, t, 0);
                w.btex = t[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.btex);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            }
            String tt = barTitle(w);
            if (fresh || w.barHov != w.barDrawnHov || !tt.equals(w.barDrawnTitle)) {
                paintBar(w);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.btex);
                if (fresh) android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, w.bbmp, 0); else android.opengl.GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, w.bbmp);
            }
            barGeom(w, bm);
            android.opengl.Matrix.translateM(barMv, 0, w.mv, 0, 0f, bg[2], 0f);
            android.opengl.Matrix.multiplyMM(barMvp, 0, mP, 0, barMv, 0);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glUseProgram(progPanel);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.btex);
            GLES20.glUniform1i(ul(progPanel, "tex"), 0);
            GLES20.glUniform1f(ul(progPanel, "al"), w.animA);
            GLES20.glUniformMatrix4fv(ul(progPanel, "mvp"), 1, false, barMvp, 0);
            GLES20.glUniform2f(ul(progPanel, "hs"), bg[0] / 2f, bg[1] / 2f);
            drawQuad(progPanel);
            GLES20.glDisable(GLES20.GL_BLEND);
        }
    }

    /** where the pointer is on the bar of this window: out = picture pixels of the bar; false = not on the bar */
    private boolean hitBar(Win w, float nx, float ny, float[] out) { return barOn(w) && hitBarGeo(w, nx, ny, out); }

    /** the same geometry without asking whether the bar is showing: a bar that has faded still has to catch the hand coming back */
    private boolean hitBarGeo(Win w, float nx, float ny, float[] out) {
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null) return false;
        float dx = nx * tanHc, dy = ny * tanVc, dz = -1f;
        float[] mInv = w.inv;
        float ox = mInv[12], oy = mInv[13], oz = mInv[14];
        float Dz = mInv[2] * dx + mInv[6] * dy + mInv[10] * dz;
        float Dx = mInv[0] * dx + mInv[4] * dy + mInv[8] * dz;
        float Dy = mInv[1] * dx + mInv[5] * dy + mInv[9] * dz;
        if (Math.abs(Dz) < 1e-5f) return false;
        float t = -oz / Dz;
        if (t <= 0) return false;
        float lx = ox + t * Dx, ly = oy + t * Dy;
        barGeom(w, bm);
        float u = lx / bg[0] + 0.5f, v = 0.5f - (ly - bg[2]) / bg[1];
        if (u < -0.03f || u > 1.03f || v < -0.35f || v > 1.35f) return false;
        out[0] = u * BAR_W; out[1] = v * BAR_H;
        return true;
    }

    /** v3.236: 1 left, 2 right, 3 top, 4 bottom side, 5 top-left, 6 top-right, 7 bottom-left, 8 bottom-right corner, 0 = the pointer is not on the outside rim of this window */
    private int edgeHit(Win w, float nx, float ny) {
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null || bm.getWidth() <= 0) return 0;
        float dx = nx * tanHc, dy = ny * tanVc, dz = -1f;
        float[] mInv = w.inv;
        float Dz = mInv[2] * dx + mInv[6] * dy + mInv[10] * dz;
        if (Math.abs(Dz) < 1e-5f) return 0;
        float t = -mInv[14] / Dz;
        if (t <= 0) return 0;
        float lx = mInv[12] + t * (mInv[0] * dx + mInv[4] * dy + mInv[8] * dz), ly = mInv[13] + t * (mInv[1] * dx + mInv[5] * dy + mInv[9] * dz);
        float pw = w.widthM * w.scale * winZoom, ph = pw * bm.getHeight() / bm.getWidth();
        float hw = pw / 2f, hh = ph / 2f, band = 0.18f * pw, bandS = 0.50f * pw, ovh = 0.22f * pw, rc = 0.11f * Math.min(pw, ph);   // v3.251: the left and right rims: a hit band almost 4 times wider than the top and bottom ones, and it runs on past the corners (the lit line does too)
        float ax = Math.abs(lx), ay = Math.abs(ly);
        if (ax > hw + bandS || ay > hh + ovh) return 0;
        if (ax <= hw && ay <= hh) return 0;                      // inside the picture: that is for what the window shows
        if (ax > hw + 0.05f * pw) return lx < 0f ? 1 : 2;        // clearly beside the window (even level with or above a corner): a side
        if (ay > hh + band) return 0;
        if (ax > hw - rc && ay > hh - rc) return ly > 0f ? (lx < 0f ? 5 : 6) : (lx < 0f ? 7 : 8);
        if (ax > hw) return lx < 0f ? 1 : 2;
        return ly > 0f ? 3 : 4;
    }

    // a point on a window (metres from its centre, x right, y up) -> the picture's pixels (centre = 0,0)
    private boolean edgePt(Win w, float lx, float ly, float[] out) {
        float[] in = {lx, ly, 0f, 1f}, v = new float[4];
        android.opengl.Matrix.multiplyMV(v, 0, w.mv, 0, in, 0);
        if (v[2] > -0.05f) return false;
        out[0] = v[0] / (-v[2]) / tanHc * sceneW / 2f * camScale;
        out[1] = v[1] / (-v[2]) / tanVc * sceneH / 2f * camScale;
        return true;
    }

    /** v3.236: the lit line along the rim the pointer is near: straight along a side, curved round a corner */
    private void drawEdgeGlow() {
        edgeAmt += (edgeTgt - edgeAmt) * 0.35f;
        final Win w = edgeShow;
        if (w == null) return;
        if (edgeAmt < 0.03f) { if (edgeTgt == 0f) edgeShow = null; return; }
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null || bm.getWidth() <= 0 || !shown(w)) return;
        final float pw = w.widthM * w.scale * winZoom, ph = pw * bm.getHeight() / bm.getWidth();
        final float hw = pw / 2f, hh = ph / 2f, g = 0.02f * pw, gS = 0.035f * pw, ins = 0.05f * pw, insS = -0.14f * pw, ra = 0.05f * pw;
        final java.util.ArrayList<float[]> pts = new java.util.ArrayList<>();
        final int k = edgeShowKind;
        if (k == 1 || k == 2) { float x = (k == 1 ? -1f : 1f) * (hw + gS); pts.add(new float[]{x, -hh + insS}); pts.add(new float[]{x, hh - insS}); }
        else if (k == 3 || k == 4) { float y = (k == 3 ? 1f : -1f) * (hh + g); pts.add(new float[]{-hw + ins, y}); pts.add(new float[]{hw - ins, y}); }
        else if (k >= 5) {
            final float sx = (k == 5 || k == 7) ? -1f : 1f, sy = (k == 5 || k == 6) ? 1f : -1f;
            final float R = g + ra;
            for (int i = 0; i <= 10; i++) {
                double a = Math.PI / 2.0 * i / 10.0;                                    // a quarter of a circle round the corner, centred on the corner itself
                pts.add(new float[]{sx * (hw + (float) Math.cos(a) * R), sy * (hh + (float) Math.sin(a) * R)});
            }
        }
        if (pts.size() < 2) return;
        final float[] a0 = new float[2], a1 = new float[2];
        final float u = sceneH / 540f, bright = dragEdgeKind > 0 && dragWin == w ? 1f : 0.85f;
        for (int pass = 0; pass < 2; pass++) {
            aaFade = (pass == 0 ? 0.25f : 0.95f * bright) * edgeAmt;
            aaBegin();
            for (int i = 0; i + 1 < pts.size(); i++) {
                if (!edgePt(w, pts.get(i)[0], pts.get(i)[1], a0) || !edgePt(w, pts.get(i + 1)[0], pts.get(i + 1)[1], a1)) continue;
                aaSeg(a0[0], a0[1], a1[0], a1[1], (pass == 0 ? (k == 1 || k == 2 ? 9f : 7f) : (k == 1 || k == 2 ? 2.8f : 2.2f)) * u);
            }
            if (pass == 0) aaFlush(0.75f, 0.9f, 1f); else aaFlush(1f, 1f, 1f);
        }
        aaFade = 1f;
    }

    /** v3.235: the pointer has gone off the window (a few pixels of room are allowed) */
    private boolean scrollOut(Win w) {
        android.graphics.Bitmap bm = w.c.bitmap();
        if (bm == null) return true;
        if (!hitWinUV(w, cnx, cny, hitUV)) return true;
        // A little room past the rim keeps a slide alive while the hand finishes its travel, but the leash has to be
        // short: with a wide one the page stuck to the hand and could not be shaken off.
        return hitUV[0] < -0.25f || hitUV[0] > 1.25f || hitUV[1] < -0.25f || hitUV[1] > 1.25f;
    }

    /** v3.235: an open hand, four fingers stretched, the thumb tucked across the palm (tip close to the roots of the middle / ring finger) */
    private boolean palmThumbIn(float[] r, float ar, float psize, boolean on) {
        if (psize < 1e-4f) return false;
        final float lim = on ? 1.25f : 1.45f;
        final float f8 = NvPoint.fold(r, 8, 5, ar), f12 = NvPoint.fold(r, 12, 9, ar), f16 = NvPoint.fold(r, 16, 13, ar), f20 = NvPoint.fold(r, 20, 17, ar);
        final float d9 = (float) Math.hypot((r[1 + 4 * 3] - r[1 + 9 * 3]) * ar, r[1 + 4 * 3 + 1] - r[1 + 9 * 3 + 1]) / psize;
        final float d13 = (float) Math.hypot((r[1 + 4 * 3] - r[1 + 13 * 3]) * ar, r[1 + 4 * 3 + 1] - r[1 + 13 * 3 + 1]) / psize;
        final float dm = Math.min(d9, d13);
        mnDbg = menuGest == 2 ? String.format(java.util.Locale.US, "开掌菜单：食指 %.2f 中指 %.2f 无名 %.2f 小指 %.2f (需>%.2f) | 拇指距掌根 %.2f (需<%.2f)", f8, f12, f16, f20, lim, dm, on ? 0.70f : 0.55f) : "";
        return f8 > lim && f12 > lim && f16 > lim && f20 > lim && dm < (on ? 0.70f : 0.55f);
    }

    /** v3.234: is the pointer near the bar under some window (a wider area than the bar itself; wider still once it is already near, so it does not flicker at the edge) */
    private boolean nearBarAt(float nx, float ny, boolean already) {
        final float um = already ? 0.35f : 0.12f, vTop = already ? -2.4f : -1.6f, vBot = already ? 2.8f : 2.0f;
        for (Win w : wins) {
            if (!barOn(w)) continue;
            android.graphics.Bitmap bm = w.c.bitmap();
            if (bm == null) continue;
            float dx = nx * tanHc, dy = ny * tanVc, dz = -1f;
            float[] mInv = w.inv;
            float ox = mInv[12], oy = mInv[13], oz = mInv[14];
            float Dz = mInv[2] * dx + mInv[6] * dy + mInv[10] * dz;
            float Dx = mInv[0] * dx + mInv[4] * dy + mInv[8] * dz;
            float Dy = mInv[1] * dx + mInv[5] * dy + mInv[9] * dz;
            if (Math.abs(Dz) < 1e-5f) continue;
            float t = -oz / Dz;
            if (t <= 0) continue;
            float lx = ox + t * Dx, ly = oy + t * Dy;
            barGeom(w, bm);
            float u = lx / bg[0] + 0.5f, v = 0.5f - (ly - bg[2]) / bg[1];
            if (u >= -um && u <= 1f + um && v >= vTop && v <= vBot) return true;
        }
        return false;
    }

    /** 0..5 = a round button, 6 = the empty part (grab to move the window), -1 = outside the pill */
    private int barRegion(float x, float y) {
        float cy = BAR_H / 2f;
        for (int i = 0; i < NBTN; i++) if (Math.hypot(x - BAR_X[i], y - cy) < 40f) return i;
        return (x >= 0 && x <= BAR_W && y >= -6 && y <= BAR_H + 6) ? 6 : -1;
    }

    private void barAct(Win w, int idx) {
        switch (idx) {
            case 0: if (w.onBack != null) try { w.onBack.run(); } catch (Throwable ignored) { } break;
            case 1: w.placeReq = true; w.newOpen = false; break;                                           // "more": bring it back in front of you
            case 2: w.scale = Math.min(SCALE_MAX, w.scale * 1.18f); w.wantScale = w.scale; w.svScale = w.scale; w.userPlaced = true; break;               // bigger (+)
            case 3: w.scale = Math.max(0.35f, w.scale / 1.18f); w.wantScale = w.scale; w.svScale = w.scale; w.userPlaced = true; break;              // smaller (-)
            case 5: { java.util.function.Consumer<Win> k = onKeysBtn; if (k != null) try { k.accept(w); } catch (Throwable ignored) { } break; }
            case 4: if (w.onClose != null) try { w.onClose.run(); } catch (Throwable ignored) { } else setVisible(w, false, 0f, 0f); break;
            default: break;
        }
    }

    /** 命中判定的顺序必须和画出来的顺序一模一样：最后画的那块在最上面。菜单永远压在别的窗口上面，所以它最先吃点击。 */
    private final java.util.ArrayList<Win> zBuf = new java.util.ArrayList<>();
    private java.util.List<Win> zOrder() {
        zBuf.clear();
        for (Win w : wins) if (w != menuWin && w != dragWin) zBuf.add(w);
        if (menuWin != null) zBuf.add(menuWin);
        if (dragWin != null && dragWin != menuWin) zBuf.add(dragWin);
        return zBuf;
    }

    /** 点过的窗口挪到列表末尾：画在最上面，也最先吃到点击（菜单和正被拖的那块不参与轮换） */
    private void toFront(Win w) {
        if (w == null || w == menuWin || w == dragWin) return;
        if (wins.size() < 2 || wins.get(wins.size() - 1) == w) return;
        if (wins.remove(w)) wins.add(w);
    }

    private void drawWins() {
        for (Win w : wins) if (shown(w) && w != menuWin && w != dragWin) drawWin(w);
        // 主菜单（和正被拖着的那块）最后画：它永远压在别的窗口上面，不会跟它们挤成一团看不清
        if (menuWin != null && shown(menuWin)) drawWin(menuWin);
        if (dragWin != null && dragWin != menuWin && shown(dragWin)) drawWin(dragWin);
    }

    private void drawWin(Win w) {
        {
            android.graphics.Bitmap bm = w.c.bitmap();
            if (bm == null) return;
            boolean d = w.c.takeDirty();
            if (w.tex == 0) {
                int[] t = new int[1];
                GLES20.glGenTextures(1, t, 0);
                w.tex = t[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.tex);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                w.c.markDirty();
                w.c.takeDirty();
                d = true;
            }
            if (d) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.tex);
                if (w.texW == bm.getWidth() && w.texH == bm.getHeight())
                    android.opengl.GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bm);   // same size: no new memory each time (smoother)
                else {
                    android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bm, 0);
                    w.texW = bm.getWidth(); w.texH = bm.getHeight();
                }
            }
            if (w.c instanceof NvVideo) drawVideo(w, (NvVideo) w.c, bm);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glUseProgram(progPanel);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.tex);
            GLES20.glUniform1i(ul(progPanel, "tex"), 0);
            GLES20.glUniform1f(ul(progPanel, "al"), w.c instanceof NvVideo ? 1f : w.animA);
            GLES20.glUniformMatrix4fv(ul(progPanel, "mvp"), 1, false, w.mvp, 0);
            float pw = w.widthM * w.scale * winZoom * w.animS;
            GLES20.glUniform2f(ul(progPanel, "hs"), pw / 2f, pw * bm.getHeight() / bm.getWidth() / 2f);
            drawQuad(progPanel);
            GLES20.glDisable(GLES20.GL_BLEND);
        }
    }

    // finger pointer: index fingertip; pinch = thumb tip close to index tip (relative to hand size)
    private boolean pinching = false;
    // 一次捏合 = 一次确认。按住这段时间里，双手判定、滚动姿势、手型来回翻都会让某一帧被判成“松了”，
    // 下一帧又成了“新捏合”：点击和它的触感反馈就跟着连成一串。所以这一捏确认过之后要真正张开才复位。
    private boolean pinchFired = false, pinchHold = false, pinchBlocked = false;
    private long pinchOpenT = 0;
    private float pinchAmt = 0f, rippleX = 0f, rippleY = 0f;
    private float ratioF = 0f; private long ratioT = 0, onSince = 0, offSince = 0;     // the finger gap, eased; when a change of the pinch state started
    /** 同一道捏合的二维读数（只穿图像平面，不含深度）和它的平滑值。模型的深度是整条链路里噪声最大的量：
     *  手一动不动它也能自己漂出十分之几个掌长。手正对镜头捏合时二维读数几乎不抖，3D 通道留给手侧
     *  对镜头、接触发生在深度方向的姿势。 */
    private float ratio2F = 0f; private long ratio2T = 0;
    private float gzY0 = 0.5f, gzPrevKyn = 0.5f, gzAcc = 0f, gzBase = 0f; private long gzRelT = 0; private boolean gzWasPinch = false, gzScrolling = false; private Win gzWin0 = null; private float scOutY = 0f, scVel = 0f; private boolean scOutOn = false; private long scOutT = 0, gzT0 = 0;  // v4.0 gazing: where the hand was when the pinch landed, how far it has travelled since, and whether that is far enough to mean scrolling
    // v3.233 relative pinch (like YorkMR): with the pointer on something that can be clicked, the pinch also counts when the finger gap has CLOSED a little
    // (relShrink = the fraction it must close from where it was when the pointer arrived; 0 = off, only the fixed limits above). The fixed limits stay as they were.
    public volatile float relShrink = 0.22f;
    /** v3.31x: a window that is opened sits right in front of the eyes on top of whatever is up (like a dialog on a desktop),
     *  instead of being pushed aside or stacked below the others. */
    public volatile boolean stackNew = true;
    private long hovT = 0, relHold = 0, relUpT = 0, relLastT = 0; private float relBase = 0f, relMin = 0f, relBase0 = 0f; private boolean relOn = false;
    public volatile String relDbg = "";
    // v3.234: two fingers up together (index + middle, the other two folded) = scroll; and near the bar under a window the pointer sits between thumb and index
    public volatile boolean scrollPose = true, barAnchor = true;
    public volatile Runnable onTap;               // a click landed on something that can be clicked: the host buzzes (the only feedback that is felt, not seen)
    public volatile String scDbg = "", mnDbg = "";
    // v3.236: the rim of every window (like Quest 3): near it a line lights up; a straight edge = grab and move, a curved corner = pull to resize. Grab with a pinch or a fist.
    // v3.239: while the fingers close on a pinch the pointer stays where it was a moment before (and only follows the hand moving, measured at the point between thumb and index), so it does not sway off the target
    public volatile boolean pinchLatch = true;
    private boolean latchOn = false; private float latchCx = 0f, latchCy = 0f, latchMx = 0f, latchMy = 0f, cLagX = 0f, cLagY = 0f, lastRF = 1f; private long latchOpenT = 0;
    public volatile int edgeGrab = 1;                       // 0 off, 1 fist only (default: a pinch never grabs the rim — that was the stray drag), 2 pinch or fist
    public volatile float winSize = 1.2f;                    // how big a window opens (1 = the old size; v3.238: 1.4 was a little too big)
    private Win edgeWin = null, edgeShow = null; private int edgeKind = 0, edgeShowKind = 0, dragEdgeKind = 0; private float edgeAmt = 0f, edgeTgt = 0f;
    private long edgeHovT = 0, fistSeenT = 0, fistHoldT = 0, fistOutT = 0; private boolean fistGrabOn = false, dragMoveOnly = false, fistNowG = false;
    // v3.28x: 搬窗口只认"抓住"这个手势——四指蜷起 + 拇指收拢，还要稳住 90ms。捏合只当点击，绝不拖走窗口。
    public volatile boolean fistDrag = true;
    private boolean prevFistGrab = false;
    private boolean scPoseRecent = false;       // v3.252: the two-finger pose was seen a moment ago (also after the scroll was lost by leaving the window): no new click or grab may start from it
    private boolean scrollOn = false, scRaw = false, scLost = false, barNear = false; private long scSince = 0, scRawT = 0; private Win scrollWin = null;
    // v3.30x: one gesture owns the hand at a time. The pinch and the two-finger scroll look alike (a scroll lays the thumb
    // right beside the index finger, which is exactly a pinch), so whichever one settles first keeps the hand for a moment
    // and the other may not start in that time. Without this the two shadow each other and the hand feels like a guess.
    private int gLock = 0;                 // 0 free / 1 pinch / 2 scroll
    private long gLockT = 0;
    private long popT = 0; private float popX = 0f, popY = 0f; private boolean popOk = false;
    private void holdPop(float nx, float ny, boolean ok) { popT = System.currentTimeMillis(); popX = nx; popY = ny; popOk = ok; }
    /** a click really landed on something: tell the host (a short buzz, so the hand knows without looking) */
    private void tap() { Runnable c = onTap; if (c != null) { try { c.run(); } catch (Throwable ignored) { } } }
    private long rippleT = 0;
    private long lastPinchT = 0, lostT = 0, mpSince = 0;
    private float sizeEma = 0, dnx = 0, dny = 0;
    // where the hand pointed in the last moments of a drag: when the fingers open to let go, the hand moves a little with them, and that used to drag the window along
    // (it slid on a little after it was put down). On let-go the window now goes to where the hand pointed just BEFORE the fingers started to open and stays there.
    private static final int DG_N = 32;
    private static final long DG_BACK_MS = 160L;
    private final float[] dgX = new float[DG_N], dgY = new float[DG_N];
    private final long[] dgT = new long[DG_N];
    private int dgI = 0, dgN = 0;
    private boolean dgFrozen = false;
    private float dgFx = 0f, dgFy = 0f;
    private boolean resizing = false, gripHot = false;
    private float rsD0 = 1f;
    private long dragT0 = 0;
    private float dgYaw0 = 0f, dgPitch0 = 0f;      // the aim at the moment of the grab: a hand that only twitches in place must not carry the window
    private boolean mpOn = false, mpLatched = false;
    private long mpT0 = 0, mpTapT = 0;
    private float mpProg = 0, mpNx = 0, mpNy = 0;

    // v3.27x: the hands do what hands do on a phone. Two hands with both index fingers out: pulling the fingertips apart / together grows / shrinks the window
    // under the pointer (and nothing is clicked while that happens). Two hands in view also means the click is meant: resting on a thing needs a quarter of the wait.
    public volatile boolean twoHandZoom = true;
    public volatile boolean twoHandDrag = false;                              // 两只手一起扒拉 = 搬窗口（双手平移太容易误触，默认关；两只手只管缩放）
    private boolean zOn = false; private float zD0 = 0f, zS0 = 1f; private Win zWin = null;
    private float zDs = 0f, zPrevD = 0f; private long zArm = 0, zRel = 0, zLastT = 0;     // smoothed gap (and the one a frame ago), when the pose was first seen / first let go
    private boolean zMove = false;                                           // 这一轮双手姿势是在搬窗口，不是在缩放
    // 两只手各自有没有捏着。捏合是二值信号（拇指尖贴食指尖），比"食指伸得多直"这种连续量稳一个数量级——
    // 后者追踪器抖一下就翻脸，于是同一个动作今天认、明天不认，缩放忽开忽关。
    private boolean zq0 = false, zq1 = false;
    public volatile boolean zBothPrev = false;                               // 上一帧两只手都捏着（双眼判定算在下面，单手捏合得靠它让路）
    private boolean twoDrag = false;                                          // dragWin 是两只手一起搬的
    private float zM0x = 0f, zM0y = 0f, zRay0 = 0f, zPitch0 = 0f, zGapPx = 0.06f;   // 两手中点、指针角度、手间距：抓取那一刻的基线
    private long zLock = 0;                                                   // 缩放刚结束：一小会儿不许再起（手一抖就把基线重新采样，窗口会自己跳）
    public volatile String zDbg = "";
    public volatile String resDbg = "";       // one frame of the hand chain: what the model gave, what the drawing got
    public volatile String gDbg = "";
    public volatile String gestShort = "";      // one line for the readout strip: how many hands, what it thinks you are doing
    /** Palm length of one hand in the picture (wrist 0 -> middle knuckle 9). Every distance a hand is judged by gets divided by it, so the same
     *  gesture reads the same whether the hand is near the camera or far from it. */
    private static float palmAt(float[] d, int base, float ar) {
        return (float) Math.hypot((d[base + 9 * 3] - d[base]) * ar, d[base + 9 * 3 + 1] - d[base + 1]);
    }

    /** How straight one index finger is: its tip (8) away from its own knuckle (5), in palm lengths. Straight is about 0.8, folded about 0.3,
     *  and turning the hand away from the camera barely moves it (both ends of the measurement are on the same finger). */
    private static float extAt(float[] d, int base, float ar) {
        final float palm = palmAt(d, base, ar);
        if (palm < 1e-4f) return 0f;
        final float kx = (d[base + 5 * 3] - d[base]) * ar, ky = d[base + 5 * 3 + 1] - d[base + 1];
        if ((float) Math.hypot(kx, ky) < 1e-4f) return 0f;
        return (float) Math.hypot((d[base + 8 * 3] - d[base + 5 * 3]) * ar, d[base + 8 * 3 + 1] - d[base + 5 * 3 + 1]) / palm;
    }

    /** How closed one hand's pinch is: thumb tip (4) to index tip (8), in three dimensions, over the same hand size the pointer uses.
     *  The picture alone is not enough: with the hand turned side-on the two touching fingertips still read most of a centimetre apart on
     *  the screen because the contact happens along the depth. Below ~0.40 the fingers are touching, above ~0.55 they are apart. */
    private static float pinchAt(float[] d, int base, float ar) {
        final float palm = palmAt(d, base, ar);
        final float palmW = (float) Math.hypot((d[base + 5 * 3] - d[base + 17 * 3]) * ar, d[base + 5 * 3 + 1] - d[base + 17 * 3 + 1]);
        final float ps = Math.max(palm, 1.15f * palmW);
        if (ps < 1e-4f) return 9f;
        final float dx = (d[base + 8 * 3] - d[base + 4 * 3]) * ar;
        final float dy = d[base + 8 * 3 + 1] - d[base + 4 * 3 + 1];
        final float dz = (d[base + 8 * 3 + 2] - d[base + 4 * 3 + 2]) * 0.8f;      // (the model's depth is noisier than its picture)
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz) / ps;
    }

    /** fold ratio of one hand inside a two-hand array (base = 1 + hand * 63, the same layout NvPoint.fold reads) */
    private static float foldAt(float[] d, int base, int tip, int mcp, float ar) {
        final float ox = d[base], oy = d[base + 1];
        final float b = (float) Math.hypot((d[base + mcp * 3] - ox) * ar, d[base + mcp * 3 + 1] - oy);
        return b < 1e-5f ? 0f : (float) Math.hypot((d[base + tip * 3] - ox) * ar, d[base + tip * 3 + 1] - oy) / b;
    }

    // with two hands in view, one of them drives the pointer: the one that is pinching / poking, otherwise the one nearest to where the pointer was
    public volatile int mainHand = 0;                     // with two hands in view: 0 = the left hand drives the pointer, 1 = the right hand
    private volatile boolean resetLayoutReq = false;
    private long okT0 = 0; private float okProg = 0; private boolean okDone = false;
    private int selHand = 0, handBase = 0;
    private long selSwitchT = 0;              // when the pointer last changed hands: right after that it stays put, so the pointer does not flicker between two hands
    private float selTx = 0, selTy = 0;
    private final float[] oneHand = new float[64];
    private float[] pickHand(float[] d) {
        int n = d.length > 0 ? (int) d[0] : 0;
        handBase = 0;
        if (n <= 1 || d.length < 1 + n * 63) { selHand = 0; return d; }
        float ar = (float) Math.max(1, imgW) / Math.max(1, imgH);
        float loyal = (System.currentTimeMillis() - selSwitchT < 600) ? 1.2f : 0.30f;   // the hand in use keeps the pointer unless the other one is clearly closer
        int best = 0; float bestScore = 1e9f;
        if (palmMenu && n == 2) {                                      // the left hand carries the palm menu, so with two hands the right hand is always the pointer
            best = rot180 ? 0 : 1;                                    // (otherwise an open left palm would also be read as pinches / pokes of the pointer)
            selHand = best; handBase = best * 63;
            oneHand[0] = 1f;
            System.arraycopy(d, 1 + best * 63, oneHand, 1, 63);
            selTx = oneHand[25]; selTy = oneHand[26];
            return oneHand;
        }
        for (int i = 0; i < n; i++) {
            int b = 1 + i * 63;
            float tx = d[b + 24], ty = d[b + 25], ax = d[b + 12], ay = d[b + 13], kx = d[b + 36], ky = d[b + 37];
            float size = Math.max(1e-3f, (float) Math.hypot((d[b + 27] - d[b]) * ar, d[b + 28] - d[b + 1]));
            float rp = (float) Math.hypot((tx - ax) * ar, ty - ay) / size, rm = (float) Math.hypot((kx - ax) * ar, ky - ay) / size;
            boolean active = rp < 0.25f || rm < 0.25f;
            float score = (float) Math.hypot((tx - selTx) * ar, ty - selTy);
            if (active) score -= 10f;
            if (i == (n == 2 ? ((mainHand == 0) != rot180 ? 0 : 1) : i)) score -= 0.5f;     // the chosen main hand (hands are sorted left to right in the picture)
            if (i == selHand) score -= loyal;                          // the hand already in use keeps the pointer: two hands in view must not pass it back and forth
            if (i == selHand && active) score -= 10f;                  // keep the hand that is in the middle of a gesture
            if (score < bestScore) { bestScore = score; best = i; }
        }
        if (best != selHand) { selHand = best; selSwitchT = System.currentTimeMillis(); }
        handBase = best * 63;
        oneHand[0] = 1f;
        System.arraycopy(d, 1 + best * 63, oneHand, 1, 63);
        selTx = oneHand[25]; selTy = oneHand[26];
        return oneHand;
    }

    /** the gesture model's own word for the hand that drives the pointer: it names the whole pose, which no single ratio threshold can do */
    private boolean gestIs(String name, float min) {
        if (cam == null) return false;
        return name.equalsIgnoreCase(cam.gestureName(selHand)) && cam.gestureScore(selHand) >= min;
    }

    /**
     * 菜单和「把窗口收回来」那个手势只归左手。右手碰巧做出同一个形状（张开的手握住拇指、或者捏着的同时其余三指伸开）时，
     * 以前照样能开菜单、照样触发回中——拖拽时手指本来就是半开的，这就是误触的来源。
     * 这里是保守闸门：只有模型明确判定这是右手时才挡住，猜不准的时候不挡——不能因为猜不准就把菜单从左手上拿走。
     */
    private boolean notTheLeftOne() {
        if (cam == null) return false;
        float lf = cam.leftness(selHand);
        if (lf < 0f) return false;                                 // the model has no opinion: do not take the menu away from the user
        return lf <= 0.30f;
    }

    // ----- menu on the left palm (two hands): open the left hand with the palm to the camera and two round icons appear on it.
    // Poke one with the index finger of the other hand and hold it there for a moment: left icon = open / close the menu, right icon = put the screens back in front of you.
    public volatile boolean palmMenu = true;
    public volatile Runnable onPalmSettings;                  // the right icon: open / close the settings window (set by the activity)
    private long pmOpenT = 0, pmLostT = 0, pmHotT = 0;
    private float pmFade = 0f, pmDwell = 0f, pmAx = 0f, pmAy = 0f, pmBx = 0f, pmBy = 0f, pmR = 0f;
    private int pmHot = -1;
    private boolean pmLatch = false;

    private float spx(float[] d, int base, int k) { float hx = d[base + k * 3]; if (rot180) hx = 1f - hx; return (hx * 2f - 1f) * sceneW / 2f * camScale; }
    private float spy(float[] d, int base, int k) { float hy = d[base + k * 3 + 1]; if (rot180) hy = 1f - hy; return (1f - hy * 2f) * sceneH / 2f * camScale; }

    /** the 🤟 sign of the left hand (thumb, index and little finger out) held for a second switches 3D mode on / off; the ring over the hand shows the hold */
    private void ilyUpdate(long nowMs) {
        float[] d = dispDraw;
        int n = d != null && d.length >= 64 ? Math.min(2, (int) d[0]) : 0;
        int mask = 0;
        if (n >= 2 && d.length >= 127) mask = h3.gestureBoth ? 3 : (rot180 ? 2 : 1);      // two hands: the left one in the picture is the left hand (the other way round when the picture is turned)
        else if (n == 1) {
            float lf = cam.leftness(0);
            mask = h3.gestureBoth || !(lf >= 0f && lf < 0.5f) ? 1 : 0;                      // a lone hand has to be a left one (the model's own guess)
        }
        float ar = (float) Math.max(1, imgW) / Math.max(1, imgH);
        ilyProg = h3.gestureStep(n > 0 ? d : null, mask, ar, nowMs);
        int ih = h3.ilyHand;
        if (ilyProg > 0f && ih >= 0 && d != null && d.length >= 1 + (ih + 1) * 63) {
            int b = 1 + ih * 63; float hx = d[b], hy = d[b + 1];
            if (rot180) { hx = 1f - hx; hy = 1f - hy; }
            ilyNx = hx * 2f - 1f; ilyNy = 1f - hy * 2f;
        }
    }

    private void palmMenu(long nowMs) {
        float[] d = dispDraw;                                    // what is drawn on the picture: the icon and the fingertip are lined up with what you see
        boolean two = palmMenu && d != null && d.length >= 64 && d[0] >= 1f && sceneW > 0;     // one hand is enough to SHOW the icons (the left palm); the other hand is only needed to poke
        boolean both = two && d.length >= 127 && d[0] >= 2f;
        boolean open = false, fin = false;
        float tx = 0f, ty = 0f;
        if (two) {
            int lh = both ? (rot180 ? 1 : 0) : 0, rh = 1 - lh;     // hands are ordered left to right in the picture (the other way round when the picture is turned); a lone hand is read as the left one
            int bL = 1 + lh * 63, bR = 1 + rh * 63;
            float ar = (float) Math.max(1, imgW) / Math.max(1, imgH);
            float wx = d[bL], wy = d[bL + 1];
            float size = (float) Math.hypot((d[bL + 27] - wx) * ar, d[bL + 28] - wy);
            boolean ext = size > 1e-3f;
            int[] tp = {8, 12, 16, 20}, pp = {6, 10, 14, 18};
            for (int q = 0; q < 4 && ext; q++) {
                float dt = (float) Math.hypot((d[bL + tp[q] * 3] - wx) * ar, d[bL + tp[q] * 3 + 1] - wy);
                float dp = (float) Math.hypot((d[bL + pp[q] * 3] - wx) * ar, d[bL + pp[q] * 3 + 1] - wy);
                if (!(dt > dp * 1.12f)) ext = false;              // all four fingers stretched out
            }
            // palm to the camera: for a left hand that shows the palm, the index knuckle -> pinky knuckle turn is one way round (the back of the hand: the other way)
            float v1x = (d[bL + 15] - wx) * ar, v1y = d[bL + 16] - wy, v2x = (d[bL + 51] - wx) * ar, v2y = d[bL + 52] - wy;
            boolean facing = (v1x * v2y - v1y * v2x) > 0.10f * size * size;      // (on the phone the palm side gave the opposite sign to the first guess)
            if (!both) { float lf = cam.leftness(0); if (lf >= 0f && lf < 0.5f) facing = false; }      // a lone hand has to be the user's LEFT one (the model's own guess), so a right hand coming in with its back to the camera shows nothing
            open = ext && facing;
            // where the icons go: on the palm, next to each other across it (index side / little finger side), so they stay on the right sides when the hand turns
            float x0 = spx(d, bL, 0), y0 = spy(d, bL, 0), x9 = spx(d, bL, 9), y9 = spy(d, bL, 9);
            float L = (float) Math.hypot(x9 - x0, y9 - y0);
            float sxv = spx(d, bL, 5) - spx(d, bL, 17), syv = spy(d, bL, 5) - spy(d, bL, 17);
            float sl = (float) Math.hypot(sxv, syv);
            if (L > 1f && sl > 1f) {
                sxv /= sl; syv /= sl;
                float cx = x0 + (x9 - x0) * 0.52f, cy = y0 + (y9 - y0) * 0.52f, off = 0.25f * L;
                float u = sceneH / 540f;
                pmAx = cx + sxv * off; pmAy = cy + syv * off;
                pmBx = cx - sxv * off; pmBy = cy - syv * off;
                pmR = Math.max(11f * u, Math.min(42f * u, 0.18f * L));
            } else open = false;
            // the finger of the other hand: its index tip, with the finger stretched
            if (both) {
            float rwx = d[bR], rwy = d[bR + 1];
            float d8 = (float) Math.hypot((d[bR + 24] - rwx) * ar, d[bR + 25] - rwy), d6 = (float) Math.hypot((d[bR + 18] - rwx) * ar, d[bR + 19] - rwy);
            fin = d8 > d6 * 1.1f;
            tx = spx(d, bR, 8); ty = spy(d, bR, 8);
            }
        }
        if (open) { pmLostT = 0; if (pmOpenT == 0) pmOpenT = nowMs; }
        else { if (pmLostT == 0) pmLostT = nowMs; if (nowMs - pmLostT > 150) pmOpenT = 0; }
        boolean show = open && pmOpenT != 0 && nowMs - pmOpenT > 300;       // the palm has to stay open for a moment
        pmFade += ((show ? 1f : 0f) - pmFade) * (show ? 0.25f : 0.35f);
        if (pmFade < 0.02f && !show) pmFade = 0f;
        int hot = -1;
        if (show && fin) {
            float dA = (float) Math.hypot(tx - pmAx, ty - pmAy), dB = (float) Math.hypot(tx - pmBx, ty - pmBy);
            if (dA < pmR * 1.25f && dA <= dB) hot = 0; else if (dB < pmR * 1.25f) hot = 1;
        }
        if (hot != pmHot) { pmHot = hot; pmHotT = nowMs; if (hot < 0) pmLatch = false; }
        pmDwell = (hot >= 0 && !pmLatch) ? Math.min(1f, (nowMs - pmHotT) / 380f) : 0f;
        if (hot >= 0 && !pmLatch && pmDwell >= 1f) {
            pmLatch = true;                                                // once per visit: take the finger away to use it again
            float kx = sceneW / 2f * camScale, ky = sceneH / 2f * camScale;
            if (hot == 0) { holdPop(pmAx / kx, pmAy / ky, false); toggleMenuGL(); }
            else { holdPop(pmBx / kx, pmBy / ky, false); Runnable rs = onPalmSettings; if (rs != null) { try { rs.run(); } catch (Throwable ignored) { } } }
        }
    }

    private void drawPalmMenu() {
        if (pmFade < 0.02f) return;
        float u = sceneH / 540f, a = pmFade;
        for (int i = 0; i < 2; i++) {
            float x = i == 0 ? pmAx : pmBx, y = i == 0 ? pmAy : pmBy;
            boolean hot = pmHot == i;
            float rr = pmR * (hot ? 1.12f : 1f);
            float cr = i == 0 ? 0.62f : 1f, cg = i == 0 ? 0.82f : 0.78f, cb = i == 0 ? 1f : 0.35f;
            aaFade = 0.50f * a; aaBegin(); aaSeg(x, y, x, y, rr + 1.5f * u); aaFlush(1f, 1f, 1f);          // rim
            aaFade = 0.88f * a; aaBegin(); aaSeg(x, y, x, y, rr); aaFlush(0.09f, 0.10f, 0.14f);            // dark glass
            if (pmDwell > 0f && hot) { aaFade = a; aaBegin(); aaArc(x, y, rr * 0.80f, 0f, pmDwell, 2.6f * u); aaFlush(cr, cg, cb); }
            else { aaFade = 0.22f * a; aaBegin(); aaArc(x, y, rr * 0.80f, 0f, 1f, 1.8f * u); aaFlush(1f, 1f, 1f); }
            aaFade = a;
            aaBegin();
            if (i == 0) {                                                    // menu: four dots (a little grid of apps)
                float g = rr * 0.26f;
                for (int sx = -1; sx <= 1; sx += 2) for (int sy = -1; sy <= 1; sy += 2) aaSeg(x + sx * g, y + sy * g, x + sx * g, y + sy * g, rr * 0.12f);
            } else {                                                         // settings: a gear (a ring with eight teeth)
                aaArc(x, y, rr * 0.30f, 0f, 1f, 2.2f * u);
                for (int q = 0; q < 8; q++) {
                    float an = q * 0.7853982f, c = (float) Math.cos(an), sn = (float) Math.sin(an);
                    aaSeg(x + c * rr * 0.42f, y + sn * rr * 0.42f, x + c * rr * 0.56f, y + sn * rr * 0.56f, 2.6f * u);
                }
            }
            aaFlush(cr, cg, cb);
        }
        aaFade = 1f;
    }

    private boolean gameUp() {
        for (Win w : wins) if (w.game && shown(w)) return true;
        return false;
    }

    private void cursor() {
        palmMenu(System.currentTimeMillis());
        float[] r = pickHand(disp);
        long nowMs = System.currentTimeMillis();
        {                                                                // all the hands (one or two) for the 3D game, every frame; null when none is seen
            NvGameWorld wg = world3; Win wgw = world3Win;
            if (wg != null && wgw != null && shown(wgw)) {
                float[] dd = disp;
                wg.hands(dd != null && dd.length >= 64 && dd[0] >= 1f ? dd : null, (float) Math.max(1, imgW) / Math.max(1, imgH), tanHc, tanVc, rot180, nowMs);
            }
        }
        boolean hand = r.length >= 64 && r[0] >= 1;
        if (!hand) {
            pinchAmt *= 0.6f;
            curOk = false; pkOn = false; pkProg = 0; pt.reset();
            mpOn = false; mpSince = 0; mpProg = 0; mpLatched = false; ptDbg = "";
            if (lostT == 0) lostT = nowMs;
            // a short loss of the hand (detection blink) must not drop a grabbed window
            if (!(dragWin != null && nowMs - lostT < 700)) { pinching = false; prevPinch = false; endDrag(); }
            for (Win w : wins) if (shown(w)) { w.c.update(false, 0, 0, false); w.c.scroll(false, false, 0f, 0f); }
            scrollOn = false; scRaw = false; scSince = 0; scrollWin = null; barNear = false; edgeWin = null; edgeKind = 0; edgeTgt = 0f; fistGrabOn = false; latchOn = false;
            { NvGameWorld wd = world3; if (wd != null) wd.pointer(false, 0f, 0f, 0f, nowMs); }
            return;
        }
        lostT = 0;
        float ar = (float) Math.max(1, imgW) / Math.max(1, imgH);
        float tx = r[1 + 8 * 3], ty = r[1 + 8 * 3 + 1];
        float ax = r[1 + 4 * 3], ay = r[1 + 4 * 3 + 1];
        float kx = r[1 + 12 * 3], ky = r[1 + 12 * 3 + 1];
        float wx = r[1], wy = r[2], mx = r[1 + 9 * 3], my = r[1 + 9 * 3 + 1];
        float size = NvPoint.d3(wx, wy, r[3], mx, my, r[1 + 9 * 3 + 2], ar);
        sizeEma = sizeEma <= 0f ? size : sizeEma + (size - sizeEma) * (dragWin != null ? 0.35f : 0.15f);
        // while moving a window the pointer is the middle of the knuckles: it stays steady when the fingers pinch
        float kxn = (r[1 + 5 * 3] + r[1 + 9 * 3] + r[1 + 13 * 3]) / 3f, kyn = (r[1 + 5 * 3 + 1] + r[1 + 9 * 3 + 1] + r[1 + 13 * 3 + 1]) / 3f;
        if (rot180) { kxn = 1f - kxn; kyn = 1f - kyn; }
        float tnx = kxn * 2f - 1f, tny = 1f - kyn * 2f;
        float d = NvPoint.d3(ax, ay, r[1 + 4 * 3 + 2], tx, ty, r[1 + 8 * 3 + 2], ar);
        // the hand size the finger gap is compared with: the length of the palm, but when the hand points at the camera that gets short, so the palm width counts too
        float palmW = NvPoint.d3(r[1 + 5 * 3], r[1 + 5 * 3 + 1], r[1 + 5 * 3 + 2], r[1 + 17 * 3], r[1 + 17 * 3 + 1], r[1 + 17 * 3 + 2], ar);
        float psize = Math.max(size, 1.15f * palmW);
        // v4.2 手掌在图片里占多高 → 手离眼睛多远：视锥在距离 d 处的高度是 2·d·tanVc，掌长就占其中的 handPalm
        // （psize 是以“图片高度”为单位的长，所以除的是垂直半角 tanVc，不是 tanHc）
        handPalm = handPalm <= 0f ? psize : handPalm + (psize - handPalm) * 0.25f;
        // 基准不需要了：距离直接算真米数。
        if (handPalm > 1e-3f) {
            // 真实相机水平视角、不除宽高比：psize 与 NvPoint.d3 量出来的长度是以图片**宽度**为单位的（不是高度）。
            // 以前两错叠在一起：用了被 uiFov 缩过 0.64 倍的“窗口视野”、又按高度去算，手掌比例换算出的距离偏大 1.78 倍——
            // 那就是“要伸到笔直才够到”的真正来源：手真的在 39 厘米，算法读成 69 厘米。
            final float tanHf = (float) Math.tan(Math.min(1.6f, Math.max(0.20f, cam.hFov)) / 2.0);
            float dEst = palmRef > 1e-4f
                    ? Math.max(0.20f, panelD()) * palmRef / handPalm         // 校准过：同一块板子，手掌大多少就是近了多少
                    : PALM_M * touchCal / (2f * Math.max(0.05f, tanHf) * handPalm);
            dEst = Math.max(0.15f, Math.min(1.35f, dEst));
            handM = handM <= 0f ? dEst : handM + (dEst - handM) * 0.22f;
        }
        float ratio = psize > 1e-4f ? d / psize : 9f;
        float dm = NvPoint.d3(ax, ay, r[1 + 4 * 3 + 2], kx, ky, r[1 + 12 * 3 + 2], ar);
        float ratioM = psize > 1e-4f ? dm / psize : 9f;
        // the gap is eased a little (one noisy look must not flip the pinch), and a change of state has to hold for a moment:
        // closing: below 0.12 at once, below 0.18 for 30 ms; opening: above 0.45 at once, above 0.31 for 50 ms
        ratioF = ratioF <= 0f || nowMs - ratioT > 300 ? ratio : ratioF + (ratio - ratioF) * 0.35f;
        ratioT = nowMs;
        // 捏合的第二通道：只用图像平面里的拇指尖-食指尖距离，拿 2D 掌宽（5 号指根到 17 号指根）做尺度。
        // 单目模型给的 z 比 x/y 粗一个量级，指尖又是最难定位的点，所以三维距离会系统性偏大——手捏紧了
        // 读数还在 0.34（进入门槛 0.28），人以为坏了。二维这条路不受 z 污染，两路任一「贴住」就算捏住。
        final float palmW2 = (float) Math.hypot((r[1 + 5 * 3] - r[1 + 17 * 3]) * ar, r[1 + 5 * 3 + 1] - r[1 + 17 * 3 + 1]);
        final float ratio2 = palmW2 > 1e-4f ? (float) Math.hypot((ax - tx) * ar, ay - ty) / palmW2 : 9f;
        ratio2F = ratio2F <= 0f || nowMs - ratio2T > 300 ? ratio2 : ratio2F + (ratio2 - ratio2F) * 0.35f;
        ratio2T = nowMs;
        // v3.250: a hand that is being waved (the palm turning fast about the wrist, or the fingertip fast across the picture) looks to the model like fingers closing, and gave clicks nobody meant.
        //         While it sways, no NEW click is started (a click that is already held is not touched); it must be calm for 150 ms.
        {
            float pax = (r[1 + 9 * 3] - r[1]) * ar, pay = r[1 + 9 * 3 + 1] - r[2];
            float pang = (float) Math.atan2(pay, pax);
            float dtS = Math.max(0.005f, Math.min(0.2f, (nowMs - swLastT) / 1000f));
            float dA = pang - swAng;
            while (dA > Math.PI) dA -= 2f * (float) Math.PI;
            while (dA < -Math.PI) dA += 2f * (float) Math.PI;
            if (swLastT == 0 || nowMs - swLastT > 300) dA = 0f;
            swRate += (Math.abs(dA) / dtS - swRate) * 0.3f;
            swAng = pang; swLastT = nowMs;
            if (swRate > swayRate || handSpd > swaySpd) swayT = nowMs;
            swDbg = swayGate ? String.format(java.util.Locale.US, "挥手：旋转 %.1f/%.1f rad/s 指尖 %.1f/%.1f %s", swRate, swayRate, handSpd, swaySpd, nowMs - swayT < 150 ? "→ 防误触" : "") : "";
        }
        final boolean swaying = (swayGate && nowMs - swayT < 150) || scPoseRecent;
        // v3.253 gesture priority: the four poses overlap in shape (a two-finger scroll puts the thumb right next to the index finger, which is exactly a pinch),
        // so they are RANKED instead of guessed: two fingers up = scroll, and while that shape is there no pinch may start. Otherwise the pinch wins the race and a
        // page scroll silently turns into a window drag or a stray click. This shape is read from the fingers alone, not from the pinch, so the two cannot deadlock.
        final float f8p = NvPoint.fold(r, 8, 5, ar), f12p = NvPoint.fold(r, 12, 9, ar), f16p = NvPoint.fold(r, 16, 13, ar), f20p = NvPoint.fold(r, 20, 17, ar);
        final float gap2p = psize > 1e-4f ? NvPoint.d3(r[1 + 8 * 3], r[1 + 8 * 3 + 1], r[1 + 8 * 3 + 2], r[1 + 12 * 3], r[1 + 12 * 3 + 1], r[1 + 12 * 3 + 2], ar) / psize : 9f;
        final float gap3p = psize > 1e-4f ? NvPoint.d3(r[1 + 12 * 3], r[1 + 12 * 3 + 1], r[1 + 12 * 3 + 2], r[1 + 16 * 3], r[1 + 16 * 3 + 1], r[1 + 16 * 3 + 2], ar) / psize : 9f;
        final float gap4p = psize > 1e-4f ? NvPoint.d3(r[1 + 16 * 3], r[1 + 16 * 3 + 1], r[1 + 16 * 3 + 2], r[1 + 20 * 3], r[1 + 20 * 3 + 1], r[1 + 20 * 3 + 2], ar) / psize : 9f;
        // v3.27x: scrolling is the phone gesture — a flat hand, four fingers together, slid up / down (the page follows the hand, like a finger on the glass).
        // A hand that cannot lie flat still has the old pose: both do the same one thing, so nothing has two jobs.
        final boolean palmSlide = f8p > 1.32f && f12p > 1.32f && f16p > 1.32f && f20p > 1.32f
                && gap2p < 0.55f && gap3p < 0.55f && gap4p < 0.60f && ratioF > 0.50f;
        final boolean twoFingerPose = f8p > 1.4f && f12p > 1.4f && f16p < 1.2f && f20p < 1.2f && gap2p < 0.45f;
        // v4.3: 两指/摊掌滚动的姿势退役——它和捏合在几何上高度重叠（拇指并到食指旁边就是捏合），
        // 两者只能靠时序抢救谁先、手一抖内容就乱跳。翻页现在只有一条路：捏住 + 手上下移动（见下面的 gzWin）。
        final boolean twoUp = false;
        // the lock from the last frame: a gesture that has the hand blocks the other one for 300 ms
        final boolean mayPinch = gLock != 2 || nowMs - gLockT >= 300;
        final boolean mayScroll = gLock != 1 || nowMs - gLockT >= 300;
        // v3.233: the pointer has been on something clickable a moment ago (set further down, each picture), and the hand is not in the pointing pose (that one has its own click)
        final boolean relHov = relShrink > 0.01f && nowMs - hovT < 200 && dragWin == null && !(pointMode > 0 && pt.pose) && !scRaw && !twoUp;
        final float relDt = relLastT == 0 ? 0.03f : Math.max(0.001f, Math.min(0.2f, (nowMs - relLastT) / 1000f));
        relLastT = nowMs;
        if (!relHov && !pinching) { relBase = 0f; relHold = 0; }
        if (!pinching) {
            offSince = 0;
            relOn = false;
            if ((ratioF < 0.18f || ratio2F < 0.14f) && !swaying && !twoUp && mayPinch && !fistNowG) { pinching = true; onSince = 0; }
            else if ((ratioF < 0.28f || ratio2F < 0.21f) && !swaying && !twoUp && mayPinch && !fistNowG) { if (onSince == 0) onSince = nowMs; else if (nowMs - onSince >= 30) { pinching = true; onSince = 0; } }
            else onSince = 0;
            if (relHov) {
                // the start: the widest the gap has been since the pointer arrived (it slowly forgets, so an old wide look does not stay for ever)
                relBase = Math.min(0.9f, Math.max(ratioF, relBase - relDt * 0.06f));
                final float drop = relBase - ratioF;
                if (!pinching && !swaying && relBase >= 0.26f && drop >= 0.07f && drop >= relBase * relShrink && nowMs - relUpT > 300) {
                    if (relHold == 0) relHold = nowMs;
                    else if (nowMs - relHold >= 40) { pinching = true; relOn = true; relMin = ratioF; relBase0 = relBase; relHold = 0; }
                } else relHold = 0;
                relDbg = String.format(java.util.Locale.US, "重新捏合：起始 %.2f 现在 %.2f 收缩 %.0f%%/%.0f%%", relBase, ratioF, relBase > 0.01f ? drop / relBase * 100f : 0f, relShrink * 100f);
            } else relDbg = relShrink > 0.01f ? "重新捏合：等指针到按钮" : "";
        } else {
            onSince = 0;
            // a window that is being carried is held until the fingers are clearly opened (it is an object in the hand: one bad look must not drop it)
            final boolean carry = dragWin != null;
            if (relOn && !carry) {
                // a pinch that began as a small close: it ends when the gap has opened again about half-way back to where it started
                relMin = Math.min(relMin, ratioF);
                final float thr = Math.min(0.50f, relMin + Math.max(0.05f, (relBase0 - relMin) * 0.5f));
                if (ratioF > thr) { if (offSince == 0) offSince = nowMs; else if (nowMs - offSince >= 50) { pinching = false; offSince = 0; relOn = false; relUpT = nowMs; relBase = ratioF; } }
                else offSince = 0;
            } else if (ratioF > (carry ? 0.62f : 0.50f) || ratio2F > (carry ? 0.62f : 0.50f)) { pinching = false; offSince = 0; relOn = false; relUpT = nowMs; relBase = ratioF; }
            else if (ratioF > (carry ? 0.46f : 0.38f) || ratio2F > (carry ? 0.48f : 0.42f)) { if (offSince == 0) offSince = nowMs; else if (nowMs - offSince >= (carry ? 120 : 50)) { pinching = false; offSince = 0; relOn = false; relUpT = nowMs; relBase = ratioF; } }
            else offSince = 0;
        }
        // 四指全蜷起来，很多人在真捏合时本来就是这样（捏这个动作天然带手），所以“像拳”不能否决已经真正合拢的指尖：
        // 只否决半松状态（0.20~0.28）那种“拇指搭在食指上”的伪捏合。以前无条件否决，把真捏合一起杀掉，点击就点不动。
        if (menuGest == 0 && !prevPinch && dragWin == null && ratioF > 0.20f && NvPoint.isFist(r, ar, 1.05f)) pinching = false;
        // 搬窗口只有一个手势：捏住。握拳不参与任何动作——它和捏合在几何上就是同一个东西（掌指合拢时拇指必然贴近食指），
        // 两条判据互相压制，结果是手一放松就被当成拳、一伸指就被当成拖。拖不靠手型，靠位移：见下面的 pendWin。
        fistNowG = false;
        fistGrabOn = false;
        if (nowMs - gDbgT > 400) {
            gDbgT = nowMs;
            android.util.Log.d("PhoenixXRGest", String.format(java.util.Locale.US,
                    "fold3 %.2f %.2f %.2f %.2f | ratio %.3f rF %.3f r2 %.3f r2F %.3f psize %.3f palmW %.3f palmW2 %.3f | pinch %b pend %b drag %b | L %.2f R %b",
                    f8p, f12p, f16p, f20p, ratio, ratioF, ratio2, ratio2F, psize, palmW, palmW2, pinching, pendWin != null, dragWin != null,
                    cam == null ? -1f : cam.leftness(selHand), notTheLeftOne()));
        }
        // while the two-finger scroll is up, a pinch that slipped in from the thumb resting near the index finger is dropped (last frame's scroll state:
        // one picture of delay is nothing, and by now twoUp has already stopped any new one from starting)
        // 两只手都捏着 = 缩放 / 搬窗口，不是点击。主手那一捏必须让路——否则每次开始缩放都会顺手在窗口上戳一下。
        // 用上一帧的状态：双手判定是后面才算的，差一帧对手感毫无影响，但省掉一轮重排。
        // 一个手势一件事：握拳在搬东西的时候，掌指合拢也会让拇指贴近食指，那个“捏合”是错觉，不能跟拳共存（它曾死死挡住放手的条件）
        if (fistGrabOn && pinching) { pinching = false; relOn = false; offSince = 0; onSince = 0; }
        if (zBothPrev && !fistGrabOn && dragWin == null) { pinching = false; relOn = false; offSince = 0; onSince = 0; }
        if ((scRaw || scrollOn) && pinching && !fistGrabOn) { pinching = false; relOn = false; offSince = 0; onSince = 0; }
        // 这一捏成立的那一帧就是 clickEdge，整段按住不再产生第二个边沿；张开满 PINCH_OPEN_MS 才复位。
        // pinchHold 是交给内容层的“按住”：捏着就是按住，中途的抖动不会让它松开。
        if (pinching) { pinchOpenT = 0; pinchHold = true; }
        else if (pinchOpenT == 0) pinchOpenT = nowMs;
        else if (nowMs - pinchOpenT >= PINCH_OPEN_MS) { pinchHold = false; pinchFired = false; pinchBlocked = false; }
        final boolean clickEdge = pinching && !prevPinch && !pinchFired;
        if (clickEdge) pinchFired = true;
        if (pinching) lastPinchT = nowMs;
        if (pinching && !prevPinch) { gLock = 1; gLockT = nowMs; }        // the pinch took the hand
        {   // v3.234: two fingers up together = scroll (held for a moment; a short blink of the hand does not end it)
            final boolean raw = twoUp && !pinching && !prevPinch && mayScroll;
            if (raw) { scRawT = nowMs; if (scSince == 0) scSince = nowMs; } else if (nowMs - scRawT > 250) { scSince = 0; scLost = false; }          // the pose must be let go of before a lost scroll can begin again (no ghost scrolling)
            scPoseRecent = nowMs - scRawT < 300 && scRawT != 0;
            final boolean was = scrollOn;
            // while the palm is moving it is still a scroll even if the shape blinks for a few frames: a hand sliding
            // down leaves the palm flat but the fingers drift, and a 200 ms leash dropped the gesture mid-slide
            scrollOn = !scLost && scSince != 0 && nowMs - scSince >= 150 && nowMs - scRawT <= (scrollOn ? 350 : 250);
            scRaw = (raw && !scLost) || scrollOn;
            if (scrollOn && !was) { rippleT = nowMs; rippleX = cnx; rippleY = cny; gLock = 2; gLockT = nowMs; }
            scDbg = !scrollPose ? "" : String.format(java.util.Locale.US, "滑动滚动：%s | %s | 四指伸直 %.2f/%.2f/%.2f/%.2f (需>1.32) 并拢 %.2f/%.2f/%.2f (需<0.55) 拇指张开 %.2f (需>0.50)", scrollOn ? "滚动中" : raw ? "摆姿势…" : scLost ? "脱离窗口：松手重做" : "否", palmSlide ? "手掌摊平" : twoFingerPose ? "两指竖起（旧）" : "—", f8p, f12p, f16p, f20p, gap2p, gap3p, gap4p, ratioF);
        }
        // how closed the fingers are (0..1), eased: the pointer ring tightens as the fingers close; a ripple goes out when the pinch lands
        float pinchTarget = (pinching || scrollOn) ? 1f : Math.max(0f, Math.min(0.85f, (0.36f - ratioF) / (0.36f - 0.17f)));
        pinchAmt += (pinchTarget - pinchAmt) * 0.35f;
        if (clickEdge) { rippleT = nowMs; rippleX = cnx; rippleY = cny; }

        // point to select (NvPoint): the index finger out and the other fingers folded; what counts as the click is set in the Hands settings
        // (just stretch / light push / firm push). It looks like poking a button, but nothing is touched: it is a pose. Pinching stays the way to grab and drag.
        if (vel.length > handBase + 27) handSpd = (float) Math.hypot(vel[1 + handBase + 8 * 3], vel[1 + handBase + 8 * 3 + 1]);    // how fast the fingertip crosses the picture (picture widths per second)
        final boolean ptActive = pointMode > 0 && !dwellClick && !relAim && !gazeAim && !gameUp() && pmFade < 0.05f;      // (rest-to-click also replaces the poking pose: two ways to click would be one too many)      // (not while a game is up, or the palm menu is shown: poking its icons is not a click on a window)
        pt.level = Math.max(0, pointMode - 1); pt.grip = pointGrip;
        if (ptActive) pt.update(r, ar, nowMs, size, psize, ratio, ratioM, swaying ? 9f : handSpd, pinching); else pt.reset();
        pkOn = pt.press; pkProg = pt.prog;
        if (ptActive && nowMs - ptDbgT > 250) { ptDbgT = nowMs; ptDbg = pt.dbg(); } else if (!ptActive) ptDbg = "";
        final boolean ptPose = ptActive && pt.pose;
        if (pinching || pkOn || ptPose) actMs = nowMs;
        // ONE ROAD TO YES. Pinch thumb and index together over a thing and it is clicked; that is the whole language. The poke (a pose) and
        // the rest-to-click (a wait) were two more roads that fired when the hand was merely near something, which is why windows clicked
        // themselves while the hand passed by.
        // 一个手势一件事：捏合 = 点，握拳 = 搬。冷却期内按下的那一捏整体作废（要真松手再捏才算新的一次）。
        // 冷却期内按下的一捏整次作废（要真松手再捏才算新的一次）。作废状态跟这一捏同生共死：
        // 一帧一帧地跳，内容层就会看到“松了”再补一次点击，那是机关枪的另一半。
        if (clickEdge) pinchBlocked = nowMs - lastClickT < CLICK_GAP;
        final boolean press = pinchHold && !fistGrabOn && !pinchBlocked;
        if (clickEdge && !pinchBlocked) lastClickT = nowMs;


        // thumb + middle finger held together for a moment: show / hide the menu
        boolean mpPrev = mpOn;
        // with two hands the pointing pose (index out, thumb on the middle finger) IS this gesture, so poking a palm icon opened the menu first: it is off while the palm menu is in use
        boolean mpBlock = (palmMenu && disp != null && disp.length > 0 && disp[0] >= 2f) || gameUp() || notTheLeftOne();     // 右手不给开菜单
        final boolean fistNow = NvPoint.isFist(r, ar, mpOn ? 1.45f : 1.25f) || (!pinching && gestIs("Closed_Fist", 0.70f));
        if (menuGest == 0) {                                                // hold a fist in front of the camera (not while pushing it forward to click)
            mpOn = !mpBlock && fistNow && handSpd < 0.5f && !(ptActive && pt.prog > 0.3f) && nowMs - lastPtClickT > 900;
        } else if (menuGest == 2) {                                         // v3.235: hold an open hand, thumb tucked across the palm, in front of the camera
            mpOn = !mpBlock && !scRaw && !pinching && palmThumbIn(r, ar, psize, mpOn) && handSpd < 0.5f && !(ptActive && pt.prog > 0.3f) && nowMs - lastPtClickT > 900;
        } else {                                                           // thumb + middle finger (the middle finger must be stretched out: a fist, or a pointing hand with the thumb resting on the folded middle finger, must not open the menu)
            mpOn = !mpBlock && (mpOn ? (ratioM < 0.32f && NvPoint.middleOut(r, ar, 1.1f)) : (ratioM < 0.20f && ratio > 0.35f && NvPoint.middleOut(r, ar, 1.2f)));
        }
        if (mpOn && !mpPrev) mpT0 = nowMs;
        if (menuGest == 1 && !mpOn && mpPrev && !mpLatched && nowMs - mpT0 < 500) {        // a quick tap; two quick taps = put the screens back in front of you
            if (nowMs - mpTapT < 1000) { recenter = true; mpTapT = 0; } else mpTapT = nowMs;
        }
        if (mpOn && !mpLatched) {
            if (mpSince == 0) mpSince = nowMs;
            mpProg = Math.min(1f, (nowMs - mpSince) / 700f);
            if (mpProg >= 1f) { holdPop(mpNx, mpNy, false); toggleMenuGL(); mpLatched = true; mpProg = 0; }
        } else if (!mpOn) { mpSince = 0; mpProg = 0; mpLatched = false; }
        float mhx = (kx + ax) * 0.5f, mhy = (ky + ay) * 0.5f;
        if (rot180) { mhx = 1f - mhx; mhy = 1f - mhy; }
        mpNx = mhx * 2f - 1f; mpNy = 1f - mhy * 2f;
        if (menuGest != 1) { mpNx = tnx; mpNy = tny; }                  // (the fist / open hand: the ring is shown on the knuckles)

        // where the pointer sits: 0 between thumb tip and index tip (closing the fingers does not push it off the target), 1 on the index tip itself,
        // 2 on the index tip worked out from the finger's JOINTS: the direction of the knuckle -> next joint (steadier than the tip, which shakes) and a smoothed finger length;
        // while the fingers close the length is kept, so the bending finger does not drag the pointer away from what was aimed at
        final boolean idxOutNow = NvPoint.fold(r, 8, 5, ar) > 1.3f;
        barNear = barAnchor && curOk && !scRaw && dragWin == null && nearBarAt(cnx, cny, barNear);       // v3.234: close to the bar under a window: the pointer sits between thumb and index (it stays put when the fingers close on a button)
        final int anc = (barNear && !(ptPose && idxOutNow)) ? 0 : ((curAnchor == 0 && ptPose && idxOutNow) ? 2 : curAnchor);
        float hx, hy;
        if (anc == 0) { hx = (tx + ax) * 0.5f; hy = (ty + ay) * 0.5f; }
        else if (anc == 1) { hx = tx; hy = ty; }
        else if (anc == 3) {                                                                // the real fingertip, found in the cut-out of the camera's pixels (NvTipPix), fixes the model's tip
            float fx = 0f, fy = 0f; boolean fok = false;
            NvCam.SegOut[] so = cam.segs;
            if (so != null && idxOutNow && !pinching && ratioF > 0.30f) {
                NvCam.SegOut bo = null; float bd = 0.15f;
                for (NvCam.SegOut o : so) {
                    if (o == null || o.lm == null || !o.tipOk || o.W <= 0 || o.H <= 0 || nowMs - o.t > 700) continue;
                    float dd2 = (float) Math.hypot(o.lm[0] / o.W - r[1], o.lm[1] / o.H - r[2]);
                    if (dd2 < bd) { bd = dd2; bo = o; }
                }
                if (bo != null) { fx = bo.tipDx; fy = bo.tipDy; fok = true; }
            }
            if (fok) { tfx += (fx - tfx) * 0.25f; tfy += (fy - tfy) * 0.25f; }
            else if (!pinching && ratioF > 0.30f) { tfx *= 0.9f; tfy *= 0.9f; }              // (while pinching the last fix is kept: the fingers meet there and the cut cannot tell the index from the thumb)
            hx = tx + tfx; hy = ty + tfy;
        }
        else {
            float bx = r[1 + 5 * 3] * ar, by = r[1 + 5 * 3 + 1];                           // the knuckle (first joint of the index finger)
            float px = r[1 + 6 * 3] * ar, py = r[1 + 6 * 3 + 1], qx = r[1 + 7 * 3] * ar, qy = r[1 + 7 * 3 + 1];
            float vx = (px - bx) * 0.4f + (qx - bx) * 0.6f, vy = (py - by) * 0.4f + (qy - by) * 0.6f;
            float vl = (float) Math.hypot(vx, vy);
            float lcur = (float) Math.hypot(tx * ar - bx, ty - by);
            float ux1 = px - bx, uy1 = py - by, ux2 = tx * ar - qx, uy2 = ty - qy;
            float n1 = (float) Math.hypot(ux1, uy1) * (float) Math.hypot(ux2, uy2);
            boolean straight = n1 > 1e-8f && (ux1 * ux2 + uy1 * uy2) / n1 > 0.93f;
            if (straight && pinchAmt < 0.2f && psize > 1e-4f) idxLr = Math.max(0.5f, Math.min(1.4f, idxLr + (lcur / psize - idxLr) * 0.05f));   // how long the finger is (compared with the hand): learnt while it is straight
            float len = lcur + (idxLr * psize - lcur) * Math.min(1f, pinchAmt * 1.2f);
            idxLf = idxLf <= 0f || nowMs - idxLfT > 300 ? len : idxLf + (len - idxLf) * 0.4f;
            idxLfT = nowMs;
            if (vl > 1e-6f && psize > 1e-4f) { hx = (bx + vx / vl * idxLf) / ar; hy = by + vy / vl * idxLf; }
            else { hx = tx; hy = ty; }
        }
        if (scRaw) { hx = (tx + kx) * 0.5f; hy = (ty + ky) * 0.5f; }                      // scrolling: the pointer is between the two raised fingertips
        if (rot180) { hx = 1f - hx; hy = 1f - hy; }
        float nx = hx * 2f - 1f, ny = 1f - hy * 2f;
        {   // v3.239: pinch latch
            final float mhx0 = (tx + ax) * 0.5f, mhy0 = (ty + ay) * 0.5f;
            final float mnx = (rot180 ? 1f - mhx0 : mhx0) * 2f - 1f, mny = 1f - (rot180 ? 1f - mhy0 : mhy0) * 2f;
            final boolean eligible = pinchLatch && !relAim && anc != 0 && curOk && !scRaw && !(pointMode > 0 && pt.pose);
            final boolean closing = ratioF < 0.60f && ratioF < lastRF - 0.004f;
            if (!latchOn) {
                if (eligible && ratioF < 0.60f && (closing || pinching)) { latchOn = true; latchCx = cLagX; latchCy = cLagY; latchMx = mnx; latchMy = mny; latchOpenT = 0; }
            } else if (!eligible) latchOn = false;
            else if (!pinching && ratioF > 0.62f) { if (latchOpenT == 0) latchOpenT = nowMs; else if (nowMs - latchOpenT > 120) latchOn = false; }
            else latchOpenT = 0;
            lastRF = ratioF;
            if (latchOn) { nx = latchCx + (mnx - latchMx); ny = latchCy + (mny - latchMy); }
        }
        boolean hold = false;                                                  // (the pointer is never locked: it always follows the fingertip)
        // v4.1 SPACE MOUSE: a cursor, not a measure of the hand. The hand's travel is integrated into a position that lives on its own — so a hand
        // that is not moving produces no motion at all (its noise is dead-zoned away, not filtered), a hand that is thrown covers the room, and a
        // hand that drops out of the picture leaves the pointer exactly where it was instead of snapping it somewhere.
        if (relAim) {
            if (!curOk || scRaw) {                                              // no hand, or both hands scrolling: the cursor simply stays put
                if (noHandT == 0 && !curOk) noHandT = nowMs;
                relOk = false; oeT = 0; oeVx = oeVy = 0f;
                // v4.6 手放下超过 0.6 秒 = 把鼠标“抬起来”重新放到中间。相对指向天生会漂（鼠标靠桌面边界兜底，
                // 我们没有桌面），所以得有一个“回到起点”的动作：手自然放下再抬起来，指针就在正中央了。
                // 只认“手真的不在画面里”：双手捏住滚动时手就在镜头前，不能把指针拉走。
                if (!curOk && nowMs - noHandT > 600) { relPx *= 0.86f; relPy *= 0.86f; if (Math.abs(relPx) < 0.01f && Math.abs(relPy) < 0.01f) { relPx = 0f; relPy = 0f; } }
                else if (curOk) noHandT = 0;
            } else {
                noHandT = 0;
                final float rdt = oeT == 0 ? 0.016f : Math.max(0.004f, Math.min(0.1f, (nowMs - oeT) / 1000f));
                oeT = nowMs;
                if (!relOk) { relLastX = nx; relLastY = ny; relOk = true; }      // the hand came back: it re-grips where it is, the cursor does not jump
                else {
                    float dx = nx - relLastX, dy = ny - relLastY;
                    relLastX = nx; relLastY = ny;
                    if (!pinching) {                                            // a pinch freezes the aim: closing the fingers must not push it off the target
                        float m = (float) Math.hypot(dx, dy);
                        if (m > relDead) {                                      // inside the dead zone the hand is not read at all: a still hand is a still pointer
                            float eff = (m - relDead) / m;
                            float spd = m / rdt;                                 // picture widths per second
                            float gain = relGain * (1f + relAcc * Math.min(1.6f, spd * 0.55f));
                            relPx = Math.max(-1.02f, Math.min(1.02f, relPx + dx * eff * gain));
                            relPy = Math.max(-1.02f, Math.min(1.02f, relPy + dy * eff * gain));
                        }
                    }
                }
            }
            cnx = relPx; cny = relPy; oePx = nx; oePy = ny; oeVx = oeVy = 0f;
        }
        else if (!curOk) { cnx = nx; cny = ny; oeT = 0; oeVx = oeVy = 0; }
        else if (!hold) {
            // One Euro filter (Casiez et al., CHI 2012) — the default for hand data in XR: the cut-off rises with speed,
            // so a slow shaky fingertip is smoothed hard while a quick one is followed almost raw (XRI 3.0 ships it for XR Hands)
            float odt = oeT == 0 ? 0.016f : Math.max(0.004f, Math.min(0.1f, (nowMs - oeT) / 1000f));
            oeT = nowMs;
            float rawVx = (nx - oePx) / odt, rawVy = (ny - oePy) / odt;
            float ad = oneEAlpha(1.0f, odt);
            oeVx += (rawVx - oeVx) * ad; oeVy += (rawVy - oeVy) * ad;
            float cut = 1.1f + 6.0f * (float) Math.hypot(oeVx, oeVy);                // 1.1 Hz still, 20+ Hz when the hand moves
            float aa = oneEAlpha(cut, odt);
            cnx += (nx - cnx) * aa; cny += (ny - cny) * aa;
            oePx = nx; oePy = ny;
        }
        // v4.0 gazing: the pointer is the middle of the view. It is not smoothed, it cannot jitter and it cannot be lost,
        // because it is not measured from anything — the aim is the head, and the head's middle IS the middle of the screen.
        // Looking at another window means turning the head to it (that is what looking at it means), and the windows are
        // fixed in the room, so the whole scene slides by while the reticle stands still: no shaking, no drift, no filter.
        // gazeAim 优先级最高：指针就是视野正中，谁都覆盖不了它（下面 eyeAim / 手当鼠标都不许改它）
        if (gazeAim) { cnx = 0f; cny = 0f; oePx = nx; oePy = ny; oeVx = oeVy = 0f; }
        // v4.7 眼睛当鼠标：眼睛只负责瞄准，手只负责确认。手放在哪儿都不参与指向，所以不用伸、不用抬、不用转头。
        // 眼睛指哪儿，指针就在哪儿。手不参与指向——看不到脸、前置掉帧、手刚伸进来，
        // 一律冻在最后一次有效的视线位置。指针不动，好过乱动。
        final boolean eyeOn = eye != null && eye.faceOk && (nowMs - eye.lastFaceT < 1200);
        if (eyeAim && !gazeAim) {
            if (eyeOn) {
                float ex = eye.gx, ey = eye.gy;
                float c0x = eye.gx0, c0y = eye.gy0;
                if (eyeFlipX) { ex = 1f - ex; c0x = 1f - c0x; }
                if (eyeFlipY) { ey = 1f - ey; c0y = 1f - c0y; }
                // 死区只能卡在虹膜原始单位上。放大之后再卡等于没卡——±1% 眼宽抖一下，屏幕上就是 4%。
                float rx = ex - c0x, ry = c0y - ey;
                float dt = eyeLastMs == 0 ? 0.05f : Math.max(0.02f, Math.min(0.2f, (nowMs - eyeLastMs) / 1000f));
                eyeLastMs = nowMs;
                if (!euInit) { euX = rx; euY = ry; euVX = euVY = 0f; euInit = true; eyeMoveT = nowMs; }
                float tauD = 1f / (2f * (float) Math.PI * EU_DCUT);
                float ad = 1f / (1f + tauD / dt);
                euVX += ad * ((rx - euX) / dt - euVX);
                euVY += ad * ((ry - euY) / dt - euVY);
                float sp = (float) Math.hypot(euVX, euVY);           // 眼宽/秒
                if (sp > 0.16f) eyeMoveT = nowMs;                     // 眼睛真的在动
                // 停住 110 毫秒就彻底钉死：生理性微扫视（microsaccade）不再透传到屏幕上。
                // 这就是为什么 Vision Pro 上没有“指针在抖”这回事——它根本不让你看见那部分抖动。
                if (nowMs - eyeMoveT < 110) {
                    float cut = EU_MINCUT + EU_BETA * sp;
                    float tau = 1f / (2f * (float) Math.PI * cut);
                    float a = 1f / (1f + tau / dt);
                    euX += a * (rx - euX);
                    euY += a * (ry - euY);
                }
                eyePx = Math.max(-1f, Math.min(1f, euX * eyeGainX * 2f));
                eyePy = Math.max(-1f, Math.min(1f, euY * eyeGainY * 2f));
                if (nowMs - eyeLogT > 400) {
                    eyeLogT = nowMs;
                    android.util.Log.i("PXREYE", String.format(java.util.Locale.US, "ptr %.3f,%.3f sp %.2f still %dms gain %.1f", eyePx, eyePy, sp, nowMs - eyeMoveT, eyeGainX));
                }
            }
            // 上面用一手算出来的 cnx/cny 在这里被无条件覆盖：眼睛通道独占指针。
            cnx = eyePx; cny = eyePy;
            oePx = nx; oePy = ny; oeVx = oeVy = 0f;
        } else { euInit = false; eyeLastMs = 0; }
        if (!curOk || !latchOn) { cLagX += (cnx - cLagX) * (curOk ? 0.25f : 1f); cLagY += (cny - cLagY) * (curOk ? 0.25f : 1f); }        // where the pointer was a little while ago (what the latch holds)
        curOk = true;
        if (dragWin != null && !twoDrag) {
            dgT[dgI] = nowMs; dgX[dgI] = tnx; dgY[dgI] = tny; dgI = (dgI + 1) % DG_N; if (dgN < DG_N) dgN++;
            if (pinching && dgFrozen) dgFrozen = false;                            // pinched again before the window was let go: it follows the hand again
            if (!pinching && prevPinch && !dgFrozen && dgN > 0) {                  // the pinch has just opened: take the pointer from before the fingers started to open
                int pick = -1;
                for (int k = 1; k <= dgN; k++) {
                    int ix = ((dgI - k) % DG_N + DG_N) % DG_N;
                    if (dgT[ix] < dragT0) break;                                   // not from before this drag began
                    pick = ix;
                    if (nowMs - dgT[ix] >= DG_BACK_MS) break;                      // old enough: this one
                }
                if (pick >= 0) { dgFx = dgX[pick]; dgFy = dgY[pick]; dgFrozen = true; }
            }
            float gxT = dgFrozen ? dgFx : tnx, gyT = dgFrozen ? dgFy : tny;
            float ddx = gxT - dnx, ddy = gyT - dny;
            float dl = (float) Math.hypot(ddx, ddy);
            float stp = Math.min(dl * 0.9f, 0.5f);                      // it sticks to the hand: (almost) one to one
            if (dl > 1e-5f) { dnx += ddx / dl * stp; dny += ddy / dl * stp; }
            // 拖窗口时射线一律跟手：拖拽这个动作本身就是手在动，指针（cnx）不必跟着跑。
            // 以前眼睛模式下这里用 cnx，眼睛锁中心后 ray 恒为 0，一拖窗口它就往正前方飞。
            rayYaw = (float) Math.toDegrees(Math.atan(dnx * tanHc));
            rayPitch = (float) Math.toDegrees(Math.atan(dny * tanVc));
        } else {
            dgFrozen = false; dgN = 0;
            rayYaw = (float) Math.toDegrees(Math.atan(cnx * tanHc));
            rayPitch = (float) Math.toDegrees(Math.atan(cny * tanVc));
        }
        {                                                                // the fingertip's direction in the room, for the 3D game
            NvGameWorld wd = world3;
            if (wd != null) {
                float vx = cnx * tanHc, vy = cny * tanVc, vz = -1f;
                float[] rv3 = rotView;
                wd.pointer(true, rv3[0] * vx + rv3[1] * vy + rv3[2] * vz, rv3[4] * vx + rv3[5] * vy + rv3[6] * vz, rv3[8] * vx + rv3[9] * vy + rv3[10] * vz, nowMs);
            }
        }

        // Typing owns the hands. A finger on the keyboard means *typing*, not zooming, dragging, scrolling or dwelling.
        // Two hands on the keys is exactly the two-hand pinch the zoom reads — that is what used to turn a sentence into
        // a shrinking window — so every other gesture stands down while a finger is on the board.
        final Win kbW = kbWinOf();
        boolean kbTyping = !relAim && fingerOn(kbW, cnx, cny) && reachAt(kbW);      // 手指在键盘的投影上还不够：不算打字，否则手势会被白白吃掉（gazeAim 不排除：它只锁指针，打字靠手）
        if (!kbTyping && kbW != null && disp != null && disp.length >= 127 && disp[0] >= 2f) {
            float kbx = disp[64 + 8 * 3], kby = disp[64 + 8 * 3 + 1];
            if (rot180) { kbx = 1f - kbx; kby = 1f - kby; }
            kbTyping = fingerOn(kbW, kbx * 2f - 1f, 1f - kby * 2f) && reachAt(kbW);
        }

        float[] o = new float[2];
        Win target = null, gripWin = null, barWin = null;
        int barReg = -1;
        nearWin = null;
        // 手一靠近标题栏原来待的地方就先把它亮回来，否则收起来以后就再也点不到它了
        if (dragWin == null && !mpOn) {
            java.util.List<Win> z0 = zOrder();
            for (int i = z0.size() - 1; i >= 0; i--) {
                Win w0 = z0.get(i);
                if (shown(w0) && !w0.ghost && !w0.noBar && hitBarGeo(w0, cnx, cny, o)) w0.actT = nowMs;
            }
        }
        final java.util.List<Win> z = zOrder();
        if (dragWin == null && !mpOn) {
            for (int i = z.size() - 1; i >= 0; i--) {                    // the one drawn last is in front (the menu is drawn on top of everything, so it is hit first too)
                Win w = z.get(i);
                if (barOn(w) && hitBar(w, cnx, cny, o) && reachAt(w)) { int rg = barRegion(o[0], o[1]); if (rg >= 0) { barWin = w; barReg = rg; break; } }
                if (!shown(w) || !hitWin(w, cnx, cny, o)) continue;
                if (!reachAt(w)) { if (nearWin == null && !w.ghost) nearWin = w; continue; }   // v4.2 手还没伸到这块板子上：它的表面不参与点击
                if (w.ghost) { target = w; break; }                       // a see-through window waiting for a click: it is hit anywhere
                if (w.c.inGrip(o[0], o[1])) { gripWin = w; break; }      // a bottom corner: pull it to resize
                if (w.c.covers(o[0], o[1])) { target = w; break; }
            }
        }
        // v3.236: the rim of a window: nothing else under the pointer, so see if it is just outside a window's edge (side = move) or corner (resize)
        // v4.7 眼睛当鼠标的最后一层：目标级滞回。眼睛的抖动落不到目标上——
        // 视线要在一个新目标上停住 260 毫秒才算真换了目标，已经锁上的目标即使视线抽到旁边也继续算它。
        // 这就是 Vision Pro 的 hover 吸附：指针可以抽，被指的那个东西不能抽。
        if (eyeOn) {
            if (target != eyeCand) { eyeCand = target; eyeCandT = nowMs; }
            if (target == eyeHover) eyeHoverT = nowMs;
            else if (eyeHover == null || !shown(eyeHover) || nowMs - eyeCandT > 260) { eyeHover = eyeCand; eyeHoverT = nowMs; }
            target = eyeHover;
        } else { eyeHover = null; eyeCand = null; }
        reachFar = touchMode && nearWin != null && target == null;
        if (target != null) { lastTarget = target; lastTargetT = nowMs; }
        if (target != hoverWin) { hoverWin = target; hoverT0 = nowMs; }
        if (touchMode && nowMs - reachDbgT > 800) {
            reachDbgT = nowMs;
            reachDbg = String.format(java.util.Locale.US, "伸手触摸 手%.0fcm 板%.0fcm（需%.0fcm）%s",
                    handM * 100f, panelD() * 100f, reachNeed * 100f,
                    reachGap > -0.06f ? "够到" : reachFar ? "够不到" : "");
        }
        Win edgeMove = null; edgeWin = null; edgeKind = 0;
        if (edgeGrab > 0 && dragWin == null && !mpOn && target == null && gripWin == null && barWin == null && !scRaw && !gameUp() && !kbTyping) {
            for (int i = z.size() - 1; i >= 0; i--) {
                Win w = z.get(i);
                if (!shown(w) || w.ghost || w.game || w.noBar || (w.c != null && w.c.locked())) continue;
                int k = edgeHit(w, cnx, cny);
                if (k > 0) { edgeWin = w; edgeKind = k; break; }
            }
            if (edgeKind >= 5) gripWin = edgeWin; else if (edgeKind >= 1) edgeMove = edgeWin;      // 边框和角现在归摄合管：捏住拖边框 = 搬窗口，捏住拖底角 = 改大小
        }
        if (edgeWin != null) edgeHovT = nowMs;
        if (fistGrabOn && edgeWin != null && gripWin == edgeWin) { edgeMove = edgeWin; gripWin = null; }          // a fist only moves a window, it never resizes it (a corner taken with a fist is just a hold on the window)
        if (edgeWin != null) { edgeShow = edgeWin; edgeShowKind = edgeKind; edgeTgt = 1f; }
        else if (dragWin != null && dragEdgeKind > 0) { edgeShow = dragWin; edgeShowKind = dragEdgeKind; edgeTgt = 1f; }
        else edgeTgt = 0f;
        barHovWin = barWin; barHovIdx = barWin != null ? barReg : -1;
        // v3.29x: two hands, two fingers on a phone: pull the two index fingertips apart and the window under the pointer grows, bring them
        // together and it shrinks. The pose is read the way hand tracking reads it everywhere else: how straight each index finger is (its tip 8
        // against its own knuckle 5, in palm lengths, so turning the hand away from the camera does not fake it) and how far the two tips are apart,
        // also in palm lengths, so leaning in does not fake a zoom. Going in and coming out use different thresholds and a short hold: one shaky
        // frame is not a pose, and a model that blinks for a moment does not end the zoom. The scale hangs off the gap measured when the pulling
        // began and is never re-based on the way, so tracker noise cannot pile up into drift.
        {
            // a finger on the keys takes the hands: a zoom that was already running ends here, and a new one cannot start
            if (kbTyping && zOn) { zOn = false; zLock = nowMs + 240; if (twoDrag) endDrag(); zWin = null; zRel = 0; zD0 = 0f; }
            final float[] dd = disp;
            final boolean both = dd != null && dd.length >= 127 && dd[0] >= 2f;
            boolean zp = false;
            float zD = 0f, e0 = 0f, e1 = 0f, q0 = 9f, q1 = 9f, zmx = 0f, zmy = 0f, gapPx = 0f;
            if (twoHandZoom && both && !scRaw && !mpOn && pmFade < 0.05f && (dragWin == null || twoDrag) && !kbTyping) {
                e0 = extAt(dd, 1, ar); e1 = extAt(dd, 64, ar);
                q0 = pinchAt(dd, 1, ar); q1 = pinchAt(dd, 64, ar);
                final float palm = (palmAt(dd, 1, ar) + palmAt(dd, 64, ar)) * 0.5f;
                final float x0 = dd[1 + 8 * 3], y0 = dd[1 + 8 * 3 + 1], x1 = dd[64 + 8 * 3], y1 = dd[64 + 8 * 3 + 1];
                gapPx = (float) Math.hypot((x0 - x1) * ar, y0 - y1);
                if (palm > 1e-4f) zD = gapPx / palm;
                zmx = (x0 + x1) * 0.5f; zmy = (y0 + y1) * 0.5f;
                // 捏住 / 松开 各走各的门槛（滞回）：捏到 0.30 算捏住，要放到 0.45 才算松开，中间那段保持原状态。
                // 追踪器抖一下不会让缩放忽开忽关——"放大了缩不回去"的感觉就是从这种翻转来的。
                zq0 = zq0 ? q0 < 0.62f : q0 < 0.46f;
                zq1 = zq1 ? q1 < 0.62f : q1 < 0.46f;
                zp = true;
            } else { zq0 = false; zq1 = false; }
            final long dtZ = zLastT == 0 ? 16 : Math.max(1, Math.min(60, nowMs - zLastT));
            zLastT = nowMs;
            // 两只手都得真捏住，缩放才成立。只要求「两只手在画面里」等于把这个动作绑在了一段随时都在的姿势上：
            // 手一松一合，窗口就跟着变，而双手点击那套加速(下面 bothNow)永远拿不到手——这就是「很容易误触」。
            final boolean zq = zq0 && zq1;
            final boolean poseOn = zp && zq && zD > 0.55f && zD < 8.0f;
            final boolean poseOff = !zp || !zq || zD < 0.35f || zD > 10f;
            zBothPrev = zOn;
            if (!zOn) {
                zArm = (poseOn && nowMs >= zLock) ? (zArm == 0 ? nowMs : zArm) : 0;
                if (zArm != 0 && nowMs - zArm >= 90) { zD0 = 0f; zOn = true; zArm = 0; zRel = 0; zMove = false; zPrevD = 0f; }      // held a moment: a pose, not a flinch
            } else {
                zRel = poseOff ? (zRel == 0 ? nowMs : zRel) : 0;
                if (zRel != 0 && nowMs - zRel >= 70) {                   // 松手就走，只要挺过一次丢帧，不留僵死期
                    zOn = false; zLock = nowMs + 80; if (twoDrag) endDrag();
                    zWin = null; zRel = 0; zD0 = 0f;
                }
            }
            zp = zOn;
            if (zp) {
                Win zw = zWin != null ? zWin : (dragWin != null ? dragWin : (target != null && !target.ghost ? target : null));
                if (zw == null) {          // nothing under the pointer: the window the eyes are looking straight at is the one the two hands are pulling
                    float[] oo = new float[2];
                    for (int i = z.size() - 1; i >= 0; i--) {
                        Win w = z.get(i);
                        if (!shown(w) || w.ghost) continue;
                        if (hitWin(w, 0f, 0f, oo)) { zw = w; break; }
                    }
                }
                if (zw == null) { zOn = false; zLock = nowMs + 80; zWin = null; zD0 = 0f; }
                else if (zD0 <= 0f) {
                    // 姿势认下来的这一帧记下全部基线：手间距、两手中点、指针角度。之后整段动作只跟它比，
                    // 途中绝不重新采样 —— 追踪器的噪声才不会一点点累成大漂移。
                    zDs = zD; zD0 = zD; zPrevD = zD; zS0 = zw.scale; zGapPx = Math.max(0.06f, gapPx);
                    zM0x = zmx; zM0y = zmy; zRay0 = rayYaw; zPitch0 = rayPitch;
                    zWin = zw;
                }
                else {
                    final float kg = 1f - (float) Math.exp(-dtZ / 70f);
                    zDs += (zD - zDs) * kg;                       // the gap over ~70 ms, so a shaking tracker is not a shaking window
                    final float gapRel = Math.abs(zDs / Math.max(1e-3f, zD0) - 1f);                    // 两手分合了多少（缩放信号）
                    final float midRel = (float) Math.hypot(zmx - zM0x, zmy - zM0y) / zGapPx;            // 两手一起挪了多少个手间距（搬动信号）
                    // 两只手同向同步扒拉 = 搬窗口，两手分合 = 缩放。两个信号比相对强度，谁明显更大听谁的；
                    // 选定了就锁到底，不会拖到一半忽然变成缩放（那正是"东西自己弹回去"的感觉）。
                    if (!zMove && twoHandDrag && midRel > 0.30f && midRel > gapRel * 1.6f
                            && zw.rot != null && !Float.isNaN(zw.yawA) && !Float.isNaN(zw.pitchA)) {
                        dragWin = zw; twoDrag = true; resizing = false; dragEdgeKind = 0; dragMoveOnly = false;
                        dgYaw0 = zRay0; dgPitch0 = zPitch0;
                        zw.dragYawOff = zw.yawA - zRay0; zw.dragPitchOff = zw.pitchA - zPitch0;
                        zw.dragS0 = zw.scale; zw.dragSize0 = Math.max(1e-3f, sizeEma); zw.dragD0 = zw.dist; dragT0 = nowMs;
                        zw.c.setDragging(true);
                        wins.remove(zw); wins.add(zw);
                        zMove = true;
                    }
                    if (zMove) {
                        if (dragWin == zw) {                          // 窗口跟着两手中点走：往哪扒拉，它往哪去
                            rayYaw = zRay0 + (float) Math.toDegrees(Math.atan((zmx - zM0x) * 2f * tanHc));
                            rayPitch = zPitch0 + (float) Math.toDegrees(Math.atan((zM0y - zmy) * 2f * tanVc));
                        }
                    } else if (zPrevD > 1e-4f) {
                        // 增量式：只看这一帧的手间距比上一帧变了多少，变了多少就把窗口改多少。
                        // 不拿"开始那一刻的间距"当基准 —— 手已经张到极限时那条基准算不出"再往里靠"，
                        // 那就是"放大了缩不回去"。增量式没有这个问题：手往哪动、窗口往哪走，随时能反向。
                        final float zr = zDs / zPrevD;
                        final float dr = zr - 1f;
                        final float dead = 0.012f;                             // 1.2% 以内不动：追踪器的呼吸
                        final float amt = dr > dead ? dr - dead : (dr < -dead ? dr + dead : 0f);
                        if (amt != 0f) {
                            final float step = zw.scale * 0.08f;               // 一帧最多变 8%：一帧坏数据跳不动这个窗口
                            float ns = zw.scale * (1f + amt * 1.8f);
                            ns = Math.max(zw.scale - step, Math.min(zw.scale + step, ns));
                            zw.scale = Math.max(0.35f, Math.min(SCALE_MAX, ns));
                            // 缩放结果必须成为它的"标准尺寸"，否则重新居中/开菜单时会被 wantScale 盖回去
                            zw.wantScale = zw.scale; zw.svScale = zw.scale; zw.shrunk = false; zw.userPlaced = true;
                        }
                        zWin = zw;
                    }
                    zPrevD = zDs;
                }
            }
            zDbg = !twoHandZoom ? "" : String.format(java.util.Locale.US, "双手：%s | 捏合 %s/%s 距离 %s 掌 | 中点挪 %s 掌",
                    zOn ? (zMove ? "搬窗口" : "缩放") : poseOn ? "摆姿势…" : !both ? "只有一只手" : !zq ? "两手没都捏住" : "手间距超范围",
                    both ? String.format(java.util.Locale.US, "%.2f", q0) : "-", both ? String.format(java.util.Locale.US, "%.2f", q1) : "-",
                    both ? String.format(java.util.Locale.US, "%.2f", zD) : "-",
                    both ? String.format(java.util.Locale.US, "%.2f", (float) Math.hypot(zmx - zM0x, zmy - zM0y) / zGapPx) : "-");
        }
        // v3.26x: REST TO CLICK. The pointer stays on a thing and does not move: after dwellS seconds that is a click. This is the only way anything
        // gets clicked while it is on, so scrolling / carrying a window / opening the menu can no longer be mistaken for a click. It fires once and then
        // waits until the pointer has left the thing (otherwise a pointer resting on a button would click it again and again).
        dwellFire = false;
        {
            final boolean dTgt = target != null || gripWin != null || (barWin != null && barReg >= 0 && barReg < 6);
            final boolean dOk = dwellClick && !relAim && !gazeAim && curOk && !scRaw && !pinching && dragWin == null && !mpOn && !zOn && dTgt && !kbTyping;
            // the keyboard is a panel of small keys: resting on one counts sooner (typing a letter at a time should not take a whole second)
            if (!dOk) { dwellT0 = 0; dwellProg = 0; dwellAx = cnx; dwellAy = cny; }
            else {
                // v3.27x: both hands in view means the click is meant, so it needs a quarter of the wait (not while the hands are zooming)
                final boolean bothNow = disp != null && disp.length >= 127 && disp[0] >= 2f && !zOn && !(target != null && target.lowDock);      // (not on the keyboard: its keys are small and close)
                final float dBase = (target != null && target.lowDock) ? Math.min(dwellS, 0.55f) : dwellS;
                final float dNeed = bothNow ? Math.max(0.18f, dBase * 0.22f) : dBase;
                // v3.28x: the count goes on while the hand merely wobbles. The pointer is measured from where it stood when the count began, not
                // from the picture before: a resting hand is never perfectly still, and a hand that is asked to be still is a hand that cannot click.
                final float mv = (float) Math.hypot(cnx - dwellAx, cny - dwellAy);
                if (dwellT0 == 0 || mv > 0.075f) { dwellT0 = nowMs; dwellProg = 0; dwellAx = cnx; dwellAy = cny; }   // a hand that goes elsewhere starts the count again
                else if (nowMs - dwellFireT < 600) { dwellT0 = 0; dwellProg = 0; }                 // that click just happened: a short rest before the same place may do it again
                else {
                    dwellAx += (cnx - dwellAx) * 0.05f; dwellAy += (cny - dwellAy) * 0.05f;        // a slow drift is still resting
                    dwellProg = Math.min(1f, (nowMs - dwellT0) / Math.max(200f, dNeed * 1000f));
                    if (dwellProg >= 1f) { dwellFire = true; dwellFireT = nowMs; dwellT0 = 0; dwellProg = 0; }
                }
            }
        }
        dwellNowF = dwellFire || nowMs - dwellFireT < 60;
        // v3.253: one buzz when the click really landed on something (a window, its bar, a corner or its rim), and nothing at all while the two-finger scroll is up.
        // The hand then knows it worked without looking away; and a scroll can no longer fire a click it was never meant to fire.
        if (!scRaw && clickEdge && (target != null || gripWin != null || (barWin != null && barReg >= 0))) tap();
        if (scrollOn && !kbTyping) {
            // the scroll belongs to the window the pointer was on when it began; once the pointer leaves it, the scroll is over for good (the pose has to be let go of and made again)
            if (scrollWin == null) { if (target != null && !target.ghost) scrollWin = target; else scLost = true; }
            else if (scrollOut(scrollWin)) scLost = true;
            if (scrollWin != null) scrollWin.actT = nowMs;                  // 正在滚 = 还在用：工具栏不要在这时插进来
            if (scLost) { scrollOn = false; scRaw = false; scrollWin = null; }
        } else scrollWin = null;
        if (dragWin != null) dragWin.actT = nowMs;
        if (dragWin == null && (target != null || gripWin != null || (barWin != null && barReg >= 0 && barReg < 6))) hovT = nowMs;      // v3.233: the pointer is on something that can be clicked / grabbed
        if (barWin != null && !scRaw && !fistGrabOn && clickEdge && barReg >= 0 && barReg < 6) { holdPop(cnx, cny, false); barAct(barWin, barReg); barWin.actT = nowMs; }
        gripHot = gripWin != null || (dragWin != null && resizing);
        // OK sign (thumb and index in a ring, the other three fingers stretched out) held for a moment over empty space:
        // all windows go back to the standard places and sizes
        {
            boolean ext = true;
            int[] tp = {12, 16, 20}, pp = {10, 14, 18};
            for (int q = 0; q < 3; q++) {
                float dt = (float) Math.hypot((r[1 + tp[q] * 3] - wx) * ar, r[1 + tp[q] * 3 + 1] - wy);
                float dp = (float) Math.hypot((r[1 + pp[q] * 3] - wx) * ar, r[1 + pp[q] * 3 + 1] - wy);
                if (!(dt > dp * 1.12f)) ext = false;
            }
            if (pinching && ext && !scRaw && target == null && gripWin == null && dragWin == null && !mpOn && !notTheLeftOne()) {     // 回中也只认左手
                if (okT0 == 0) okT0 = nowMs;
                okProg = Math.min(1f, (nowMs - okT0) / 1500f);
                if (okProg >= 1f && !okDone) { okDone = true; recenter = true; holdPop(cnx, cny, true); }     // 只回中：大小留着
            } else { okT0 = 0; okProg = 0; if (!pinching) okDone = false; }
        }
        if (target != null && target.ghost && !scRaw && clickEdge) {      // the confirming click: it opens for real
            target.ghost = false; target.confT0 = System.nanoTime(); holdPop(cnx, cny, false);
        }
        if (gripWin != null && fistGrabOn && dragWin == null && !scRaw) {
            if (motion != null && motion.enabled) rebase(gripWin, sux, suy, suz);
            dragWin = gripWin; resizing = true; dragEdgeKind = edgeWin == gripWin ? edgeKind : 0;
            dnx = tnx; dny = tny;
            rayYaw = (float) Math.toDegrees(Math.atan(dnx * tanHc)); rayPitch = (float) Math.toDegrees(Math.atan(dny * tanVc));
            rsD0 = Math.max(3f, (float) Math.hypot(rayYaw - gripWin.yawA, rayPitch - gripWin.pitchA));
            gripWin.dragS0 = gripWin.scale;
            gripWin.c.setDragging(true);
            wins.remove(gripWin); wins.add(gripWin);
        }
        // 捏住落在窗口上，先当“点击”对待：手真的移动超过 slop（2.4°）才把窗口交出去。手指合拢本身就会让指针偏一两度，
        // 所以按下那一帧就抓，会把每一次想点击都变成拖走整个窗口。
        if (clickEdge && dragWin == null && !scRaw && !zOn && !kbTyping) {
            Win pw = (gripWin != null) ? gripWin : ((barWin != null && barReg == 6) ? barWin : edgeMove);
            if (pw != null) { pendWin = pw; pendYaw = rayYaw; pendPitch = rayPitch; pendHX = tnx; pendHY = tny; }
        }
        // 点谁谁上来：后点的那块窗口压在先点的上面，不用再找办法把被压住的窗口翻出来
        if (clickEdge && target != null && !target.ghost) toFront(target);
        if (pendWin != null) {
            if (!pinching || dragWin != null || scRaw || zOn || kbTyping) pendWin = null;
            else {
                // 凝视模式下 rayYaw 恒为 0（指针钉在正中），拿它判“手移开了没有”永远为假：把手和角落都拖不起来。
                // 拖拽这个动作本来就是手的事，所以瞄准锁定时改用手的位移判。
                final boolean go = (gazeAim || eyeAim)
                        ? Math.max(Math.abs(tnx - pendHX), Math.abs(tny - pendHY)) > 0.055f
                        : Math.max(Math.abs(rayYaw - pendYaw), Math.abs(rayPitch - pendPitch)) > GRAB_SLOP;
                if (go) { startGrab(pendWin, 0, false, tnx, tny, nowMs); pendWin = null; }
            }
        }
        if (dragWin != null && resizing && (pinching || fistGrabOn)) {                 // the corner follows the hand: size = distance from the window centre
            float rd = (float) Math.hypot(rayYaw - dragWin.yawA, rayPitch - dragWin.pitchA);
            float tg = Math.max(0.5f, Math.min(2.5f, dragWin.dragS0 * rd / rsD0));
            dragWin.scale += (tg - dragWin.scale) * 0.3f;
        }
        if (dragWin != null && !resizing && pinching && !dragMoveOnly && nowMs - dragT0 > 180) {
            // push / pull: the hand coming closer to the camera brings the window closer, the hand going away pushes it away.
            // Small changes are ignored (soft dead zone) and it moves gently, so it does not stutter or run away.
            float lr = (float) Math.log(Math.max(1e-3f, sizeEma) / dragWin.dragSize0);
            float f = lr > 0.04f ? lr - 0.04f : (lr < -0.04f ? lr + 0.04f : 0f);
            float tgD = Math.max(0.5f, Math.min(Math.max(6f, dragWin.dragD0), dragWin.dragD0 * (float) Math.exp(-2.8f * f)));
            dragWin.dist += (tgD - dragWin.dist) * 0.25f;
        }
        // let go only when the pinch has been open for a moment (one bad detection must not drop the window)
        if (dragWin != null && !twoDrag && !pinching && !fistGrabOn && nowMs - lastPinchT > 260) endDrag();
        prevPinch = pinching;
        prevFistGrab = fistGrabOn;
        gDbg = String.format(java.util.Locale.US, "手势：撚合=%b 3D=%.2f 2D=%.2f 拖动=%s 挂起=%s 目标=%s 把手=%d 抓握=%s 缩放=%b 双拖=%b 滚动=%b 锁定=%d",
                pinching, ratioF, ratio2F, dragWin == null ? "-" : (resizing ? "改大小" : (twoDrag ? "双手搬" : (dragEdgeKind > 0 ? "边缘" : (dragMoveOnly ? "只移" : "本体")))),
                pendWin == null ? "-" : "等移动", target == null ? "-" : (target.ghost ? "虚影" : "窗口"),
                barReg, fistGrabOn ? "抓住" : (fistNowG ? String.format(java.util.Locale.US, "攒 %.0fms", (float) (nowMs - fistHoldT)) : "否"), zOn, twoDrag, scrollOn, gLock)
                + (touchMode ? " | " + reachDbg : " | 伸手触摸关")
                + (relAim && !eyeOn ? String.format(java.util.Locale.US, " | 手当鼠标 指针%.2f,%.2f 目标%s", cnx, cny, target == null ? "无" : "有") : "")
                + (eyeAim ? " | " + (eye == null ? "眼睛未启动" : eye.dbg + (eye.faceOk ? "" : " 没看到脸") + (target == null ? " 目标无" : " 目标有") + String.format(java.util.Locale.US, " 指针%.3f,%.3f", eyePx, eyePy)) : "");
        // 一行话讲清「现在认出了什么」。手势判断不解释给人看，人就只能靠猜——猜错时还以为是自己手不对。
        final int nHand = (disp != null && disp.length >= 1 && disp[0] >= 1f) ? Math.min(2, (int) disp[0]) : 0;
        gestShort = (nHand == 0 ? "✋ 没看到手"
                : (nHand >= 2 ? "✋✋ 双手" : "✋ 单手") + "  ·  "
                  + (dragWin != null ? (resizing ? "调整大小" : twoDrag ? "双手搬窗" : "拖动窗口")
                     : gzScrolling ? "翻页"
                     : pinching ? "捏住"
                     : pendWin != null ? "按住（移动就拖）"
                     : "松开")
                   + (target == null ? "" : (target.lowDock ? "  → 键盘" : target.ghost ? "  → 虚影" : "  → 窗口"))
                    + "  ·  3D手 " + (h3.mode > 0 ? Nv3DHands.STYLE_N[Math.max(0, Math.min(Nv3DHands.STYLE_N.length - 1, h3.style))]
                     + (h3.gripOf(0) > 0.08f ? String.format(java.util.Locale.US, " 握%2d%%", Math.round(h3.gripOf(0) * 100)) : " 张开") : "关"));
        if (!h3.err.isEmpty()) gestShort = "⚠ 3D手 " + h3.err;
        if (gLock != 0 && !pinching && !scrollOn && nowMs - gLockT > 300) gLock = 0;      // both are gone: the hand is free again

        final float[] so = new float[2];
        // v4.0 gazing: the reticle stands still, so a page can no longer be dragged by the pointer running down it. While the hand is
        // pinched on a window the paper follows the HAND: lift it and the page runs on, lower it and it comes back. Pinching and then
        // holding still is a click, not a scroll — the paper only starts following once the hand has really travelled (gzY0 = where the pinch landed).
        Win gzWin = null;
        {   // 捏住 + 手上下移动 = 翻页。所有模式都这样，不再要求摆出“两指并拢手掌摊平”的手型——那个姿势
            // 和捏合在几何上高度重叠，两者只能靠时序打呛，谁先稳住谁抢到，这就是手一抖内容就乱跳的根源。
            if (pinching && !gzWasPinch) {
                // 松手后 420ms 内再捏在同一块板子上 = 接着滑。手在镜头前能走的距离就这么点，滑一整屏往往要分两三次，
                // 每次都从原点重来内容就会往回跳一下。visionOS 上松手再抓是连着的，它没有这个跳。
                final boolean resume = gzWin0 != null && gzRelT != 0 && nowMs - gzRelT <= 420 && (target == null || target == gzWin0);
                if (!resume) { gzY0 = kyn; gzAcc = 0f; gzBase = 0f; gzScrolling = false;
                // 捏住的那一刻就把窗口钉死。指针只是手的影子：手往下滑，指针自然跟着往下走，走出窗口边界，
                // 于是 target 变成 null、滚动当场断掉——这就是“滑一下就没感觉”的一半原因。
                gzWin0 = (target != null && !target.ghost && dragWin == null) ? target : null; }
                gzPrevKyn = kyn; gzRelT = 0; gzT0 = nowMs;
            }
            // 合手指这个动作本身会把掌心点往上带 2~3% 画面高，那一段只跟不积：以前一捏就先滑一截，感觉像页面自己窜了一下
            if (pinching) { if (nowMs - gzT0 >= 120) gzAcc += kyn - gzPrevKyn; gzPrevKyn = kyn; }
            // 阈值只管“算不算滚动”，不从位移里扣：起滚那一帧从 gzBase 起算，内容才从手抓住的地方接着走。
            // 以前直接拿 gzAcc 当位移，越过 0.030 的那一刻内容先自己跳了 8% 的页高。
            if (pinching && !gzScrolling && Math.abs(gzAcc) > 0.045f) { gzScrolling = true; gzBase = gzAcc; }
            if (!pinching) { if (gzScrolling) gzRelT = nowMs; gzScrolling = false; if (gzRelT != 0 && nowMs - gzRelT > 420) gzWin0 = null; }
            gzWasPinch = pinching;
            if (pinching && gzScrolling && dragWin == null && gzWin0 != null) gzWin = gzWin0;
        }
        final boolean sv = gzWin != null || (scrollOn && scrollWin != null && hitWinFree(scrollWin, cnx, cny, so));
        if (gzWin != null) {
            android.graphics.Bitmap gb = gzWin.c.bitmap();
            if (gb != null && gb.getHeight() > 0) {
                final float tgt = (0.5f + (gzAcc - gzBase) * Math.max(0.3f, Math.min(6f, gazeScrollSpd))) * gb.getHeight();
                // v4.1: 手模型只出 15~30Hz，直接拿它当滚动位置，页面就是一格一格跳的。
                // 每一帧往目标推一步，MOVE 事件变成 60Hz 的连续流；手停住时自然收敛、不再抖。
                if (!scOutOn) { scOutOn = true; scOutY = tgt; scOutT = nowMs; scVel = 0f; }
                else {
                    final float dtc = Math.max(1f, Math.min(60f, nowMs - scOutT));
                    final float prev = scOutY;
                    scOutY += (tgt - scOutY) * (1f - (float) Math.exp(-dtc / 18f));
                    scVel = (scOutY - prev) / dtc * 1000f;          // 像素/秒：松手那一刻用它接惯性
                    scOutT = nowMs;
                }
                so[0] = o[0]; so[1] = scOutY;
            }
            else gzWin = null;
        }
        if (gzWin == null) { scOutOn = false; scVel = 0f; }
        // The keyboard is the one place both hands may work at once: each finger has its own key, so a sentence is typed
        // with two thumbs the way it is on a phone. It also hears only a real pinch — a hand merely resting on a key,
        // which elsewhere counts as a click, must never type by itself.
        final NvKeyboard kbT = (target != null && target.c instanceof NvKeyboard) ? (NvKeyboard) target.c : null;
        final float[] o2 = new float[2];
        boolean kb2ok = false, kb2press = false;
        if (kbT != null && disp != null && disp.length >= 127 && disp[0] >= 2f) {
            float hx1 = disp[64 + 8 * 3], hy1 = disp[64 + 8 * 3 + 1];
            if (rot180) { hx1 = 1f - hx1; hy1 = 1f - hy1; }
            kb2press = pinchAt(disp, 64, ar) < 0.40f;
            kb2ok = hitWin(target, hx1 * 2f - 1f, 1f - hy1 * 2f, o2);
        }
        // 指针刚扫到目标就捏上的那一捏不算点击：手是扫过去的，不是指着它。停住 100ms 之后捏合才作数。
        final boolean hoverSettled = target != null && hoverWin == target && nowMs - hoverT0 >= HOVER_MS;
        for (Win w : wins) {
            if (!shown(w)) continue;
            final boolean sc = w == gzWin || (scrollOn && w == scrollWin);
            // The keyboard hears the pinch and nothing else. A pointing index with the other fingers folded reads as a
            // "poke", and that is exactly the shape a hand makes while typing — feeding that in typed every key the
            // finger passed over. Pressing a key is a pinch; the finger merely being above the board is not a press.
            if (!sc && w == target && dragWin == null && !w.ghost) w.c.update(true, o[0], o[1], press && hoverSettled);
            // 目标在“够到 / 够不到”的边界上闪一下时，不能把“手指松开了”传给它：内容层一看到 pinch=false 就以为手松了，
            // 下一次捏合又成了新的一轮点击——一秒抖出好几次点击就是这么来的。保持按下、不给坐标就行。
            else if (w == lastTarget && press && nowMs - lastTargetT < 320) w.c.update(false, o[0], o[1], true);
            else w.c.update(false, 0, 0, false);
            if (kbT != null && w == target && dragWin == null) kbT.updateSecond(kb2ok, o2[0], o2[1], kb2press);
            w.c.scroll(sc, sc && sv, so[0], so[1]);
        }
    }

    /**
     * 物体框：模型在相机原图上给 0..1 的坐标，这里换成画面像素。相机画面在屏幕上可能整个翻了 180°（shader 里的 rf），
     * 所以先跟着翻一次，否则框会落在东西的对角线上。
     */
    // ---- 物体标签：类别中文名 + 置信度压在框里，眼睛不用离开东西去看底栏 ----
    private static final int LBL_MAX = 12, LBL_LH = 40, LBL_W = 512, LBL_H = 256;
    private int progTxt = 0, lblTex = 0;
    private String lblKey = "\u0000";
    private android.graphics.Bitmap lblBmp;
    private android.graphics.Canvas lblCv;
    private android.graphics.Paint lblPaint, lblBg;
    private final android.graphics.RectF lblRf = new android.graphics.RectF();
    private FloatBuffer lblBuf;
    private final String[] lbTxt = new String[LBL_MAX];
    private final float[] lbBox = new float[LBL_MAX * 4];      // l, t, r, d —— scene 像素，t 在上（数值更大）
    private final float[] lbUV = new float[LBL_MAX * 4];
    private final float[] lbPxW = new float[LBL_MAX];
    private int lbN = 0;

    private void drawObjBoxes() {
        lbN = 0;
        if (cam == null || !cam.objOn) return;
        NvObjects o = cam.objects;
        NvObjects.Obj[] list = o.found;
        if (list == null || list.length == 0) return;
        final long now = System.currentTimeMillis();
        final long age = now - o.foundT;
        if (age > 1600) return;                                     // 东西已经挪了，旧框不要挂在那儿
        final float u = sceneH / 540f;
        final float hw = sceneW / 2f * camScale, hh = sceneH / 2f * camScale;
        final float al = 1f - Math.min(1f, age / 1600f) * 0.7f;      // 旧一点就淡一点：眼睛能分出“刚看到的”和“上次的”
        final float lw = Math.max(1.3f, 2.1f * u);
        int drew = 0;
        for (NvObjects.Obj b : list) {
            if (b == null || b.s < 0.25f) continue;
            if (drew++ >= 16) break;                                  // 上限大了才装得下满屋子东西：原先只画 6 个，第 7 个永远上不了屏
            // 确定到什么程度：颜色从青（能看出个大概）到亮白蓝（很清楚），框下的短杠长短跟着分数走 —— 不用读字就知道该信几分
            final float cf = Math.max(0f, Math.min(1f, (b.s - 0.25f) / 0.55f));
            final float cr = 0.30f + 0.45f * cf, cg = 0.88f + 0.12f * cf, cb = 1f;
            float x0 = b.x, y0 = b.y, x1 = b.x + b.w, y1 = b.y + b.h;
            if (rot180) {
                final float tx = 1f - x0; x0 = 1f - x1; x1 = tx;
                final float ty = 1f - y0; y0 = 1f - y1; y1 = ty;
            }
            final float sx0 = (x0 * 2f - 1f) * hw, sx1 = (x1 * 2f - 1f) * hw;
            // 场景坐标的 y 向上为正（drawSkeleton 就是这么换算的）。模型给的是图像坐标（原点左上），y0 是框的上边，
            // 所以必须是 (1 - y*2)。翻错这一下，整个框会跑到上下颠倒的那一半去 —— 看着就像「认不准」。
            final float sy0 = (1f - y0 * 2f) * hh, sy1 = (1f - y1 * 2f) * hh;
            final float bw = sx1 - sx0, bh = sy0 - sy1;                // sy0 在上，数值更大
            if (bw < 5f * u || bh < 5f * u) continue;                  // 太小的框看着像噪点
            final float cw = Math.min(bw, bh) * 0.24f;
            final float l = sx0, r = sx1, t = sy0, d = sy1;
            aaFade = 0.35f * al; aaBegin();
            aaSeg(l, t, r, t, lw * 2.6f); aaSeg(l, d, r, d, lw * 2.6f);
            aaSeg(l, t, l, d, lw * 2.6f); aaSeg(r, t, r, d, lw * 2.6f);
            aaFlush(0.10f, 0.62f, 0.86f);
            aaFade = 0.95f * al; aaBegin();
            aaSeg(l, t, l + cw, t, lw); aaSeg(l, t, l, t + cw, lw);
            aaSeg(r, t, r - cw, t, lw); aaSeg(r, t, r, t + cw, lw);
            aaSeg(l, d, l + cw, d, lw); aaSeg(l, d, l, d - cw, lw);
            aaSeg(r, d, r - cw, d, lw); aaSeg(r, d, r, d - cw, lw);
            aaFlush(cr, cg, cb);
            // 置信度短杠：框的左下角往下一点，长短就是分数本身（满分才画满整条框宽）
            final float by = d - 3f * u, bw2 = (r - l) * Math.max(0f, Math.min(1f, b.s));
            aaFade = 0.28f * al; aaBegin();
            aaSeg(l, by, r, by, lw * 0.9f); aaFlush(0.35f, 0.55f, 0.68f);
            aaFade = 0.90f * al; aaBegin();
            aaSeg(l, by, l + bw2, by, lw * 2.1f); aaFlush(cr, cg, cb);
            if (lbN < LBL_MAX) {                                     // 名字和分数压在这个框里：一眼就知道框住的是什么
                lbTxt[lbN] = NvObjects.cn(b.n) + " " + Math.round(b.s * 100f) + "%";
                lbBox[lbN * 4] = l; lbBox[lbN * 4 + 1] = t; lbBox[lbN * 4 + 2] = r; lbBox[lbN * 4 + 3] = d;
                lbN++;
            }
        }
        aaFade = 1f;
        drawObjLabels(al);
    }

    /**
     * 标签：框里写「杯子 72%」。GL 里没有字体，中文只能先用 Canvas 画进一张小图，再当纹理贴在框的内侧。
     * 内容是「看一眼」才变一次，所以按文字做缓存，同样的话不重复画也不重复上传。
     */
    private void drawObjLabels(float al) {
        if (lbN == 0 || progTxt == 0) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lbN; i++) sb.append(lbTxt[i]).append('\u0001');
        final String key = sb.toString();
        if (lblBuf == null) lblBuf = fb(LBL_MAX * 6 * 4);
        final boolean fresh = lblCv == null || !key.equals(lblKey);
        if (fresh) paintLabelAtlas(key);
        if (lblTex == 0) {
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            lblTex = t[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lblTex);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, lblBmp, 0);
        } else if (fresh) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lblTex);
            android.opengl.GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, lblBmp);
        }
        final float cxs = sceneW / 2f, cys = sceneH / 2f, u = sceneH / 540f;
        lblBuf.clear();
        int n = 0;
        for (int i = 0; i < lbN; i++) {
            final float l = lbBox[i * 4], t = lbBox[i * 4 + 1], r = lbBox[i * 4 + 2], d = lbBox[i * 4 + 3];
            float k = 23f * u / 26f;                                 // 26px 的字在屏幕上该有多大
            float w = lbPxW[i] * k, hgt = LBL_LH * k;
            final float maxH = (t - d) * 0.42f;                      // 标签最多占框高的四成：别把框住的东西盖住
            if (hgt > maxH) { final float s2 = maxH / hgt; k *= s2; w *= s2; hgt *= s2; }
            if (hgt < 7f * u) continue;                              // 框太小就不写字，框本身已经说明了
            final float x0 = l + 1.5f * u, y1 = t - 1.5f * u;        // 贴框的内侧左上角
            final float x1 = x0 + w, y0 = y1 - hgt;
            final float u0 = lbUV[i * 4], v0 = lbUV[i * 4 + 1], u1 = lbUV[i * 4 + 2], v1 = lbUV[i * 4 + 3];
            final float ax = x0 / cxs, bx = x1 / cxs, ay = y0 / cys, by = y1 / cys;
            lblBuf.put(ax).put(by).put(u0).put(v0);
            lblBuf.put(ax).put(ay).put(u0).put(v1);
            lblBuf.put(bx).put(by).put(u1).put(v0);
            lblBuf.put(bx).put(by).put(u1).put(v0);
            lblBuf.put(ax).put(ay).put(u0).put(v1);
            lblBuf.put(bx).put(ay).put(u1).put(v1);
            n += 6;
        }
        lbN = 0;
        if (n == 0) return;
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glUseProgram(progTxt);
        final int ap = attr(progTxt, "p", 0), at = attr(progTxt, "t", 1);
        GLES20.glEnableVertexAttribArray(ap);
        GLES20.glEnableVertexAttribArray(at);
        lblBuf.position(0);
        GLES20.glVertexAttribPointer(ap, 2, GLES20.GL_FLOAT, false, 16, lblBuf);
        lblBuf.position(2);
        GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 16, lblBuf);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lblTex);
        GLES20.glUniform1i(ul(progTxt, "tex"), 0);
        GLES20.glUniform1f(ul(progTxt, "al"), 0.55f + 0.45f * al);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, n);
        GLES20.glDisableVertexAttribArray(ap);
        GLES20.glDisableVertexAttribArray(at);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    private void paintLabelAtlas(String key) {
        if (lblBmp == null) {
            lblBmp = android.graphics.Bitmap.createBitmap(LBL_W, LBL_H, android.graphics.Bitmap.Config.ARGB_8888);
            lblCv = new android.graphics.Canvas(lblBmp);
            lblPaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            lblBg = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        }
        lblCv.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
        lblPaint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        lblPaint.setTextSize(26f);
        lblBg.setColor(0xFF06111A);
        lblBg.setAlpha(212);
        float y = 0f;
        for (int i = 0; i < lbN; i++) {
            final String s = lbTxt[i];
            final float w = Math.min(LBL_W - 4f, lblPaint.measureText(s) + 22f);
            lblRf.set(2f, y + 2f, 2f + w, y + LBL_LH - 2f);
            lblCv.drawRoundRect(lblRf, 10f, 10f, lblBg);
            lblPaint.setColor(0xFFFFFFFF);
            lblCv.drawText(s, 13f, y + LBL_LH * 0.5f + 9.5f, lblPaint);
            lbPxW[i] = 2f + w;
            lbUV[i * 4] = 2f / LBL_W;              lbUV[i * 4 + 1] = y / LBL_H;
            lbUV[i * 4 + 2] = (2f + w) / LBL_W;    lbUV[i * 4 + 3] = (y + LBL_LH) / LBL_H;
            y += LBL_LH;
        }
        lblKey = key;
    }

    private void drawCursor() {
        float u = sceneH / 540f;
        drawEdgeGlow();
        drawObjBoxes();                                              // 物体识别：四角瞄准框先画，手势徽章压在上面
        gestureHud();                                                // 动作徽章：现在在做哪个动作，一眼看得见
        // a small glass badge with three bars, one above the other, that light up from the top down while a gesture is held
        // (menu: thumb + middle finger; layout reset: OK sign). When all three are lit the badge pops and fades.
        drawPalmMenu();
        if (mpProg > 0f) drawHold(mpNx, mpNy, mpProg, false, 1f, 1f);
        if (okProg > 0f && curOk) drawHold(cnx, cny, okProg, true, 1f, 1f);
        if (ilyProg > 0f && ilyProg < 1f) drawHold(ilyNx, ilyNy, ilyProg, false, 1f, 1f);
        long pa0 = System.currentTimeMillis() - popT;
        if (popT != 0 && pa0 >= 0 && pa0 < 380) {
            float k = pa0 / 380f;
            drawHold(popX, popY, 1f, popOk, 1f + 0.55f * (1f - (1f - k) * (1f - k)), 1f - k);
        }
        if (!curOk || !anyVisible()) { cWasPress = false; cHov = 0f; cAppr = 0f; return; }
        float x = cnx * sceneW / 2f * camScale, y = cny * sceneH / 2f * camScale;
        // small and faint so it does not cover what you are pointing at. Like on Quest: the ring tightens as the fingers close,
        // the dot grows, and a soft ripple spreads from the point where the pinch landed.
        float[] ro = {8f, 12f, 18f}, ri = {2.6f, 4f, 6f}, fo = {0.55f, 0.7f, 1f};
        int cs = Math.max(0, Math.min(2, cursorSz));
        if (relAim) {
            // v4.1: the cursor drags its own recent path behind it — a thrown hand reads as a streak, a still hand as one point.
            float mv = (float) Math.hypot(x - trLastX, y - trLastY);
            trLastX = x; trLastY = y;
            if (mv > 0.55f * u) { trX[trI] = x; trY[trI] = y; trI = (trI + 1) % 14; if (trN < 14) trN++; }
            else if (trN > 0) trN--;                                              // stopped: the tail pulls back in
            for (int i2 = 1; i2 < trN; i2++) {
                int k2 = (trI - 1 - i2 + 28) % 14;
                float f = 1f - (float) i2 / 14f;
                float w2 = Math.max(0.5f, ro[cs] * 0.62f * f * f * u);
                aaFade = 0.30f * f * f;
                aaBegin(); aaSeg(trX[k2], trY[k2], trX[k2], trY[k2], w2); aaFlush(0.50f, 0.93f, 1f);
            }
        }
        boolean pv = pinching || pkOn || dwellNowF;
        float pa = Math.max(pinchAmt, pv ? 1f : 0f);
        long age = System.currentTimeMillis() - rippleT;
        if (rippleT != 0 && age >= 0 && age < 340) {
            float k = age / 340f, e = 1f - (1f - k) * (1f - k);
            float rx = rippleX * sceneW / 2f * camScale, ry = rippleY * sceneH / 2f * camScale;
            aaFade = 0.45f * (1f - k);
            aaBegin();
            aaSeg(rx, ry, rx, ry, ro[cs] * (0.9f + 2.6f * e) * u);
            aaFlush(1f, 1f, 1f);
        }
        // ---- v3.249: the pointer's animation. BEFORE a click: over something that can be clicked a soft halo breathes, and as the click gets near (the finger pushes in / the fingers close)
        //      a thin ring fills round the pointer. WHILE it is pressed: the pointer squeezes in and the dot swells. AFTER: a crisp ring bursts out, then a green ring closes back in ("done"), and the pointer springs back.
        final long nowC = System.currentTimeMillis();
        final boolean pvNow = pinching || pkOn || dwellNowF;
        if (pvNow && !cWasPress) cPressT = nowC; else if (!pvNow && cWasPress) cRelT = nowC;
        cWasPress = pvNow;
        cHov += (((hovT != 0 && nowC - hovT < 220) ? 1f : 0f) - cHov) * 0.25f;
        cAppr += ((pvNow ? 0f : Math.max(pkProg, Math.min(1f, pinchAmt / 0.85f))) - cAppr) * 0.4f;
        // ---- v4.2 伸手触摸：正对着一块板子但手还没伸到 = 橙色环，越接近板面越亮（伸手过去它就白回来）；
        //      刚够到的那一下亮一个绿环：手知道“摸到了”，不用看也能确认。 ----
        if (touchMode && reachFar) {
            float k = 1f - Math.min(1f, Math.abs(reachGap) / Math.max(1e-3f, reachNeed * 0.9f));
            aaFade = 0.45f + 0.45f * k;
            aaBegin(); aaArc(x, y, ro[cs] * (2.0f + 0.5f * k) * u, 0f, 1f, 1.4f * u); aaFlush(1f, 0.55f, 0.12f);
        }
        final long reachAge = nowC - reachT;
        if (reachT != 0 && reachAge >= 0 && reachAge < 280) {
            float k = reachAge / 280f, e = 1f - (1f - k) * (1f - k);
            aaFade = 0.8f * (1f - k);
            aaBegin(); aaArc(x, y, ro[cs] * (1.2f + 2.2f * e) * u, 0f, 1f, 1.6f * u); aaFlush(0.35f, 1f, 0.55f);
        }
        if (cHov > 0.03f && !pvNow) {
            float br = 0.5f + 0.5f * (float) Math.sin(nowC / 170.0);
            aaFade = (0.16f + 0.12f * br) * cHov;
            aaBegin(); aaSeg(x, y, x, y, ro[cs] * (1.5f + 0.18f * br) * u); aaFlush(0.55f, 0.9f, 1f);
        }
        if (cAppr > 0.06f && !pvNow) {
            aaFade = 0.22f; aaBegin(); aaArc(x, y, ro[cs] * 1.85f * u, 0f, 1f, 1.5f * u); aaFlush(1f, 1f, 1f);
            aaFade = 0.95f; aaBegin(); aaArc(x, y, ro[cs] * 1.85f * u, 0f, Math.min(1f, cAppr), 2.1f * u); aaFlush(1f, 1f, 1f);
        }
        final long landAge = nowC - cPressT;
        float dotBoost = 1f;
        if (cPressT != 0 && landAge >= 0 && landAge < 260) {
            float k = landAge / 260f, e = 1f - (1f - k) * (1f - k);
            aaFade = 0.9f * (1f - k); aaBegin(); aaArc(x, y, ro[cs] * (1.1f + 2.4f * e) * u, 0f, 1f, (0.7f + 1.8f * (1f - k)) * u); aaFlush(1f, 1f, 1f);
            if (landAge < 200) dotBoost = 1f + 0.9f * (1f - landAge / 200f);
        }
        final long relAge = nowC - cRelT;
        float spring = 1f;
        if (cRelT != 0 && relAge >= 0 && relAge < 320 && !pvNow) {
            float k = relAge / 320f;
            spring = 1f + 0.30f * (float) Math.sin(k * Math.PI) * (1f - k);
            aaFade = 0.7f * (1f - k); aaBegin(); aaArc(x, y, ro[cs] * (2.4f - 1.3f * k) * u, 0f, 1f, 2.0f * u); aaFlush(0.4f, 1f, 0.6f);
        }
        if (gazeAim) {
            // v4.0 the eye's own reticle: a ring that never moves or shakes (it IS the middle of the view), four ticks turning slowly round it,
            // and a bright core the moment the gaze is on something — so "I am looking at it" and "I may pinch it" are two different pictures
            final float gzA = 0.55f + 0.45f * cHov;
            final float rr0 = ro[cs] * 2.3f * u;
            final float spin = (nowC % 5200) / 5200f;
            aaFade = 0.16f * gzA; aaBegin(); aaArc(x, y, rr0, 0f, 1f, 1.0f * u); aaFlush(0.55f, 0.9f, 1f);
            for (int q = 0; q < 4; q++) {
                aaFade = (0.30f + 0.55f * cHov) * gzA; aaBegin(); aaArc(x, y, rr0, spin + q * 0.25f, 0.085f, 1.9f * u); aaFlush(0.6f, 1f, 1f);
            }
            if (cHov > 0.05f) { aaFade = 0.55f * cHov; aaBegin(); aaSeg(x, y, x, y, ro[cs] * 0.75f * u); aaFlush(0.75f, 1f, 1f); }
        }
        if (cursorLook == 1) {
            // a small arrow like a mouse pointer, its tip exactly on the pointer point, so what you rest it on is what gets clicked
            final float k = 1.15f * u * (1f - 0.18f * pa) * spring * dotBoost;
            final float[] ax0 = {0f, 0f, 3f, 5f, 7f, 5f, 9f};
            final float[] ay0 = {0f, -13f, -10f, -15f, -14f, -9f, -9f};
            for (int pass = 0; pass < 2; pass++) {
                aaFade = pass == 0 ? 0.92f : 1f;
                aaBegin();
                for (int i = 0; i < 6; i++) aaSeg(x + ax0[i] * k, y + ay0[i] * k, x + ax0[i + 1] * k, y + ay0[i + 1] * k, (pass == 0 ? 2.8f : 1.2f) * u);
                aaSeg(x + ax0[6] * k, y + ay0[6] * k, x, y, (pass == 0 ? 2.8f : 1.2f) * u);
                if (gripHot) aaFlush(0.10f, 0.55f, 0.62f);
                else if (pass == 0) aaFlush(0.03f, 0.05f, 0.08f);
                else if (pvNow) aaFlush(1f, 0.85f, 0.55f);
                else aaFlush(1f, 1f, 1f);
            }
        } else {
            aaFade = fo[cs];
            aaBegin();
            aaSeg(x, y, x, y, ro[cs] * (1f - 0.42f * pa) * (1f - 0.2f * pkProg) * spring * u);
            if (gripHot) aaFlush(0.13f, 0.72f, 0.81f); else aaFlush(0.55f + 0.45f * pa, 0.9f - 0.35f * pa, 1f - pa);
            aaFade = Math.min(1f, fo[cs] + 0.2f);
            aaBegin();
            aaSeg(x, y, x, y, ri[cs] * (1f + 0.6f * pa) * dotBoost * u);
            aaFlush(1f, 1f, 1f);
        }
        // v3.26x: the rest-to-click ring: it fills while the pointer rests on something and the click lands when it is full
        if (dwellProg > 0.01f) {
            aaFade = 0.28f; aaBegin(); aaArc(x, y, 30f * u, 0f, 0.999f, 1.1f * u); aaFlush(1f, 1f, 1f);
            aaFade = 0.95f; aaBegin(); aaArc(x, y, 30f * u, 0f, dwellProg * 0.999f, 2.3f * u); aaFlush(0.30f, 1f, 0.50f);
        }
        aaFade = 1f;
    }

    /** part of a circle drawn as short capsules. Angles in turns (0 = top, clockwise); scene y points up. */
    private void aaArc(float cx, float cy, float r, float t0, float t1, float hw) {
        if (t1 - t0 < 0.002f) return;
        int n = Math.max(1, (int) Math.ceil((t1 - t0) * 48f));
        float px = cx + r * (float) Math.sin(t0 * 6.2831853f), py = cy + r * (float) Math.cos(t0 * 6.2831853f);
        for (int i = 1; i <= n; i++) {
            float t = t0 + (t1 - t0) * i / n;
            float qx = cx + r * (float) Math.sin(t * 6.2831853f), qy = cy + r * (float) Math.cos(t * 6.2831853f);
            aaSeg(px, py, qx, qy, hw);
            px = qx; py = qy;
        }
    }

    // ---- 动作徽章：每个手势都有自己形状 + 颜色的图标，带流动动画，落在指针上方 ----
    //  抓握搬 = 青框被四爪扣住；捏合搬 = 蓝点带拖尾；改大小 = 黄框四角往外撑；
    //  双手缩放 = 绿双线开合；双手搬 = 橙双线一起挪；滚动 = 紫轨道流的箭头；待搬 = 灰脉冲圈。
    //  动作一变图标就换，不用记口诀。
    private static final int ACT_FIST = 1, ACT_DRAG = 2, ACT_RESIZE = 3, ACT_ZOOM = 4, ACT_TWOBRING = 5, ACT_SCROLL = 6, ACT_PEND = 7;
    private int actId = 0, actLast = 0;
    private long actT0 = 0;
    private float actA = 0f;
    private float hudX = 0.5f, hudY = 0.5f, hudVX = 0f, hudVY = 0f;
    private boolean hudValid = false;

    private void gestureHud() {
        int want;
        if (dragWin != null && resizing) want = ACT_RESIZE;
        else if (dragWin != null && twoDrag) want = ACT_TWOBRING;
        else if (dragWin != null && dragMoveOnly) want = ACT_FIST;
        else if (dragWin != null) want = ACT_DRAG;
        else if (zOn && zMove) want = ACT_TWOBRING;
        else if (zOn) want = ACT_ZOOM;
        else if (scrollOn) want = ACT_SCROLL;
        else if (pendWin != null) want = ACT_PEND;
        else want = 0;
        final long now = System.currentTimeMillis();
        if (want != actId) {
            if (actId != 0) actLast = actId;
            actId = want; actT0 = now;
        }
        actA += ((actId != 0 ? 1f : 0f) - actA) * 0.25f;
        if (actId == 0 && actA < 0.05f) { actA = 0f; return; }
        final int id = actId != 0 ? actId : actLast;
        if (id == 0) return;
        if (curOk) {
            final float mx = cnx - hudX, my = -(cny - hudY);
            hudX += mx * 0.35f; hudY += (cny - hudY) * 0.35f;
            hudVX += (mx - hudVX) * 0.18f; hudVY += (my - hudVY) * 0.18f;
            hudValid = true;
        }
        if (!hudValid) return;
        final float u = sceneH / 540f, al = actA;
        final float x = hudX * sceneW / 2f * camScale, y = hudY * sceneH / 2f * camScale + 92f * u;
        final float age = now - actT0;
        final float pop = age < 220 ? 1f + 0.5f * (1f - age / 220f) : 1f;      // 出现时鼓一下，眼睛才抓得住
        final float R = 21f * u * pop;
        final float ph = (now % 600000L) / 1000f;
        float cr, cg, cb;
        switch (id) {
            case ACT_FIST: cr = 0.13f; cg = 0.72f; cb = 0.81f; break;
            case ACT_DRAG: cr = 0.42f; cg = 0.78f; cb = 1f; break;
            case ACT_RESIZE: cr = 1f; cg = 0.82f; cb = 0.30f; break;
            case ACT_ZOOM: cr = 0.45f; cg = 1f; cb = 0.55f; break;
            case ACT_TWOBRING: cr = 1f; cg = 0.60f; cb = 0.22f; break;
            case ACT_SCROLL: cr = 0.66f; cg = 0.58f; cb = 1f; break;
            default: cr = 0.80f; cg = 0.86f; cb = 0.92f; break;
        }
        // 暗玻璃底盘：摄像头画面是亮的，图标没底就看不见
        aaFade = 0.45f * al; aaBegin(); aaSeg(x, y, x, y, R * 1.44f); aaFlush(1f, 1f, 1f);
        aaFade = 0.86f * al; aaBegin(); aaSeg(x, y, x, y, R * 1.34f); aaFlush(0.07f, 0.08f, 0.11f);
        if (id == ACT_FIST) drawActFist(x, y, R, u, al, ph, cr, cg, cb);
        else if (id == ACT_DRAG) drawActDrag(x, y, R, u, al, ph, cr, cg, cb);
        else if (id == ACT_RESIZE) drawActResize(x, y, R, u, al, ph, cr, cg, cb);
        else if (id == ACT_ZOOM) drawActZoom(x, y, R, u, al, ph, cr, cg, cb);
        else if (id == ACT_TWOBRING) drawActTwoBring(x, y, R, u, al, ph, cr, cg, cb);
        else if (id == ACT_SCROLL) drawActScroll(x, y, R, u, al, ph, cr, cg, cb);
        else drawActPend(x, y, R, u, al, ph, cr, cg, cb);
        aaFade = 1f;
    }

    /** 抓握搬：一块面板被四只爪子扣住，钩子一收一放，外面绕着走的弧表示它正被拿着走 */
    private void drawActFist(float x, float y, float R, float u, float al, float ph, float cr, float cg, float cb) {
        final float b = R * 0.60f, claw = 0.80f + 0.24f * (float) Math.sin(ph * 7.0);
        aaFade = 0.85f * al; aaBegin();
        aaSeg(x - b, y - b, x + b, y - b, 1.3f * u); aaSeg(x + b, y - b, x + b, y + b, 1.3f * u);
        aaSeg(x + b, y + b, x - b, y + b, 1.3f * u); aaSeg(x - b, y + b, x - b, y - b, 1.3f * u);
        aaFlush(cr, cg, cb);
        aaFade = al; aaBegin();
        for (int sx = -1; sx <= 1; sx += 2) for (int sy = -1; sy <= 1; sy += 2) {
            final float px = x + sx * b * claw, py = y + sy * b * claw;
            aaSeg(px, py, px - sx * b * 0.46f, py, 2.1f * u);
            aaSeg(px, py, px, py - sy * b * 0.46f, 2.1f * u);
        }
        aaFlush(cr, cg, cb);
        for (int i = 0; i < 2; i++) {
            final float a0 = (ph * 0.55f + i * 0.5f) % 1f;
            aaFade = 0.55f * al * (1f - a0); aaBegin();
            aaArc(x, y, R * 1.10f, a0, a0 + 0.20f, 1.7f * u); aaFlush(cr, cg, cb);
        }
    }

    /** 捏合搬：一个亮点，后面拖着越来越淡的尾迹，尾迹朝它来的方向 —— 和抓握的方框形状完全不同，一眼能分开 */
    private void drawActDrag(float x, float y, float R, float u, float al, float ph, float cr, float cg, float cb) {
        float dx = hudVX, dy = hudVY;
        final float dl = (float) Math.hypot(dx, dy);
        if (dl < 0.0025f) { dx = -1f; dy = 0f; } else { dx /= dl; dy /= dl; }
        for (int i = 0; i < 3; i++) {
            final float f = 1f - i / 3.4f;
            final float o = R * (0.52f + i * 0.40f + (ph * 0.8f) % 0.40f);
            aaFade = 0.32f * f * al; aaBegin();
            aaSeg(x - dx * o, y - dy * o, x - dx * (o + R * 0.34f * f), y - dy * (o + R * 0.34f * f), 2.6f * f * u);
            aaFlush(cr, cg, cb);
        }
        aaFade = 0.55f * al; aaBegin(); aaSeg(x, y, x, y, 6.0f * u); aaFlush(cr, cg, cb);
        aaFade = al; aaBegin(); aaSeg(x, y, x, y, 3.2f * u); aaFlush(1f, 1f, 1f);
        aaFade = 0.60f * al; aaBegin(); aaArc(x, y, R * 0.62f, 0f, 0.999f, 1.2f * u); aaFlush(cr, cg, cb);
    }

    /** 改大小：四个角一路往外撑，中间一条斜杠顶着 */
    private void drawActResize(float x, float y, float R, float u, float al, float ph, float cr, float cg, float cb) {
        final float b = R * 0.54f, k = (float) Math.sin(ph * 5.0) * 0.16f;
        aaFade = al; aaBegin();
        for (int sx = -1; sx <= 1; sx += 2) for (int sy = -1; sy <= 1; sy += 2) {
            final float px = x + sx * b * (1f + k), py = y + sy * b * (1f + k);
            aaSeg(px, py, px - sx * b * 0.60f, py, 1.8f * u);
            aaSeg(px, py, px, py - sy * b * 0.60f, 1.8f * u);
        }
        aaFlush(cr, cg, cb);
        aaFade = 0.75f * al; aaBegin();
        aaSeg(x - b * 0.42f, y - b * 0.42f, x + b * 0.42f, y + b * 0.42f, 1.4f * u);
        aaFlush(cr, cg, cb);
    }

    /** 双手缩放：两只手当两条竖线，手开它就开、手合它就合，中间双向箭头跟着一起动 */
    private void drawActZoom(float x, float y, float R, float u, float al, float ph, float cr, float cg, float cb) {
        float g = 0.5f;
        if (zD0 > 1e-4f) g = Math.max(0.42f, Math.min(1.7f, zDs / zD0));
        g *= 1f + 0.05f * (float) Math.sin(ph * 6.0);
        final float hw2 = R * 0.62f * g, hh2 = R * 0.48f;
        aaFade = al; aaBegin();
        aaSeg(x - hw2, y - hh2, x - hw2, y + hh2, 2.4f * u);
        aaSeg(x + hw2, y - hh2, x + hw2, y + hh2, 2.4f * u);
        aaFlush(cr, cg, cb);
        final float a1 = x - hw2 + 3.5f * u, a2 = x + hw2 - 3.5f * u;
        if (a2 > a1) {
            aaFade = 0.80f * al; aaBegin();
            aaSeg(a1, y, a2, y, 1.4f * u);
            aaSeg(a1, y, a1 + 4.5f * u, y + 3.2f * u, 1.4f * u);
            aaSeg(a1, y, a1 + 4.5f * u, y - 3.2f * u, 1.4f * u);
            aaSeg(a2, y, a2 - 4.5f * u, y + 3.2f * u, 1.4f * u);
            aaSeg(a2, y, a2 - 4.5f * u, y - 3.2f * u, 1.4f * u);
            aaFlush(cr, cg, cb);
        }
    }

    /** 双手搬：两条竖线连着一条横杠，整条横杠一起挪 —— 和缩放的「开合」是两种不同的动 */
    private void drawActTwoBring(float x, float y, float R, float u, float al, float ph, float cr, float cg, float cb) {
        final float hw2 = R * 0.52f, hh2 = R * 0.52f, slide = (float) Math.sin(ph * 3.2) * R * 0.24f;
        aaFade = al; aaBegin();
        aaSeg(x - hw2 + slide, y - hh2, x - hw2 + slide, y + hh2, 2.3f * u);
        aaSeg(x + hw2 + slide, y - hh2, x + hw2 + slide, y + hh2, 2.3f * u);
        aaSeg(x - hw2 + slide, y, x + hw2 + slide, y, 1.9f * u);
        aaFlush(cr, cg, cb);
        final float dot = (ph * 1.4f) % 1f;
        for (int i = 0; i < 2; i++) {
            final float f = (dot + i * 0.5f) % 1f;
            final float dx2 = x - hw2 + slide + f * hw2 * 2f;
            aaFade = 0.85f * al * Math.max(0f, 1f - Math.abs(f - 0.5f) * 1.2f); aaBegin();
            aaSeg(dx2, y, dx2, y, 2.2f * u); aaFlush(1f, 1f, 1f);
        }
    }

    /** 滚动：一条轨道，箭头从上往下流 —— 内容正在滑 */
    private void drawActScroll(float x, float y, float R, float u, float al, float ph, float cr, float cg, float cb) {
        final float hh2 = R * 0.62f;
        aaFade = 0.40f * al; aaBegin();
        aaSeg(x - R * 0.72f, y - hh2, x - R * 0.72f, y + hh2, 1.1f * u);
        aaSeg(x + R * 0.72f, y - hh2, x + R * 0.72f, y + hh2, 1.1f * u);
        aaFlush(cr, cg, cb);
        for (int i = 0; i < 3; i++) {
            final float f = (ph * 0.85f + i / 3f) % 1f;
            final float yy = y + hh2 - f * hh2 * 2f;
            aaFade = 0.90f * al * Math.max(0f, 1f - Math.abs(f - 0.5f) * 1.7f); aaBegin();
            aaSeg(x - R * 0.30f, yy + 3.2f * u, x, yy, 1.7f * u);
            aaSeg(x + R * 0.30f, yy + 3.2f * u, x, yy, 1.7f * u);
            aaFlush(cr, cg, cb);
        }
    }

    /** 待搬：一圈一圈往外扩的脉冲 —— 「再动一下就把它搬走」 */
    private void drawActPend(float x, float y, float R, float u, float al, float ph, float cr, float cg, float cb) {
        for (int i = 0; i < 2; i++) {
            final float f = (ph * 0.85f + i * 0.5f) % 1f;
            aaFade = 0.55f * (1f - f) * al; aaBegin();
            aaArc(x, y, R * (0.45f + 0.80f * f), 0f, 0.999f, 1.6f * u); aaFlush(cr, cg, cb);
        }
        aaFade = 0.70f * al; aaBegin();
        for (int sx = -1; sx <= 1; sx += 2) for (int sy = -1; sy <= 1; sy += 2) {
            final float px = x + sx * R * 0.62f, py = y + sy * R * 0.62f;
            aaSeg(px, py, px - sx * R * 0.30f, py, 1.7f * u);
            aaSeg(px, py, px, py - sy * R * 0.30f, 1.7f * u);
        }
        aaFlush(cr, cg, cb);
        aaFade = al; aaBegin(); aaSeg(x, y, x, y, 2.6f * u); aaFlush(1f, 1f, 1f);
    }

    /**
     * The badge shown above the hand while a gesture is held: a round glass disc with a ring and a small picture, two different looks:
     *  - menu (thumb + middle finger): the ring FILLS clockwise and a grid of 3 x 3 dots lights up row by row, top to bottom;
     *  - layout reset (OK sign): like a countdown, the ring EMPTIES, and four corner brackets (a screen frame) close in towards the middle. In green.
     * When the hold is complete the badge swells and fades.
     */
    private void drawHold(float nx, float ny, float prog, boolean ok, float scale, float alpha) {
        float u = sceneH / 540f * scale;
        float x = nx * sceneW / 2f * camScale, y = ny * sceneH / 2f * camScale + 58f * sceneH / 540f;      // a little above the hand
        float[] c = ok ? new float[]{0.25f, 0.88f, 0.45f} : new float[]{0.62f, 0.82f, 1f};
        // rim, then the dark glass disc
        aaFade = 0.50f * alpha;
        aaBegin(); aaSeg(x, y, x, y, 31.5f * u); aaFlush(1f, 1f, 1f);
        aaFade = 0.88f * alpha;
        aaBegin(); aaSeg(x, y, x, y, 30f * u); aaFlush(0.09f, 0.10f, 0.14f);
        // the ring: a faint track, and the bright part
        aaFade = 0.20f * alpha;
        aaBegin(); aaArc(x, y, 23.5f * u, 0f, 1f, 2.1f * u); aaFlush(1f, 1f, 1f);
        aaFade = alpha;
        aaBegin();
        if (ok) aaArc(x, y, 23.5f * u, prog, 1f, 2.6f * u);       // countdown: what is left
        else aaArc(x, y, 23.5f * u, 0f, prog, 2.6f * u);          // filling up
        aaFlush(c[0], c[1], c[2]);
        if (!ok) {
            // 3 x 3 dots; a row lights up when the hold has reached it (top row first)
            for (int r = 0; r < 3; r++) {
                float f = Math.max(0f, Math.min(1f, prog * 3f - r));
                for (int q = 0; q < 3; q++) {
                    float dx = x + (q - 1) * 8.5f * u, dy = y + (1 - r) * 8.5f * u;
                    aaFade = 0.28f * alpha;
                    aaBegin(); aaSeg(dx, dy, dx, dy, 2.2f * u); aaFlush(1f, 1f, 1f);
                    if (f > 0f) { aaFade = alpha * f; aaBegin(); aaSeg(dx, dy, dx, dy, 2.5f * u); aaFlush(1f, 1f, 1f); }
                }
            }
        } else {
            // four corner brackets that close in as the time runs
            float sq = (15f - 7f * prog) * u, arm = 6f * u;
            aaFade = alpha;
            aaBegin();
            for (int sx = -1; sx <= 1; sx += 2) for (int sy = -1; sy <= 1; sy += 2) {
                aaSeg(x + sx * sq, y + sy * sq, x + sx * (sq - arm), y + sy * sq, 1.9f * u);
                aaSeg(x + sx * sq, y + sy * sq, x + sx * sq, y + sy * (sq - arm), 1.9f * u);
            }
            aaFlush(c[0], c[1], c[2]);
            if (prog > 0.75f) { aaFade = alpha * Math.min(1f, (prog - 0.75f) * 4f); aaBegin(); aaSeg(x, y, x, y, 2.4f * u); aaFlush(c[0], c[1], c[2]); }
        }
        aaFade = 1f;
    }

    private final int[] alc = new int[256];                    // attribute places already asked for (location + 1; 0 = not asked yet)
    private int attr(int prog, String n, int slot) {
        int k = prog * 2 + slot;
        if (k >= 0 && k < alc.length) {
            if (alc[k] == 0) alc[k] = GLES20.glGetAttribLocation(prog, n) + 1;
            return alc[k] - 1;
        }
        return GLES20.glGetAttribLocation(prog, n);
    }

    private void drawQuad(int prog) {
        int a = attr(prog, "p", 0);
        GLES20.glEnableVertexAttribArray(a);
        GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(a);
    }

    private void ensureMask() {
        if (maskW != 0 && maskW == sceneW * 3 / 4) return;
        if (maskTex[0] != 0) { GLES20.glDeleteTextures(1, maskTex, 0); GLES20.glDeleteFramebuffers(1, maskFbo, 0); }
        if (refTex[0] != 0) { GLES20.glDeleteTextures(1, refTex, 0); GLES20.glDeleteFramebuffers(1, refFbo, 0); }
        maskW = Math.max(2, sceneW * 3 / 4); maskH = Math.max(2, sceneH * 3 / 4);
        GLES20.glGenTextures(1, maskTex, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex[0]);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, maskW, maskH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glGenFramebuffers(1, maskFbo, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, maskFbo[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, maskTex[0], 0);
        GLES20.glGenTextures(1, refTex, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, refTex[0]);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, maskW, maskH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glGenFramebuffers(1, refFbo, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, refFbo[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, refTex[0], 0);
    }

    // hand shape (fingers as fat soft bars, palm filled) drawn to a small soft mask; the mask is blurred a little and a thin smooth line
    // is drawn along its middle value, with a faint glow outside: a clean single contour like the web version
    // step 1 of the outline: the soft hand shape into the small mask. This is done BEFORE the camera picture is started, so the big scene
    // picture is drawn in one go (switching away from it half way makes a phone GPU save and reload the whole picture: a lot of memory traffic)
    private boolean maskReady = false;
    private final float[] ringH = new float[8];
    /** half width of the bone ending at each landmark, in hand-size units (size = wrist to the root of the middle finger): the fingers get thinner towards the tip, the palm lines are wide */
    private static final float[] BONE_W = {0f, 0.10f, 0.11f, 0.105f, 0.09f, 0.10f, 0.088f, 0.078f, 0.068f, 0.10f, 0.092f, 0.082f, 0.07f, 0.10f, 0.088f, 0.078f, 0.066f, 0.10f, 0.072f, 0.064f, 0.056f};

    private void renderMask(float[] r) {
        maskReady = false;
        int n = (int) r[0];
        if (n <= 0 || sceneW == 0) return;
        ensureMask();
        maskReady = true;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, maskFbo[0]);
        GLES20.glViewport(0, 0, maskW, maskH);
        GLES20.glColorMask(true, true, true, true);
        GLES20.glClearColor(0, 0, 0, 0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        float hwS = sceneW / 2f, hhS = sceneH / 2f;
        final boolean thr = true, arm = skel == 4;
        for (int pass = 0; pass < 3; pass++) {              // pass 0: R = the skin-checked band around the hand; pass 1: G = the sure core; pass 2: A = a wide area round the CURRENT skeleton (nothing is accepted as hand outside it)
            if (thr) GLES20.glColorMask(pass == 0, pass == 1, pass == 0, pass == 2);
            for (int i = 0; i < n; i++) {
                float[] X = ohX, Y = ohY;
                for (int k = 0; k < 21; k++) {
                    float hx = r[1 + i * 63 + k * 3], hy = r[1 + i * 63 + k * 3 + 1];
                    if (rot180) { hx = 1f - hx; hy = 1f - hy; }
                    X[k] = (hx * 2f - 1f) * hwS * camScale; Y[k] = (1f - hy * 2f) * hhS * camScale;
                }
                float size = (float) Math.hypot(X[9] - X[0], Y[9] - Y[0]);
                boolean core = thr && pass == 1, gate = thr && pass == 2;
                float hw = Math.max(3f, size * (thr ? (core ? 0.034f : (arm ? 0.15f : 0.125f) + Math.min(0.10f, handSpd * 0.10f)) : 0.115f));
                aaBegin();
                for (int b2 = 0; b2 < BONES.length; b2 += 2) {
                    int p0 = BONES[b2], p1 = BONES[b2 + 1];
                    float x1 = X[p1], y1 = Y[p1];
                    if (p1 == 4 || p1 == 8 || p1 == 12 || p1 == 16 || p1 == 20) {
                        float dx = x1 - X[p0], dy = y1 - Y[p0], l = (float) Math.hypot(dx, dy);
                        if (l > 1e-3f) {
                            float ext = thr ? (core ? -0.0f : (gate ? 0.10f : (arm ? 0.05f : 0.015f)) * size) : -hw * 0.8f;   // see-through: the stroke reaches to the nail (the end cap adds the rest); the other modes keep the cap inside the fingertip
                            x1 += dx / l * ext; y1 += dy / l * ext;
                        }
                    }
                    // the width follows the real finger (so the gaps between the fingers stay open): the sure core a little inside of it, the colour-checked band a little outside of it
                    boolean palmLine = p1 == 1 || p1 == 5 || p1 == 9 || p1 == 13 || p1 == 17;
                    float wf = BONE_W[p1 < 21 ? p1 : 0];
                    float bwid = core ? (palmLine ? 0.10f : Math.max(0.028f, wf - 0.045f)) : gate ? wf + (arm ? 0.22f : 0.16f) + Math.min(0.12f, handSpd * 0.12f) : (arm ? wf + 0.06f + Math.min(0.06f, handSpd * 0.06f) : wf + 0.012f + Math.min(0.02f, handSpd * 0.02f));
                    aaSeg(X[p0], Y[p0], x1, y1, Math.max(3f, size * bwid));
                }
                if (thr) {
                    if (core) {                                                     // the root of the thumb joins the palm: sure hand (close to the palm only)
                        float cw = size * 0.06f; aaSeg(X[0], Y[0], X[2], Y[2], cw); aaSeg(X[1], Y[1], X[5], Y[5], cw); aaSeg(X[2], Y[2], X[5], Y[5], cw);
                    } else {
                        // the thumb root and the web between thumb and index: the triangle (wrist side of the thumb, thumb joint, root of the index) is filled, but nothing reaches out to the index's middle joint
                        float wh = size * (gate ? 0.22f : (arm ? 0.10f : 0.085f));
                        aaSeg(X[0], Y[0], X[2], Y[2], wh); aaSeg(X[1], Y[1], X[5], Y[5], wh); aaSeg(X[2], Y[2], X[5], Y[5], wh); aaSeg(X[3], Y[3], X[5], Y[5], wh * 0.8f);
                        aaSeg((X[2] + X[3]) / 2f, (Y[2] + Y[3]) / 2f, X[5], Y[5], wh);
                    }
                }
                aaSeg(X[0] + (X[9] - X[0]) * 0.32f, Y[0] + (Y[9] - Y[0]) * 0.32f, X[0] + (X[9] - X[0]) * 0.78f, Y[0] + (Y[9] - Y[0]) * 0.78f, size * (thr ? (core ? 0.25f : (gate ? 0.60f : 0.44f)) : 0.38f));
                if (arm && size > 1e-3f) {
                    float ax = (X[0] - X[9]) / size, ay = (Y[0] - Y[9]) / size;
                    aaSeg(X[0] + ax * size * 0.10f, Y[0] + ay * size * 0.10f, X[0] + ax * size * 5.0f, Y[0] + ay * size * 5.0f, size * (core ? 0.12f : (gate ? 0.50f : 0.36f)));
                }
                aaFlush(1f, 1f, 1f);
            }
        }
        GLES20.glColorMask(true, true, true, true);
        segDraw = false; segLutUse = 0;
        if (thr) { try { drawSegs(r, n); } catch (Throwable t) { segDraw = false; } }
    }

    /** puts the hand cut out of the real pixels (NvSeg) into the B channel of the mask, moved and turned to where the hand is NOW (the cut was made ~100 ms ago, the 21 points have moved since) */
    public volatile String segDbg = "";
    private final float[] sgP = new float[8];
    private static final int[] SG_PAL = {0, 5, 9, 13, 17};
    private void drawSegs(float[] r, int n) {
        cam.segArm = skel == 4;
        NvCam.SegOut[] ss = cam.segs;
        if (ss == null || progSeg == 0) { segDbg = "seg: 没有数据 (" + (progSeg == 0 ? "shader" : "null") + ") 错误=" + cam.segErr; return; }
        String dbg = "seg: 轮次 " + cam.segCount + " 跳过 " + cam.segSkips + " " + Math.round(cam.segMs) + "ms | 手部置信度 " + String.format("%.2f", handConfNow) + (handAlpha < 0.98f ? " (淡 " + String.format("%.2f", handAlpha) + ")" : "") + (cam.segErr.isEmpty() ? "" : " 错误=" + cam.segErr);
        long now = System.currentTimeMillis();
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        for (int i = 0; i < n && i < 2; i++) {
            NvCam.SegOut s = ss[i];
            if (s == null || s.p == null || s.la == null) { dbg += " | 手" + i + ": 还没有分割结果"; continue; }
            if (now - s.t > 700) { dbg += " | 手" + i + ": 过旧 " + (now - s.t) + "ms"; continue; }
            if (s.arm != (skel == 4) || r.length < 1 + (i + 1) * 63) { dbg += " | 手" + i + ": 手臂模式不匹配"; continue; }
            float W = s.W, H = s.H;
            // the cut is carried to where the hand is now finger by finger (NvWarp): the palm and every finger get their own turn, so a finger that moved on its own does not leave a second outline
            for (int k = 0; k < 21; k++) { sgNow[k * 2] = r[1 + i * 63 + k * 3] * W; sgNow[k * 2 + 1] = r[1 + i * 63 + k * 3 + 1] * H; }
            if (!sgWarp.warp(s.lm, sgNow, s.x0, s.y0, s.side, sgPos)) continue;
            float dev = sgWarp.resid, szc = (float) Math.hypot((r[1 + i * 63 + 27] - r[1 + i * 63]) * W, (r[1 + i * 63 + 28] - r[1 + i * 63 + 1]) * H);
            segTr = Math.min(6f, Math.max(3f, 0.012f * szc / Math.max(1f, W) * Math.max(1, imgW)));
            float t0 = Math.min(1f, Math.max(0f, (dev - 0.09f) / 0.14f));
            float w = 1f - t0 * t0 * (3f - 2f * t0);
            float ag = (now - s.t - 350f) / 350f; if (ag > 0f) w *= 1f - Math.min(1f, ag);
            dbg += String.format(" | 手%d: 偏移 %.2f 权重 %.2f 时长 %dms", i, dev, w, now - s.t);
            if (w < 0.02f) continue;
            if (segTex[i] == 0) {
                int[] t = new int[1]; GLES20.glGenTextures(1, t, 0); segTex[i] = t[0]; segUp[i] = null;
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segTex[i]);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            } else GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segTex[i]);
            if (segUp[i] != s) {
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA, NvSeg.S, NvSeg.S, 0, GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(s.la));
                segUp[i] = s;
            }
            if (segLutUse == 0 && s.cl != null && s.cl.length == 4096) {          // the colour table of the first hand in view (both hands are of the same person)
                if (segLutTex == 0) {
                    int[] t = new int[1]; GLES20.glGenTextures(1, t, 0); segLutTex = t[0]; segLutFor = null;
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segLutTex);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                } else GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segLutTex);
                if (segLutFor != s) {
                    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
                    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, 64, 64, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(s.cl));
                    segLutFor = s;
                }
                segLutUse = segLutTex;
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segTex[i]);
            // the grid of the square area, every corner carried to now, then into the scene (same mapping as the 21 points)
            int G = NvWarp.G, nvt = 0;
            for (int v = 0; v < G; v++) {
                for (int u = 0; u < G; u++) {
                    int i00 = (v * (G + 1) + u) * 2, i10 = i00 + 2, i01 = ((v + 1) * (G + 1) + u) * 2, i11 = i01 + 2;
                    int[] ids = {i00, i10, i01, i10, i11, i01};
                    int[] us = {u, u + 1, u, u + 1, u + 1, u}, vs = {v, v, v + 1, v, v + 1, v + 1};
                    for (int c = 0; c < 6; c++) {
                        float qx = sgPos[ids[c]] / W, qy = sgPos[ids[c] + 1] / H;
                        if (rot180) { qx = 1f - qx; qy = 1f - qy; }
                        int o = nvt * 4;
                        sgMesh[o] = (qx * 2f - 1f) * camScale; sgMesh[o + 1] = (1f - qy * 2f) * camScale; sgMesh[o + 2] = us[c] / (float) G; sgMesh[o + 3] = vs[c] / (float) G;
                        nvt++;
                    }
                }
            }
            sgBuf.position(0); sgBuf.put(sgMesh, 0, nvt * 4); sgBuf.position(0);
            GLES20.glUseProgram(progSeg);
            GLES20.glColorMask(true, false, true, false);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segTex[i]);
            GLES20.glUniform1i(ul(progSeg, "tex"), 0);
            GLES20.glUniform1f(ul(progSeg, "w"), w);
            int ap = attr(progSeg, "p", 0), at = attr(progSeg, "t", 1);
            GLES20.glEnableVertexAttribArray(ap); GLES20.glEnableVertexAttribArray(at);
            sgBuf.position(0); GLES20.glVertexAttribPointer(ap, 2, GLES20.GL_FLOAT, false, 16, sgBuf);
            sgBuf.position(2); GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 16, sgBuf);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, nvt);
            GLES20.glDisableVertexAttribArray(ap); GLES20.glDisableVertexAttribArray(at);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glColorMask(true, true, true, true);
            segDraw = true;
        }
        segDbg = dbg;
    }

    private final int[] scBox = new int[4];
    /** a rectangle (x, y, w, h in pixels of a w x h picture that covers the screen) round the hands with room for the cut and its widening (and the forearm when asked); false when there is no hand */
    private boolean handBox(float[] r, boolean arm, int w, int h) {
        int n = (int) r[0];
        if (n <= 0 || w <= 0 || h <= 0) return false;
        float hwS = w / 2f, hhS = h / 2f;
        float bx0 = 1e9f, by0 = 1e9f, bx1 = -1e9f, by1 = -1e9f, mg = 0f;
        for (int i = 0; i < n && i < 2; i++) {
            for (int k = 0; k < (arm ? 22 : 21); k++) {
                float hx, hy;
                if (k < 21) { hx = r[1 + i * 63 + k * 3]; hy = r[1 + i * 63 + k * 3 + 1]; }
                else {   // the end of the forearm: from the wrist away from the middle finger, 2.4 hand sizes
                    float x0 = r[1 + i * 63], y0 = r[1 + i * 63 + 1], x9 = r[1 + i * 63 + 27], y9 = r[1 + i * 63 + 28];
                    hx = x0 + (x0 - x9) * 2.4f; hy = y0 + (y0 - y9) * 2.4f;
                }
                if (rot180) { hx = 1f - hx; hy = 1f - hy; }
                float px = (hx * 2f - 1f) * hwS * camScale + hwS, py = (1f - hy * 2f) * hhS * camScale + hhS;
                bx0 = Math.min(bx0, px); bx1 = Math.max(bx1, px); by0 = Math.min(by0, py); by1 = Math.max(by1, py);
            }
            mg = Math.max(mg, Math.max(bx1 - bx0, by1 - by0) * 0.35f + 40f * w / Math.max(1, sceneW));
        }
        int x0 = Math.max(0, (int) (bx0 - mg)), y0 = Math.max(0, (int) (by0 - mg));
        int x1 = Math.min(w, (int) (bx1 + mg) + 1), y1 = Math.min(h, (int) (by1 + mg) + 1);
        if (x1 <= x0 || y1 <= y0) return false;
        scBox[0] = x0; scBox[1] = y0; scBox[2] = x1 - x0; scBox[3] = y1 - y0;
        return true;
    }

    /** the hand shape for the outline made from the 21 model points alone (no camera pixels at all): thick bones + palm, drawn into the same texture the outline reads */
    private void renderShapeMask(float[] r) {
        maskReady = false;
        int n = (int) r[0];
        if (n <= 0 || sceneW == 0) return;
        ensureMask();
        maskReady = true;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, refFbo[0]);
        GLES20.glViewport(0, 0, maskW, maskH);
        GLES20.glColorMask(true, true, true, true);
        GLES20.glClearColor(0, 0, 0, 0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        float hwS = sceneW / 2f, hhS = sceneH / 2f;
        float savedFade = aaFade; aaFade = 1f;
        for (int i = 0; i < n; i++) {
            float[] X = ohX, Y = ohY;
            for (int k = 0; k < 21; k++) {
                float hx = r[1 + i * 63 + k * 3], hy = r[1 + i * 63 + k * 3 + 1];
                if (rot180) { hx = 1f - hx; hy = 1f - hy; }
                X[k] = (hx * 2f - 1f) * hwS * camScale; Y[k] = (1f - hy * 2f) * hhS * camScale;
            }
            float size = (float) Math.hypot(X[9] - X[0], Y[9] - Y[0]);
            if (size < 1e-3f) continue;
            float grow = Math.min(0.03f, handSpd * 0.03f);                 // a fast hand: the shape is a little wider (the points are older than the real hand)
            aaBegin();
            for (int b2 = 0; b2 < BONES.length; b2 += 2) {
                int p0 = BONES[b2], p1 = BONES[b2 + 1];
                if (p0 == 0) continue;                                           // the wrist's spokes, the thumb's root: built below with the palm
                if (p0 == 5 && p1 == 9 || p0 == 9 && p1 == 13 || p0 == 13 && p1 == 17) continue;   // the knuckle line: part of the palm
                float x1 = X[p1], y1 = Y[p1];
                if (p1 == 4 || p1 == 8 || p1 == 12 || p1 == 16 || p1 == 20) {      // the stroke reaches to the nail
                    float dx = x1 - X[p0], dy = y1 - Y[p0], l = (float) Math.hypot(dx, dy);
                    if (l > 1e-3f) { x1 += dx / l * 0.015f * size; y1 += dy / l * 0.015f * size; }
                }
                aaSeg(X[p0], Y[p0], x1, y1, Math.max(3f, size * (BONE_W[p1 < 21 ? p1 : 0] * 0.85f + grow)));
            }
            {   // the palm: narrow at the wrist, wide at the knuckles; many cross strokes that overlap (so it is solid), and two straight strokes for its sides
                float ux = X[17] - X[5], uy = Y[17] - Y[5], wk = (float) Math.hypot(ux, uy);
                if (wk > 1e-3f) {
                    ux /= wk; uy /= wk;
                    float ex = 0.05f * size, hwW = 0.30f * wk;
                    float ax = X[5] - ux * ex, ay = Y[5] - uy * ex, bx = X[17] + ux * ex, by = Y[17] + uy * ex;
                    float wax = X[0] - ux * hwW, way = Y[0] - uy * hwW, wbx = X[0] + ux * hwW, wby = Y[0] + uy * hwW;
                    float rh = Math.max(3f, size * (0.10f + grow));
                    for (int q = 0; q <= 16; q++) {
                        float t = q / 16f;
                        aaSeg(wax + (ax - wax) * t, way + (ay - way) * t, wbx + (bx - wbx) * t, wby + (by - wby) * t, rh);
                    }
                    aaSeg(wax, way, ax, ay, rh); aaSeg(wbx, wby, bx, by, rh);
                    if (skel == 5) {      // the forearm: the neon line runs on down the arm
                        float fx = X[0] - X[9], fy = Y[0] - Y[9], fl = (float) Math.hypot(fx, fy);
                        if (fl > 1e-3f) aaSeg(X[0], Y[0], X[0] + fx / fl * 1.1f * size, Y[0] + fy / fl * 1.1f * size, hwW + rh * 0.9f);
                    }
                    float wh = size * 0.09f, cx2 = (wax + ax) / 2f, cy2 = (way + ay) / 2f;       // the thumb's root and the web between thumb and index finger
                    aaSeg(X[0], Y[0], X[2], Y[2], wh); aaSeg(X[1], Y[1], X[5], Y[5], wh * 1.4f); aaSeg(X[2], Y[2], X[5], Y[5], wh); aaSeg(X[3], Y[3], X[5], Y[5], wh * 0.8f);
                    aaSeg(X[0], Y[0], X[5], Y[5], wh); aaSeg(X[0], Y[0], X[1], Y[1], wh); aaSeg(X[1], Y[1], X[9], Y[9], wh);
                    aaSeg((X[2] + X[3]) / 2f, (Y[2] + Y[3]) / 2f, X[5], Y[5], wh);
                    aaSeg((X[1] + X[2]) / 2f, (Y[1] + Y[2]) / 2f, cx2, cy2, wh * 1.2f); aaSeg(X[2], Y[2], cx2, cy2, wh * 1.2f);
                }
            }
            aaFlush(1f, 1f, 1f);
        }
        aaFade = savedFade;
    }

    // step 2 of the outline: a thin line along the middle of the blurred mask, drawn on the scene picture
    private void drawOutline(float[] r) {
        int n = (int) r[0];
        if (n <= 0 || !maskReady) return;
        float hwS = sceneW / 2f, hhS = sceneH / 2f;
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        // the thin outline only needs to be worked out around the hands, not over the whole picture (a big saving on a weak GPU)
        float bx0 = 1e9f, by0 = 1e9f, bx1 = -1e9f, by1 = -1e9f, mg = 0f;
        for (int i = 0; i < n; i++) {
            float sz0 = 0f;
            for (int k = 0; k < 21; k++) {
                float hx = r[1 + i * 63 + k * 3], hy = r[1 + i * 63 + k * 3 + 1];
                if (rot180) { hx = 1f - hx; hy = 1f - hy; }
                float px = (hx * 2f - 1f) * hwS * camScale + hwS, py = (1f - hy * 2f) * hhS * camScale + hhS;
                bx0 = Math.min(bx0, px); bx1 = Math.max(bx1, px); by0 = Math.min(by0, py); by1 = Math.max(by1, py);
            }
            sz0 = Math.max(bx1 - bx0, by1 - by0);
            mg = Math.max(mg, sz0 * 0.35f + 40f);
        }
        int sx0 = Math.max(0, (int) (bx0 - mg)), sy0 = Math.max(0, (int) (by0 - mg));
        int sx1 = Math.min(sceneW, (int) (bx1 + mg)), sy1 = Math.min(sceneH, (int) (by1 + mg));
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
        GLES20.glScissor(sx0, sy0, Math.max(1, sx1 - sx0), Math.max(1, sy1 - sy0));
        GLES20.glUseProgram(progRing);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, refTex[0]);
        GLES20.glUniform1i(ul(progRing, "tex"), 0);
        GLES20.glUniform2f(ul(progRing, "px"), 1f / maskW, 1f / maskH);
        GLES20.glUniform1f(ul(progRing, "rad"), 3.0f);
        GLES20.glUniform1f(ul(progRing, "ha"), handAlpha);
        // for the glass look: where each wrist is and which way the hand points (in picture-height units), so the film and the line melt away down the forearm
        float asp = (float) sceneW / Math.max(1, sceneH);
        float[] hu = ringH;
        java.util.Arrays.fill(hu, 0f);
        hu[3] = 1f; hu[7] = 1f;
        float palmL = 0.12f;
        for (int i = 0; i < n && i < 2; i++) {
            float x0 = r[1 + i * 63], y0 = r[1 + i * 63 + 1], x9 = r[1 + i * 63 + 27], y9 = r[1 + i * 63 + 28];
            if (rot180) { x0 = 1f - x0; y0 = 1f - y0; x9 = 1f - x9; y9 = 1f - y9; }
            float ux0 = (x0 * 2f - 1f) * camScale * 0.5f + 0.5f, uy0 = 0.5f - (y0 * 2f - 1f) * camScale * 0.5f;
            float ux9 = (x9 * 2f - 1f) * camScale * 0.5f + 0.5f, uy9 = 0.5f - (y9 * 2f - 1f) * camScale * 0.5f;
            float dx = (ux9 - ux0) * asp, dy = uy9 - uy0, dl = (float) Math.hypot(dx, dy);
            if (dl < 1e-4f) { dx = 0f; dy = 1f; dl = 1f; }
            hu[i * 4] = ux0 * asp; hu[i * 4 + 1] = uy0; hu[i * 4 + 2] = dx / dl; hu[i * 4 + 3] = dy / dl;
            if (i == 0) palmL = Math.max(0.03f, dl); else palmL = (palmL + Math.max(0.03f, dl)) * 0.5f;
        }
        GLES20.glUniform4f(ul(progRing, "h0"), hu[0], hu[1], hu[2], hu[3]);
        GLES20.glUniform4f(ul(progRing, "h1"), hu[4], hu[5], hu[6], hu[7]);
        GLES20.glUniform3f(ul(progRing, "hs"), palmL * 1.15f, asp, n);
        GLES20.glUniform1f(ul(progRing, "gl"), skel == 5 ? 3f : skel == 6 ? 2f : (skel == 2 ? 1f : 0f));
        drawQuad(progRing);
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    // ---- soft-edged lines and dots: every stroke is a small quad whose edge fades over ~1.5 px, so nothing looks jagged ----
    private int progAA;
    private float aaFade = 1f;
    private FloatBuffer aaBuf;
    private int aaN = 0;
    private float aaSoft = 1.5f;

    private void aaBegin() { aaBuf.position(0); aaN = 0; }

    // one rounded stroke from (x0,y0) to (x1,y1), half width hw, all in scene pixels centred on the picture
    private void aaSeg(float x0, float y0, float x1, float y1, float hw) {
        float dx = x1 - x0, dy = y1 - y0;
        float len = (float) Math.hypot(dx, dy);
        if (len < 1e-3f) { dx = 1f; dy = 0f; len = 0f; } else { dx /= len; dy /= len; }
        float nx = -dy, ny = dx;
        float hwS = sceneW / 2f, hhS = sceneH / 2f;
        float lh = len / hw;
        float pad = hw + aaSoft;
        float pa = pad / hw;
        // the four corners go into a fixed array (nothing new is made here: this runs dozens of times every frame)
        float[] c = aaC;
        c[0] = x0 - dx * pad + nx * pad;  c[1] = y0 - dy * pad + ny * pad;  c[2] = -pa;      c[3] = pa;
        c[4] = x0 - dx * pad - nx * pad;  c[5] = y0 - dy * pad - ny * pad;  c[6] = -pa;      c[7] = -pa;
        c[8] = x1 + dx * pad + nx * pad;  c[9] = y1 + dy * pad + ny * pad;  c[10] = lh + pa; c[11] = pa;
        c[12] = x1 + dx * pad - nx * pad; c[13] = y1 + dy * pad - ny * pad; c[14] = lh + pa; c[15] = -pa;
        for (int k : AA_IDX) {
            int o = k * 4;
            aaBuf.put(c[o] / hwS).put(c[o + 1] / hhS).put(c[o + 2]).put(c[o + 3]).put(lh).put(hw);
            aaN++;
        }
    }
    private final float[] aaC = new float[16];
    private static final int[] AA_IDX = {0, 1, 2, 1, 3, 2};
    private final float[] ohX = new float[21], ohY = new float[21];

    private void aaFlush(float cr, float cg, float cb) {
        if (aaN == 0) return;
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glUseProgram(progAA);
        int ap = attr(progAA, "p", 0), aq = attr(progAA, "q", 1);
        GLES20.glEnableVertexAttribArray(ap);
        GLES20.glEnableVertexAttribArray(aq);
        aaBuf.position(0);
        GLES20.glVertexAttribPointer(ap, 2, GLES20.GL_FLOAT, false, 24, aaBuf);
        aaBuf.position(2);
        GLES20.glVertexAttribPointer(aq, 4, GLES20.GL_FLOAT, false, 24, aaBuf);
        GLES20.glUniform3f(ul(progAA, "col"), cr, cg, cb);
        GLES20.glUniform1f(ul(progAA, "sf"), aaSoft);
        GLES20.glUniform1f(ul(progAA, "fade"), aaFade);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, aaN);
        GLES20.glDisableVertexAttribArray(ap);
        GLES20.glDisableVertexAttribArray(aq);
        GLES20.glDisable(GLES20.GL_BLEND);
        aaBuf.position(0);
        aaN = 0;
    }

    private void drawSkeleton(float[] r) {
        int n = (int) r[0];
        if (n <= 0) return;
        float u = sceneH / 540f;
        float hwS = sceneW / 2f, hhS = sceneH / 2f;
        for (int i = 0; i < n; i++) {
            float[] X = ohX, Y = ohY;
            for (int k = 0; k < 21; k++) {
                float hx = r[1 + i * 63 + k * 3], hy = r[1 + i * 63 + k * 3 + 1];
                if (rot180) { hx = 1f - hx; hy = 1f - hy; }
                X[k] = (hx * 2f - 1f) * hwS * camScale; Y[k] = (1f - hy * 2f) * hhS * camScale;
            }
            aaBegin();
            for (int b = 0; b < BONES.length; b += 2) aaSeg(X[BONES[b]], Y[BONES[b]], X[BONES[b + 1]], Y[BONES[b + 1]], 5f * u);
            aaFlush(0.0f, 0.45f, 0.62f);
            aaBegin();
            for (int b = 0; b < BONES.length; b += 2) aaSeg(X[BONES[b]], Y[BONES[b]], X[BONES[b + 1]], Y[BONES[b + 1]], 2.4f * u);
            aaFlush(0.45f, 1f, 1f);
            aaBegin();
            for (int k = 0; k < 21; k++) aaSeg(X[k], Y[k], X[k], Y[k], 5.5f * u);
            aaFlush(1f, 1f, 1f);
        }
    }

    @Override public void onDrawFrame(GL10 gl) {
        int cap = fpsCap;
        if (cap > 0) {                                     // slow down: wait until it is time for the next picture
            long target = 1_000_000_000L / cap;
            long el = System.nanoTime() - lastFrameNs;
            if (el < target) { try { Thread.sleep((target - el) / 1_000_000L, (int) ((target - el) % 1_000_000L)); } catch (Throwable ignored) { } }
        }
        lastFrameNs = System.nanoTime();
        long now = System.nanoTime() / 1000000L;
        fc++;
        if (ft0 == 0) ft0 = now;
        if (now - ft0 >= 1000) {
            fps = fc * 1000f / (now - ft0); fc = 0; ft0 = now;
            // automatic picture size: step down 10 % when the frame rate is clearly under what we aim at, step up when it is at the aim for a while
            float aim = cap > 0 ? cap : 60f;
            if (autoRes) {
                if (fps < aim * 0.9f && now - lastScaleT > 2500 && sceneScale > 0.71f) { sceneScale = Math.max(0.7f, sceneScale - 0.1f); sceneW = 0; lastScaleT = now; }
                else if (fps >= aim - 1.5f && sceneScale < 0.99f && now - lastScaleT > 9000) { sceneScale = Math.min(1f, sceneScale + 0.1f); sceneW = 0; lastScaleT = now; }
            } else if (sceneScale < 1f) { sceneScale = 1f; sceneW = 0; }
        }

        {   // AR 那条腿每帧都要走一次：位姿、相机纹理、平面都在这里算
            NvPoseAr a0 = ar;
            if (a0 != null && a0.isOn()) { try { a0.update(vw, vh, dispRot); } catch (Throwable ignored) { } }
        }
        updateView();
        int iw = imgW, ih = imgH;
        if (iw <= 0 || ih <= 0) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glViewport(0, 0, vw, vh);
            GLES20.glClearColor(0, 0, 0, 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            return;
        }
        if (sceneW == 0) makeScene(iw, ih);
        boolean upd;
        synchronized (lock) { upd = newFrame; newFrame = false; }
        if (upd && st != null) {
            try { st.updateTexImage(); st.getTransformMatrix(stm); } catch (Throwable ignored) { }
            // how old is this picture? the camera stamps it with the time it was taken; if that stamp makes sense, use it instead of a guess
            long lagNs = (long) camLagMs * 1_000_000L;
            try {
                long age = android.os.SystemClock.elapsedRealtimeNanos() - st.getTimestamp();
                if (age > 8_000_000L && age < 350_000_000L) {
                    camLagMeasured = camLagMeasured <= 0f ? age / 1e6f : camLagMeasured + (age / 1e6f - camLagMeasured) * 0.15f;     // (only shown in the settings)
                    lagNs = age;                                   // this very picture's own age: smoothing it would only add the jitter of when the screen happened to pick it up
                } else camLagMeasured = 0f;
            } catch (Throwable ignored) { camLagMeasured = 0f; }
            NvMotion mo2 = motion;
            if (mo2 != null) lagNs += (long) (mo2.offMs * 1e6f);           // how much older the picture really is than its time says (found by NvLagTune, the camera against the turn sensor)
            NvPoseAr a3 = ar;
            frameRot = (reproj && (a3 == null || !a3.isOn())) ? rotBefore(System.nanoTime() - lagNs) : null;
        }
        int pc = panoCmd;
        if (pc != 0) {
            panoCmd = 0;
            if (pc == 2) { panoOn = false; panoBmp = null; }
            else {
                android.graphics.Bitmap pb = panoBmp; panoBmp = null;
                if (pb != null) {
                    try {
                        int[] mx = new int[1];
                        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, mx, 0);
                        int lim = Math.max(1024, mx[0]);
                        if (pb.getWidth() > lim) {
                            android.graphics.Bitmap b2 = android.graphics.Bitmap.createScaledBitmap(pb, lim, Math.max(1, (int) ((long) pb.getHeight() * lim / pb.getWidth())), true);
                            pb.recycle(); pb = b2;
                        }
                        if (panoTex == 0) { int[] t = new int[1]; GLES20.glGenTextures(1, t, 0); panoTex = t[0]; }
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, panoTex);
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                        android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, pb, 0);
                        pb.recycle();
                        float[] m = rotView;                              // the picture's middle is where you are looking now
                        panoLon0 = -(float) Math.atan2(-m[2], -m[6]);
                        panoOn = true;
                    } catch (Throwable t) { panoOn = false; }
                }
            }
        }
        predictNow(now);                                    // where the hand is on screen right now (needed first: the outline mask is made before the scene picture)
        try { ilyUpdate(now); } catch (Throwable ignored) { ilyProg = 0f; }
        final boolean hide3 = h3.mode > 0 && h3.hideCam;     // 3D mode: the camera's own outline / skeleton of the hand is not shown, the 3D hand is
        cam.noCut = hide3;                                    // ... and the heavy cutting of the hand out of the camera's pixels is not done at all
        if (skel >= 5 && !hide3) {
            try { renderShapeMask(dispDraw); } catch (Throwable ignored) { maskReady = false; }   // the hand shape is drawn from the 21 model points alone: no camera pixels, so no lag from the cut-out and no mistakes when the room has the colour of the skin
        } else if (skel >= 2 && skel <= 4 && !hide3) {
            renderMask(dispDraw);
            if (maskReady) {                                          // the same for every hand mode: the shape is checked against the skin colour of the camera picture, so it sticks to the real hand
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, refFbo[0]);
                GLES20.glViewport(0, 0, maskW, maskH);
                GLES20.glClearColor(0, 0, 0, 0);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                if (handBox(dispDraw, skel == 4, maskW, maskH)) {         // the hand check is only worked out round the hands (on a weak GPU the whole picture used to be worked out each frame)
                    GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
                    GLES20.glScissor(scBox[0], scBox[1], scBox[2], scBox[3]);
                    drawCamera(2);
                    GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
                }
            }
        } else maskReady = false;
        // 1) scene picture: camera (or the 360 picture) + hand skeleton
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
        GLES20.glViewport(0, 0, sceneW, sceneH);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);         // always start clean: the GPU then does not have to load last frame's picture back in
        if (panoOn && panoTex != 0) {
            float[] m = rotView;
            rm3[0] = m[0]; rm3[1] = m[1]; rm3[2] = m[2]; rm3[3] = m[4]; rm3[4] = m[5]; rm3[5] = m[6]; rm3[6] = m[8]; rm3[7] = m[9]; rm3[8] = m[10];
            GLES20.glUseProgram(progPano);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, panoTex);
            GLES20.glUniform1i(ul(progPano, "tex"), 0);
            GLES20.glUniform2f(ul(progPano, "tn"), tanH, tanV);
            GLES20.glUniformMatrix3fv(ul(progPano, "rm"), 1, false, rm3, 0);
            GLES20.glUniform1f(ul(progPano, "lon0"), panoLon0);
            drawQuad(progPano);
        } else if (h3.mode == 3 && !cinema && h3.drawScene(mP, rotView, sux, suy, suz)) {
            // the 3D place (sky, floor, towers) is drawn by Nv3DHands, as real 3D: it turns and moves with the head
        } else if ((envScene == 1 || h3.mode == 3) && !cinema) {
            float[] m = rotView;
            rm3[0] = m[0]; rm3[1] = m[1]; rm3[2] = m[2]; rm3[3] = m[4]; rm3[4] = m[5]; rm3[5] = m[6]; rm3[6] = m[8]; rm3[7] = m[9]; rm3[8] = m[10];
            GLES20.glUseProgram(progCity);
            GLES20.glUniform2f(ul(progCity, "tn"), tanH, tanV);
            GLES20.glUniformMatrix3fv(ul(progCity, "rm"), 1, false, rm3, 0);
            GLES20.glUniform3f(ul(progCity, "eo"), sux, suy, 1.15f);
            drawQuad(progCity);
        } else if (cinema) {
            GLES20.glClearColor(0.01f, 0.01f, 0.015f, 1f);          // the room goes dark: only the screen is left
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        } else {
        drawCamera(false);
        }
        draw3D();
        computePanel();
        cursor();
        drawWins();
        drawBars();
        if (h3.mode > 0 && !cinema) {
            try { h3.frame(mP, rotView, dispDraw, handAlpha, rot180, tanH, tanV, sux, suy, suz, now); } catch (Throwable t) { StackTraceElement[] st0 = t.getStackTrace(); h3.err = t + " @" + (st0 != null && st0.length > 0 ? st0[0] : "?"); h3.dbg = "3D手 异常 " + h3.err; }
        }
        if (!hide3) {
            if (skel == 4 && maskReady) drawCamera(true);
            if (skel == 1) drawSkeleton(dispDraw); else if (skel == 2 || skel == 3 || skel >= 5) drawOutline(dispDraw);
        }
        drawCursor();

        // 2) screen: mono or split, with lens warp
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(progFin);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sceneTex[0]);
        GLES20.glUniform1i(ul(progFin, "tex"), 0);
        boolean s = stereo;
        int eyes = s ? 2 : 1;
        int ew = vw / eyes;
        float ea = (float) ew / vh, sa = (float) sceneW / sceneH;
        float scx = ea < sa ? ea / sa : 1f, scy = ea < sa ? 1f : sa / ea;
        GLES20.glUniform2f(ul(progFin, "sc"), scx, scy);
        GLES20.glUniform1f(ul(progFin, "k"), LENS_K[Math.max(0, Math.min(3, lens))]);
        GLES20.glUniform1f(ul(progFin, "ca"), stereo ? chroma : 0f);
        int ush = ul(progFin, "sh");
        for (int e = 0; e < eyes; e++) {
            GLES20.glViewport(e * ew, 0, ew, vh);
            GLES20.glUniform1f(ush, eyes == 2 ? (e == 0 ? -eyeShift : eyeShift) : 0f);   // each eye's picture is moved towards the nose so its middle sits in front of that lens
            drawQuad(progFin);
        }
    }
}
