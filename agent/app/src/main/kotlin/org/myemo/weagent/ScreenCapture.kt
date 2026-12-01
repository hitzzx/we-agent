package org.myemo.weagent

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.util.Log
import android.view.Display
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * AccessibilityService.takeScreenshot 同步封装。
 *
 * 对应个微版的「语音OCR截图成功(无障碍服务)」第一通道；商业版另有 MediaProjection
 * + 前台服务兜底，本项目先用无障碍截图，黑屏则由 darkRatio 判死并停止写操作。
 */
object ScreenCapture {

    private const val TAG = "ScreenCapture"

    // AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT 是 @hide 常量，SDK 不暴露
    private const val CAP_SCREENSHOT = 128

    fun available(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val caps = runCatching { NodeUtils.service()?.serviceInfo?.capabilities }.getOrNull() ?: 0
        return caps and CAP_SCREENSHOT != 0
    }

    fun capture(timeoutMs: Long = 4000): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.w(TAG, "无障碍截图需要 Android 11+（当前 API ${Build.VERSION.SDK_INT}）")
            return null
        }
        val s = NodeUtils.service() ?: run {
            Log.w(TAG, "无障碍服务未连接")
            return null
        }
        if (!available()) {
            Log.w(TAG, "服务没有截图能力（capability 缺少 128），可能需要重新绑定无障碍服务")
            return null
        }
        val executor = Executors.newSingleThreadExecutor()
        val latch = CountDownLatch(1)
        var bitmap: Bitmap? = null
        var errorCode = 0
        runCatching {
            s.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                executor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        bitmap = runCatching {
                            Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, false)
                        }.onFailure { Log.w(TAG, "wrapHardwareBuffer 失败: ${it.message}") }.getOrNull()
                        buffer.close()
                        latch.countDown()
                    }

                    override fun onFailure(code: Int) {
                        errorCode = code
                        latch.countDown()
                    }
                }
            )
        }.onFailure {
            Log.w(TAG, "takeScreenshot 调用失败: ${it.message}")
            latch.countDown()
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) Log.w(TAG, "截图超时 ${timeoutMs}ms")
        executor.shutdown()
        if (errorCode != 0) Log.w(TAG, "截图失败 errorCode=$errorCode（1=无能力 / 4=超时）")
        bitmap?.let { Log.i(TAG, "截图成功 ${it.width}x${it.height} 暗像素占比=${darkRatio(it)}") }
        return bitmap
    }

    /** 稀疏采样亮度，接近 1 说明挂了 FLAG_SECURE 变成黑屏 */
    fun darkRatio(bitmap: Bitmap): Double {
        val stepX = maxOf(1, bitmap.width / 40)
        val stepY = maxOf(1, bitmap.height / 40)
        var dark = 0
        var total = 0
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val p = bitmap.getPixel(x, y)
                val lum = (Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000
                total++
                if (lum < 12) dark++
                x += stepX
            }
            y += stepY
        }
        return if (total == 0) -1.0 else dark.toDouble() / total
    }

    fun save(bitmap: Bitmap, file: File): Boolean = runCatching {
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        Log.i(TAG, "截图已保存 ${file.absolutePath}")
        true
    }.onFailure { Log.w(TAG, "保存截图失败: ${it.message}") }.getOrDefault(false)
}
