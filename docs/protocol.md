# 接口契约 · server ↔ agent（APP 名 weAgent）

> **本文件是两端唯一的协议来源。** `server/app.py` 与 `agent/app/src/main/kotlin/org/myemo/weagent/Bridge.kt`
> 都按此实现；两份 README 只做指引，不重复定义字段。
>
> 改动顺序：先改本文件 → 改服务端 → 改 APP → 重跑 `server/.venv/bin/python app.py selftest` 与安卓构建。

## 1. 通用约定

| 项目 | 约定 |
| --- | --- |
| 传输 | HTTP/1.1，`Content-Type: application/json; charset=utf-8`，UTF-8 |
| Base URL | APP 设置页填的服务根地址，例如 `http://192.168.1.5:8000`，**不带结尾斜杠** |
| 明文 | 局域网可用 http（APP Manifest 已允许 `usesCleartextTraffic`）；公网建议 HTTPS 反代 |
| 鉴权 | 除 `/health` 外，所有请求带 `X-Callback-Token: <CALLBACK_TOKEN>`（推荐）或 `?token=<CALLBACK_TOKEN>` |
| token | 必须等于服务端 `.env` 的 `CALLBACK_TOKEN`；服务端未配置 token 时不校验（仅限内网调试） |
| 响应 | 成功含 `"code": 0`；失败含非零 `code` 与 `message` |

## 2. GET /health

无鉴权，供 APP「测试连接」与运维探活。

```json
{
  "ok": true,
  "time": "2026-11-30T15:00:00",
  "token_set": true,
  "notify_mode": "wechat",
  "pending": 0,
  "queued": 0
}
```

`pending` = 待发指令条数，`queued` = 后台业务线程排队数。

## 3. POST /callback

APP 识别到私聊消息后调用。**服务端只做校验 + 入队，立即返回**，业务在后台线程处理。

请求字段：

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `receivedName` | string | 是 | 发送者在**小号通讯录**里的昵称/备注名 |
| `spoken` | string | 是 | 消息正文；非文本可留空并用 `textType` 表示 |
| `roomType` | int | 是 | `2` = 私聊（本项目固定用 2）；`1`/`3` = 群聊 |
| `textType` | int | 是 | `1` = 纯文本；其余取值见 `server/app.py` 的 `TEXT_LABELS` |
| `messageId` | string | 是 | **稳定唯一 ID**，重试必须复用同一个；服务端按它去重 |
| `groupName` | string | 否 | 群名；私聊填空串 |

示例：

```json
{
  "receivedName": "张三",
  "spoken": "你好",
  "roomType": 2,
  "textType": 1,
  "messageId": "2f4c...（UUID）",
  "groupName": ""
}
```

响应：`{"code": 0, "message": "ok"}`

处理语义：

- `receivedName == BIG_ACCOUNT_NAME` → 按 `@昵称 内容` 解析成**代发指令**入队；
  昵称与内容之间需有空格或冒号，目标是小号通讯录里的名字。
- 其他私聊 → 生成**自动回复**（默认每人一次）与**通知大号**（`【小号·张三】内容`），
  两者都写入待发队列；`NOTIFY_MODE=none` 时只有自动回复。
- `DEDUP_WINDOW_SECONDS`（默认 180s）内相同 `messageId` 直接忽略。
- 群聊默认忽略，除非 `ALLOW_GROUP_MESSAGES=true`。

## 4. GET /commands?limit=5

APP 轮询取待发指令。`limit` 会被服务端夹到 `1..50`，默认 5。

```json
{
  "code": 0,
  "commands": [
    {"id": "cmd-00000001", "title": "张三", "content": "你好，消息已收到，我稍后回复你。"}
  ]
}
```

| 字段 | 说明 |
| --- | --- |
| `id` | 指令唯一 ID，形如 `cmd-00000001`；ack 时原样回传 |
| `title` | 接收人昵称（小号通讯录里的名字） |
| `content` | 要发送的文本 |

- 取走的指令会加**租约** `COMMAND_LEASE_SECONDS`（默认 120 秒），租约内不会再次返回。
- APP 应逐条执行 `title` → `content`，**只有发送成功**的 id 才能进入 ack。
- 队列为空返回 `{"code":0,"commands":[]}`。

## 5. POST /commands/ack

```json
{"ids": ["cmd-00000001", "cmd-00000002"]}
```

响应：`{"code": 0, "acked": 2}`

ack 后指令从 `outbox.json` 移除。未 ack 的指令在租约到期后重新下发。

## 6. 可靠性状态机

| 场景 | 行为 |
| --- | --- |
| 上报 HTTP 失败 | APP 把消息留在内存队列，下轮轮询重试，`messageId` 不变 → 服务端去重不会产生重复回复 |
| 指令执行失败 | APP **不 ack**，服务端租约到期后重新下发 |
| ack 请求丢失 | 服务端重复下发同一 `id`，APP 用本地 `handled` 集合识别，只补 ack、**不重复发消息** |
| 服务端重启 | `outbox.json` / `state.json` 持久化，队列与去重状态不丢 |
| APP 重启 | 未 ack 指令由租约机制重新下发 |

## 7. 错误响应

| HTTP | body | 触发条件 |
| --- | --- | --- |
| 403 | `{"code":-1,"message":"invalid token"}` | token 缺失或不匹配 |
| 400 | `{"code":-1,"message":"invalid json"}` | `/callback` 请求体不是 JSON 对象 |
| 400 | `{"code":-1,"message":"ids must be a list"}` | `/commands/ack` 的 `ids` 不是数组 |

## 8. 端到端时序（可直接用于联调）

```bash
TOKEN=your-token
BASE=http://127.0.0.1:8000

# 1) 探活（无鉴权）
curl -s $BASE/health

# 2) 上报一条好友消息
curl -s -X POST -H 'Content-Type: application/json' -H "X-Callback-Token: $TOKEN" \
  -d '{"receivedName":"张三","spoken":"你好","roomType":2,"textType":1,"messageId":"demo-1","groupName":""}' \
  $BASE/callback

# 3) 取自动回复指令
curl -s -H "X-Callback-Token: $TOKEN" "$BASE/commands?limit=5"

# 4) 模拟 APP 发送成功后确认
curl -s -X POST -H 'Content-Type: application/json' -H "X-Callback-Token: $TOKEN" \
  -d '{"ids":["cmd-00000001"]}' $BASE/commands/ack

# 5) 大号远程代发：receivedName 等于 BIG_ACCOUNT_NAME
curl -s -X POST -H 'Content-Type: application/json' -H "X-Callback-Token: $TOKEN" \
  -d '{"receivedName":"大号","spoken":"@李四 晚上好","roomType":2,"textType":1,"messageId":"demo-2"}' \
  $BASE/callback
```

## 9. 变更检查清单

改任何字段时，同步检查以下位置：

- `docs/protocol.md`（本文件，先改）
- `server/app.py`：`process_callback` / `commands` / `commands_ack` / `Outbox`
- `agent/app/src/main/kotlin/org/myemo/weagent/Bridge.kt`：`postInbound` / `fetchCommands` / `ack`
- `server/README.md`、`agent/README.md` 中指向契约的链接
- `server/app.py selftest` 的 `_selftest_http` 用例
