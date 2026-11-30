package com.phoenixxr.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

/** Turns the picture string the page sends into a Bitmap. "R:w:h:" + base64 RGB bytes skips the JPEG step. */
public final class FrameBytes {
    private FrameBytes() { }

    public static Bitmap decode(String frame) {
        if (frame == null) return null;
        if (frame.startsWith("R:")) {
            int c1 = frame.indexOf(':', 2), c2 = frame.indexOf(':', c1 + 1);
            int w = Integer.parseInt(frame.substring(2, c1)), h = Integer.parseInt(frame.substring(c1 + 1, c2));
            byte[] rgb = Base64.decode(frame.substring(c2 + 1), Base64.DEFAULT);
            if (rgb.length < w * h * 3) return null;
            int[] px = new int[w * h];
            for (int i = 0, j = 0; i < px.length; i++, j += 3) {
                px[i] = 0xFF000000 | ((rgb[j] & 255) << 16) | ((rgb[j + 1] & 255) << 8) | (rgb[j + 2] & 255);
            }
            return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
        }
        byte[] raw = Base64.decode(frame, Base64.DEFAULT);
        return BitmapFactory.decodeByteArray(raw, 0, raw.length);
    }
}
