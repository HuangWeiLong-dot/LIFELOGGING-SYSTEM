package com.lifelogging.bridge;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.TreeMap;

/**
 * 系统历史事件流 → `app_switch` + `screen_on` / `screen_off`。
 *
 * 为什么用 queryEvents 而不是轮询当前应用 / 收广播：事件里带的是**系统记录的时间戳**，
 * 设备睡眠、服务被推迟时，下次醒来会把这期间真实发生的事补回来 ——
 * 轮询只能看到「现在是谁」，广播只在进程醒着时才收得到，中间那段全丢。
 * Tasker 那条链路能给你 200 条/天，靠的也是同一个数据源。
 *
 * 需要「使用情况访问」权限（设置里的 Usage access）。没授权时静默跳过，
 * 和其它采集项一样：缺一个源不影响别的；屏幕那两条会退回广播（见 ScreenWatcher）。
 *
 * 每 20 秒拉一次。只把**与上一条不同**的包名发出去，避免同一应用反复上报。
 */
public final class UsageWatcher {

    private static final long INTERVAL_MS = 20_000L;
    /** 进程被杀后重新拉起，最多往回补多久。太长的补发会和中继上已有的重复。 */
    private static final long MAX_BACKFILL_MS = 6L * 60L * 60L * 1000L;
    /**
     * 屏幕开关的回补窗口：app_switch 之外没有第二个源在写这两个 metric
     * （广播只在没有 Usage 权限时兜底，见 ScreenWatcher），所以敢往系统保留期
     * 的长度补 —— 整机掉电、App 被冻结几天，回来后照样补得回来。
     */
    private static final long MAX_SCREEN_BACKFILL_MS = 7L * 24L * 3600L * 1000L;
    /** 探针窗口：系统保留期各厂商不同（MIUI 通常更短），问 30 天看实际能读到多远。 */
    private static final long PROBE_WINDOW_MS = 30L * 24L * 3600L * 1000L;
    private static final String PREFS = "lifebridge_usage";
    private static final String KEY_LAST_TS = "last_ts";
    private static final String KEY_SCREEN_LAST_TS = "screen_last_ts";
    private static final String KEY_USAGE_DAY = "usage_day";
    private static final String KEY_USAGE_TOTALS = "usage_totals";
    private static final String KEY_SCREEN_STATE = "screen_state";
    private static final String KEY_PROBE_DAY = "probe_day";

    /** app_usage 的快照节奏：15 分钟一次，和 Tasker 那个 Profile 的窗口一致。 */
    private static final long USAGE_SNAPSHOT_MS = 15L * 60L * 1000L;
    /** 一个窗口里前台不足 30 秒的应用不值得单独记一条。 */
    private static final long APP_USAGE_MIN_SECONDS = 30L;

    private static HandlerThread thread;
    private static volatile boolean running = false;
    private static String lastPkg = "";
    private static String lastScreen = "";
    private static long lastTs = 0L;
    private static long screenTs = 0L;
    private static long lastUsageAt = 0L;

    private UsageWatcher() {}

