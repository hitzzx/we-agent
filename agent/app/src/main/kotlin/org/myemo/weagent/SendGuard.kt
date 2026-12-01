package org.myemo.weagent

import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 发送链路校验，对齐反编译里的三条：
 *  「发送前房间校验」、「发送前消息文本校验（末尾 U+200B 兼容）」、
 *  「发送按钮快速消失，按已提交处理」。
 */
object SendGuard {

    private const val TAG = "SendGuard"
    private const val ZWSP = '\u200B'

    /** 微信常在文本末尾补零宽空格，比对与校验前统一去掉 */
    fun normalize(text: String): String = text.trimEnd(ZWSP, ' ', '\n', '\r', '\t')

    /**
     * 发送前房间校验。
     *
     * 真机微信 8.0.80 的聊天页标题栏是自绘 View，**没有文字节点**，能拿到联系人名的
     * 只有消息区头像的 contentDescription「malo头像」（1080×2400 上 y≈330），
     * 旧实现硬编码 `top < 300` 因此永远失败（12-01 09:33 已复现）。
     * 这里改为按屏幕比例放宽，并要求标签以目标名开头或以「头像」结尾，
     * 避免正文里偶然出现同名文字造成误判。
     */
    fun verifyRoom(expected: String?, nodes: List<AccessibilityNodeInfo>): Boolean {
        if (expected.isNullOrBlank()) return true
        val height = android.content.res.Resources.getSystem().displayMetrics.heightPixels
        val zone = (height * 0.75f).toInt()
        val hit = nodes.firstOrNull { n ->
            val label = NodeUtils.label(n).trim()
            val top = NodeUtils.bounds(n).top
            top in 0 until zone &&
                label.contains(expected, ignoreCase = true) &&
                (top < 300 || label.startsWith(expected, ignoreCase = true) || label.endsWith("头像"))
        }
        if (hit == null) {
            val topLabels = nodes.filter { NodeUtils.bounds(it).top < 400 }
                .map { NodeUtils.label(it).trim() }
                .filter { it.isNotBlank() }.distinct().take(6)
            Log.w(TAG, "发送前房间校验失败：当前会话不是 $expected，拒绝发送 | 顶部标签=$topLabels")
            return false
        }
        Log.i(TAG, "发送前房间校验通过：$expected ← ${NodeUtils.label(hit).trim()}")
        return true
    }

    fun verifyText(text: String, nodes: List<AccessibilityNodeInfo>): Boolean {
        if (text.isBlank()) {
            Log.w(TAG, "发送前消息文本校验失败：空文本")
            return false
        }
        val probe = text.take(10)
        val inInput = nodes.any { n ->
            runCatching { n.isEditable }.getOrDefault(false) &&
                (NodeUtils.txt(n).contains(probe, true) || NodeUtils.txt(n).endsWith(ZWSP.toString()))
        }
        if (!inInput) Log.w(TAG, "发送前消息文本校验失败：输入框未检出目标文本")
        return inInput
    }

    /** 按钮点击失败但输入框已清空 → 视为已提交，避免重复发送 */
    fun submitted(buttonClicked: Boolean, text: String, after: List<AccessibilityNodeInfo>): Boolean {
        if (buttonClicked) return true
        val probe = text.take(10)
        val stillTyped = after.any { n ->
            runCatching { n.isEditable }.getOrDefault(false) && NodeUtils.txt(n).contains(probe, true)
        }
        if (!stillTyped) {
            Log.i(TAG, "发送按钮快速消失且输入框已清空，按已提交处理")
            return true
        }
        return false
    }

    fun findInput(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? =
        nodes.firstOrNull { n ->
            runCatching { n.isEditable }.getOrDefault(false) &&
                n.className?.toString()?.contains("EditText") == true
        } ?: nodes.firstOrNull { n ->
            WechatRules.matchesAny(NodeUtils.des(n), WechatRules.inputHints) &&
                runCatching { n.isClickable }.getOrDefault(false)
        }
}
