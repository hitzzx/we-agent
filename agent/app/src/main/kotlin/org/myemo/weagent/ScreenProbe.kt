package org.myemo.weagent

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 截图兜底通道可行性探针（纯只读）。
 *
 * 个微版用 AccessibilityService.takeScreenshot() + ML Kit 中文 OCR 作为节点树失效
 * 时的第二通道；但微信检测到无障碍写操作后可能挂 FLAG_SECURE 让截图变黑。
 * 因此先验证「微信界面截图是否可见」，再决定是否开启 OCR 写兜底。
 *
 * 触发：adb shell am broadcast -a org.myemo.weagent.SCREEN_PROBE -p org.myemo.weagent
 * 取图：adb shell run-as org.myemo.weagent cat files/screen_probe.png > /tmp/screen_probe.png
 */
object ScreenProbe {

    private const val TAG = "ScreenProbe"

    fun capture(context: Context) {
        val bitmap = ScreenCapture.capture() ?: run {
            Log.w(TAG, "截图判定=FAIL：服务无截图能力或未连接")
            return
        }
        val dark = ScreenCapture.darkRatio(bitmap)
        ScreenCapture.save(bitmap, File(context.filesDir, "screen_probe.png"))
        Log.i(TAG, "截图 ${bitmap.width}x${bitmap.height} 暗像素占比=$dark")
        Log.i(
            TAG,
            "截图判定=${if (dark > 0.95) "FAIL：疑似黑屏（FLAG_SECURE），OCR 路线不可行" else "PASS：画面可见，OCR 路线可行"}"
        )
        bitmap.recycle()
    }
}
