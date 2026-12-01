# agent · Android 端（APP 名 weAgent）

wechat-echo 的安卓端：独立可编译的 Android 工程。监听**个人微信小号**消息并上报自建 wechat-echo 服务，
同时轮询取回「自动回复 / 通知大号 / 大号代发」指令执行。

> 目录名 `agent/` 表示部署单元（常驻设备侧的执行代理，不是 client）；APP 产品名 **weAgent**、
> 包名 `org.myemo.weagent`、Kotlin 类名前缀 `WeAgent*`，系统设置、adb 命令与日志 TAG 都用同一套名字。
> 无障碍服务注册类名是 `com.android.switchaccess.SwitchAccessService`（微信白名单伪装，功能性命名）。

- 不需要 WorkTool APP、不需要 `robotId`、不连任何第三方服务端。
- **不依赖 Assists**：节点树、手势、输入、截图全部走 Android 原生 `AccessibilityService` API，
  形态与反编译的个微版 WorkTool（`WChat Tool2` 4.3.9.8）一致。
- 包名 `org.myemo.weagent`；入站只处理 `com.tencent.mm`。

> ✅ **真机只读闸门全套复测通过**（Xiaomi Civi 1S / MIUI 14 / 微信 8.0.80，2026-11-30）：
> T0 与 T+30s 均为根节点 1 / **416 节点**，截图 1080×2400、暗像素占比 0.001875（非黑屏），
> `mWakefulness=Awake`；中文 OCR 识别到 38 行文字，关键词「通讯录」定位 `[359,2218][451,2246]`。
>
> 曾出现的「T+30s 退化」有两个**独立**根因：① 熄屏（常亮被系统重置成 60 秒）；
> ② `OCR_PROBE` 在主线程同步阻塞 8 秒 × 2，MIUI 判定无障碍服务无响应后把
> `enabled_accessibility_services` 重置为 `null`。② 已修复：探针移入后台线程、
> OCR 超时 8000ms → 30000ms、两个探针加 `@Synchronized` 串行执行。
> 中文模型首次初始化可能超过 1 分钟，模型热起来后单次识别约 0.7 秒。
>
> 出站写操作仍受版本门禁、节流、OCR 开关三重保护，未用备用机验证前不要压到主力小号。

## 一、两条通道（务必分清）

| 方向 | 实现 | 依赖 |
| --- | --- | --- |
| **入站**：收到消息 → `POST /callback` | `WeNotificationListener`（系统通知监听） | **通知使用权**，不依赖无障碍 |
| **出站**：`GET /commands` → 发微信 | `SwitchAccessService` + `WechatOperator` | 无障碍服务 + 微信可访问的节点树 |

入站不用无障碍事件的原因：部分 ROM（实测 MIUI 14 / Android 12）不向无障碍服务派发
`TYPE_NOTIFICATION_STATE_CHANGED`，`NotificationListenerService` 由系统直接投递，能稳定拿到「昵称 + 正文」。
两个通道是**两个独立的系统开关**。

**连续多条消息不能丢**（12-01 真机 111/222/333 只收到 111）：微信/MIUI 会把同一会话的
连发消息合并进一条通知（`EXTRA_MESSAGES` / `EXTRA_TEXT_LINES`），且更新同一条通知时可能
不再回调 `onNotificationPosted`。`WeNotificationListener` 现在解析**全部**消息行，按通知
key 做增量差集只上报新增条目；`CommandPoller` 每轮再主动读一次 `activeNotifications` 补偿
（首次只建基线、不补报旧通知）。另外出站/探测一结束就 `NodeUtils.goHome()` 回桌面——
**微信在前台时新消息不产生系统通知**，出站把微信拉前台的十几秒会直接吞掉期间到达的消息。
根治这个结构性冲突的办法是把 `NOTIFY_MODE` 改为 `bark`，让通知大号完全不碰小号微信。

