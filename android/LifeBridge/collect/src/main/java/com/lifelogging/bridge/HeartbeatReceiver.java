package com.lifelogging.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 定时闹钟 + 插拔电源时触发：发一条 battery/network，顺带补发积压的 app_switch。 */
public class HeartbeatReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        final Context app = context.getApplicationContext();
        Heartbeat.sendNow(app);
        // 常驻服务被系统回收后，app_switch 会跟着断。借这次闹钟把进程唤醒、
        // 把断档期间的前台切换补发出去（UsageWatcher 会从上次的 last_ts 接着查）。
        UsageWatcher.start(app);
        // 上面的 HTTP 是异步的，给它在 onReceive 结束后几秒钟活口。
        final PendingResult pending = goAsync();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(4000L);
                } catch (InterruptedException ignored) {
                }
                pending.finish();
            }
        }).start();
    }
}

