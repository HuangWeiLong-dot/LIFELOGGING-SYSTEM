#!/usr/bin/env python3
"""reflex 执行器：每 10 分钟跑一次反射弧，把「现在值得打断你」的状态发到站点横幅。

**为什么有这个脚本**

    规则一直住在 reflex.py，但唯一的调用方是飞书机器人；那个机器人弃用之后
    就再没有人跑它 —— 2026-12-02 起采集器哑了 5 天，7 条规则一条没响过。
    不是规则没写，是**根本没被执行**。所以「跑」这件事从此独立于任何投递通道，
    这个脚本只做三件事：取数 → 评估 → 投递。

**取数**

    直接读中继落盘的 `phone-<day>.jsonl` / `desktop-latest.json`（和
    phone_publisher 同一套口径），不走 HTTP —— 它就跑在中继那台机器上。
    今天 + 昨天两份都要读：熬夜规则跨零点。

**投递**

    POST {LIFE_API_BASE}/api/life/alerts/ingest（Bearer LIFE_INGEST_TOKEN），
    站点把最近几条渲染成 LIFE 页顶部的横幅。**发送失败不记「已发」**，下一轮
    再试；规则自己有一条一天一次 + 最小间隔的冷却，重试不会变轰炸。

**配置**

    RELAY_DATA_DIR    默认 /var/lib/lifelogging（与中继一致）
    LIFE_API_BASE     默认 https://cms.liveinpassion.me
    LIFE_INGEST_TOKEN 必填（与 Worker secret 相同），--dry-run 时可省
    LIFE_PHONE_TZ     默认 Asia/Shanghai（分天口径，与中继一致）
    REFLEX_*          规则阈值，见 reflex.py 顶部

用法：

    python3 server/reflex/reflex_check.py            # 跑一次（timer 用这个）
    python3 server/reflex/reflex_check.py --dry-run  # 只打印会发什么
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from datetime import datetime, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo

import httpx

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(ROOT / "scripts"))

import reflex  # noqa: E402

DATA_DIR = Path(os.environ.get("RELAY_DATA_DIR", "/var/lib/lifelogging")).resolve()
API_BASE = (os.environ.get("LIFE_API_BASE") or "https://cms.liveinpassion.me").rstrip("/")
TOKEN = os.environ.get("LIFE_INGEST_TOKEN", "").strip()
TZ = ZoneInfo(os.environ.get("LIFE_PHONE_TZ", "Asia/Shanghai"))

ALERT_URL = f"{API_BASE}/api/life/alerts/ingest"
STATE_PATH = DATA_DIR / "reflex-state.json"
LOG_PATH = DATA_DIR / "reflex-log.jsonl"


# ── 取数 ────────────────────────────────────────────────────────────
def read_day(day: str) -> list[dict]:
    """中继当天那份 JSONL。文件不存在 = 没有数据（不是错误）。"""
    path = DATA_DIR / f"phone-{day}.jsonl"
    if not path.is_file():
        return []
    out: list[dict] = []
    try:
        with path.open("r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    e = json.loads(line)
                except json.JSONDecodeError:
                    continue      # 断电写坏的半行：跳过，不让一行拖垮整天
                if isinstance(e, dict):
                    out.append(e)
    except OSError as exc:
        print(f"WARN 读 {path} 失败：{exc}", file=sys.stderr)
    return out


def read_desktop() -> dict | None:
    path = DATA_DIR / "desktop-latest.json"
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None
    return raw if isinstance(raw, dict) else None


def phone_summary(events: list[dict]) -> dict | None:
    """手机当天聚合。归一化模块坏了不该让「电脑久坐」那条也哑掉。"""
    try:
        from normalize import summarize_phone
        return summarize_phone(events)
    except Exception as e:  # noqa: BLE001
        print(f"WARN 手机汇总拿不到：{type(e).__name__}: {e}", file=sys.stderr)
        return None


# ── 状态与日志 ──────────────────────────────────────────────────────
def load_state() -> dict:
    try:
        raw = json.loads(STATE_PATH.read_text(encoding="utf-8"))
        return raw if isinstance(raw, dict) else {}
    except (OSError, json.JSONDecodeError):
        return {}


def save_state(state: dict) -> None:
    STATE_PATH.parent.mkdir(parents=True, exist_ok=True)
    tmp = STATE_PATH.with_suffix(".tmp")
    tmp.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
    tmp.replace(STATE_PATH)


def load_log() -> list[dict]:
    rows: list[dict] = []
    try:
        with LOG_PATH.open("r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    rows.append(json.loads(line))
                except json.JSONDecodeError:
                    continue
    except OSError:
        pass
    return rows


def append_log(rows: list[dict]) -> None:
    if not rows:
        return
    LOG_PATH.parent.mkdir(parents=True, exist_ok=True)
    try:
        with LOG_PATH.open("a", encoding="utf-8") as f:
            for row in rows:
                f.write(json.dumps(row, ensure_ascii=False) + "\n")
    except OSError as e:
        print(f"WARN 反馈日志写不进 {LOG_PATH}：{e}", file=sys.stderr)


# ── 投递 ────────────────────────────────────────────────────────────
def send_alerts(alerts: list[dict]) -> bool:
    """一批提醒发到站点横幅。全部成功才返回 True。"""
    if not alerts:
        return True
    body = {"v": 1, "alerts": alerts}
    try:
        r = httpx.post(ALERT_URL, json=body,
                       headers={"Authorization": f"Bearer {TOKEN}"},
                       timeout=15.0)
        r.raise_for_status()
    except Exception as e:  # noqa: BLE001
        print(f"WARN 站点横幅发不出去：{type(e).__name__}: {e}", file=sys.stderr)
        return False
    return True


def run_once(dry_run: bool = False, now: datetime | None = None) -> int:
    if now is None:
        now = datetime.now(TZ)
    day = now.date().isoformat()

    events = read_day(day)
    # 熬夜规则跨零点：01:00 时「今天」可能一条活动都没有，得看昨天那份。
    events += read_day((now.date() - timedelta(days=1)).isoformat())

    # 反馈回路：之前发过的提醒，窗口到了补一行「后来发生了什么」。只记录。
    log_rows = load_log()
    new_rows = reflex.pending_outcomes(log_rows, now, events)
    append_log(new_rows)
    log_rows += new_rows

    st = load_state()
    alerts = reflex.evaluate(now, day, events=events,
                             phone=phone_summary(events),
                             snap=read_desktop(), state=st)

    if not alerts:
        print(f"[reflex] {now:%H:%M} 无需提醒")
        return 0

    for a in alerts:
        record = {
            "id": f"{a['key']}-{now:%Y%m%dT%H%M%S}",
            "day": day,
            "ts": now.isoformat(timespec="seconds"),
            "rule": a["key"],
            "title": a["title"],
            "lines": a["lines"],
        }
        if dry_run:
            print(f"[reflex][dry-run] {a['text']}")
            continue
        if not send_alerts([record]):
            # 发失败**不记已发** —— 下一轮还会再试（冷却只在成功后推进）。
            continue
        if st.get("day") != day:
            st = {"day": day, "fired": {}}
        st.setdefault("fired", {})[a["key"]] = now.isoformat(timespec="seconds")
        st["last_at"] = now.isoformat(timespec="seconds")
        save_state(st)
        append_log([{
            "kind": "sent", "id": record["id"], "rule": a["key"],
            "ts": record["ts"], "text": a["text"],
        }])
        print(f"[reflex] {a['key']} → {record['id']}")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description="跑一次反射弧，提醒发到站点横幅")
    ap.add_argument("--dry-run", action="store_true",
                    help="只打印会发什么，不写状态、不发站点")
    args = ap.parse_args()

    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except (AttributeError, ValueError):
        pass

    if not TOKEN and not args.dry_run:
        print("缺 LIFE_INGEST_TOKEN（--dry-run 可以不带）", file=sys.stderr)
        return 2
    return run_once(dry_run=args.dry_run)


if __name__ == "__main__":
    raise SystemExit(main())
