package org.myemo.weagent

import android.util.Log
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * 个人微信消息监听。
 *
 * 三条采集路径：
 *  1) NotificationListenerService —— 通知栏，能拿到「发送者 + 内容」，最可靠（入站主通道）；
 *  2) TYPE_NOTIFICATION_STATE_CHANGED —— 无障碍通知事件兜底；
 *  3) TYPE_WINDOW_CONTENT_CHANGED —— 聊天页节点树增量快照（MessageSnapshot），
 *     对齐商业版「消息nodeTree(lastParse=) / 已见消息跳过 / 消息锚点重复」逻辑。
 *
 * ⚠️ 本类只做识别与轻量上报，耗时 UI 操作一律丢后台线程。
 */
object WechatMessageObserver {

    private const val TAG = "WechatMessageObserver"
    private val seen = LinkedHashMap<String, Long>()
    private val seenLock = Any()
    private val repliedSenders = HashSet<String>()

    /**
     * 端侧主动操作微信 UI 时（发出站指令、联系人探测），页面会被我们自己切换，
     * 节点树兜底通道必须暂停，否则会把搜索页/聊天页的控件文字当成新消息上报。
     */
    private val uiDepth = AtomicInteger(0)
    fun beginUiOperation() { uiDepth.incrementAndGet() }
    fun endUiOperation() { uiDepth.decrementAndGet() }
    private val uiBusy: Boolean get() = uiDepth.get() > 0

    fun onAccessibilityEvent(event: AccessibilityEvent, className: String) {
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg != WechatRules.PACKAGE) {
            if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
                val preview = runCatching {
                    event.text?.joinToString(" | ") { it.toString().take(40) }.orEmpty()
                }.getOrDefault("")
                Log.i(TAG, "非微信通知事件: pkg=$pkg text=$preview")
            }
            return
        }
        runCatching {
            when (event.eventType) {
                AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> onNotification(event)
                // 新窗口先把整屏历史文本记为基线，只有窗口内**新增**内容才算新消息
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> onWindowChanged(className, true)
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> onWindowChanged(className, false)
            }
        }.onFailure { Log.w(TAG, "事件处理异常: ${it.message}") }
    }

    private fun onNotification(event: AccessibilityEvent) {
        val texts = runCatching {
            event.text?.map { it.toString() }?.filter { it.isNotBlank() }.orEmpty()
        }.getOrDefault(emptyList())
        if (texts.isEmpty()) {
            Log.i(TAG, "通知事件无文本（锁屏脱敏或系统隐藏了内容）")
            return
        }
        Log.i(TAG, "收到通知文本: ${texts.joinToString(" | ") { it.take(40) }}")

        val (sender, content) = if (texts.size >= 2) {
            normalizeSender(texts[0]) to texts.drop(1).joinToString(" ")
        } else {
            val raw = texts[0]
            val sep = listOf("：", ": ").firstOrNull { raw.contains(it) }
            if (sep != null) {
                val parts = raw.split(sep, limit = 2)
                normalizeSender(parts[0]) to parts.getOrElse(1) { raw }
            } else {
                "微信通知" to raw
            }
        }
        if (WechatRules.isNoise(content)) {
            Log.i(TAG, "噪声过滤: sender=$sender content=${content.take(40)}")
            return
        }
        handleInbound(sender, content)
    }

    private fun normalizeSender(raw: String): String = raw.trim()
        .replace(Regex("""\s*\[\d+条\]?$"""), "")
        .replace(Regex("""\s*\(\d+\)$"""), "")
        .trim()

    /** 聊天页节点树兜底：新窗口建基线，窗口内容变化才做增量比对 */
    private fun onWindowChanged(className: String, newWindow: Boolean) {
        if (uiBusy) return
        if (!WechatRules.matchesAny(className, WechatRules.chatPageHints)) return
        val nodes = NodeUtils.allNodes()
        if (nodes.size < 5) {
            Log.i(TAG, "聊天页节点为空（窗口不可交互）className=$className")
            return
        }
        if (newWindow) {
            MessageSnapshot.prime(nodes, "微信消息")
            return
        }
        for (msg in MessageSnapshot.onTreeChanged(nodes, "微信消息")) {
            handleInbound(msg.sender, msg.content)
        }
    }

    fun handleInbound(sender: String, content: String) {
        if (WechatRules.looksLikeNonSender(sender)) {
            Log.i(TAG, "发送者非法，丢弃: ${sender.take(40)} | ${content.take(40)}")
            return
        }
        val key = "$sender|$content"
        if (isDuplicate(key)) {
            Log.i(TAG, "重复消息跳过: ${key.take(60)}")
            return
        }
        Log.i(TAG, "识别到消息: sender=$sender content=${content.take(40)}")

        if (WeAgentConfig.nodeDumpEnabled) {
            thread(name = "weagent-dump") { WechatOperator.dumpNodes("inbound:$sender") }
        }

        if (WechatRules.matchesAny(content, WechatRules.friendRequestHints)) {
            if (WeAgentConfig.autoPassFriendRequest) {
                thread(name = "weagent-pass-friend") {
                    val count = runCatching { WechatOperator.passFriendRequests() }.getOrDefault(0)
                    Log.i(TAG, "自动通过好友申请 $count 条")
                }
            }
            return
        }

        Bridge.enqueueInbound(sender, content)
        maybeLocalAutoReply(sender)
    }

    private fun isDuplicate(key: String): Boolean = synchronized(seenLock) {
        val now = System.currentTimeMillis()
        val window = WeAgentConfig.dedupWindowMs
        seen.entries.removeIf { now - it.value > window }
        val last = seen[key]
        seen[key] = now
        last != null && now - last < window
    }

    private fun maybeLocalAutoReply(sender: String) {
        if (!WeAgentConfig.localAutoReplyEnabled) return
        val text = WeAgentConfig.localAutoReplyText
        if (text.isBlank()) return
        synchronized(repliedSenders) {
            if (!repliedSenders.add(sender)) return
        }
        thread(name = "weagent-local-reply") {
            WechatOperator.runExclusive { WechatOperator.sendText(sender, text) }
            Log.i(TAG, "本地自动回复已发送给 $sender")
        }
    }

    fun reset() = synchronized(seenLock) {
        seen.clear()
        MessageSnapshot.reset()
        synchronized(repliedSenders) { repliedSenders.clear() }
    }
}
