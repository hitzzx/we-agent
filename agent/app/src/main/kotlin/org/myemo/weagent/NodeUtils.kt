package org.myemo.weagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 原生无障碍节点工具层。
 *
 * 对齐个微版 WorkTool 4.3.9.8：工程里只保留一个 AccessibilityService，实例由
 * [WeAgentService.instance] 自持，全部走 Android 原生 API。此前用 assists-base
 * 的全局单例，在多个无障碍服务并存时会拿到 capability=0 的占位服务，导致节点
 * 读取与截图能力同时失效（真机已复现），因此整库移除。
 */
object NodeUtils {

    private const val TAG = "NodeUtils"
    private const val MAX_NODES = 1500
    private const val MAX_DEPTH = 45

    fun service(): AccessibilityService? = WeAgentService.instance

    fun connected(): Boolean = service() != null

    /** 活动窗口优先；为空时用 windows 兜底，对应商业版「rootInActiveWindow 为空，等待恢复」 */
    fun roots(): List<AccessibilityNodeInfo> {
        val s = service() ?: return emptyList()
        val out = ArrayList<AccessibilityNodeInfo>()
        runCatching { s.rootInActiveWindow?.let { out.add(it) } }
        if (out.isEmpty()) {
            runCatching {
                for (w in s.windows) {
                    val r = w.root ?: continue
                    if (out.none { it === r }) out.add(r)
                }
            }.onFailure { Log.w(TAG, "windows 兜底失败: ${it.message}") }
        }
        return out
    }

    /** 微信切页瞬间经常返回空根，轮询等待窗口恢复 */
    fun waitRoots(timeoutMs: Long = 3000, minNodes: Int = 2): List<AccessibilityNodeInfo> {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = roots()
        while (System.currentTimeMillis() < deadline) {
            if (last.isNotEmpty() && flatten(last).size >= minNodes) return last
            Thread.sleep(200)
            last = roots()
        }
        if (last.isEmpty()) Log.w(TAG, "rootInActiveWindow 为空，等待恢复超时 ${timeoutMs}ms")
        return last
    }

    fun flatten(list: List<AccessibilityNodeInfo>): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>(list.size * 4)
        for (r in list) collect(r, out, 0)
        return out
    }

    fun allNodes(): List<AccessibilityNodeInfo> = flatten(roots())

    private fun collect(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (depth > MAX_DEPTH || out.size >= MAX_NODES) return
        out.add(node)
        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until count) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            collect(child, out, depth + 1)
        }
    }

    fun txt(n: AccessibilityNodeInfo): String = runCatching { n.text?.toString() }.getOrNull().orEmpty()
    fun des(n: AccessibilityNodeInfo): String = runCatching { n.contentDescription?.toString() }.getOrNull().orEmpty()
    fun viewId(n: AccessibilityNodeInfo): String = runCatching { n.viewIdResourceName }.getOrNull().orEmpty()
    fun label(n: AccessibilityNodeInfo): String = txt(n).takeIf { it.isNotBlank() } ?: des(n)

    fun bounds(n: AccessibilityNodeInfo): Rect {
        val r = Rect()
        runCatching { n.getBoundsInScreen(r) }
        return r
    }

    /** 文本 / contentDescription / resource-id 三路匹配，再补系统 API 找未展开节点 */
    fun findNodes(keywords: List<String>, includeSystemApi: Boolean = true): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        for (n in allNodes()) {
            val t = txt(n)
            val d = des(n)
            val id = viewId(n)
            if (keywords.any { k -> t.contains(k, true) || d.contains(k, true) || id.contains(k, true) }) {
                out.add(n)
            }
        }
        if (includeSystemApi) {
            for (k in keywords) {
                for (root in roots()) {
                    val found: List<AccessibilityNodeInfo> =
                        runCatching { root.findAccessibilityNodeInfosByText(k) }.getOrNull().orEmpty()
                    out.addAll(found)
                }
            }
        }
        return out.distinctBy { signature(it) }
    }

    private fun signature(n: AccessibilityNodeInfo): String =
        "${txt(n)}|${des(n)}|${viewId(n)}|${bounds(n).toShortString()}"

    /** 节点点击优先，沿父节点回溯；最后用坐标手势兜底（商业版 nodeRect 可见性判断） */
    fun clickNode(n: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = n
        var hops = 0
        while (hops++ < 6) {
            val node = cur ?: break
            if (runCatching { node.isClickable }.getOrDefault(false)) {
                if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                    return true
                }
            }
            cur = runCatching { node.parent }.getOrNull()
        }
        return gestureClick(n)
    }

    fun gestureClick(n: AccessibilityNodeInfo): Boolean = gestureClickAt(bounds(n))

    fun gestureClickAt(r: Rect): Boolean {
        val s = service() ?: return false
        if (r.width() <= 0 || r.height() <= 0) return false
        val x = r.centerX().toFloat()
        val y = r.centerY().toFloat()
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val desc = GestureDescription.Builder().addStroke(stroke).build()
        return runCatching {
            s.dispatchGesture(
                desc,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) { Log.i(TAG, "坐标手势完成 ($x,$y)") }
                    override fun onCancelled(g: GestureDescription?) { Log.w(TAG, "坐标手势被取消 ($x,$y)") }
                },
                null
            )
        }.onFailure { Log.w(TAG, "dispatchGesture 失败: ${it.message}") }.getOrDefault(false)
    }

    fun clickByTexts(keywords: List<String>): Boolean {
        for (n in findNodes(keywords)) if (clickNode(n)) return true
        return false
    }

    /** ACTION_SET_TEXT 主路径，失败走剪贴板 ACTION_PASTE（商业版 ClipboardReadActivity） */
    fun setText(n: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (runCatching { n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)) return true
        runCatching { n.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        if (runCatching { n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)) return true
        return ClipboardInput.paste(n, text)
    }

    fun globalBack(): Boolean = runCatching {
        service()?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) ?: false
    }.getOrDefault(false)

    /**
     * 把微信切回桌面。
     * 微信在前台时新消息不产生系统通知，而入站主通道完全依赖通知监听；
     * 出站/探测一结束就必须立刻回后台，否则这段时间到达的消息会永久丢失。
     */
    fun goHome(): Boolean = runCatching {
        service()?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) ?: false
    }.onFailure { Log.w(TAG, "回桌面失败: ${it.message}") }.getOrDefault(false)

    fun launchWechat(): Boolean = runCatching {
        val s = service() ?: return false
        s.startActivity(Intent().apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            component = ComponentName(WechatRules.PACKAGE, WechatRules.LAUNCHER_ACTIVITY)
        })
        true
    }.onFailure { Log.w(TAG, "拉起微信失败: ${it.message}") }.getOrDefault(false)

    fun logSummary(tag: String, limit: Int = 60) {
        val nodes = allNodes()
        val sb = StringBuilder("=== 节点快照 [$tag] 共 ${nodes.size} 个，前 $limit ===\n")
        for (n in nodes.take(limit)) {
            runCatching {
                sb.append(" ").append(n.className).append(" id=").append(viewId(n))
                    .append(" txt=").append(txt(n)).append(" des=").append(des(n))
                    .append(" click=").append(n.isClickable).append(" edit=").append(n.isEditable)
                    .append(" rect=").append(bounds(n).toShortString()).append('\n')
            }
        }
        Log.i(TAG, sb.toString())
    }
}
