package org.myemo.weagent

import com.blankj.utilcode.util.SPUtils

/**
 * 全部配置存 SPUtils，改完立即生效，无需重新打包。
 * 「服务端配置」用设置页填写；「UI 规则」用 WechatRules 里的 wc_* 键覆盖。
 */
object WeAgentConfig {

    private const val K = "wa_"
    private fun sp() = SPUtils.getInstance()

    /** wechat-echo 服务根地址，例如 http://192.168.1.5:8000 */
    var serverBase: String
        get() = sp().getString(K + "server", "").orEmpty().trim().trimEnd('/')
        set(value) { sp().put(K + "server", value.trim().trimEnd('/')) }

    /** 与服务端 CALLBACK_TOKEN 一致，走 X-Callback-Token 头 */
    var token: String
        get() = sp().getString(K + "token", "").orEmpty().trim()
        set(value) { sp().put(K + "token", value.trim()) }

    /** 拉取待发指令 / 重试上报的间隔 */
    var pollIntervalMs: Long
        get() = sp().getLong(K + "poll_ms", 3000L).coerceIn(1000L, 60000L)
        set(value) { sp().put(K + "poll_ms", value.coerceIn(1000L, 60000L)) }

    /** 收到好友申请通知时自动进入「新的朋友」逐个通过 */
    var autoPassFriendRequest: Boolean
        get() = sp().getBoolean(K + "auto_pass", true)
        set(value) { sp().put(K + "auto_pass", value) }

    /** 是否把收到的消息上报给服务端 */
    var notifyEnabled: Boolean
        get() = sp().getBoolean(K + "notify", true)
        set(value) { sp().put(K + "notify", value) }

    /** 本地兜底自动回复，默认关闭（正常链路用服务端自动回复） */
    var localAutoReplyEnabled: Boolean
        get() = sp().getBoolean(K + "local_reply", false)
        set(value) { sp().put(K + "local_reply", value) }

    var localAutoReplyText: String
        get() = sp().getString(K + "local_reply_text", "您好，消息已收到，稍后回复～").orEmpty()
        set(value) { sp().put(K + "local_reply_text", value) }

    /** 大号在小号通讯录里的备注名，仅本地兜底逻辑使用 */
    var bigAccountName: String
        get() = sp().getString(K + "big_account", "").orEmpty()
        set(value) { sp().put(K + "big_account", value) }

    /** 输出节点树快照到日志，配合 AssistsX 做真机校准 */
    var nodeDumpEnabled: Boolean
        get() = sp().getBoolean(K + "node_dump", false)
        set(value) { sp().put(K + "node_dump", value) }

    /** 同一条消息的去重窗口（毫秒） */
    var dedupWindowMs: Long
        get() = sp().getLong(K + "dedup_ms", 15000L)
        set(value) { sp().put(K + "dedup_ms", value) }

    /** 联调开关：监听服务连接时把通知栏里最新一条微信通知补报一次，默认关闭以免重连重复上报 */
    var debugReplayNotification: Boolean
        get() = sp().getBoolean(K + "debug_replay", false)
        set(value) { sp().put(K + "debug_replay", value) }

    /** 操作节点之间的等待（毫秒），慢机型调大 */
    var stepIntervalMs: Long
        get() = sp().getLong(K + "step_ms", 600L)
        set(value) { sp().put(K + "step_ms", value) }

    /** 出站版本门禁：false 时只放行商业版适配白名单内的微信版本（最高 8.0.77） */
    var skipVersionGate: Boolean
        get() = sp().getBoolean(K + "skip_version_gate", true)
        set(value) { sp().put(K + "skip_version_gate", value) }

    /** 两次出站写操作的最小间隔（毫秒），对齐商业版「间隔发送，间隔 @秒」 */
    var sendIntervalMs: Long
        get() = sp().getLong(K + "send_interval_ms", 3000L).coerceIn(0L, 600000L)
        set(value) { sp().put(K + "send_interval_ms", value.coerceIn(0L, 600000L)) }

    /** 随机抖动上限，拟人化间隔 */
    var jitterMs: Long
        get() = sp().getLong(K + "jitter_ms", 700L).coerceIn(0L, 5000L)
        set(value) { sp().put(K + "jitter_ms", value.coerceIn(0L, 5000L)) }

    /** 防卡顿模式：叠加随机抖动，页面切换之间留等待 */
    var antiLag: Boolean
        get() = sp().getBoolean(K + "anti_lag", true)
        set(value) { sp().put(K + "anti_lag", value) }

    /** 节点找不到控件时是否允许 OCR 坐标兜底（会注入点击，默认关闭） */
    var ocrFallbackEnabled: Boolean
        get() = sp().getBoolean(K + "ocr_fallback", false)
        set(value) { sp().put(K + "ocr_fallback", value) }

    val configured: Boolean get() = serverBase.isNotBlank() && token.isNotBlank()
}