    /** 系统设置里是否已授予 Usage access。 */
    public static boolean hasAccess(Context context) {
        try {
            Context app = context.getApplicationContext();
            AppOpsManager ops = (AppOpsManager) app.getSystemService(Context.APP_OPS_SERVICE);
            if (ops == null) return false;
            int mode = ops.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    app.getPackageName());
            if (mode == AppOpsManager.MODE_DEFAULT) {
                return app.checkCallingOrSelfPermission(
                        android.Manifest.permission.PACKAGE_USAGE_STATS)
                        == PackageManager.PERMISSION_GRANTED;
            }
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    /** 幂等：重复调用只会有一个轮询线程。授权之前调用会直接返回，授权后再调一次即可。 */
    public static synchronized void start(Context context) {
        if (running) return;
        final Context app = context.getApplicationContext();
        if (!hasAccess(app)) return;

        SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long saved = sp.getLong(KEY_LAST_TS, 0L);
        long now = System.currentTimeMillis();
        // 第一次运行（包括从旧版升级）从「现在」开始，不回头补 ——
        // 那段时间 Tasker 可能已经发过同一条 app_switch，补发只会重复计数。
        lastTs = saved > 0 ? Math.max(saved, now - MAX_BACKFILL_MS) : now;
        // 旧版本没有这个游标（升级后 = 0）：这时跟着 app_switch 从「现在」起算，
        // 不把系统里已有的历史整段倒出来 —— 那几天广播已经发过同名 metric，
        // 差一秒就是两条，屏幕次数会被虚增。能补哪几天由 bridge_probe 的每天计数决定。
        long savedScreen = sp.getLong(KEY_SCREEN_LAST_TS, 0L);
        screenTs = savedScreen > 0 ? Math.max(savedScreen, now - MAX_SCREEN_BACKFILL_MS) : lastTs;
        lastScreen = sp.getString(KEY_SCREEN_STATE, "");

        running = true;
        thread = new HandlerThread("lifebridge-usage");
        thread.start();
        final Handler handler = new Handler(thread.getLooper());
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                try {
                    poll(app);
                } catch (Exception ignored) {
                    // 权限被撤回 / 系统接口异常：下一轮再试，不拖垮采集线程
                }
                handler.postDelayed(this, INTERVAL_MS);
            }
        });
    }

    private static void poll(Context ctx) {
        long now = System.currentTimeMillis();
        long from = Math.min(lastTs, screenTs);
        if (from <= 0 || from >= now) return;

        UsageStatsManager usm =
                (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return;

        UsageEvents events = usm.queryEvents(from, now);
        if (events == null) {
            lastTs = screenTs = now;
            return;
        }

        UsageEvents.Event ev = new UsageEvents.Event();
        JSONArray out = new JSONArray();
        while (events.hasNextEvent()) {
            events.getNextEvent(ev);
            long ts = ev.getTimeStamp();

            String screen = screenMetric(ev.getEventType());
            if (screen != null) {
                if (ts <= screenTs) continue;
                // 相邻同向的两次不算一次新的开关（亮屏后解锁等操作可能连着补发）。
                if (screen.equals(lastScreen)) continue;
                lastScreen = screen;
                // 只把「今天」的事件计入本地信号：整机掉电几天后补回来的历史事件
                // 该进中继，不该改 App 上今天亮了多少次屏。
                if (LocalDate.ofInstant(
                        Instant.ofEpochMilli(ts), ZoneId.systemDefault()).isEqual(LocalDate.now())) {
                    SignalStore.onScreen(ctx, screen);
                }
                add(out, ts / 1000L, screen, null);
                continue;
            }

            if (ts <= lastTs) continue;

            // MOVE_TO_FOREGROUND 与 API 29 的 ACTIVITY_RESUMED 是同一个值（1）。
            // 用旧常量可以同时兼容 minSdk 26 和新系统。
            if (ev.getEventType() != UsageEvents.Event.MOVE_TO_FOREGROUND) continue;

            String pkg = ev.getPackageName();
            if (TextUtils.isEmpty(pkg)) continue;
            if (pkg.equals(ctx.getPackageName())) continue;   // 自己不算前台活动
            if (pkg.equals(lastPkg)) continue;                // 没有真正切换

            lastPkg = pkg;
            add(out, ts / 1000L, "app_switch", pkg);
        }

        lastTs = screenTs = now;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_TS, lastTs)
                .putLong(KEY_SCREEN_LAST_TS, screenTs)
                .putString(KEY_SCREEN_STATE, lastScreen)
                .apply();

        if (out.length() > 0) {
            try {
                JSONObject body = new JSONObject();
                body.put("events", out);
                Http.post(ctx, body.toString());
            } catch (Exception ignored) {
            }
        }

        // 实测应用时长：和切换事件走同一个权限，但口径不同 ——
        // 这个是系统统计的「每个应用在前台待了多少秒」，不会因为漏一次切换就记错。
        if (lastUsageAt == 0L || now - lastUsageAt >= USAGE_SNAPSHOT_MS) {
            lastUsageAt = now;
            try {
                snapshotAppUsage(ctx, now);
            } catch (Exception ignored) {
            }
        }

        try {
            probeHistory(ctx, usm, now);
        } catch (Exception ignored) {
        }
    }

    /**
     * 屏幕亮灭在系统事件里的公开名字。
     * （隐藏的 SCREEN_ON/OFF 不在 android.jar 里，取值 15/16 这对等价语义。）
     */
    private static String screenMetric(int eventType) {
        if (eventType == UsageEvents.Event.SCREEN_INTERACTIVE) return "screen_on";
        if (eventType == UsageEvents.Event.SCREEN_NON_INTERACTIVE) return "screen_off";
        return null;
    }

    private static void add(JSONArray out, long tsSec, String metric, String valueText) {
        try {
            JSONObject e = new JSONObject();
            e.put("ts", tsSec);
            e.put("domain", "phone");
            e.put("source", "lifebridge");
            e.put("metric", metric);
            if (valueText != null) e.put("value_text", valueText);
            out.put(e);
        } catch (Exception ignored) {
        }
    }

    /**
     * 一次性回补：把系统历史里 `fromMs` 之后的屏幕事件按天补发到中继。
     *
     * 只碰屏幕两条，不碰 app_switch —— 切换那条 Tasker 也在发，补历史会撞车；
     * 而且常规轮询的游标已经在「现在」，不会把这些历史再发一遍。重跑同一段也
     * 不会翻倍（中继按 (ts, metric, value_text) 去重）。
     *
     * 一天一个 POST：某天失败不牵连别天，也在 outbox 的单条长度限制之内。
     *
     * @return 补了什么（`2026-12-02:258,...`），给 logcat 和 bridge_probe 用。
     */
    public static String backfillScreen(Context context, long fromMs) {
        final Context app = context.getApplicationContext();
        if (!hasAccess(app)) return "usage access missing";
        UsageStatsManager usm =
                (UsageStatsManager) app.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return "no UsageStatsManager";

        long now = System.currentTimeMillis();
        if (fromMs <= 0 || fromMs >= now) return "bad from_ms";
        UsageEvents history = usm.queryEvents(fromMs, now);
        if (history == null) return "queryEvents returned null";

        TreeMap<String, JSONArray> byDay = new TreeMap<>();
        String prev = "";
        UsageEvents.Event ev = new UsageEvents.Event();
        while (history.hasNextEvent()) {
            history.getNextEvent(ev);
            String metric = screenMetric(ev.getEventType());
            if (metric == null) continue;
            long ts = ev.getTimeStamp();
            // 相邻同向不算一次新开关 —— 和常规轮询同一口径，否则补发和实时的数对不上。
            if (metric.equals(prev)) continue;
            prev = metric;
            String day = LocalDate.ofInstant(
                    Instant.ofEpochMilli(ts), ZoneId.systemDefault()).toString();
            JSONArray arr = byDay.get(day);
            if (arr == null) {
                arr = new JSONArray();
                byDay.put(day, arr);
            }
            add(arr, ts / 1000L, metric, null);
        }

        StringBuilder sent = new StringBuilder();
        for (Map.Entry<String, JSONArray> en : byDay.entrySet()) {
            JSONArray arr = en.getValue();
            if (arr.length() == 0) continue;
            try {
                JSONObject body = new JSONObject();
                body.put("events", arr);
                Http.post(app, body.toString());
                if (sent.length() > 0) sent.append(',');
                sent.append(en.getKey()).append(':').append(arr.length());
            } catch (Exception ignored) {
            }
        }

        // 回执走同一条队列（顺序在其后）：中继里看到它，就说明前面的 POST 至少交出去了。
        try {
            JSONObject e = new JSONObject();
            e.put("ts", System.currentTimeMillis() / 1000L);
            e.put("domain", "phone");
            e.put("source", "lifebridge");
            e.put("metric", "bridge_probe");
            e.put("value_text", "backfill_sent=" + sent);
            JSONArray arr = new JSONArray();
            arr.put(e);
            JSONObject body = new JSONObject();
            body.put("events", arr);
            Http.post(app, body.toString());
        } catch (Exception ignored) {
        }
        return sent.length() > 0 ? sent.toString() : "no screen events in window";
    }

    /**
     * 诊断探针：本机 UsageEvents 覆盖到哪几天、每天各有多少屏幕开关。
     *
     * 换用系统历史源之后，「12-01~12-06 补不补得回、补几天」取决于系统的保留期，
     * 而保留期是厂商定的（MIUI 往往比 AOSP 短），只能实机问。探针把**每天的事件数**
     * 一起报回来，好和中继上 `phone-<day>.jsonl` 里已有的条数对齐：
     * 系统有、中继没有的那些天才是能补且不会重复的。
     *
     * 一天最多一条，不占事件流的量级。
     */
    private static void probeHistory(Context ctx, UsageStatsManager usm, long now) {
        String today = LocalDate.now().toString();
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (today.equals(sp.getString(KEY_PROBE_DAY, ""))) return;
        sp.edit().putString(KEY_PROBE_DAY, today).apply();

        long earliest = 0L;
        int total = 0;
        int screenEvents = 0;
        TreeMap<String, int[]> perDay = new TreeMap<>();
        UsageEvents history = usm.queryEvents(now - PROBE_WINDOW_MS, now);
        if (history != null) {
            UsageEvents.Event ev = new UsageEvents.Event();
            while (history.hasNextEvent()) {
                history.getNextEvent(ev);
                total++;
                long ts = ev.getTimeStamp();
                if (ts > 0 && (earliest == 0L || ts < earliest)) earliest = ts;
                String screen = screenMetric(ev.getEventType());
                if (screen == null) continue;
                screenEvents++;
                String day = LocalDate.ofInstant(
                        Instant.ofEpochMilli(ts), ZoneId.systemDefault()).toString();
                int[] pair = perDay.get(day);
                if (pair == null) {
                    pair = new int[2];
                    perDay.put(day, pair);
                }
                pair["screen_on".equals(screen) ? 0 : 1]++;
            }
        }
        if (earliest == 0L) return;

        StringBuilder days = new StringBuilder();
        for (Map.Entry<String, int[]> en : perDay.entrySet()) {
            if (days.length() > 0) days.append(',');
            days.append(en.getKey()).append(':')
                    .append(en.getValue()[0]).append('/').append(en.getValue()[1]);
        }

        try {
            JSONObject meta = new JSONObject();
            meta.put("earliest_ts", earliest / 1000L);
            meta.put("window_days", PROBE_WINDOW_MS / 86_400_000L);
            meta.put("events", total);
            meta.put("screen_events", screenEvents);
            meta.put("screen_per_day", days.toString());
            JSONObject e = new JSONObject();
            e.put("ts", now / 1000L);
            e.put("domain", "phone");
            e.put("source", "lifebridge");
            // 专用 metric：和 bridge_test 一样，不会被当成音乐或别的行为数据
            e.put("metric", "bridge_probe");
            e.put("value_text", "usage_history_earliest=" + LocalDate.ofInstant(
                    Instant.ofEpochMilli(earliest), ZoneId.systemDefault())
                    + ";screen_on_off=" + days);
            JSONArray arr = new JSONArray();
            arr.put(e);
            JSONObject body = new JSONObject();
            body.put("events", arr);
            Http.post(ctx, body.toString());
        } catch (Exception ignored) {
        }
    }

    /**
     * 一天的累计前台秒数 → 与上次快照的差值 → `app_usage`。
     *
     * 用累计值做差、而不是自己配对 RESUMED/PAUSED：进程被杀、设备重启都不会
     * 让账目错位；新的一天 / 新装的应用从 0 起算，差值自然是对的。
     * 第一次快照（当天还没有基线）会把当天到此刻的累计量发出去。
     */
    private static void snapshotAppUsage(Context ctx, long now) {
        UsageStatsManager usm =
                (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return;

        LocalDate today = LocalDate.now();
        long startMs = today.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        Map<String, UsageStats> stats = usm.queryAndAggregateUsageStats(startMs, now);
        if (stats == null || stats.isEmpty()) return;

        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        JSONObject prev = new JSONObject();
        if (today.toString().equals(sp.getString(KEY_USAGE_DAY, ""))) {
            try {
                prev = new JSONObject(sp.getString(KEY_USAGE_TOTALS, "{}"));
            } catch (Exception ignored) {
            }
        }

        JSONObject next = new JSONObject();
        JSONArray out = new JSONArray();
        long nowSec = now / 1000L;
        for (Map.Entry<String, UsageStats> en : stats.entrySet()) {
            String pkg = en.getKey();
            if (TextUtils.isEmpty(pkg) || pkg.equals(ctx.getPackageName())) continue;
            long total = en.getValue().getTotalTimeInForeground() / 1000L;
            if (total <= 0) continue;
            long before = prev.optLong(pkg, 0L);
            long delta = total - before;
            if (delta >= APP_USAGE_MIN_SECONDS) {
                try {
                    JSONObject e = new JSONObject();
                    e.put("ts", nowSec);
                    e.put("domain", "phone");
                    e.put("source", "lifebridge");
                    e.put("metric", "app_usage");
                    e.put("value_text", pkg);
                    e.put("value_num", delta);
                    out.put(e);
                } catch (Exception ignored) {
                }
            }
            try {
                next.put(pkg, total);
            } catch (Exception ignored) {
            }
        }

        sp.edit()
                .putString(KEY_USAGE_DAY, today.toString())
                .putString(KEY_USAGE_TOTALS, next.toString())
                .apply();

        if (out.length() == 0) return;
        try {
            JSONObject body = new JSONObject();
            body.put("events", out);
            Http.post(ctx, body.toString());
        } catch (Exception ignored) {
        }
    }
}
