package org.myemo.weagent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo

/** 剪贴板粘贴兜底：直接写 → 失败则拉起透明 Activity → ACTION_PASTE。 */
object ClipboardInput {

    private const val TAG = "ClipboardInput"

    fun paste(node: AccessibilityNodeInfo, text: String): Boolean {
        val s = WeAgentService.instance ?: return false
        if (!writeClipboard(s, text)) {
            Log.i(TAG, "后台写剪贴板受限，改用 ClipboardActivity")
            if (!ClipboardActivity.launch(s, text)) return false
            Thread.sleep(350)
        }
        if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)) {
            Log.i(TAG, "ACTION_PASTE 成功")
            return true
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }
            .onFailure { Log.w(TAG, "SET_TEXT 二次尝试失败: ${it.message}") }
            .getOrDefault(false)
    }

    private fun writeClipboard(ctx: Context, text: String): Boolean = runCatching {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("wa", text))
        true
    }.onFailure { Log.w(TAG, "直接写剪贴板失败: ${it.message}") }.getOrDefault(false)
}
