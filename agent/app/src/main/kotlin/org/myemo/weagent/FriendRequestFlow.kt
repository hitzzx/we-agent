package org.myemo.weagent

import android.util.Log

/** 商业版「发现好友请求 → 通过朋友验证 → 完成好友请求」三段式流程。 */
object FriendRequestFlow {

    private const val TAG = "FriendRequestFlow"
    private const val MAX_ITEMS = 20
    private val COMPLETE_TEXTS = listOf("完成", "确定", "完成好友请求")

    fun run(): Int {
        if (!NodeUtils.connected()) {
            Log.w(TAG, "无障碍服务未连接")
            return 0
        }
        if (!WechatVersion.outboundAllowed()) return 0
        if (!NodeUtils.launchWechat()) return 0
        Thread.sleep(WeAgentConfig.stepIntervalMs * 2)
        if (!WechatPage.goHome()) Log.w(TAG, "未确认首页，继续尝试")

        if (!NodeUtils.clickByTexts(WechatRules.contactsHints)) {
            Log.w(TAG, "未找到通讯录入口，请校准 wc_contacts_hints")
            return 0
        }
        Thread.sleep(WeAgentConfig.stepIntervalMs)
        if (!NodeUtils.clickByTexts(WechatRules.newFriendEntryTexts)) {
            Log.w(TAG, "未找到「新的朋友」入口，请校准 wc_new_friend_entry")
            return 0
        }
        Thread.sleep(WeAgentConfig.stepIntervalMs)
        Log.i(TAG, "发现好友请求，进入申请列表")

        var passed = 0
        repeat(MAX_ITEMS) {
            val accept = NodeUtils.findNodes(WechatRules.acceptButtonTexts).firstOrNull { n ->
                runCatching { n.isClickable }.getOrDefault(false) || NodeUtils.bounds(n).width() > 0
            } ?: run {
                Log.i(TAG, "好友请求处理完成，共 $passed 条")
                return passed
            }
            if (!NodeUtils.clickNode(accept)) {
                Log.w(TAG, "「通过验证」点击失败")
                return passed
            }
            Thread.sleep(WeAgentConfig.stepIntervalMs)
            NodeUtils.findNodes(COMPLETE_TEXTS).firstOrNull()?.let { NodeUtils.clickNode(it) }
            passed++
            Log.i(TAG, "通过朋友验证 → 完成好友请求（第 $passed 条）")
            Throttle.waitSlot()
            Thread.sleep(WeAgentConfig.stepIntervalMs)
            NodeUtils.globalBack()
            Thread.sleep(WeAgentConfig.stepIntervalMs)
        }
        Log.i(TAG, "完成好友请求，共 $passed 条")
        return passed
    }
}
