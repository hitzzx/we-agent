package org.myemo.weagent

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 节点树失效时的第二通道：截图 → 中文 OCR 定位 → dispatchGesture 坐标点击。
 * probe() 纯只读，不注入任何点击；clickByOcr() 才会写操作。
 */
object OcrFallback {

    private const val TAG = "OcrFallback"

    /** 两个探针连发时串行执行，避免并发抢同一个 ML Kit recognizer 实例。 */
    @Synchronized
    fun probe(context: Context, keyword: String) {
        val bitmap = ScreenCapture.capture() ?: return
        val dark = ScreenCapture.darkRatio(bitmap)
        Log.i(TAG, "OCR 探针：截图 ${bitmap.width}x${bitmap.height} 暗像素占比=$dark")
        if (dark > 0.95) {
            Log.w(TAG, "FAIL：疑似 FLAG_SECURE 黑屏，OCR 通道不可用")
            bitmap.recycle()
            return
        }
        ScreenCapture.save(bitmap, File(context.filesDir, "ocr_probe.png"))
        val boxes = OcrEngine.recognize(bitmap)
        boxes.take(40).forEach { Log.i(TAG, "  text=${it.text} rect=${it.rect.toShortString()}") }
        val kw = keyword.ifBlank { "搜索" }
        val hit = OcrEngine.find(boxes, kw)
        Log.i(TAG, "关键词[$kw] 定位=${hit?.rect?.toShortString() ?: "未命中"}")
        Log.i(TAG, "OCR 判定=${if (boxes.isNotEmpty()) "PASS：画面可读" else "FAIL：未识别到文字"}")
        bitmap.recycle()
    }

    fun clickByOcr(keyword: String): Boolean {
        val bitmap = ScreenCapture.capture() ?: return false
        if (ScreenCapture.darkRatio(bitmap) > 0.95) {
            Log.w(TAG, "截图黑屏，拒绝注入手势")
            bitmap.recycle()
            return false
        }
        val hit = OcrEngine.find(OcrEngine.recognize(bitmap), keyword)
        bitmap.recycle()
        if (hit == null) {
            Log.w(TAG, "OCR 未命中关键词 $keyword")
            return false
        }
        Log.i(TAG, "OCR 命中 $keyword → ${hit.rect.toShortString()}，执行坐标手势")
        return NodeUtils.gestureClickAt(hit.rect)
    }
}
