#!/usr/bin/env python3
"""反射弧：从当天数据里认出一个**现在值得打断你**的状态，推一句飞书。

**它和「问答」的区别**

    问答是你问、它答；这里没人问。它只在一条规则**确定成立**的时候开口，
    而且每条规则一天最多一次。规则是确定性的 —— 没有模型、没有概率、
    不猜「你可能累了」。理由和 live.py 开头那段一样：一个会瞎猜的提醒，
    比没有提醒更快被关掉。

**为什么只提醒，不执行**

    「连续坐了 4 小时就关掉网卡」听着很硬核，但它只要误报一次，代价就是
    你正在做的事被硬生生打断 —— 然后你会把整个系统关掉。所以这里只发一句话，
    不做任何不可逆的动作。

**为什么不用神经网络/预测**

    现在的数据是「6 天、138 条回答」，任何模型都只会学到噪声。等自评标签
    （state/labels.jsonl）攒够 60 天再谈预测。在那之前，确定性的阈值反而更准。

规则和阈值（都可以直接在下面改）：

    late_night       00:30–04:00 之间，手机 20 分钟内还有活动
    screen_heavy     18:00 之后，手机亮屏 ≥ 6 小时
    leisure_heavy    18:00 之后，单个娱乐应用 ≥ 3 小时
    long_desktop     电脑快照新鲜（≤30 分钟）且同一窗口连续 ≥ 3 小时
    sensor_silent    手机活动整整 13 小时没有
    collector_blind  心跳里 notif_listener 连续两次为 0，而心跳本身还是新鲜的
    day_degraded     当天有 app_switch、心跳也新鲜，却一条 screen_on 都没有
"""

from __future__ import annotations

import os
from datetime import datetime, timedelta
from typing import Any

# ── 阈值 ────────────────────────────────────────────────────────────
SCREEN_MIN = int(os.environ.get("REFLEX_SCREEN_MIN", "360"))
LEISURE_MIN = int(os.environ.get("REFLEX_LEISURE_MIN", "180"))
DESKTOP_MIN = int(os.environ.get("REFLEX_DESKTOP_MIN", "180"))
# 电脑快照超过这么久没更新就不算「现在」—— 笔记本一天只醒几小时，
# 一份 5 小时前的快照不能拿来判断「你已经连续坐了 3 小时」。
DESKTOP_FRESH_MIN = int(os.environ.get("REFLEX_DESKTOP_FRESH_MIN", "30"))
# 最近一次手机活动距现在多久算「还在用」。
ACTIVE_MIN = int(os.environ.get("REFLEX_ACTIVE_MIN", "20"))
# 两条提醒之间至少隔这么久。连着响三次的提醒 = 噪音。
MIN_GAP_MIN = int(os.environ.get("REFLEX_MIN_GAP_MIN", "60"))

# Sensors哑了：白天（>=13 点）最近一次手机活动已经过去这么久。
# ⚠️ 这个阈值要能容忍一次长睡。8 小时睡眠是常态，13 小时才值得怀疑 ——
#    而 Tasker 半夜被杀的话，到下午正好就是这个数。
SENSOR_STALE_HOURS = float(os.environ.get("REFLEX_SENSOR_STALE_HOURS", "13"))
SENSOR_CHECK_FROM_HOUR = 13

# 采集器半瞎：心跳里的 notif_listener 连续两次是 0。
#
# ⚠️ 为什么 `sensor_silent` 抓不到这种情况 —— 它只看「手机今天有没有活动」，
#    而 app_switch / battery / traffic 走的是轮询那条链路，通知使用权掉了以后
#    它们**照常上报**。2026-12-02 起通知、亮屏、解锁、Now Playing 全停，
#    但没有任何一条规则响过：`sensor_silent` 看到的是一天几百条 app_switch。
#    所以这里读的是设备自己报上来的状态量，不是「事件多不多」。
#
# 心跳每 15 分钟一条；超过 LISTENER_FRESH_MIN 没有心跳 = 手机没电/没网，
# 那是另一回事，不该报「权限掉了」。
LISTENER_FRESH_MIN = int(os.environ.get("REFLEX_LISTENER_FRESH_MIN", "45"))

