package com.phoenixxr.app;

/**
 * 位姿源：真 MR 的地基。窗口能不能钉在真实的墙上，全看这里给的位姿是不是真的。
 * 两条腿：NvPoseMotion（单目估计，尺度靠走一米标定，会漂）和 NvPoseAr（ARCore 的 VIO，带真实尺度）。
 * 渲染只认这个接口，换腿不用改渲染。
 */
public interface NvPose {
    /** 位姿这一刻可信吗（不可信时窗口不该跟着动） */
    boolean tracked();

    /** 眼睛在世界里的位置，米，世界轴；长度 3 */
    float[] pos();

    /** 4x4 view 矩阵（world -> view），与 VRRenderer 现有约定一致；可能为 null */
    float[] view();

    /** 0..100，跟踪质量 */
    int quality();

    /** 尺度是不是真实的：ARCore 是，单目估计不是（它的米是标定出来的，走动后会缩） */
    boolean metric();

    /** 显示用的名字 */
    String name();
}
