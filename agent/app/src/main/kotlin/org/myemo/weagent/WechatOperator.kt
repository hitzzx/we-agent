package org.myemo.weagent

import android.util.Log

/**
 * 个人微信 UI 操作层（原生无障碍 + 商业版执行层）。
 *
 * 流程：版本门禁 → 节流 → 首页状态机 → 搜索联系人（节点为主 / OCR 兜底）
 *      → 发送前房间校验 → 写入（SET_TEXT / 剪贴板）→ 发送前文本校验
 *      → 发送按钮（节点 / 坐标手势）→「按钮快速消失按已提交」判定。
 *
 * ⚠️ 所有方法会阻塞（含节点等待与节流），必须在后台线程调用。
 */
object WechatOperator {

    private const val TAG = "WechatOperator"

    private fun sleep(ms: Long = WeAgentConfig.stepIntervalMs) {
        runCatching { Thread.sleep(ms) }
    }

    private fun log(message: String) = Log.i(TAG, message)

    /**
     * 所有主动操作微信 UI 的入口都必须走这里：
     *  - 串行化，避免 CommandPoller 与调试探针同时抢微信页面（真机 09:21 复现互踩）；
     *  - 操作期间暂停节点树兜底采集，避免把自己切出来的页面当成新消息。
     */
    private val uiLock = Any()
    fun <T> runExclusive(block: () -> T): T = synchronized(uiLock) {
        WechatMessageObserver.beginUiOperation()
        try {
            block()
        } finally {
            WechatMessageObserver.endUiOperation()
        }
    }

    fun launchWechat(): Boolean = NodeUtils.launchWechat()

    fun openChat(contact: String?): Boolean {
        if (contact.isNullOrBlank()) return true
        if (!NodeUtils.connected()) {
            log("无障碍服务未连接")
            return false
        }
        if (!WechatVersion.outboundAllowed()) return false
        if (!launchWechat()) return false
        sleep(1500) // 微信冷启动 1~3 秒
        val roots = NodeUtils.waitRoots(3000)
        if (roots.isEmpty()) {
            log("rootInActiveWindow 为空，等待恢复失败")
            return false
        }
        if (!ensureWechatHome()) {
            log("微信主界面未就绪，放弃本次操作")
            return false
        }

        // 用户指定入口：微信主界面右上角放大镜（见截图），从这里搜大号联系人。
        // 不再切「通讯录」tab，也不用 clickByTexts("搜索")——它会命中「搜一搜」
        // 网络搜索 WebView（MMFTSSearchTabWebViewUI），里面只有网页没有联系人。
        // 成功判据只看「搜索结果里是否出现联系人条目」，不看 Activity 类名
        // （无障碍事件会把控件类名写进 WechatPage.activity，极不可靠）。
        repeat(2) { attempt ->
            var found = tapHomeSearch()
            if (!found) {
                found = NodeUtils.clickByTexts(WechatRules.searchHints) ||
                    (WeAgentConfig.ocrFallbackEnabled && OcrFallback.clickByOcr("搜索"))
            }
            if (found) {
                // FTSMainUI 异步启动，固定 sleep 会拿不到输入框；轮询等 EditText。
                val input = waitSearchInput(3500)
                if (input != null && NodeUtils.setText(input, contact)) {
                    val result = waitContactResult(contact, 4000)
                    if (result != null && NodeUtils.clickNode(result)) {
                        sleep(900)
                        WechatPage.noteEnterSuccess()
                        return true
                    }
                    log("第 ${attempt + 1} 次：搜索页无联系人结果，退回主界面重试")
                } else {
                    log("第 ${attempt + 1} 次：搜索输入框未就绪或写入失败")
                }
            }
            if (!ensureWechatHome()) launchWechat()
            Thread.sleep(600)
        }
        log("微信搜索结果中未找到联系人 $contact；当前节点数 ${NodeUtils.allNodes().size}")
        NodeUtils.logSummary("contact-result-fail")
        WechatPage.noteEnterFailed()
        return false
    }

    /**
     * 确保微信主界面（底部四个 tab）在前台。
     * 不能用 WechatPage.goHome()：它在微信首页按返回键会把微信整个退到后台，
     * 之后所有手势都落在别的应用上（真机 09:19 已复现）。
     */
    private fun ensureWechatHome(): Boolean {
        if (isWechatHome()) return true
        // 搜索页 → 聊天页 → 主界面可能要连退 2~3 次；只退一次会停在聊天页，
        // 导致「微信主界面未就绪，放弃本次操作」并让指令无限重试（真机 09:21）。
        repeat(4) {
            NodeUtils.globalBack()
            Thread.sleep(500)
            if (isWechatHome()) return true
        }
        launchWechat()
        sleep(1200)
        return isWechatHome()
    }

