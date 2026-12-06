# server/reflex —— 反射弧（确定性提醒）

没人问的时候它自己开口：从当天数据里认出一个**现在值得打断你**的状态，发一句提醒。
规则全是确定性阈值（没有模型、不猜），每条一天最多一次，两条提醒之间至少隔一小时。

- `reflex.py`：规则库（纯函数，不取数、不发消息），阈值都在文件顶部。
  规则：`late_night` / `screen_heavy` / `leisure_heavy` / `long_desktop` /
  `sensor_silent` / `collector_blind` / `day_degraded`。
- `reflex_check.py`：执行器。读中继落盘的 `phone-<day>.jsonl` + `desktop-latest.json`，
  交给 `reflex.evaluate`，命中的提醒 POST 到站点的
  `/api/life/alerts/ingest`，由 LIFE 页顶部的横幅显示。
  发送失败不记「已发」，下一轮重试；反馈回路（提醒后 +15/+60 分钟发生了什么）
  只记录进 `reflex-log.jsonl`，不下结论。

**为什么独立出来**：规则原来只有飞书机器人会调用，机器人弃用后就再没人跑 ——
2026-12-02 起采集器哑了 5 天，7 条规则一条没响过。所以「跑」不再依赖任何投递通道。

## 部署（当前服务器是 Docker 部署）

```bash
# 代码在镜像里：改完要重建，timer 下一轮自动用新镜像
rsync -a --delete server/reflex/ aliyun:/srv/stacks/lifelogging/app/server/reflex/
ssh aliyun 'cd /srv/stacks/lifelogging && docker compose build relay'

sudo cp lifelogging-reflex.{service,timer} /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now lifelogging-reflex.timer
```

令牌复用 `/etc/lifelogging/watch.env` 里的 `LIFE_INGEST_TOKEN`；本地试跑：

```bash
python3 server/reflex/reflex_check.py --dry-run   # 不发站点，只打印会发什么
```

状态在中继数据目录里：`reflex-state.json`（今天哪几条发过 / 上次几点）、
`reflex-log.jsonl`（发出与观察的流水，反馈回路的数据源）。
