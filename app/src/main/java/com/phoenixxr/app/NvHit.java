package com.phoenixxr.app;

import android.graphics.RectF;

/**
 * Where a hand counts as being on a button. A hand never lands on a pixel: a button owns a band around
 * itself as well, so resting close to it means it. The band grows with the button and is capped, so two
 * small keys next to each other do not steal each other's presses (the closest one wins).
 */
final class NvHit {
    private NvHit() { }

    /** The band around a button that still counts as on it. */
    static float slack(RectF r) {
        if (r == null || r.isEmpty()) return 0f;
        return Math.max(6f, Math.min(22f, Math.min(r.width(), r.height()) * 0.34f));
    }

    /** Inside the button, or inside its band. */
    static boolean near(RectF r, float x, float y) {
        if (r == null || r.isEmpty()) return false;
        if (r.contains(x, y)) return true;
        float s = slack(r);
        return x >= r.left - s && x <= r.right + s && y >= r.top - s && y <= r.bottom + s;
    }

    /** Distance from the point to the button (0 = inside it), for picking the closest of two that both reach it. */
    static float dist(RectF r, float x, float y) {
        if (r == null || r.isEmpty()) return Float.MAX_VALUE;
        float dx = x < r.left ? r.left - x : x > r.right ? x - r.right : 0f;
        float dy = y < r.top ? r.top - y : y > r.bottom ? y - r.bottom : 0f;
        return (float) Math.hypot(dx, dy);
    }
}
