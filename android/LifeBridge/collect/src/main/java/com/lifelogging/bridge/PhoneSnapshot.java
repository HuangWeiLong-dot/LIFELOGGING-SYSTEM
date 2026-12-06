package com.lifelogging.bridge;

import android.app.NotificationManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.TrafficStats;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * 15 分钟一次的手机状态快照：设备状态、流量、步数、新增照片、Wi-Fi、音频出口。
 *
 * 这些都不需要「实时」——它们是**状态量**，由心跳顺带采样即可。
 * 所有读数都只在端上聚合，不发送照片、文件名或任何内容：
 * 照片只数「今天新增了几张」，输入法只数「打了多少个字符」。
 */
public final class PhoneSnapshot {

    private static final String PREFS = "lifebridge_phone";

    private PhoneSnapshot() {}

    public static void send(Context context) {
        Context app = context.getApplicationContext();
        JSONArray events = new JSONArray();
        long now = System.currentTimeMillis() / 1000L;

        addDeviceState(app, now, events);
        addTraffic(app, now, events);
        addSteps(app, now, events);
        addPhotos(app, now, events);
        addWifi(app, now, events);
        addAudioRoute(app, now, events);

        if (events.length() == 0) return;
        try {
            JSONObject body = new JSONObject();
            body.put("events", events);
            Http.post(app, body.toString());
        } catch (Exception ignored) {
        }
    }

    // ── 免打扰 / 铃声模式 / 亮度 ────────────────────────────────

