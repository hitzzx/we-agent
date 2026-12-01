package org.myemo.weagent

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log

/**
 * 透明 Activity：到前台把文本写进剪贴板后立刻 finish。
 *
 * Android 10+ 限制后台应用读写剪贴板，个微版 WorkTool 用 ClipboardReadActivity
 * 走的就是这条路。写完回到微信再执行 ACTION_PASTE。
 */
class ClipboardActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
        if (text.isNotEmpty()) {
            runCatching {
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("wa", text))
                Log.i(TAG, "剪贴板已写入 ${text.length} 字")
            }.onFailure { Log.w(TAG, "剪贴板写入失败: ${it.message}") }
        }
        finish()
    }

    companion object {
        private const val TAG = "ClipboardActivity"
        const val EXTRA_TEXT = "text"

        fun launch(ctx: Context, text: String): Boolean = runCatching {
            ctx.startActivity(Intent(ctx, ClipboardActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra(EXTRA_TEXT, text)
            })
            true
        }.onFailure { Log.w(TAG, "拉起剪贴板 Activity 失败: ${it.message}") }.getOrDefault(false)
    }
}
