package com.lifelogging.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Process;
import android.util.Log;

/** 重启 / 覆盖安装后闹钟会丢，重新排一次。 */
public class BootReceiver extends BroadcastReceiver {

    /**
     * 历史回补开关：`adb shell am broadcast -n com.lifelogging.bridge/.BootReceiver --el from_ms <ms>`。
     * 采集器哑掉的那几天只有手机上的系统历史还留着，只能从端侧发。
     */
    public static final String BACKFILL = "com.lifelogging.bridge.BACKFILL_SCREEN";

    @Override
    public void onReceive(Context context, Intent intent) {
        Context app = context.getApplicationContext();

        if (BACKFILL.equals(intent.getAction())) {
            // 这个 receiver 因为要收 BOOT_COMPLETED 才是 exported 的，所以对外来的
            // 广播先验一下：只认 adb（shell）、系统、和自家进程。
            int uid = Binder.getCallingUid();
            if (uid != 2000 && uid != Process.SYSTEM_UID && uid != Process.myUid()) return;
            long from = intent.getLongExtra("from_ms", 0L);
            PendingResult pr = goAsync();       // 读几天历史 + 排队 POST，别在 receiver 里被掐掉
            new Thread(() -> {
                try {
                    Log.i("LifeBridge", "backfill_screen -> " + UsageWatcher.backfillScreen(app, from));
                } catch (Exception e) {
                    Log.w("LifeBridge", "backfill_screen failed", e);
                } finally {
                    pr.finish();
                }
            }, "lifebridge-backfill").start();
            return;
        }

        Heartbeat.schedule(app);
        Heartbeat.sendNow(app);

        Intent service = new Intent(app, BridgeForegroundService.class);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            app.startForegroundService(service);
        } else {
            app.startService(service);
        }
    }
}