节点树兜底（`MessageSnapshot`）只在通知被关闭时补位，并有三道防误报闸门（12-01 真机修复）：
① 进入聊天页先 `prime()` 建基线，整屏历史文本不参与上报；② 端侧主动操作 UI 期间
（`WechatOperator.runExclusive`）暂停节点树采集；③ 时间戳、纯数字、「+」面板文字等
非消息文本由 `WechatRules` 过滤。缺任何一道，都会出现「一进聊天页就把历史消息当新消息
→ 自动生成回复 → 指令发不出去无限重试」的循环。

## 二、按反编译结论落地的架构

反编译 `chat-latest.apk` 得到的个微版做法，与本工程的对应实现：

| 商业版做法 | 本工程实现 | 文件 |
| --- | --- | --- |
| 只注册一个无障碍服务，类名伪装成系统白名单服务 | `com.android.switchaccess.SwitchAccessService` | `SwitchAccessService.kt` / Manifest |
| `eventTypes=all`、`flags=0x43`、无 packageNames、`canPerformGestures`、`canTakeScreenshot` | 已逐项对齐 | `res/xml/accessibility_service_config.xml` |
| 微信版本白名单 `8.0.56~8.0.77` + 已适配/未兼容提示 | 门禁可用 `wa_skip_version_gate` 放行试验 | `WechatVersion.kt` |
| Activity 页面状态机、`goHomeTab` 连续回退、系统返回熔断、空根等待恢复 | 已实现 | `WechatPage.kt` |
| 「消息nodeTree(lastParse=)」「已见消息跳过」「锚点重复保留完整列表」 | 节点树增量快照去重 | `MessageSnapshot.kt` |
| 发送前房间/文本校验、末尾 U+200B、发送按钮快速消失按已提交 | 已实现 | `SendGuard.kt` |
| 好友请求：发现 → 通过验证 → 完成 | 已实现 | `FriendRequestFlow.kt` |
| `ClipboardReadActivity` + `ACTION_PASTE` | 透明 Activity 到前台写剪贴板 | `ClipboardActivity.kt` / `ClipboardInput.kt` |
| `takeScreenshot()` + ML Kit 中文 OCR + boundingBox → `dispatchGesture` | 已实现且真机验证（38 行中文、关键词可定位），写兜底默认关闭 | `ScreenCapture.kt` / `OcrEngine.kt` / `OcrFallback.kt` |
| 节点查找 / 点击 / 坐标手势 / 全局返回 | 原生封装，无第三方单例 | `NodeUtils.kt` |
| `CustomMessageQueue` 持久化 + ack + 中断恢复 | 服务端 `outbox.json` 租约 + 端侧 `handled` | `CommandPoller.kt` / `server/` |
| 「间隔发送，间隔 @秒」「防卡顿模式」 | 最小间隔 + 随机抖动 | `Throttle.kt` |
| WebSocket 云控 + 热更新适配表 | **不采用**：保留自建 HTTP 轮询，数据留在自己手里 | `Bridge.kt` |

**未实现的商业版能力**：`MediaProjection` 截图兜底、端侧持久化队列（服务端已有）、云端版本适配热更新。

**为什么移除 Assists**：`assists-base` 的 `AssistsService.getOrNull()` 是全局单例，多服务并存时会拿到
capability=0 的占位服务，真机上表现为节点 0 + 截图能力丢失，还一度被误判为「微信屏蔽节点树」。
换成自持实例后从根上消除这类状态错乱，同时去掉 GPL-3.0 与 Kotlin 版本锁定。

## 三、工程结构

