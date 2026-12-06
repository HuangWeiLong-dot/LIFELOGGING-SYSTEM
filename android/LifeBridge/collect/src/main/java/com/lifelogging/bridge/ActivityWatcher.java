package com.lifelogging.bridge;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

import com.google.android.gms.common.ConnectionResult;
import com.google.android.gms.common.GoogleApiAvailability;
import com.google.android.gms.location.ActivityRecognition;

/**
 * 行为识别：静止 / 走路 / 跑步 / 骑车 / 乘车。
 *
 * 用 Google Play Services 的 ActivityRecognition —— AOSP 没有等价 API，
 * 自己拿加速度积分出来的东西既费电又不可信。没有 GMS 的机器上这里直接
 * 跳过（{@link #available} 会返回 false），不影响其它采集。
 *
 * 5 分钟一次：状态量，不需要秒级。每次上报当前最可能的活动 + 置信度，
 * 下游可以按相邻两条算出「走了多久」。
 */
public final class ActivityWatcher {

    private static final long INTERVAL_MS = 5L * 60L * 1000L;
    private static boolean started = false;

    private ActivityWatcher() {}

    public static boolean available(Context context) {
        try {
            return GoogleApiAvailability.getInstance()
                    .isGooglePlayServicesAvailable(context.getApplicationContext())
                    == ConnectionResult.SUCCESS;
        } catch (Throwable t) {
            return false;
        }
    }

    public static synchronized void start(Context context) {
        if (started) return;
        if (!available(context)) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                && context.checkSelfPermission("android.permission.ACTIVITY_RECOGNITION")
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        Context app = context.getApplicationContext();
        try {
            Intent intent = new Intent(app, ActivityReceiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(app, 1001, intent, flags);
            ActivityRecognition.getClient(app).requestActivityUpdates(INTERVAL_MS, pi);
            started = true;
        } catch (Throwable ignored) {
            // 没装 GMS / 权限被撤：下一轮心跳或下次打开 App 再试
        }
    }
}
