# server · wechat-echo 服务端

Flask 服务：接收端侧 Agent（weAgent APP）上报的消息，做去重、自动回复、通知大号、`@昵称` 代发解析，
把要发出的消息写进本地持久化队列，等 APP 来取。

**不连任何第三方服务端**，接口契约见 [`../docs/protocol.md`](../docs/protocol.md)。

## 一、部署

```bash
cd server
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements.txt

cp .env.example .env
# 编辑 .env，至少填 CALLBACK_TOKEN / BIG_ACCOUNT_NAME

python3 app.py selftest     # 本地自测：解析、队列租约/ack、回调全链路（不碰真实数据）
python3 app.py serve        # 启动，默认 0.0.0.0:8000
```

验证：`curl http://127.0.0.1:8000/health` → `{"ok": true, "pending": 0, ...}`。

> `.env`、`state.json`、`outbox.json`、`logs/`、`.venv/` 都在本目录内，由 `app.py` 的
> `BASE_DIR` 自动定位；**所有命令都要在 `server/` 目录下执行**。
> 若把本目录整个搬走，`.venv` 里的 shebang 是绝对路径，需要重新 `python3 -m venv .venv`。

生产运行建议用 waitress（requirements 里已包含，`app.py serve` 会自动选用），
再套一层 Nginx 反代 443；仅局域网使用时 HTTP 即可（APP Manifest 已允许明文流量）。

## 二、命令行

```bash
python3 app.py serve       # 启动服务
python3 app.py selftest    # 不联机自测（用临时目录，不污染真实队列与状态）
python3 app.py pending     # 查看待发指令队列
python3 app.py panel       # 打印菜单栏面板数据（状态检查 / 最近消息），不开 GUI 也能体检
python3 app.py send --to 大号备注名 --text "小号中继测试"   # 手动入队一条
```

