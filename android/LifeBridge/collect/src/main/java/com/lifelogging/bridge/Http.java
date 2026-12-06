package com.lifelogging.bridge;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 单线程顺序 POST 到中继；**发不出去的先进本地 outbox，之后重试**。
 *
 * 为什么要 outbox：这是一条增量流，一条 POST 掉了就是永久少一条 —— 云端不会
 * 自己补回来（不像 Gadgetbridge 那种每次推全量快照的）。而「断网 / 隧道 530 /
 * 服务器重启」这几分钟，恰好和「手机正在被用」重叠得最多。
 *
 * 重试是安全的：中继按 (ts_utc, metric, value_text) 当天去重，events.db 有
 * (source, domain, metric, ts_utc, value_text) 唯一索引 + INSERT OR IGNORE，
 * Worker 读的时候再按同一组去重 —— 同一条发两次不会翻倍。事件的时间戳在 body
 * 里，重发时不改，所以补发也不会被算到「重试那一刻」的日期上。
 *
 * 401/403/400/413 这类「重发也不会成」的直接丢，但**计入 dropped 并由心跳报出去**：
 * 无声丢弃才是最难查的那类缺数据。
 */
public final class Http {
    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();

    /** outbox 一行 = 一次 POST 的 body；前面带上入队时间，好按年龄淘汰。 */
    private static final String FILE = "outbox.jsonl";
    private static final int MAX_LINES = 400;
    private static final int MAX_LINE_CHARS = 100_000;
    private static final long MAX_AGE_MS = 7L * 24L * 3600L * 1000L;

    private static final String PREFS = "lifebridge_outbox";
    private static final String KEY_DROPPED = "dropped";
    private static final String KEY_DROP_REASON = "drop_reason";
    private static final String KEY_FLUSH_TS = "flush_ts";
    private static final String KEY_FLUSH_COUNT = "flush_count";

    private Http() {}

    /** 结果回调；code 为 HTTP 状态码，失败时 -1 并带 error。 */
    public interface Result {
        void onResult(int code, String error);
    }

    private static final class Res {
        int code = -1;
        String error;

        /** 值得留到下次再试的：连不上、超时、网关/服务端错、被限流。 */
        boolean retryable() {
            return code <= 0 || code >= 500 || code == 408 || code == 429;
        }
    }

    public static void post(Context context, String body) {
        post(context, body, null);
    }

    public static void post(final Context context, final String body, final Result cb) {
        final Context app = context.getApplicationContext();
        POOL.execute(() -> {
            Res r = attempt(app, body);
            if (r.code == 200) {
                drain(app);                      // 通了就顺手把积压按顺序冲掉
            } else if (r.retryable()) {
                enqueue(app, body);              // 队列里等下一轮（心跳 / 网络恢复）
            } else {
                recordDrop(app, "http_" + r.code);
            }
            if (cb != null) cb.onResult(r.code, r.error);
        });
    }

    /** 网络恢复、心跳时踢一下队列。 */
    public static void flush(Context context) {
        final Context app = context.getApplicationContext();
        POOL.execute(() -> drain(app));
    }

    /**
     * 把排队情况发成一条 `outbox` 事件（pending 条数 + 累计丢弃数）。
     * 只在「有事可报」时发，正常状态不给事件流添噪音。
     */
    public static void reportQueue(Context context) {
        final Context app = context.getApplicationContext();
        POOL.execute(() -> {
            int pending = countLines(app);
            SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long dropped = sp.getLong(KEY_DROPPED, 0L);
            long flushTs = sp.getLong(KEY_FLUSH_TS, 0L);
            int flushed = sp.getInt(KEY_FLUSH_COUNT, 0);
            boolean recentFlush = flushTs > 0
                    && System.currentTimeMillis() - flushTs < 24L * 3600L * 1000L;
            if (pending == 0 && dropped == 0 && !recentFlush) return;
            try {
                JSONObject meta = new JSONObject();
                meta.put("dropped", dropped);
                meta.put("drop_reason", sp.getString(KEY_DROP_REASON, ""));
                if (recentFlush) meta.put("flushed", flushed);
                JSONObject e = new JSONObject();
                e.put("ts", System.currentTimeMillis() / 1000L);
                e.put("domain", "phone");
                e.put("source", "lifebridge");
                e.put("metric", "outbox");
                e.put("value_num", pending);
                e.put("meta", meta);
                JSONArray events = new JSONArray();
                events.put(e);
                JSONObject body = new JSONObject();
                body.put("events", events);
                // 状态本身掉了不重试（下次心跳还会报），但「报成功」才清计数：
                // 没送达就清等于把丢失记录自己抹掉了。
                if (attempt(app, body.toString()).code == 200) {
                    sp.edit()
                            .putLong(KEY_DROPPED, 0L)
                            .remove(KEY_DROP_REASON)
                            .remove(KEY_FLUSH_TS)
                            .remove(KEY_FLUSH_COUNT)
                            .apply();
                }
            } catch (Exception ignored) {
            }
        });
    }

