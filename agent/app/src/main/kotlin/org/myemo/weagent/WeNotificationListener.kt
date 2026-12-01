package org.myemo.weagent

import android.app.Notification
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * 入站主通道：直接读取系统通知内容，不依赖无障碍事件分发。
 *
 * 微信 8.0.80 对第三方无障碍服务返回空节点树，且部分 ROM 不派发
 * TYPE_NOTIFICATION_STATE_CHANGED 事件；NotificationListenerService 由系统
 * 直接投递 StatusBarNotification，能稳定拿到「昵称 + 正文」，且不受
 * 微信窗口节点屏蔽影响。
 *
 * ⚠️ 连续多条消息会被微信/MIUI **合并进同一条通知**（EXTRA_MESSAGES /
 * EXTRA_TEXT_LINES）。旧实现只取最后一条 text，导致 111/222/333 连发时
 * 只上报一条、其余永久丢失（12-01 真机复现）。现在解析出全部消息行，
 * 按通知 key 做增量差集，只上报本次新增的条目，既不丢也不重复。
 *
 * 解析后复用 [WechatMessageObserver.handleInbound]，去重、好友申请判断、
 * Bridge 上报与服务端协议保持一致。
 */
class WeNotificationListener : NotificationListenerService() {

    private var bootstrapDone = false