```
agent/
├── settings.gradle.kts / build.gradle.kts / gradle/libs.versions.toml
├── app/build.gradle.kts
├── app/src/main/AndroidManifest.xml
├── app/src/main/res/xml/accessibility_service_config.xml
├── app/src/main/kotlin/com/android/switchaccess/SwitchAccessService.kt   ★ 唯一无障碍服务注册入口
└── app/src/main/kotlin/org/myemo/weagent/
    ├── App.kt / WeAgentService.kt       初始化 + 原生服务（自持 instance）
    ├── WeNotificationListener.kt          ★ 入站主通道
    ├── SettingsActivity.kt / WeAgentConfig.kt / WechatRules.kt
    ├── Bridge.kt / CommandPoller.kt        HTTP 协议 + 指令执行
    ├── WechatMessageObserver.kt            消息识别与去重
    ├── NodeUtils.kt                        节点/手势/输入/启动的原生封装
    ├── WechatVersion.kt / WechatPage.kt    版本门禁 + 页面状态机
    ├── MessageSnapshot.kt / SendGuard.kt   消息增量 + 发送校验
    ├── FriendRequestFlow.kt / Throttle.kt  好友申请 + 节流
    ├── ClipboardActivity.kt / ClipboardInput.kt
    ├── ScreenCapture.kt / OcrEngine.kt / OcrFallback.kt
    ├── WechatOperator.kt                   出站主流程编排
    └── NodeProbe.kt / ScreenProbe.kt / StateProbe.kt   只读自检探针
```

技术栈：Gradle 8.7 · AGP 8.5.2 · Kotlin 2.1.0 · JDK 17 · compileSdk/targetSdk 34 · minSdk 24 ·
OkHttp 4.12 · utilcodex 1.31.1 · ML Kit 中文 OCR 16.0.1。
**APK 约 48MB**（中文 OCR 模型占大头；若不需要 OCR 可移除该依赖回到约 6MB）。

## 四、编译 APK

需要 JDK 17 与 Android SDK 34，`local.properties` 里写 `sdk.dir=/你的路径/Android/sdk`。

```bash
cd wechat-echo/agent
export JAVA_HOME=/path/to/temurin-17.jdk/Contents/Home
./gradlew :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

安装：`adb install -r app/build/outputs/apk/debug/app-debug.apk`。MIUI 若报
`INSTALL_FAILED_USER_RESTRICTED`，改走 `adb push <apk> /data/local/tmp/weagent.apk` +
`adb shell pm install -r /data/local/tmp/weagent.apk`。

> ⚠️ **从旧包名升级 = 装一个全新的 APP**。包名由 `org.myemo.weassists` 改为
> `org.myemo.weagent`，Android 不会继承任何权限与本地数据，必须按顺序做一遍：
>
> ```bash
> adb uninstall org.myemo.weassists                 # 1) 卸载旧包，避免两个无障碍服务并存
> adb install -r app/build/outputs/apk/debug/app-debug.apk
> adb shell cmd deviceidle whitelist +org.myemo.weagent   # 2) 重新加入电池优化白名单
> adb shell settings put system screen_off_timeout 2147483647
> adb shell settings put global stay_on_while_plugged_in 7
> ```
>
> 之后在系统设置里**重新打开**「通知使用权」和「无障碍服务 → weAgent 小号助理」，
> 并在 APP 设置页**重新填写**服务地址 / token / 轮询间隔（SPUtils 数据不跨包名迁移）。
> 旧的无障碍条目 `org.myemo.weassists/com.android.switchaccess.SwitchAccessService`
> 会在第六节第 1 步被一并清掉。

## 五、首次配置（两个开关）

1. 先启动服务端，确认 `curl http://服务IP:8000/health` 正常。
2. 打开 APP 设置页填写**服务地址**、**回调 token**（与服务端 `CALLBACK_TOKEN` 一致）、**轮询间隔**。
3. **通知使用权（入站必需）**：设置 → 通知使用权 → 勾选 `weAgent`，或
   ```bash
   adb shell cmd notification allow_listener org.myemo.weagent/org.myemo.weagent.WeNotificationListener
   ```
   微信自身通知权限与「显示消息详情」也要开。
4. **无障碍服务（出站必需）**：系统设置里打开 `weAgent 小号助理`（Android 13+ 侧载可能需「允许受限制的设置」）。
   **系统里只有这一个 weAgent 无障碍条目**，组件名是 `com.android.switchaccess.SwitchAccessService`。
5. 保持微信小号登录、APP 后台存活、屏幕常亮可解锁；发消息时让微信待在后台（前台消息不产生系统通知）。

## 六、真机验证（只读闸门，设备连上后执行）

