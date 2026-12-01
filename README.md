# wechat-echo（微回声）

把一台安卓机上的**个人微信小号**变成「自动通过 + 自动回复 + 通知大号 + 大号远程代发」的半自动助理。

名字里的 echo 一语双关：对方发消息，小号自动「回」一句；消息同时「回响」到苹果大号。

> **完全自建链路**：不装 WorkTool APP、不连第三方服务端、不需要 robotId。
> 两端都是自己的代码，唯一耦合是一份写在 [`docs/protocol.md`](docs/protocol.md) 的 HTTP 接口契约。

## 仓库结构

```
wechat-echo/
├── README.md              本文件：总览与快速开始
├── .gitignore
├── docs/
│   └── protocol.md        ★ 两端唯一的接口契约，改字段必须先改这里
├── server/                Python Flask 服务（部署在服务器 / 常开主机）
│   ├── README.md          部署、配置、CLI、排障
│   ├── app.py             接口 + 业务逻辑 + 本机面板数据 API
│   ├── StatusBarApp/      macOS 菜单栏面板（Swift/AppKit 源码 + 构建脚本）
│   ├── dist/              构建产物 weAgentPanel.app（忽略）
│   ├── requirements.txt
│   ├── .env.example
│   ├── .venv/             本地虚拟环境（忽略）
│   └── state.json / outbox.json / logs/   运行时生成（忽略）
└── agent/                 Android 端 Agent（编译成 APK 装在手机）
    ├── README.md          构建、安装、真机校准
    ├── settings.gradle.kts / gradle/
    └── app/               Kotlin 源码、Manifest、无障碍配置
```

按**部署单元**分层：服务端会部署到一台常开的机器，安卓端只在本机编译后装进手机，
两者有各自独立的依赖、构建与发布节奏。端侧目录叫 `agent/` 而不是 `client/`：它绑定一台设备、
持有系统级权限、常驻后台轮询并执行微信 UI 动作，是 **Agent** 而非可随意多开的客户端；
大号入口 / Web 控制台将来才是 client。

> `agent/` 是目录（部署单元）名；APP 产品名 **weAgent**、Android 包名 `org.myemo.weagent`、
> Kotlin 类名前缀 `WeAgent*`，三者命名一致。唯一例外是无障碍服务注册类名
> `com.android.switchaccess.SwitchAccessService`——那是命中微信白名单所需的功能性伪装，不是产品命名。
>
> ⚠️ 包名已由 `org.myemo.weassists` 改为 `org.myemo.weagent`，Android 会视作**全新应用**：
> 旧包不会自动升级，需卸载后重装，并重新授予通知使用权、无障碍服务、电池优化白名单，
> 还要在 APP 设置页重新填写服务地址与 token（本地配置不跨包名迁移）。步骤见
> [`agent/README.md` 第四节](agent/README.md#四编译-apk)。

## 快速开始

1. **服务端**：见 [`server/README.md`](server/README.md)
   ```bash
   cd server
   python3 -m venv .venv && source .venv/bin/activate
   pip install -r requirements.txt
   cp .env.example .env      # 填 CALLBACK_TOKEN / BIG_ACCOUNT_NAME
   python3 app.py selftest   # 不联机的全链路自测
   python3 app.py serve      # 默认 0.0.0.0:8000
   ```
   macOS 可选：`zsh StatusBarApp/build.sh --open` 编译并启动**菜单栏面板**——通知栏图标点开主面板，
   上半是状态检查与最近接收到的消息，下半是启动/停止、模拟入站、清空待发等操作按钮，
   详见 [`server/README.md` 第七节](server/README.md#七macos-菜单栏面板statusbarapp)。
2. **安卓端**：见 [`agent/README.md`](agent/README.md) —— 编译 APK、安装、
   在设置页填服务地址与 token，**开启「通知使用权」与「无障碍服务」两个独立开关**
   （前者负责收消息，后者负责发消息）。
3. **对接**：两端都按 [`docs/protocol.md`](docs/protocol.md) 实现；新增或修改字段时，
   先更新这份契约文档，再同步改 `server/app.py` 与 `agent/.../Bridge.kt`。

## 链路

```
对方 --> 微信小号 --> weAgent(通知监听) --POST /callback--> server
                                                          │
                                       自动回复 + 通知大号（写入 outbox.json）
                                                          │
weAgent --GET /commands--> 取指令 --> 小号发出 --> POST /commands/ack

大号 --"@张三 你好"--> 微信小号 --> weAgent 上报 --> server 解析 --> 入队 --> 小号代发给张三
```

| 环节 | 由谁完成 |
| --- | --- |
| 自动通过好友申请 | weAgent（收到好友申请通知后自动进入「新的朋友」） |
| 自动回复一条消息 | server（默认每人只回一次） |
| 通知苹果大号 | server（小号发微信，或 Bark 推送） |
| 大号远程回复对方 | server 解析 `@昵称 内容` 入队，weAgent 取走并由小号代发 |

**做不到的**：让大号以大号身份出现在对方会话里（微信无官方跨账号代理）。对方全程只看到小号。

> **实测状态（微信 8.0.80 / MIUI 14）**：真机只读闸门 T0 与 T+30s 都拿到 **320 个节点**、
> 截图非黑屏，中文 OCR 第二通道也已验证；自动回复与 `NOTIFY_MODE=wechat` 代发均已真机跑通
> （聊天页出现代发内容、指令 ack 归零）。此前「空节点树」的主因是装包后无障碍服务未重新
> 绑定与熄屏，不是版本被封死。
>
> **已知限制**：微信前台不弹新消息通知，逐条代发会把紧接着的消息吞掉（连发 3 条只收到 2 条）。
> 服务端默认用 `NOTIFY_DEBOUNCE_SECONDS=8` + `NOTIFY_MERGE=true` 做静默合并下发；
> 想零漏采可设 `NOTIFY_MODE=bark` 让通知直达 iPhone。务必用备用机和不重要的小号。
> 详见 [`server/README.md`](server/README.md) 第三节。

## 准备与风险

- 一台长期在线的安卓机（Android 7.0+，建议非华为/荣耀），登录**微信小号**；大号与小号互为好友。
- 一台安卓机能访问到的服务主机：局域网即可，公网请走 HTTPS 反代或内网穿透。
- 本机需 JDK 17 + Android SDK 34 用于编译 APK。

> **重要前提**：这是基于安卓无障碍模拟点击的非官方自动化，有封号风险。只用小号、控制频率、不要用于营销/群发。
> 本项目仅用于个人合法自用的消息提醒场景，请自行评估并遵守平台规则与当地法律法规。
