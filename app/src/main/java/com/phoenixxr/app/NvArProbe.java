package com.phoenixxr.app;

import android.content.Context;

import com.google.ar.core.ArCoreApk;

/**
 * 这台手机能不能跑真 MR。答案只能运行时问，看设备型号，也看有没有装 Google 的 AR 服务。
 * 所有异常都吞掉换成一句话：探测本身坏掉不该拖累 App 启动。
 */
public final class NvArProbe {
    private NvArProbe() { }

    /** 设备能不能用 ARCore：true = 可以走真 6DoF 那条腿 */
    public static boolean usable(Context ctx) {
        try {
            ArCoreApk.Availability a = ArCoreApk.getInstance().checkAvailability(ctx);
            return a.isSupported();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 给设置页看的一句话 */
    public static String describe(Context ctx) {
        try {
            ArCoreApk.Availability a = ArCoreApk.getInstance().checkAvailability(ctx);
            if (a.isSupported()) return a == ArCoreApk.Availability.SUPPORTED_INSTALLED ? "可用（已装 AR 服务）" : "可用（还需装 AR 服务）";
            if (a.isTransient()) return "检查中（稍后再看）";
            return "不支持（" + a.name() + "）";
        } catch (Throwable t) {
            return "不可用：" + t.getClass().getSimpleName();
        }
    }
}
