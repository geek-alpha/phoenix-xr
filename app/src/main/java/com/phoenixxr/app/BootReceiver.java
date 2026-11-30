package com.phoenixxr.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机直接把 VR 界面拉起来：戴上头显就该看到东西，不必先摸到桌面点图标 */
public class BootReceiver extends BroadcastReceiver {
    static final String[] BOOT = {
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
    };

    @Override public void onReceive(Context c, Intent i) {
        String a = i == null ? null : i.getAction();
        boolean boot = false;
        for (String b : BOOT) if (b.equals(a)) boot = true;
        // 显式发到本组件的（调试/测试）也认，免得为了试一次要先真重启
        if (!boot && (i == null || i.getComponent() == null)) return;
        Intent go = new Intent(c, NativeVRActivity.class);
        go.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            c.startActivity(go);
            android.util.Log.i("PhoenixXR", "boot: launched");
        } catch (Throwable t) {
            // 后台启动被拦（Android 10+ 没给「显示在其他应用上层」时）：不崩，用户手动点图标一样进
            android.util.Log.w("PhoenixXR", "boot: launch blocked", t);
        }
    }
}
