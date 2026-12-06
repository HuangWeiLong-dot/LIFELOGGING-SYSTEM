package com.lifelogging.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * 常驻通知：一是让用户看得见它在跑，二是 foreground service 的优先级
 * 比普通后台进程高，通知监听服务不容易被系统回收。
 */
public class BridgeForegroundService extends Service {

    private static final String CHANNEL = "lifebridge_status";
    private static final int NOTIFICATION_ID = 42;

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL, "LifeBridge Status", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Collector running state");
            channel.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(channel);
        }
        // 前台应用切换（app_switch / app_usage）。没有「使用情况访问」权限时它会
        // 直接返回，授权后 App 回到前台会再调一次。
        UsageWatcher.start(this);
        // 硬件计步器 + 行为识别（静止/走路/跑步/骑车/乘车）
        StepSensor.start(this);
        ActivityWatcher.start(this);
        // 屏幕亮灭 / 解锁。挂在这里而不是通知监听服务上：通知使用权掉了的时候，
        // 这三类事件不该跟着一起消失。
        ScreenWatcher.start(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 服务已在跑时不会再走 onCreate，但用户可能刚授权；
        // 这几个 start() 都是幂等的，这里再试一次。
        UsageWatcher.start(this);
        StepSensor.start(this);
        ActivityWatcher.start(this);
        ScreenWatcher.start(this);
        Notification notification = build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
        return START_STICKY;
    }

    private Notification build() {
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? new Notification.Builder(this, CHANNEL)
            : new Notification.Builder(this);
        return builder
            .setContentTitle("LifeBridge is collecting")
            .setContentText("Music · Screen · Apps · Battery · Network · Notifications")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setShowWhen(false)
            .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
