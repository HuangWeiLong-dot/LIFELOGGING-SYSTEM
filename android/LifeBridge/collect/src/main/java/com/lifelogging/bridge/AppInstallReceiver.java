package com.lifelogging.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import org.json.JSONArray;
import org.json.JSONObject;

/** 应用安装 / 卸载：生活变化的信号，只记包名。 */
public class AppInstallReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (intent == null || intent.getAction() == null || intent.getData() == null) return;
            String pkg = intent.getData().getSchemeSpecificPart();
            if (pkg == null || pkg.isEmpty()) return;

            Context app = context.getApplicationContext();
            if (pkg.equals(app.getPackageName())) return;   // 自己升级不算生活事件
            if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return;

            String metric;
            if (Intent.ACTION_PACKAGE_ADDED.equals(intent.getAction())) {
                metric = "app_install";
            } else if (Intent.ACTION_PACKAGE_REMOVED.equals(intent.getAction())) {
                metric = "app_uninstall";
            } else {
                return;
            }

            JSONObject e = new JSONObject();
            e.put("ts", System.currentTimeMillis() / 1000L);
            e.put("domain", "phone");
            e.put("source", "lifebridge");
            e.put("metric", metric);
            e.put("value_text", pkg);

            JSONObject body = new JSONObject();
            JSONArray events = new JSONArray();
            events.put(e);
            body.put("events", events);
            Http.post(app, body.toString());
        } catch (Exception ignored) {
        }
    }
}