    /** 真正发一次；不做排队、不递归。 */
    private static Res attempt(Context app, String body) {
        Res r = new Res();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(Config.url(app)).openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(8000);
            c.setReadTimeout(10000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");

            String key = Config.key(app);
            if (!key.isEmpty()) c.setRequestProperty("X-API-Key", key);
            String id = Config.cfId(app);
            String secret = Config.cfSecret(app);
            if (!id.isEmpty()) c.setRequestProperty("CF-Access-Client-Id", id);
            if (!secret.isEmpty()) c.setRequestProperty("CF-Access-Client-Secret", secret);

            try (OutputStream os = c.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            r.code = c.getResponseCode();
        } catch (Exception e) {
            r.code = -1;
            r.error = e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            if (c != null) c.disconnect();
        }
        return r;
    }

    private static File outboxFile(Context app) {
        return new File(app.getFilesDir(), FILE);
    }

    private static void enqueue(Context app, String body) {
        if (body == null) return;
        if (body.length() > MAX_LINE_CHARS) {
            recordDrop(app, "too_large");
            return;
        }
        try {
            List<String> lines = readLines(app);
            if (lines.size() >= MAX_LINES) {
                // 保留新的：旧的多半已经过期或没意义了，但丢了多少要留下痕迹。
                lines.remove(0);
                recordDrop(app, "queue_full");
            }
            lines.add(System.currentTimeMillis() + "\t" + body);
            writeLines(app, lines);
        } catch (Exception ignored) {
            // 连本地队列都写不进去（磁盘满）：这一条只能丢，且无法计数上报
        }
    }

    private static List<String> readLines(Context app) {
        List<String> out = new ArrayList<>();
        File f = outboxFile(app);
        if (!f.exists()) return out;
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.indexOf('\t') > 0) out.add(line);
            }
        } catch (IOException e) {
            out.clear();
        }
        return out;
    }

    private static int countLines(Context app) {
        return readLines(app).size();
    }

    /** 先写临时文件再换名：中途被杀不会留下半截队列。 */
    private static void writeLines(Context app, List<String> lines) {
        File f = outboxFile(app);
        if (lines.isEmpty()) {
            if (f.exists()) f.delete();
            return;
        }
        File tmp = new File(f.getPath() + ".tmp");
        try (FileWriter w = new FileWriter(tmp, false)) {
            for (String s : lines) {
                w.write(s);
                w.write("\n");
            }
        } catch (IOException e) {
            if (tmp.exists()) tmp.delete();
            return;
        }
        if (!tmp.renameTo(f)) {
            tmp.delete();
        }
    }

    private static void drain(Context app) {
        List<String> lines = readLines(app);
        if (lines.isEmpty()) return;

        long now = System.currentTimeMillis();
        List<String> keep = new ArrayList<>();
        int flushed = 0;
        boolean stopped = false;
        for (String line : lines) {
            int tab = line.indexOf('\t');
            if (tab <= 0) continue;
            long queuedAt;
            try {
                queuedAt = Long.parseLong(line.substring(0, tab));
            } catch (NumberFormatException e) {
                recordDrop(app, "bad_line");
                continue;
            }
            if (stopped) {
                keep.add(line);
                continue;
            }
            if (now - queuedAt > MAX_AGE_MS) {
                recordDrop(app, "aged_out");
                continue;
            }
            Res r = attempt(app, line.substring(tab + 1));
            if (r.code == 200) {
                flushed++;
            } else if (r.retryable()) {
                keep.add(line);
                // 中继还在闹：别把整队对着一个不通的地址空跑（每次最长 18 秒）
                stopped = true;
            } else {
                recordDrop(app, "http_" + r.code);
            }
        }

        if (flushed > 0) {
            // 累加：一次心跳之间可能冲了好几轮（每条成功的 POST 都会带一次 drain）。
            SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long ts = sp.getLong(KEY_FLUSH_TS, 0L);
            int before = ts > 0 && now - ts < 24L * 3600L * 1000L
                    ? sp.getInt(KEY_FLUSH_COUNT, 0) : 0;
            sp.edit().putLong(KEY_FLUSH_TS, now)
                    .putInt(KEY_FLUSH_COUNT, before + flushed).apply();
        }
        writeLines(app, keep);
    }

    private static void recordDrop(Context app, String reason) {
        try {
            SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            sp.edit()
                    .putLong(KEY_DROPPED, sp.getLong(KEY_DROPPED, 0L) + 1L)
                    .putString(KEY_DROP_REASON, reason)
                    .apply();
        } catch (Exception ignored) {
        }
    }
}
