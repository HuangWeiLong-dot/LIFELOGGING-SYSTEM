package com.lifelogging.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.google.android.gms.location.ActivityRecognitionResult;
import com.google.android.gms.location.DetectedActivity;

import org.json.JSONArray;
import org.json.JSONObject;

/** ActivityRecognition 的 PendingIntent 落点：最可能的活动 → `activity` 事件。 */
public class ActivityReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (!ActivityRecognitionResult.hasResult(intent)) return;
            ActivityRecognitionResult result = ActivityRecognitionResult.extractResult(intent);
            if (result == null) return;
            DetectedActivity best = result.getMostProbableActivity();
            if (best == null) return;

            JSONObject meta = new JSONObject();
            meta.put("confidence", best.getConfidence());
            meta.put("code", best.getType());

            JSONObject e = new JSONObject();
            e.put("ts", System.currentTimeMillis() / 1000L);
            e.put("domain", "phone");
            e.put("source", "lifebridge");
            e.put("metric", "activity");
            e.put("value_text", label(best.getType()));
            e.put("meta", meta);

            JSONObject body = new JSONObject();
            JSONArray events = new JSONArray();
            events.put(e);
            body.put("events", events);
            Http.post(context.getApplicationContext(), body.toString());
        } catch (Throwable ignored) {
            // 没有 GMS / 结果损坏 —— 丢这一条不影响别的采集
        }
    }

    private static String label(int type) {
        switch (type) {
            case DetectedActivity.IN_VEHICLE:
                return "in_vehicle";
            case DetectedActivity.ON_BICYCLE:
                return "on_bicycle";
            case DetectedActivity.ON_FOOT:
                return "on_foot";
            case DetectedActivity.STILL:
                return "still";
            case DetectedActivity.WALKING:
                return "walking";
            case DetectedActivity.RUNNING:
                return "running";
            case DetectedActivity.TILTING:
                return "tilting";
            default:
                return "unknown";
        }
    }
}