```bash
# 0) 【MIUI 必做】允许 weAgent 从后台拉起微信，否则出站永远失败
#    典型症状：logcat 出现
#      MIUILOG- Permission Denied Activity : Intent { ... cmp=com.tencent.mm/.ui.LauncherUI }
#      WechatOperator: 微信主界面未就绪，放弃本次操作
#    对应系统开关：设置 → 应用设置 → 应用管理 → weAgent → 权限 → 「后台弹出界面」
#    ⚠️ 每次 adb install -r 重装 APK 后该 op 会重置回 ignore，必须重新执行这一行。
adb shell appops set org.myemo.weagent 10021 allow
adb shell appops get org.myemo.weagent | grep 'MIUIOP(10021)'   # 应显示 allow

# 1) 清掉新旧包名的所有 weAgent 无障碍条目，只留唯一的白名单组件
#    （换包名后旧条目不会自动消失，两个服务并存会让节点树/截图能力判错）
CUR=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r\n')
CLEAN=$(python3 -c "import sys;print(':'.join(p for p in sys.argv[1].split(':') if p and p != 'null' and not p.startswith('org.myemo.we')))" "$CUR")
adb shell settings put secure enabled_accessibility_services \
  "$CLEAN:org.myemo.weagent/com.android.switchaccess.SwitchAccessService"
adb shell settings get secure enabled_accessibility_services

# 2) 微信切到前台主界面
adb shell am start -n com.tencent.mm/.ui.LauncherUI

# 3) 只读探针（都不写入、不发送）
adb logcat -c
adb shell am broadcast -a org.myemo.weagent.NODE_PROBE   -p org.myemo.weagent   # 节点树 + 版本 + capability
adb shell am broadcast -a org.myemo.weagent.SCREEN_PROBE -p org.myemo.weagent   # 截图是否黑屏
adb shell am broadcast -a org.myemo.weagent.STATE_PROBE  -p org.myemo.weagent   # 架构汇总自检
adb shell am broadcast -a org.myemo.weagent.OCR_PROBE --es keyword 搜索 -p org.myemo.weagent

# 联系人定位（会切微信页面，但不写入不发送；验证「主界面右上角放大镜 → 搜人 → 进聊天页」）
adb shell am broadcast -a org.myemo.weagent.CONTACT_PROBE --es contact malo -p org.myemo.weagent
# 期望日志：联系人探测 contact=malo | 进入聊天页=true | CHATTING / ...ChattingUI
adb logcat -s NodeProbe ScreenProbe StateProbe OcrFallback weAgent WechatOperator

# 注意：从「微信」聊天列表点搜索会进「搜一搜」网络搜索 WebView，里面没有通讯录联系人；
# 正确入口是**主界面右上角放大镜**（真机 1080×2400 坐标 [820,95][950,225]），
# 由 WechatOperator.tapHomeSearch() 按比例点击，成功判据是搜索结果里出现同名联系人条目。
# 探测结束会自动退回主界面；正式收消息前再按一次 HOME 让微信回后台。
adb shell run-as org.myemo.weagent cat files/screen_probe.png > /tmp/screen_probe.png
```

判定：`节点总数 > 5` 且截图暗像素占比 `< 0.95` 才继续出站；OCR 探针能打印出文字行说明第二通道可用
（首次运行中文模型初始化可能超过 1 分钟，模型热起来后约 0.7 秒/次；图标类无文字控件 OCR 定位不到属正常）。
装包后若探针异常，先清空再写回 `enabled_accessibility_services` 强制重绑服务（真机已验证这一步决定成败）。

## 七、配置项

UI 规则（改完立即生效，无需重打包）：

| 键 | 默认值 | 用途 |
| --- | --- | --- |
| `wc_chat_page_hints` | `chatting,ChattingUI` | 聊天页类名片段 |
| `wc_search_hints` | `搜索` | 搜索入口 |
| `wc_contacts_hints` | `通讯录` | 通讯录入口 |
| `wc_new_friend_entry` | `新的朋友` | 好友申请入口 |
| `wc_accept_button_texts` | `通过验证,接受,同意,添加` | 通过按钮 |
| `wc_send_button_texts` | `发送` | 发送按钮 |
| `wc_noise_texts` / `wc_input_hints` | 见 `WechatRules.kt` | 噪声过滤 / 输入框兜底 |

