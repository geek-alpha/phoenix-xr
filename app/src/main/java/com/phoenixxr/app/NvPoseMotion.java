package com.phoenixxr.app;

/** 把现有的单目估计（NvMotion）包成位姿源。走这条腿时 metric() 是 false——它的米是标定出来的。 */
final class NvPoseMotion implements NvPose {
    private final NvMotion mo;
    private final float[] pos = new float[3];

    NvPoseMotion(NvMotion mo) { this.mo = mo; }

    @Override public boolean tracked() { return mo != null && mo.enabled && mo.quality > 0.30f; }

    @Override public float[] pos() {
        if (mo != null) { pos[0] = mo.px; pos[1] = mo.py; pos[2] = mo.pz; }
        else { pos[0] = pos[1] = pos[2] = 0f; }
        return pos;
    }

    @Override public float[] view() { return mo != null && mo.rot != null ? mo.rot.get() : null; }

    @Override public int quality() { return mo == null ? 0 : Math.round(mo.quality * 100f); }

    @Override public boolean metric() { return false; }

    @Override public String name() { return "单目估计"; }
}
