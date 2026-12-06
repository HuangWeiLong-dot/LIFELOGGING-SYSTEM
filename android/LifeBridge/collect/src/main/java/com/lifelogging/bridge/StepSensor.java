package com.lifelogging.bridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;

/**
 * 计步传感器 → 本地累计值。
 *
 * `TYPE_STEP_COUNTER` 给的是「开机以来的总步数」，这里只负责把它落到
 * SharedPreferences；具体每天增加多少由 {@link PhoneSnapshot} 做差得出。
 * 用硬件计步器而不是自己算加速度：耗电可以忽略，也不会把「晃动」算成步。
 *
 * Android 10+ 需要 ACTIVITY_RECOGNITION 权限；没有时静默跳过。
 */
public final class StepSensor implements SensorEventListener {

    public static final String KEY_TOTAL = "step_total";

    private static StepSensor active;

    private final Context app;
    private final SensorManager manager;

    private StepSensor(Context app, SensorManager manager) {
        this.app = app;
        this.manager = manager;
    }

    public static synchronized void start(Context context) {
        if (active != null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                && context.checkSelfPermission("android.permission.ACTIVITY_RECOGNITION")
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return;
        }
        Context app = context.getApplicationContext();
        SensorManager sm = (SensorManager) app.getSystemService(Context.SENSOR_SERVICE);
        if (sm == null) return;
        Sensor sensor = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER);
        if (sensor == null) return;
        StepSensor w = new StepSensor(app, sm);
        try {
            if (sm.registerListener(w, sensor, SensorManager.SENSOR_DELAY_NORMAL)) {
                active = w;
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event == null || event.values == null || event.values.length == 0) return;
        long total = (long) event.values[0];
        if (total < 0) return;
        SharedPreferences sp = app.getSharedPreferences("lifebridge_phone", Context.MODE_PRIVATE);
        sp.edit().putLong(KEY_TOTAL, total).apply();
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        // 不需要
    }
}