    private static void addDeviceState(Context app, long now, JSONArray out) {
        try {
            int dnd = -1;
            NotificationManager nm =
                    (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) dnd = nm.getCurrentInterruptionFilter();

            int ringer = -1;
            AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) ringer = am.getRingerMode();

            int brightness = Settings.System.getInt(
                    app.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, -1);

            JSONObject meta = new JSONObject();
            meta.put("dnd", dnd);          // 0 all / 1 priority / 2 none / 3 alarms
            meta.put("ringer", ringer);    // 0 silent / 1 vibrate / 2 normal
            meta.put("brightness", brightness);
            // 采集器自己的状态。这两个数不一样时才说明问题在系统那边：
            //   perm=0 listener=0 -> 通知使用权没开
            //   perm=1 listener=0 -> 权限是开的，但服务被解绑/杀掉了
            // 通知、屏幕时长、解锁、Now Playing 全都挂在监听服务上，
            // 而 app_switch / battery / traffic 走的是另一条链路 ——
            // 所以只有这里能看出「半瞎」。
            meta.put("notif_perm", BridgeService.hasAccess(app) ? 1 : 0);
            meta.put("notif_listener", BridgeService.isConnected() ? 1 : 0);

            JSONObject e = base(now, "device_state");
            e.put("meta", meta);
            out.put(e);
        } catch (Exception ignored) {
        }
    }

    // ── 流量（字节，增量）──────────────────────────────────────

    private static void addTraffic(Context app, long now, JSONArray out) {
        try {
            long total = TrafficStats.getTotalRxBytes() + TrafficStats.getTotalTxBytes();
            long mobile = TrafficStats.getMobileRxBytes() + TrafficStats.getMobileTxBytes();
            if (total <= 0 || total == TrafficStats.UNSUPPORTED) return;
            if (mobile < 0) mobile = 0;

            SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long prevTotal = sp.getLong("traffic_total", 0L);
            long prevMobile = sp.getLong("traffic_mobile", 0L);

            long deltaTotal;
            long deltaMobile;
            if (prevTotal > 0 && total >= prevTotal) {
                deltaTotal = total - prevTotal;
                deltaMobile = Math.max(0L, mobile - prevMobile);
            } else {
                // 首次运行 / 重启后计数器归零：只记基线，不把开机以来的总量当成增量
                deltaTotal = 0L;
                deltaMobile = 0L;
            }
            sp.edit()
                    .putLong("traffic_total", total)
                    .putLong("traffic_mobile", mobile)
                    .apply();

            long wifi = Math.max(0L, deltaTotal - deltaMobile);
            if (deltaMobile > 0) out.put(trafficEvent(now, "mobile", deltaMobile));
            if (wifi > 0) out.put(trafficEvent(now, "wifi", wifi));
        } catch (Exception ignored) {
        }
    }

    private static JSONObject trafficEvent(long now, String kind, long bytes) throws Exception {
        JSONObject e = base(now, "traffic");
        e.put("value_text", kind);
        e.put("value_num", bytes);
        return e;
    }

    // ── 步数（取自 StepSensor 维护的累计值）────────────────────

    private static void addSteps(Context app, long now, JSONArray out) {
        try {
            SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long total = sp.getLong(StepSensor.KEY_TOTAL, 0L);
            if (total <= 0) return;
            long reported = sp.getLong("steps_reported", 0L);
            if (total < reported) {          // 重启后传感器累计值归零
                reported = 0L;
            }
            long delta = total - reported;
            if (delta <= 0) return;

            JSONObject e = base(now, "steps");
            e.put("value_num", delta);
            out.put(e);
            sp.edit().putLong("steps_reported", total).apply();
        } catch (Exception ignored) {
        }
    }

    // ── 今天新增的照片张数 ─────────────────────────────────────

    private static void addPhotos(Context app, long now, JSONArray out) {
        try {
            if (!canReadImages(app)) return;

            long dayStart = LocalDate.now()
                    .atStartOfDay(ZoneId.systemDefault()).toEpochSecond();
            int total = countImagesSince(app, dayStart);
            if (total < 0) return;

            SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String today = LocalDate.now().toString();
            int prev = today.equals(sp.getString("photo_day", ""))
                    ? sp.getInt("photo_count", 0) : 0;
            int delta = total - prev;
            sp.edit()
                    .putString("photo_day", today)
                    .putInt("photo_count", total)
                    .apply();
            if (delta <= 0) return;

            JSONObject e = base(now, "photo_added");
            e.put("value_num", delta);
            out.put(e);
        } catch (Exception ignored) {
        }
    }

    private static boolean canReadImages(Context app) {
        int granted = android.content.pm.PackageManager.PERMISSION_GRANTED;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14 的「部分照片」授权：READ_MEDIA_IMAGES 可能被拒，
            // 真正给的是 VISUAL_USER_SELECTED。
            if (app.checkSelfPermission("android.permission.READ_MEDIA_VISUAL_USER_SELECTED") == granted) {
                return true;
            }
        }
        String perm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? "android.permission.READ_MEDIA_IMAGES"
                : "android.permission.READ_EXTERNAL_STORAGE";
        return app.checkSelfPermission(perm) == granted;
    }

    private static int countImagesSince(Context app, long sinceSeconds) {
        ContentResolver cr = app.getContentResolver();
        Uri uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String[] projection = {MediaStore.Images.Media._ID};
        String selection = MediaStore.Images.Media.DATE_ADDED + " >= ?";
        String[] args = {String.valueOf(sinceSeconds)};
        try (Cursor c = cr.query(uri, projection, selection, args, null)) {
            return c == null ? -1 : c.getCount();
        } catch (SecurityException e) {
            return -1;
        }
    }

    // ── Wi-Fi SSID（需要位置权限；只在变化时记）─────────────────

    private static void addWifi(Context app, long now, JSONArray out) {
        try {
            if (app.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return;
            }
            WifiManager wm = (WifiManager) app.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return;
            WifiInfo info = wm.getConnectionInfo();
            if (info == null) return;
            String ssid = info.getSSID();
            if (TextUtils.isEmpty(ssid)) return;
            ssid = ssid.replace("\"", "").trim();
            if (ssid.isEmpty() || ssid.toLowerCase(java.util.Locale.US).contains("unknown")) return;

            SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (ssid.equals(sp.getString("wifi_ssid", ""))) return;
            sp.edit().putString("wifi_ssid", ssid).apply();

            JSONObject e = base(now, "wifi_ssid");
            e.put("value_text", ssid);
            out.put(e);
        } catch (Exception ignored) {
        }
    }

    // ── 当前音频出口（蓝牙耳机 / 音箱 / 有线）───────────────────

    private static void addAudioRoute(Context app, long now, JSONArray out) {
        try {
            AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            if (devices == null) return;

            StringBuilder sb = new StringBuilder();
            for (AudioDeviceInfo d : devices) {
                int type = d.getType();
                if (type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        && type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        && type != AudioDeviceInfo.TYPE_BLE_HEADSET
                        && type != AudioDeviceInfo.TYPE_BLE_SPEAKER
                        && type != AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        && type != AudioDeviceInfo.TYPE_WIRED_HEADSET
                        && type != AudioDeviceInfo.TYPE_USB_HEADSET) {
                    continue;
                }
                String label = routeLabel(type);
                CharSequence name = null;
                try {
                    name = d.getProductName();
                } catch (Exception ignored) {
                }
                if (!TextUtils.isEmpty(name)) label = label + ":" + name;
                if (sb.length() > 0) sb.append(",");
                sb.append(label);
            }
            String route = sb.length() == 0 ? "speaker" : sb.toString();

            SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (route.equals(sp.getString("audio_route", ""))) return;
            sp.edit().putString("audio_route", route).apply();

            JSONObject e = base(now, "audio_route");
            e.put("value_text", route);
            out.put(e);
        } catch (Exception ignored) {
        }
    }

    private static String routeLabel(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                return "bt_a2dp";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                return "bt_sco";
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
                return "ble_headset";
            case AudioDeviceInfo.TYPE_BLE_SPEAKER:
                return "ble_speaker";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                return "wired_headphone";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                return "wired_headset";
            case AudioDeviceInfo.TYPE_USB_HEADSET:
                return "usb_headset";
            default:
                return "audio";
        }
    }

    private static JSONObject base(long now, String metric) throws Exception {
        JSONObject e = new JSONObject();
        e.put("ts", now);
        e.put("domain", "phone");
        e.put("source", "lifebridge");
        e.put("metric", metric);
        return e;
    }
}