    private fun isWechatHome(): Boolean {
        val labels = NodeUtils.allNodes().map { NodeUtils.txt(it).trim() }
        return listOf("微信", "通讯录", "发现", "我").count { tab -> labels.any { it == tab } } >= 3
    }

    /** 微信主界面右上角放大镜（真机 1080×2400 为 [820,95][950,225]）。 */
    private fun tapHomeSearch(): Boolean {
        val m = NodeUtils.service()?.resources?.displayMetrics ?: return false
        return NodeUtils.gestureClickAt(
            android.graphics.Rect(
                (m.widthPixels * 0.76f).toInt(), (m.heightPixels * 0.040f).toInt(),
                (m.widthPixels * 0.89f).toInt(), (m.heightPixels * 0.100f).toInt(),
            )
        )
    }

    /** 等待微信搜索页的 EditText 出现；微信切页时节点树会短暂为空。 */
    private fun waitSearchInput(timeoutMs: Long): android.view.accessibility.AccessibilityNodeInfo? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val n = SendGuard.findInput(NodeUtils.allNodes())
            if (n != null && runCatching { n.isEditable }.getOrDefault(false)) return n
            Thread.sleep(200)
        }
        return null
    }

    /**
     * 等搜索结果里的「联系人」条目。微信搜索页同名节点很多：最常使用 / 联系人 /
     * 「微信号: xxx」/「包含: xxx」的群聊 /「查找账号:xxx」/ 搜索网络结果。
     * 旧实现用 findNodes(contains) 取第一个非 editable 节点，会点到微信号或网络搜索
     * （真机 08:45 起连续失败已复现）。这里只认文本完全等于联系人名、非输入框、
     * 且位于屏幕上方 78% 结果区的可见节点，排除底部网络搜索同名项与 bounds=0 隐藏节点。
     */
    private fun waitContactResult(
        contact: String,
        timeoutMs: Long,
    ): android.view.accessibility.AccessibilityNodeInfo? {
        val deadline = System.currentTimeMillis() + timeoutMs
        val zoneBottom = ((NodeUtils.service()?.resources?.displayMetrics?.heightPixels ?: 2400) * 0.78f).toInt()
        while (System.currentTimeMillis() < deadline) {
            val hit = NodeUtils.allNodes().filter { n ->
                NodeUtils.txt(n).trim() == contact &&
                    !runCatching { n.isEditable }.getOrDefault(false) &&
                    NodeUtils.bounds(n).top in 1 until zoneBottom
            }.minByOrNull { NodeUtils.bounds(it).top }
            if (hit != null) return hit
            Thread.sleep(200)
        }
        return null
    }

    fun sendText(contact: String?, rawText: String): Boolean {
        val text = SendGuard.normalize(rawText)
        if (text.isBlank()) return false
        if (!WechatVersion.outboundAllowed()) return false
        Throttle.waitSlot()
        if (!openChat(contact)) return false

        val before = NodeUtils.allNodes()
        if (!SendGuard.verifyRoom(contact, before)) return false
        val input = SendGuard.findInput(before) ?: run {
            log("聊天页未找到输入框")
            return false
        }
        if (!NodeUtils.setText(input, text)) {
            log("文本写入失败（可尝试调大 wa_step_ms）")
            return false
        }
        sleep(400)

        val typed = NodeUtils.allNodes()
        if (!SendGuard.verifyText(text, typed)) {
            log("发送前文本校验未通过，剪贴板重填一次")
            SendGuard.findInput(typed)?.let { NodeUtils.setText(it, text) }
            sleep(300)
        }

        var clicked = NodeUtils.clickByTexts(WechatRules.sendButtonTexts)
        if (!clicked && WeAgentConfig.ocrFallbackEnabled) {
            log("未找到发送按钮，尝试 OCR 坐标兜底")
            clicked = OcrFallback.clickByOcr("发送")
        }
        sleep(500)
        val sent = SendGuard.submitted(clicked, text, NodeUtils.allNodes())
        if (sent) log("发送完成 → $contact") else log("发送未确认，指令不 ack，等待下轮重试")
        // 出站把微信拉到前台约 10 秒；微信前台期间到达的消息不产生系统通知，
        // 而入站主通道是通知监听（真机 12-01 连发 111/222/333 丢后两条）。
        // 发送一完成立刻回桌面，把这个「吞消息窗口」压到最短。
        Thread.sleep(300)
        NodeUtils.goHome()
        return sent
    }

    fun passFriendRequests(): Int = FriendRequestFlow.run()

    /** 输出当前页面节点树到日志，用于真机控件校准 */
    fun dumpNodes(tag: String) = NodeUtils.logSummary(tag, 300)
}
