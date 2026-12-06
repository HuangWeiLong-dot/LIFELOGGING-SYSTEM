package com.lifelogging.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 屏幕亮灭 / 解锁广播：`unlock` 的主源，`screen_on` / `screen_off` 的兜底源。
 *
 * ⚠️ 原来这三个 action 注册在 `BridgeService.onListenerConnected()` 里，
 *    于是「通知使用权掉了」会把屏幕和解锁一起带走 —— 站点上 SCREEN TIME /
 *    UNLOCKS 全变 0，而 `app_switch` 一直在进，谁都不报错。前台服务和通知
 *    监听服务的生死无关，所以注册挪到这里。
 *
 * 屏幕开关优先由 `UsageWatcher` 从系统事件历史取（广播只在进程醒着时才收得到，
 * 整机 Deep Sleep / 被杀期间的那一段会整块丢失）。这里只在**没有 Usage 权限**
 * 时才发这两条，避免同一个开关记两次。`unlock` 没有对应的系统历史，只能靠广播。
 *
 * 这些 action 只能动态注册（Android 8+ 不再投递隐式广播）；挂在
 * application context 上，进程活着就一直收。
 */
public final class ScreenWatcher {

    private static volatile boolean registered = false;
    private static Context app;

    private ScreenWatcher() {}

    /** 幂等：重复调用只会注册一次（前台服务 onCreate / onStartCommand 都会调）。 */
    public static void start(Context context) {
        if (registered) return;
        synchronized (ScreenWatcher.class) {
            if (registered) return;
            app = context.getApplicationContext();
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            app.registerReceiver(new Receiver(), filter);
            registered = true;
        }
    }

    private static final class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            String metric;
            if (Intent.ACTION_SCREEN_ON.equals(action)) {
                metric = "screen_on";
            } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                metric = "screen_off";
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                metric = "unlock";
            } else {
                return;
            }
            // 有 Usage 权限时屏幕那两条归 UsageWatcher（带系统时间戳、可回补）。
            if (!metric.equals("unlock") && UsageWatcher.hasAccess(context)) return;
            SignalStore.onScreen(context, metric);
            send(metric);
        }
    }

    private static void send(String metric) {
        Context ctx = app;
        if (ctx == null) return;
        try {
            JSONObject e = new JSONObject();
            e.put("ts", System.currentTimeMillis() / 1000);
            e.put("domain", "phone");
            e.put("source", "lifebridge");
            e.put("metric", metric);
            JSONArray events = new JSONArray();
            events.put(e);
            JSONObject body = new JSONObject();
            body.put("events", events);
            Http.post(ctx, body.toString());
        } catch (Exception ignored) {
        }
    }
}