APP 开关（`wa_` 前缀）：

| 键 | 默认值 | 用途 |
| --- | --- | --- |
| `wa_skip_version_gate` | `true` | 放行 8.0.80 等非适配版本（试验模式）；`false` 则只放行白名单 |
| `wa_send_interval_ms` | `3000` | 两次出站写操作最小间隔 |
| `wa_jitter_ms` | `700` | 随机抖动上限 |
| `wa_anti_lag` | `true` | 防卡顿模式（叠加抖动） |
| `wa_ocr_fallback` | `false` | 允许 OCR 坐标兜底**注入点击**，默认关闭 |
| `wa_auto_pass` / `wa_notify` / `wa_local_reply` / `wa_node_dump` / `wa_debug_replay` | — | 原有开关 |
| `wa_dedup_ms` / `wa_step_ms` / `wa_poll_ms` | — | 去重窗口 / 步骤等待 / 轮询间隔 |

## 八、消息与指令协议

**唯一契约在 [`../docs/protocol.md`](../docs/protocol.md)**。APP 侧实现在 `Bridge.kt`：
`POST /callback`、`GET /commands`、`POST /commands/ack`。

- 每条消息生成稳定的 `messageId`（UUID），重试时复用，服务端据此去重；
- 指令**只有发送成功才 ack**，失败留给服务端租约到期重发；
- ack 丢失时的重复 id 由 `CommandPoller` 的 `handled` 集合只补确认、不重复发消息。

## 九、限制与风险

- **真机结论修正**：早期看到的「微信 8.0.80 空节点树」，真机闸门验证为 **320 节点 + 截图正常**。
  两个主因：装包后无障碍服务未重新绑定（清空再写回 `enabled_accessibility_services` 即可恢复），
  以及熄屏（`mWakefulness=Dozing` 时节点掉到 4、截图全黑）。**不是被微信按类名彻底封死**；
  单服务 + 白名单类名 + 原生自持实例 + 常亮，在 8.0.80 上可以稳定读到节点树。
  另一条实测教训：MIUI 会在无障碍服务长时间无响应时**撤销授权**（`enabled_accessibility_services`
  被重置成 `null`），所以截图、OCR 等耗时动作一律放后台线程，不能占主线程。
- **商业版自己也只适配到 8.0.77**；8.0.80 属于试验模式，控件结构随时可能变，需用第六节探针重新校准。
- **出站三道真机坑（12-01 全部复现并修复）**：① MIUI 拦截后台启动微信 Activity（`10021` 需 allow，
  见第六节）；② 微信 8.0.80 聊天页标题栏是自绘 View、**没有文字节点**，旧
  `SendGuard.verifyRoom` 硬编码 `top < 300` 必然失败，现改用消息区头像的
  contentDescription「`<昵称>头像`」按屏幕比例判定；③ 从「微信」聊天列表点搜索会进
  搜一搜网页，正确入口是主界面右上角放大镜。三者缺一，表现都是「大号收不到消息、
  指令每 2 分钟重试一次」，但服务端其实是**已入队**的，看面板「待发队列」即可定位。
- **注入写操作有风险**：社区在 8.0.80 有「首次由无障碍注入点击约 5 秒后进入保护态（截图黑屏、
  节点树空、强停无效）」的报告。务必用备用机和不重要的小号验证，`wa_ocr_fallback` 默认关闭。
- 通知使用权与无障碍是两个独立开关；通知栏关闭 / 锁屏隐藏内容会让入站失效。
- MIUI 应用分身（`user 999`）里的微信收不到，需把 APK 装进分身单独授权。
- 熄屏/锁屏下出站必失败；建议专用机常亮插电、关闭电池优化。
- 个微自动化有**封号风险**：只用小号、低频、不要营销群发；伪装系统服务类名可能违反微信使用条款。
