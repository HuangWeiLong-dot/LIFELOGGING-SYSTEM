package com.lifelogging.bridge;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 打字字数：只数「新增了多少个字符」，不保存任何文本内容。
 *
 * 为什么必须是无障碍服务：Android 没有公开的「输入字符计数」API。
 * 自己写输入法能拿到精确按键，但要用户换键盘，代价太大；无障碍的
 * `TYPE_VIEW_TEXT_CHANGED` 事件自带 `getAddedCount()`，是唯一不打扰
 * 用户的方案。
 *
 * 隐私：
 *   · 密码输入框（`isPassword`）整条跳过；
 *   · 拿不到输入框节点时也跳过（宁可不数，也不冒险把密码算进去）；
 *   · 只上报一个数字，text 本身从不离开这个回调。
 *
 * 每 5 分钟发一条 `typing`（value_num = 这 5 分钟新打的字符数）；
 * 服务被杀时把未发送的零头写进 SharedPreferences，下次接着算。
 */
public class TypingService extends AccessibilityService {

    private static final String PREFS = "lifebridge_phone";
    private static final String KEY_PENDING = "typing_pending";
    private static final long FLUSH_MS = 5L * 60L * 1000L;

    private long pending = 0L;
    private long lastFlush = 0L;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        pending = sp.getLong(KEY_PENDING, 0L);
        lastFlush = SystemClock.elapsedRealtime();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null
                || event.getEventType() != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            return;
        }
        CharSequence pkg = event.getPackageName();
        if (!TextUtils.isEmpty(pkg) && pkg.toString().equals(getPackageName())) return;

        // 拿不到节点时无法判断是不是密码框 —— 宁可漏计，也不记密码。
        AccessibilityNodeInfo source = event.getSource();
        if (source == null) return;
        try {
            if (source.isPassword()) return;
        } catch (Exception ignored) {
            return;
        }

        int added = event.getAddedCount();
        if (added <= 0) return;       // 删除、光标移动、整段替换都不算「打出来的字」

        pending += added;
        long now = SystemClock.elapsedRealtime();
        if (lastFlush == 0L) lastFlush = now;
        if (now - lastFlush >= FLUSH_MS) {
            flush();
        }
    }

    private void flush() {
        long count = pending;
        pending = 0L;
        lastFlush = SystemClock.elapsedRealtime();
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putLong(KEY_PENDING, 0L).apply();
        if (count <= 0) return;

        try {
            JSONObject e = new JSONObject();
            e.put("ts", System.currentTimeMillis() / 1000L);
            e.put("domain", "phone");
            e.put("source", "lifebridge");
            e.put("metric", "typing");
            e.put("value_num", count);

            JSONObject body = new JSONObject();
            JSONArray events = new JSONArray();
            events.put(e);
            body.put("events", events);
            Http.post(this, body.toString());
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onDestroy() {
        // 零头落地，下次 onServiceConnected 接着算
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putLong(KEY_PENDING, pending).apply();
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
        // 系统抢占（例如另一个无障碍服务）时不做处理
    }
}