    /** 每条通知（同一会话会复用 id）已经上报过的 "sender|content" */
    private val reportedLock = Any()
    private val reportedByKey = LinkedHashMap<String, LinkedHashSet<String>>()

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "通知监听服务已连接")
        if (bootstrapDone) return
        bootstrapDone = true
        // 连接时只打印通知栏里现存的微信通知字段，便于联调校准。
        // 默认不补报：服务重连时把旧通知当新消息上报会造成重复自动回复/通知。
        // 需要验证链路时把 wa_debug_replay 置 true。
        runCatching {
            val list = activeNotifications
                ?.filter { it.packageName == WechatRules.PACKAGE }
                .orEmpty()
            Log.i(TAG, "活跃微信通知 ${list.size} 条")
            list.forEach { Log.i(TAG, "活跃通知字段: ${describe(it)}") }
            if (WeAgentConfig.debugReplayNotification) {
                list.maxByOrNull { it.postTime }?.let { emit(it, "bootstrap") }
            }
        }.onFailure { Log.w(TAG, "读取活跃通知失败: ${it.message}") }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val s = sbn ?: return
        if (s.packageName != WechatRules.PACKAGE) return
        emit(s, "posted")
    }

    private fun emit(sbn: StatusBarNotification, source: String) {
        val n = runCatching { sbn.notification }.getOrNull() ?: return
        val extras: Bundle = n.extras ?: Bundle.EMPTY
        val title = str(extras, Notification.EXTRA_TITLE)
        val text = str(extras, Notification.EXTRA_TEXT)
        val big = str(extras, Notification.EXTRA_BIG_TEXT)
        val ticker = runCatching { n.tickerText?.toString() }.getOrNull().orEmpty()

        val verbose = source != "poll"
        if (verbose) {
            Log.i(
                TAG,
                "[$source] id=${sbn.id} postTime=${sbn.postTime} title=$title | " +
                    "text=$text | big=$big | ticker=$ticker"
            )
        }

        val candidates = collectMessages(extras, title, text, big, ticker)
        if (verbose) Log.i(TAG, "[$source] 解析出 ${candidates.size} 条候选: ${candidates.take(5)}")
        if (candidates.isEmpty()) {
            if (verbose) Log.i(TAG, "[$source] 无法解析出消息内容，跳过")
            return
        }

        val key = "${sbn.packageName}|${sbn.id}|${sbn.tag.orEmpty()}"
        val fresh = synchronized(reportedLock) {
            val seen = reportedByKey.getOrPut(key) { LinkedHashSet() }
            val out = candidates.filter { (sender, content) -> seen.add("$sender|$content") }
            // 只保留最近若干条：用户隔一会儿再发同样的内容仍能正常上报
            while (seen.size > MAX_REMEMBERED && seen.isNotEmpty()) {
                seen.remove(seen.iterator().next())
            }
            if (reportedByKey.size > MAX_NOTIFICATIONS) {
                reportedByKey.keys.firstOrNull()?.let { reportedByKey.remove(it) }
            }
            out
        }
        if (verbose || fresh.isNotEmpty()) {
            Log.i(TAG, "[$source] 本次新增 ${fresh.size} 条待上报（key=$key）")
        }

        for ((sender, content) in fresh) {
            if (WechatRules.isNoise(content)) {
                Log.i(TAG, "[$source] 噪声过滤: sender=$sender content=${content.take(40)}")
                continue
            }
            Log.i(TAG, "[$source] 提交入站: sender=$sender content=${content.take(40)}")
            WechatMessageObserver.handleInbound(sender, content)
        }
    }

    /** 只把当前通知里的消息记为「已处理」，不上报（服务重启后不补报旧消息） */
    private fun baseline(sbn: StatusBarNotification) {
        val n = runCatching { sbn.notification }.getOrNull() ?: return
        val e = n.extras ?: return
        val ticker = runCatching { n.tickerText?.toString() }.getOrNull().orEmpty()
        val candidates = collectMessages(
            e,
            str(e, Notification.EXTRA_TITLE),
            str(e, Notification.EXTRA_TEXT),
            str(e, Notification.EXTRA_BIG_TEXT),
            ticker,
        )
        val key = "${sbn.packageName}|${sbn.id}|${sbn.tag.orEmpty()}"
        synchronized(reportedLock) {
            val seen = reportedByKey.getOrPut(key) { LinkedHashSet() }
            candidates.forEach { (sender, content) -> seen.add("$sender|$content") }
        }
    }

    /**
     * 优先取 MessagingStyle 的 EXTRA_MESSAGES / 展开通知的 EXTRA_TEXT_LINES
     * （微信合并通知会把每条消息都放进来），没有多行时才退回单条 text/big/ticker。
     */
    private fun collectMessages(
        extras: Bundle,
        title: String,
        text: String,
        big: String,
        ticker: String,
    ): List<Pair<String, String>> {
        val raw = ArrayList<String>()

        runCatching {
            extras.getParcelableArray(Notification.EXTRA_MESSAGES)?.forEach { item ->
                val b = item as? Bundle ?: return@forEach
                val t = runCatching {
                    b.getCharSequence("text")?.toString() ?: b.getString("text").orEmpty()
                }.getOrDefault("")
                if (t.isNotBlank()) raw.add(t)
            }
        }
        if (raw.isEmpty()) {
            runCatching {
                extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { cs ->
                    val t = cs?.toString().orEmpty()
                    if (t.isNotBlank()) raw.add(t)
                }
            }
        }
        if (raw.isEmpty()) {
            listOf(big, text, ticker).firstOrNull { it.isNotBlank() }?.let { raw.add(it) }
        }

        return raw.map { cleanLine(it) }
            .map { splitSender(it, title) }
            .filter { (sender, content) ->
                content.isNotBlank() &&
                    !WechatRules.isNoise(content) &&
                    !WechatRules.looksLikeNonSender(sender)
            }
            .distinct()
    }

    /** 剥掉微信合并通知的「[N条]」前缀 */
    private fun cleanLine(raw: String): String =
        raw.replace(Regex("""^\s*\[\d+条\]\s*"""), "").trim()

    /** 兼容三种排版：昵称做标题 / 「微信」做标题 / 合并通知里每行自带昵称 */
    private fun splitSender(line: String, title: String): Pair<String, String> {
        val genericTitle = title.isBlank() ||
            title == "微信" || title.equals("WeChat", true) ||
            title.contains("条新消息") || title.contains("new messages", true)

        if (genericTitle) {
            val sep = listOf(": ", "：").firstOrNull { line.contains(it) }
            if (sep != null) {
                val parts = line.split(sep, limit = 2)
                return normalizeSender(parts[0]) to parts.getOrElse(1) { "" }.trim()
            }
            return "微信消息" to line.trim()
        }

        var content = line
        listOf("$title: ", "$title：").forEach { prefix ->
            if (content.startsWith(prefix)) content = content.removePrefix(prefix)
        }
        return normalizeSender(title) to content.trim()
    }

    private fun normalizeSender(raw: String): String = cleanLine(raw)
        .replace(Regex("""\s*\(\d+\)$"""), "")
        .trim()

    private fun str(extras: Bundle, key: String): String = runCatching {
        extras.getCharSequence(key)?.toString()
            ?: extras.getString(key)
            ?: ""
    }.getOrDefault("")

    private fun describe(sbn: StatusBarNotification): String {
        val e = runCatching { sbn.notification?.extras }.getOrNull()
            ?: return "extras=null"
        val t = runCatching { sbn.notification?.tickerText?.toString() }.getOrNull().orEmpty()
        return "title=${str(e, Notification.EXTRA_TITLE)} | text=${str(e, Notification.EXTRA_TEXT)} | " +
            "big=${str(e, Notification.EXTRA_BIG_TEXT)} | ticker=$t"
    }

    companion object {
        private const val TAG = "WeNotificationListener"
        private const val MAX_REMEMBERED = 24
        private const val MAX_NOTIFICATIONS = 50

        @Volatile
        private var instance: WeNotificationListener? = null

        @Volatile
        private var baselineDone = false

        /**
         * 补偿通道：微信/MIUI 合并通知时可能只更新同一条通知、不再回调
         * onNotificationPosted，或系统在短时间内节流掉回调。由 CommandPoller
         * 每轮主动读通知栏，emit 的增量差集保证不会重复上报已处理过的条目。
         * 只处理可清除的通知，跳过语音通话等 ongoing 通知。
         *
         * 首次运行只建基线：服务刚启动/重装时通知栏里都是旧消息，
         * 直接补报会造成重复自动回复与重复通知大号。
         */
        fun pollActive() {
            val svc = instance ?: return
            runCatching {
                val list = svc.activeNotifications
                    ?.filter { it.packageName == WechatRules.PACKAGE && it.isClearable }
                    .orEmpty()
                if (!baselineDone) {
                    list.forEach { svc.baseline(it) }
                    baselineDone = true
                    Log.i(TAG, "活跃通知基线已建立：${list.size} 条旧通知不补报")
                    return
                }
                list.forEach { svc.emit(it, "poll") }
            }.onFailure { Log.w(TAG, "轮询活跃通知失败: ${it.message}") }
        }
    }
}
