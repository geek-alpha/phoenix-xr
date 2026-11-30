package com.phoenixxr.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * What was on screen when the app was left: which browser windows were up with which page, which floating apps were
 * running, and where each of them stood. Written when the app goes to the background, read at the next start, so the
 * room comes back as it was instead of empty every time.
 */
public final class NvSession {
    private static final String SP = "pxr_session", KEY = "state", ON = "on";

    public static final class Item {
        public int slot;
        public String url = "", pkg = "", comp = "", name = "";
        public float yaw, pitch;
        // ---- 上次多大、挂多远：好不容易放大到的尺寸回来还得是那个尺寸 ----
        public float scale = 0f, dist = 0f;        // 0 = 没存过（用默认），不是真的 0
        // ---- 网页停在哪：光一个地址不够，页面里滚到哪、视频看到哪、窗口里开了几个标签、能退回几页 ----
        public String title = "";
        public String scrollPath = "";              // 滚动容器的元素路径（页面里滚的常常不是窗口而是某个 div），空=窗口本身
        public int scrollTop = 0, scrollLeft = 0;
        public int videoMs = 0;                      // 视频播放到第几毫秒
        public String tabs = "";                     // 窗口内所有标签的 [{"u":地址,"t":标题}]
        public int tabCur = 0;
        public String hist = "";                     // 返回栈（WebView saveState 出来的 base64），没它「◀」在重进后就是灰的
    }

    private NvSession() { }

    private static SharedPreferences sp(Context c) { return c.getSharedPreferences(SP, Context.MODE_PRIVATE); }

    public static boolean on(Context c) { return sp(c).getBoolean(ON, true); }

    public static void setOn(Context c, boolean v) { sp(c).edit().putBoolean(ON, v).apply(); }

    public static void save(Context c, List<Item> webs, List<Item> apps) {
        try {
            JSONArray wa = new JSONArray();
            for (Item it : webs) {
                JSONObject o = new JSONObject();
                o.put("s", it.slot).put("u", it.url).put("y", it.yaw).put("p", it.pitch).put("sc", it.scale).put("d", it.dist);
                o.put("ti", it.title).put("sp", it.scrollPath).put("st", it.scrollTop).put("sl", it.scrollLeft);
                o.put("vm", it.videoMs).put("tb", it.tabs).put("tc", it.tabCur).put("h", it.hist);
                wa.put(o);
            }
            JSONArray aa = new JSONArray();
            for (Item it : apps) {
                JSONObject o = new JSONObject();
                o.put("s", it.slot).put("k", it.pkg).put("c", it.comp).put("n", it.name).put("y", it.yaw).put("p", it.pitch).put("sc", it.scale).put("d", it.dist);
                aa.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("v", 2).put("web", wa).put("app", aa);
            sp(c).edit().putString(KEY, root.toString()).apply();
        } catch (Throwable ignored) { }
    }

    public static List<Item> webs(Context c) { return read(c, "web"); }

    public static List<Item> apps(Context c) { return read(c, "app"); }

    private static List<Item> read(Context c, String key) {
        List<Item> out = new ArrayList<>();
        try {
            String raw = sp(c).getString(KEY, "");
            if (raw == null || raw.isEmpty()) return out;
            JSONArray a = new JSONObject(raw).optJSONArray(key);
            if (a == null) return out;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Item it = new Item();
                it.slot = o.optInt("s", i);
                it.url = o.optString("u", "");
                it.pkg = o.optString("k", "");
                it.comp = o.optString("c", "");
                it.name = o.optString("n", "");
                it.yaw = (float) o.optDouble("y", 0);
                it.pitch = (float) o.optDouble("p", 0);
                it.scale = (float) o.optDouble("sc", 0);
                it.dist = (float) o.optDouble("d", 0);
                it.title = o.optString("ti", "");
                it.scrollPath = o.optString("sp", "");
                it.scrollTop = o.optInt("st", 0);
                it.scrollLeft = o.optInt("sl", 0);
                it.videoMs = o.optInt("vm", 0);
                it.tabs = o.optString("tb", "");
                it.tabCur = o.optInt("tc", 0);
                it.hist = o.optString("h", "");
                out.add(it);
            }
        } catch (Throwable ignored) { }
        return out;
    }
}