> macOS 上还可以用**菜单栏面板**管理服务：通知栏图标 + 主面板（状态检查 / 最近消息 / 操作按钮），
> 见 [第七节](#七macos-菜单栏面板statusbarapp)。

## 三、配置（.env）

| 变量 | 作用 |
| --- | --- |
| `CALLBACK_TOKEN` | 接口鉴权，APP 设置页必须一致；留空则接口无鉴权 |
| `BIG_ACCOUNT_NAME` | 大号在小号通讯录里的备注名；**出站指令靠它识别来源** |
| `AUTO_REPLY_ENABLED` / `AUTO_REPLY_ONCE` / `AUTO_REPLY_TEXT` | 自动回复开关与文案 |
| `NOTIFY_MODE` | `wechat` / `bark` / `both` / `none` |
| `BARK_URL` / `BARK_DEVICE_KEY` | 仅 NOTIFY_MODE 含 bark 时需要 |
| `NOTIFY_DEBOUNCE_SECONDS` | 微信代发前的静默等待（默认 8 秒），防连续消息漏采；0 = 逐条实时 |
| `NOTIFY_MERGE` | 静默窗口内同一人的多条消息合并成一条微信（默认 true） |
| `COMMAND_ACK` | 代发后是否给大号回执 |
| `COMMAND_LEASE_SECONDS` | 指令租约，超时未 ack 自动重发（默认 120 秒） |
| `DEDUP_WINDOW_SECONDS` | 消息去重窗口（默认 180 秒） |
| `ALLOW_GROUP_MESSAGES` | 是否处理群消息，默认否 |
| `STATE_FILE` / `OUTBOX_FILE` | 状态与队列持久化路径（相对本目录） |
| `MAX_WORKERS` / `HOST` / `PORT` | 并发与监听 |

完整变量见 `.env.example`。安卓端配置见 [`../agent/README.md`](../agent/README.md)。

> ⚠️ **`NOTIFY_MODE=wechat` 的固有限制：微信前台会吞掉新消息通知。**
> 代发必须把微信拉到前台，约 10~25 秒内微信不再弹通知、还会清掉通知栏里已有的
> 微信通知；同时 agent 主动操作 UI 时会暂停节点树兜底通道，三条采集通道一起失效，
> 这段窗口内到达的消息会永久漏采（12-01 真机复现：连发 `444/555/666`，大号只收到前两条）。
>
> 服务端默认开启**静默聚合**规避：收到入站后等 `NOTIFY_DEBOUNCE_SECONDS`（默认 8 秒）
> 静默，把同一人的多条消息合并成一条微信再一次性下发，只做一次 UI 操作。
> 连续消息因此全部在微信后台期间被采集完，大号收到的是
> `【小号·贤小哥】3条新消息：444 | 555 | 666`，代价是约 8 秒延迟。
>
> - `NOTIFY_MERGE=false`：不合并，但仍延迟下发。
> - `NOTIFY_DEBOUNCE_SECONDS=0`：恢复逐条实时下发，**仅在 `bark`/`none` 下建议**。
> - 想完全避开前台窗口、做到零漏采：`NOTIFY_MODE=bark` + `BARK_URL` +
>   `BARK_DEVICE_KEY`（iPhone 装 Bark，通知直达，不碰微信 UI）；
>   或 `NOTIFY_MODE=none` + `AUTO_REPLY_ENABLED=false` 走纯只读模式。
>
> 另外，**测试时不要手动把小号微信切到前台看消息**——微信前台本身就不产生通知，
> 这一样会导致漏采，与本项目无关。

## 四、接口速查

完整契约（字段、示例、错误码、可靠性语义）在 [`../docs/protocol.md`](../docs/protocol.md)。

| 接口 | 调用方 | 说明 |
| --- | --- | --- |
| `GET /health` | 任意 | 健康检查，无需 token |
| `POST /callback` | agent | 上报消息，立即返回，业务在后台线程处理 |
| `GET /commands?limit=5` | agent | 取待发指令（带租约） |
| `POST /commands/ack` | agent | 确认已发送，从队列移除 |
| `GET /api/panel` | 本机菜单栏面板 | 状态检查、最近消息、待发队列、日志尾部 |
| `POST /api/panel/action` | 本机菜单栏面板 | 清空待发 / 模拟入站 / 切换自动回复 / 手动入队 |

鉴权：`X-Callback-Token` 请求头或 `?token=` 查询参数，取 `CALLBACK_TOKEN`。
`GET /health` 与 `/api/panel*` 是例外：健康检查无鉴权；面板接口**只允许 127.0.0.1 / ::1**
（不返回 token 明文），不要把它反代到公网。面板接口是本机管理用途，不属于两端契约。

## 五、可靠性

- 指令持久化在 `outbox.json`，服务端重启不丢。
- `GET /commands` 加租约，租约内不重复下发；APP 崩溃后租约到期自动重发。
- APP 只有**发送成功**才 ack；ack 丢失时下轮只补确认、不重复发消息。
- 入站消息用 `messageId` 去重（APP 生成稳定 UUID，重试保持不变），`state.json` 记录已自动回复的人。
- `/callback` 只做校验 + 入队，立即返回，不会因业务耗时被 APP 判超时。

## 六、常见问题

- **收不到消息**：APP 设置页地址/token、**通知使用权是否授权**（`adb logcat -s WeNotificationListener` 应出现「通知监听服务已连接」）、微信通知权限与「显示消息详情」、手机能否访问本机；看 `logs/relay.log`。前台微信不产生系统通知，测试时让微信待在后台。
  macOS 上打开菜单栏面板即可一眼定位：服务是否运行、小号端**最近一次轮询**时间、adb 是否连上、端侧授权是否齐全、最近一次入站时间。
- **不发消息**：`python3 app.py pending` 看是否堆积；APP 轮询是否在运行；无 token 会返回 403；
  再查无障碍服务是否重新绑定、屏幕是否常亮（熄屏会让节点树掉到 4、截图全黑）。见第三节说明。
- **发错人 / 找不到联系人**：昵称必须与小号通讯录完全一致且唯一，建议给联系人改唯一备注名。
- **重复回复**：`state.json` 记录已回复的人，删除会清空记录。
- **被风控**：降低频率、别群发；`AUTO_REPLY_ONCE=true` 最保守。

## 七、macOS 菜单栏面板（StatusBarApp）

参照 `wechat-notifier/mac/StatusBarApp` 的原生 AppKit 方案，服务端自带一个不占 Dock 的状态栏 App：
**通知栏常驻双气泡图标，左键点开主面板，右键是菜单**。面板上半是「状态检查 + 最近接收到的消息」，
下半是操作按钮，每 3 秒自动刷新。

### 构建与启动

```bash
cd server
zsh StatusBarApp/build.sh --open     # 编译成 dist/weAgentPanel.app 并立即启动
```

产物 `server/dist/weAgentPanel.app`（Swift 5 / AppKit，ad-hoc 签名，`LSUIElement`）。
源码只有两个文件：`StatusBarApp/main.swift`、`StatusBarApp/build.sh`，不引入任何第三方依赖。

- 首次启动会额外弹一次独立窗口（防止刘海屏挡住状态栏图标），之后只在点图标时弹浮层。
- 右键菜单：打开独立窗口 / 双击 App 自动启动服务开关 / 选择服务端目录 / 浏览器打开 `/health` / 退出。
- **退出面板不会停止中继服务**，服务是独立进程；把 App 加进
  「系统设置 → 通用 → 登录项与扩展」即可开机常驻。
- App 会自动识别同级的 `server/` 目录；移到别处时用右键「选择服务端目录…」，
  或设环境变量 `WECHAT_ECHO_SERVER_DIR`。
- 调试开关：`open dist/weAgentPanel.app --args --show-panel` 启动时直接弹出浮层。
- 面板可以自己拉起 / 停止服务：优先用 `server/.venv/bin/python app.py serve`，
  日志写 `logs/panel-server.log`；若服务是外部启动的，「停止服务」会用 `lsof -ti tcp:PORT`
  找到 PID 并发送 SIGTERM（有确认弹窗）。

### 面板内容

**上半｜状态检查**（9 行，绿点正常 / 红点待处理，鼠标悬停看详细说明）：

| 状态项 | 含义 |
| --- | --- |
| 中继服务 | 进程 PID、端口、运行时长 |
| 局域网地址 | 手机 APP 设置页要填的 `http://<本机IP>:<PORT>` |
| 鉴权 Token | 是否已设置（脱敏，不显示明文） |
| 配置校验 | `.env` 启动校验结果 |
| 小号端 weAgent | 最近一次 `GET /commands` 轮询，12 秒内算在线 |
| 安卓设备 adb | `adb devices` 是否检测到已授权设备 |
| 端侧授权 | 无障碍 + 通知使用权 + 屏幕是否唤醒（三项合一） |
| 待发队列 | 未 ack 指令条数、自动回复开关 |
| 最近入站 | 最后一次 `/callback` 时间 |

**上半｜最近接收到的消息**：最多 16 条，最新在上，显示时间 / 方向（收到消息 / 大号指令）/
发送者 / 内容 / 处理结果（如「已自动回复 · 已通知大号」「已代发给 张三」「非 @昵称 指令，忽略」
「重复消息，跳过」）。记录持久化在 `logs/messages.jsonl`，重启服务不丢。

**下半｜操作按钮**（3×3）：

| | | |
| --- | --- | --- |
| 启动服务 | 停止服务 | 刷新状态 |
| 模拟入站 | 清空待发 | 自动回复：开/关 |
| 打开日志 | 复制接入信息 | 打开 .env |

「复制接入信息」把服务地址 + token + 大号备注名一起放进剪贴板，直接粘到 weAgent 设置页。
图标角标：`·` = 服务未启动，`!` = 小号端离线，数字 = 待发指令条数，无角标 = 全绿。

### 安全与边界

- 面板只读本机 `GET /api/panel`，写操作走 `POST /api/panel/action`；两者**仅允许回环地址**，
  不返回 token 明文。adb 探测结果缓存 10 秒，没装 adb 也能用（对应行显示「未连接」）。
- ⚠️ 「模拟入站」和「清空待发」是**写操作**：前者会真的走自动回复 + 通知大号并生成待发指令
  （小号端在线时消息会被真的发出去），后者丢弃所有未 ack 的指令，两者都有确认弹窗。
- 「自动回复」开关与「停止服务」只影响**本次运行**，不改 `.env`；重启服务后以 `.env` 为准。
- 不开 GUI 也能体检：`python3 app.py panel` 打印同一份 JSON。