# 当天不变量：手机只要在用，screen_on 就不可能是 0。
#
# 这条**不依赖新 App 的 notif_listener 字段**，所以老版本也能抓到同一类缺数据
# （2026-12-02 起亮屏/解锁/通知全停，而 app_switch 一天几百条，没有任何规则响过）。
# 起点放在 12 点：半天不碰手机是可能的，一整个上午一次都没亮屏不是。
DEGRADED_FROM_HOUR = int(os.environ.get("REFLEX_DEGRADED_FROM_HOUR", "12"))
DEGRADED_MIN_SWITCHES = int(os.environ.get("REFLEX_DEGRADED_MIN_SWITCHES", "5"))

# 只有通知监听服务能给出的事件。最后一条的时间用来回答「从什么时候开始瞎的」。
_LISTENER_METRICS = frozenset({
    "notification", "notification_action", "screen_on", "screen_off",
    "unlock", "music",
})

# 夜里这几个小时只有「Late night」能说话；其余规则白天才有意义。
QUIET_FROM_HOUR = 23
QUIET_TO_HOUR = 8

# Late night规则的窗口（左闭右开）。
LATE_FROM = (0, 30)
LATE_TO_HOUR = 4

# ⚠️ 和 `normalize.PHONE_LEISURE_APPS` **必须一致**。这里不能 import 那份：
#    normalize.py 在 import 时就 load_config()，而机器人要能在配置坏掉时
#    照样起得来（见 live.py 开头的「惰性依赖」）。smoke_test 钉住两份相等。
LEISURE_APPS = frozenset({
    "WeChat", "QQ", "Weibo", "Douyin", "Bilibili", "Xiaohongshu",
    "Taobao", "JD", "Pinduoduo", "Xianyu", "NetEase Music",
})

_ACTIVITY_METRICS = frozenset({"unlock", "screen_on", "app_switch"})

# 提醒发出后，在这些时间点各记一次「后来发生了什么」。
#
# ⚠️ 只记录，不评价。15 分钟后解锁 0 次可能表示「你听了」，也可能表示
#    「你把手机放桌上走了」—— 现在下结论就是编故事。等积累了足够的
#    「提醒 → 行为」配对，才谈得上「哪条提醒有效」。
OUTCOME_WINDOWS = (15, 60)


def _dt(v: Any) -> datetime | None:
    if not v:
        return None
    try:
        d = datetime.fromisoformat(str(v).replace("Z", "+00:00"))
    except ValueError:
        return None
    return d if d.tzinfo else None


def _hm(minutes: float) -> str:
    total = int(round(minutes))
    h, m = divmod(total, 60)
    if h and m:
        return f"{h}h {m}m"
    if h:
        return f"{h}h"
    return f"{m}m"


def _last_activity(events: list[dict]) -> datetime | None:
    """最近一次手机活动的时间。**只看活动类事件** —— 位置事件也会持续上报，
    拿它当「他还在用手机」等于一晚都在响。"""
    ts = [_dt(e.get("ts_utc")) for e in events
          if isinstance(e, dict) and e.get("metric") in _ACTIVITY_METRICS]
    ts = [t for t in ts if t is not None]
    return max(ts) if ts else None


def _device_states(events: list[dict], limit: int = 2) -> list[tuple[datetime, dict]]:
    """最近的几条 `device_state` 心跳，新的在前。"""
    rows: list[tuple[datetime, dict]] = []
    for e in events:
        if isinstance(e, dict) and e.get("metric") == "device_state":
            t = _dt(e.get("ts_utc"))
            if t is not None:
                rows.append((t, e))
    rows.sort(key=lambda x: x[0], reverse=True)
    return rows[:limit]


def _listener_off(row: dict) -> bool | None:
    """心跳里的 listener 状态。缺字段 = 老版本 App，**不猜**（返回 None）。"""
    meta = row.get("meta") if isinstance(row.get("meta"), dict) else {}
    if "notif_listener" not in meta:
        return None
    try:
        return int(meta.get("notif_listener")) == 0
    except (TypeError, ValueError):
        return None


def _quiet(now: datetime) -> bool:
    return now.hour >= QUIET_FROM_HOUR or now.hour < QUIET_TO_HOUR


