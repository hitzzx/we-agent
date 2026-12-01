package org.myemo.weagent

import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 聊天页消息增量快照，对齐反编译里的三条逻辑：
 *  「消息nodeTree(lastParse=)」、「已见消息，跳过 sender=」、
 *  「消息锚点重复…保留完整当前列表」。
 *
 * 通知监听仍是入站主通道，这里只作通知被关闭 / 群消息兜底。
 */
object MessageSnapshot {

    private const val TAG = "MessageSnapshot"

    data class Msg(val sender: String, val content: String) {
        val key: String get() = "$sender|$content"
    }

    @Volatile
    private var lastParse = ""

    @Volatile
    private var anchor = ""

    @Volatile
    private var primed = false

    private val seen = LinkedHashMap<String, Long>()
    private val lock = Any()

    fun parse(nodes: List<AccessibilityNodeInfo>, fallbackSender: String): List<Msg> {
        val screenHeight = android.content.res.Resources.getSystem().displayMetrics.heightPixels
        val title = nodes.firstOrNull { n ->
            val t = NodeUtils.txt(n)
            !WechatRules.isNoise(t) &&
                !WechatRules.looksLikeNonSender(t) &&
                NodeUtils.bounds(n).top < screenHeight * 0.15 &&
                n.className?.toString()?.contains("TextView") == true
        }?.let { NodeUtils.txt(it) }?.takeIf { it.isNotBlank() } ?: fallbackSender

        return nodes.filter { n ->
            val t = NodeUtils.txt(n)
            val b = NodeUtils.bounds(n)
            !WechatRules.isNoise(t) &&
                !WechatRules.looksLikeNonSender(t) &&
                b.top > screenHeight * 0.12 &&          // 排除标题栏 / 时间分隔条
                !runCatching { n.isEditable }.getOrDefault(false) &&
                !runCatching { n.isClickable }.getOrDefault(false) &&
                n.className?.toString()?.contains("TextView") == true
        }.map { Msg(title, NodeUtils.txt(it)) }
    }

    /**
     * 进入新聊天窗口时先建立基线：把当前屏幕上已有的历史消息全部记为「已见」，
     * 不作为新消息上报。否则每次打开聊天页都会把整屏历史消息灌进 /callback
     * （真机 09:21 进入 malo 聊天页即产生一条假入站并触发自动回复）。
     */
    fun prime(nodes: List<AccessibilityNodeInfo>, fallbackSender: String) {
        val messages = parse(nodes, fallbackSender)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            messages.forEach { seen[it.key] = now }
            lastParse = messages.joinToString("\u0001") { it.key }
            anchor = messages.lastOrNull()?.key.orEmpty()
            primed = true
        }
        Log.i(TAG, "聊天页基线已建立，忽略 ${messages.size} 条历史文本")
    }

    fun onTreeChanged(nodes: List<AccessibilityNodeInfo>, fallbackSender: String): List<Msg> {
        // 双保险：若窗口切换事件没带上聊天页类名，首次内容变化同样只建基线，不上报整屏历史
        if (!primed) {
            prime(nodes, fallbackSender)
            return emptyList()
        }
        val messages = parse(nodes, fallbackSender)
        val signature = messages.joinToString("\u0001") { it.key }
        if (signature == lastParse) {
            Log.i(TAG, "消息nodeTree(lastParse=) 无变化，跳过")
            return emptyList()
        }
        val newAnchor = messages.lastOrNull()?.key.orEmpty()
        if (newAnchor == anchor && newAnchor.isNotEmpty()) {
            Log.i(TAG, "消息锚点重复，保留完整当前列表")
        }
        lastParse = signature
        anchor = newAnchor

        val now = System.currentTimeMillis()
        val window = WeAgentConfig.dedupWindowMs
        return synchronized(lock) {
            seen.entries.removeIf { now - it.value > window }
            messages.filter { msg ->
                val last = seen[msg.key]
                seen[msg.key] = now
                if (last != null && now - last < window) {
                    Log.i(TAG, "已见消息，跳过 sender=${msg.sender}")
                    false
                } else {
                    true
                }
            }
        }
    }

    fun reset() = synchronized(lock) {
        seen.clear()
        lastParse = ""
        anchor = ""
        primed = false
    }
}
