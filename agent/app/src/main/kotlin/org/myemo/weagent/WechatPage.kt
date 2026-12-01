package org.myemo.weagent

import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 页面状态机，对齐反编译得到的个微版做法：
 *  - 按微信 Activity 识别 LauncherUI / ChattingUI / FTSMainUI / ChatroomInfoUI /
 *    SingleChatInfoUI / ImageGalleryUI / SnsTimeLineUI / MMFlutterViewActivity；
 *  - goHomeTab 连续回退诊断、系统返回熔断；
 *  - 「未读房间连续进入失败切换首页 tab」；
 *  - rootInActiveWindow 为空时等待窗口恢复。
 */
object WechatPage {

    private const val TAG = "WechatPage"
    private const val MAX_BACK = 8
    private const val FUSE_MS = 30_000L

    enum class Page {
        HOME, CHATTING, SEARCH, CONTACTS, NEW_FRIENDS, CHAT_INFO, IMAGE, SNS, FLUTTER, UNKNOWN
    }

    @Volatile
    var current: Page = Page.UNKNOWN

    @Volatile
    var activity: String = ""

    @Volatile
    private var fuseUntil = 0L

    @Volatile
    private var failedEnterCount = 0

    private val HOME_TABS = listOf("微信", "通讯录", "发现", "我")

    fun onEvent(event: AccessibilityEvent, className: String) {
        if (event.packageName?.toString() != WechatRules.PACKAGE) return
        if (className.isBlank()) return
        activity = className
        val next = classify(className)
        if (next != Page.UNKNOWN && next != current) {
            Log.i(TAG, "页面切换 $current → $next ($className)")
            current = next
        }
    }

    fun classify(name: String): Page = when {
        name.contains("ChattingUI") -> Page.CHATTING
        name.contains("FTS") || name.contains("Search") -> Page.SEARCH
        name.contains("LauncherUI") -> Page.HOME
        name.contains("ChatroomInfoUI") || name.contains("SingleChatInfoUI") -> Page.CHAT_INFO
        name.contains("ImageGalleryUI") -> Page.IMAGE
        name.contains("SnsTimeLineUI") -> Page.SNS
        name.contains("MMFlutterViewActivity") || name.contains("Flutter") -> Page.FLUTTER
        name.contains("NewFriends") || name.contains("FMessage") -> Page.NEW_FRIENDS
        name.contains("Contact") || name.contains("Address") -> Page.CONTACTS
        else -> Page.UNKNOWN
    }

    /** 回退到含底部四个 tab 的首页；系统返回失败时熔断，避免无限回退 */
    fun goHome(): Boolean {
        if (System.currentTimeMillis() < fuseUntil) {
            Log.w(TAG, "系统返回熔断中，跳过 goHomeTab")
            return false
        }
        if (isHomeByNodes(NodeUtils.allNodes())) {
            current = Page.HOME
            return true
        }
        var hops = 0
        while (hops++ < MAX_BACK) {
            if (!NodeUtils.globalBack()) {
                Log.w(TAG, "系统返回失败，触发熔断 ${FUSE_MS / 1000}s")
                fuseUntil = System.currentTimeMillis() + FUSE_MS
                return false
            }
            Thread.sleep(WeAgentConfig.stepIntervalMs)
            val roots = NodeUtils.waitRoots(1200)
            if (roots.isNotEmpty() && isHomeByNodes(NodeUtils.flatten(roots))) {
                current = Page.HOME
                Log.i(TAG, "goHomeTab 成功，回退 $hops 次")
                return true
            }
        }
        Log.w(TAG, "goHomeTab 连续回退 $MAX_BACK 次仍未到首页")
        return false
    }

    private fun isHomeByNodes(nodes: List<AccessibilityNodeInfo>): Boolean {
        val labels = nodes.map { NodeUtils.label(it).trim() }
        return HOME_TABS.count { tab -> labels.any { it == tab } } >= 3
    }

    /** 连续进入会话失败时切回首页「微信」tab，对齐商业版诊断逻辑 */
    fun noteEnterFailed() {
        failedEnterCount++
        if (failedEnterCount >= 3) {
            Log.w(TAG, "连续 $failedEnterCount 次进入会话失败，切换首页 tab 重试")
            failedEnterCount = 0
            goHome()
            NodeUtils.clickByTexts(listOf("微信"))
            Thread.sleep(WeAgentConfig.stepIntervalMs)
        }
    }

    fun noteEnterSuccess() {
        failedEnterCount = 0
    }

    fun describe(): String = "$current / $activity / 节点=${NodeUtils.allNodes().size}"
}