def _late(now: datetime) -> bool:
    """现在是不是Late night窗口。跨零点写成「分钟数」比较，避免 23 → 0 的日界问题。"""
    minutes = now.hour * 60 + now.minute
    return LATE_FROM[0] * 60 + LATE_FROM[1] <= minutes < LATE_TO_HOUR * 60


def _alert(key: str, title: str, lines: list[str]) -> dict:
    # title / lines 都是英文，卡片那边直接拿去排版（见 feishu_bot.alert_card）
    return {"key": key, "title": title, "lines": lines,
            "text": f"⚡ {title}\n" + "\n".join(lines)}


def evaluate(now: datetime, day_iso: str, *, events: list[dict],
             phone: dict | None, snap: dict | None, state: dict,
             awaiting: bool = False) -> list[dict]:
    """返回**现在该发**的提醒（通常 0 或 1 条）。纯函数：不取数、不发消息。

    `state` 的形状：``{"day": "...", "fired": {"<key>": "<iso>"},
                       "last_at": "<iso>"}``

    ⚠️ `awaiting=True`（正有一道题在等答案）时**什么都不发**：
       飞书里那条提醒会被当成题目的答案，而你刚打了一半的字就没了。
       提醒晚一轮不要紧，答案丢了补不回来。

       机器人那边的判据比这个布尔更细：它看「这题是什么时候发的」，
       只拦最近一小时内的题 —— 昨晚 23:00 没答的题会一直挂在 awaiting 上，
       拿它挡的话凌晨的Late night提醒就永远发不出去（见 feishu_bot.reflex_tick）。
    """
    if awaiting:
        return []

    fired: dict[str, str] = {}
    if state.get("day") == day_iso and isinstance(state.get("fired"), dict):
        fired = dict(state["fired"])

    # 全局最小间隔：连续响的提醒会被静音，然后连真正重要的那条也一起错过。
    last_at = _dt(state.get("last_at"))
    if last_at is not None and now - last_at < timedelta(minutes=MIN_GAP_MIN):
        return []

    alerts: list[dict] = []

    def take(key: str, build: Any) -> None:
        if key in fired:
            return
        a = build()
        if a:
            alerts.append(a)

    # 1. Late night —— 唯一一条允许在夜里响的规则。
    if _late(now):
        def _late_alert() -> dict | None:
            last = _last_activity(events)
            if last is None or now - last > timedelta(minutes=ACTIVE_MIN):
                return None
            lines = [f"It is {now:%H:%M} and the phone was in use "
                     f"{max(0, int((now - last).total_seconds() // 60))} minutes ago."]
            if phone and phone.get("screen_minutes"):
                lines.append(f"Screen time so far today: {_hm(phone['screen_minutes'])}.")
            lines.append("Sleep now — keep scrolling and tomorrow's first focus block is gone.")
            return _alert("late_night", "Late night", lines)
        take("late_night", _late_alert)

    # 白天/傍晚的规则：静音时段不说话。
    if not _quiet(now):
        # 2. 手机亮屏总量
        if now.hour >= 18 and phone:
            def _screen_alert() -> dict | None:
                minutes = float(phone.get("screen_minutes") or 0)
                if minutes < SCREEN_MIN:
                    return None
                lines = [f"{_hm(minutes)} of screen time today (threshold {_hm(SCREEN_MIN)})."]
                top = phone.get("top_apps") or []
                if top:
                    lines.append(f"Most of it in {top[0][0]} ({_hm(top[0][1])}).")
                return _alert("screen_heavy", "Screen time", lines)
            take("screen_heavy", _screen_alert)

            # 3. 单个娱乐应用
            def _leisure_alert() -> dict | None:
                top = [(str(a), float(m)) for a, m in
                       (phone.get("top_apps") or [])
                       if str(a) in LEISURE_APPS]
                if not top:
                    return None
                app, minutes = max(top, key=lambda x: x[1])
                if minutes < LEISURE_MIN:
                    return None
                return _alert("leisure_heavy", "Entertainment", [
                    f"{app}: {_hm(minutes)} today (threshold {_hm(LEISURE_MIN)}).",
                ])
            take("leisure_heavy", _leisure_alert)

        # 4. 电脑前连续太久了
        if snap:
            def _desktop_alert() -> dict | None:
                pushed = _dt(snap.get("pushed_at"))
                if pushed is None or now - pushed > timedelta(minutes=DESKTOP_FRESH_MIN):
                    return None
                cur = snap.get("current")
                if not isinstance(cur, dict):
                    return None
                minutes = float(cur.get("minutes") or 0)
                if minutes < DESKTOP_MIN:
                    return None
                app = str(cur.get("app") or "").strip() or "this window"
                ago = max(0, int((now - pushed).total_seconds() // 60))
                return _alert("long_desktop", "Long sitting", [
                    f"{app} running for {_hm(minutes)}; snapshot {ago} min ago.",
                    "Stand up and walk five minutes before continuing.",
                ])
            take("long_desktop", _desktop_alert)

        # 5. Sensors哑了 —— 先让系统感知自己的感官。
        #
        # ⚠️ 这是唯一一条「关于系统自己」的规则。没有它，Tasker 半夜被杀
        #    这种事只会表现为「今天数据很少」，然后被当成「今天很安静」。
        if now.hour >= SENSOR_CHECK_FROM_HOUR:
            def _sensor_alert() -> dict | None:
                if not events:
                    return None       # 一条都没有：多半是刚部署，不吓人
                last = _last_activity(events)
                if last is None:
                    return None
                gap = now - last
                if gap < timedelta(hours=SENSOR_STALE_HOURS):
                    return None
                # ⚠️ 必须换到 `now` 的时区再格式化。`last` 是从 `ts_utc` 解析
                #    出来的 **UTC**，直接 `{last:%H:%M}` 会写出小 8 小时的时间：
                #    实测北京 18:25 那次印成了「last one 10:25」，和同一句里的
                #    「19h 44m」自相矛盾，看着像数据坏了。
                last_local = last.astimezone(now.tzinfo or last.tzinfo)
                return _alert("sensor_silent", "Sensors", [
                    f"No phone events for {_hm(gap.total_seconds() / 60)}"
                    f" (last one {last_local:%H:%M}).",
                    "Either the phone is dead or Tasker was killed — go check.",
                ])
            take("sensor_silent", _sensor_alert)

        # 6. 采集器半瞎 —— 通知监听掉了，而轮询链路看起来一切正常。
        def _collector_alert() -> dict | None:
            rows = _device_states(events)
            if len(rows) < 2:
                return None
            if _listener_off(rows[0][1]) is not True:
                return None
            # ⚠️ 要连续两次。改权限、系统重绑的那几十秒里也会有一条 0，
            #    为它发一条打扰不值。
            if _listener_off(rows[1][1]) is not True:
                return None
            fresh_at = rows[0][0]
            if now - fresh_at > timedelta(minutes=LISTENER_FRESH_MIN):
                return None      # 心跳本身都陈旧 = 没电/没网，不是权限
            meta = rows[0][1].get("meta") or {}
            granted = str(meta.get("notif_perm")) == "1"

            if granted:
                lines = ["Notification access is granted, but the listener service is not bound."]
            else:
                lines = ["Notification access is off."]
            lines.append("Notifications, screen time, unlocks and Now Playing all stopped; "
                         "apps, battery and traffic still upload, so nothing else looks broken.")
            lost_ts = [t for t in (_dt(e.get("ts_utc")) for e in events
                                   if isinstance(e, dict)
                                   and e.get("metric") in _LISTENER_METRICS)
                       if t is not None]
            if lost_ts:
                last = max(lost_ts)
                lines.append(f"Last one {last.astimezone(now.tzinfo or last.tzinfo):%H:%M} "
                             f"({_hm((now - last).total_seconds() / 60)} ago).")
            lines.append("Toggle it off and on: Settings → Notification access → Life Bridge."
                         if granted else
                         "Enable it: Settings → Notification access → Life Bridge.")
            return _alert("collector_blind", "Collector", lines)
        take("collector_blind", _collector_alert)

        # 7. 当天不变量 —— 心跳新鲜、app_switch 有一堆，screen_on 却是 0。
        #
        #    站点上「没数据」和「没活动」长得一模一样（都是 0 分钟 / 0 次），
        #    而前者会让所有拿屏幕时长当分母的结论一起失真。这条把区别说出来。
        #    排在 collector_blind 后面：同一个毛病，能报出原因的优先。
        if now.hour >= DEGRADED_FROM_HOUR:
            def _degraded_alert() -> dict | None:
                rows = _device_states(events, limit=1)
                if not rows or now - rows[0][0] > timedelta(minutes=LISTENER_FRESH_MIN):
                    return None       # 心跳都陈旧 = 没电/没网，那是 sensor_silent 的领域
                switches = 0
                newest = None
                for e in events:
                    if not isinstance(e, dict):
                        continue
                    if e.get("metric") == "screen_on":
                        return None   # 有亮屏事件，今天只是用得少
                    if e.get("metric") == "app_switch":
                        switches += 1
                    if e.get("domain") == "phone":
                        t = _dt(e.get("ts_utc"))
                        if t is not None and (newest is None or t > newest):
                            newest = t
                if switches < DEGRADED_MIN_SWITCHES:
                    return None
                lines = [f"{switches} app switches today but zero screen_on events.",
                         "Screen time on the site is 0 for today — treat it as missing, "
                         "not as a quiet day."]
                if newest is not None:
                    lines.append(f"Last phone event "
                                 f"{newest.astimezone(now.tzinfo or newest.tzinfo):%H:%M}; "
                                 "screen/unlock stopped while the rest kept uploading.")
                lines.append("Screen events need Usage access on the new build and "
                             "notification access on the old one — re-check Life Bridge "
                             "there, then open the app once.")
                return _alert("day_degraded", "Degraded day", lines)
            take("day_degraded", _degraded_alert)

    # 一次只发一条：同一轮堆三条会像系统坏了。其余的下一轮再看。
    return alerts[:1]


# ── 提醒之后的观察（反馈回路）────────────────────────────────────────
def outcome_row(alert: dict, window_min: int, now: datetime,
                events: list[dict]) -> dict | None:
    """一条已发出的提醒，在 +N 分钟时观察到的手机行为。

    窗口没到就返回 None（**不提前记**）；提醒本身没有可解析的时间也返回
    None（不猜）。窗口是左闭右闭：[发出, 发出+N 分钟]。
    """
    start = _dt(alert.get("ts"))
    if start is None:
        return None
    end = start + timedelta(minutes=window_min)
    if now < end:
        return None

    unlocks = switches = screen_off = activity = 0
    for e in events:
        if not isinstance(e, dict):
            continue
        t = _dt(e.get("ts_utc"))
        if t is None or not (start <= t <= end):
            continue
        metric = e.get("metric")
        if metric == "unlock":
            unlocks += 1
        elif metric == "app_switch":
            switches += 1
        if metric == "screen_off":
            screen_off += 1
        if metric in _ACTIVITY_METRICS or metric == "screen_off":
            activity += 1

    return {
        "kind": "outcome",
        "id": str(alert.get("id") or ""),
        "rule": str(alert.get("rule") or ""),
        "window_min": window_min,
        "window_start": start.isoformat(timespec="seconds"),
        "window_end": end.isoformat(timespec="seconds"),
        "recorded_at": now.isoformat(timespec="seconds"),
        "unlocks": unlocks,
        "switches": switches,
        "screen_off": screen_off,
        "activity": activity,
    }


def pending_outcomes(log_rows: list[dict], now: datetime,
                     events: list[dict]) -> list[dict]:
    """从日志里找出「该观察但还没观察」的提醒 → 要追加的 outcome 行。

    已经记过的 (id, window) 不重复记。日志坏了、id 缺了都跳过 ——
    这是观测数据，宁可少一行，也不要在同一窗口上写两次。
    """
    done: set[tuple[str, int]] = set()
    sent: list[dict] = []
    for r in log_rows:
        if not isinstance(r, dict):
            continue
        if r.get("kind") == "outcome":
            try:
                w = int(r.get("window_min"))
            except (TypeError, ValueError):
                continue
            done.add((str(r.get("id") or ""), w))
        elif r.get("kind") == "sent" and r.get("id"):
            sent.append(r)

    out: list[dict] = []
    for s in sent:
        for w in OUTCOME_WINDOWS:
            if (str(s["id"]), w) in done:
                continue
            row = outcome_row(s, w, now, events)
            if row:
                out.append(row)
    return out
