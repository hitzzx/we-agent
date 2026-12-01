package org.myemo.weagent

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 中文 OCR，对齐个微版 APK 里的 libmlkit_google_ocr_pipeline.so + 中文识别模型。
 * 输出每行的 boundingBox，供坐标手势定位节点树读不到的文字（语音、图片、Flutter 页）。
 */
object OcrEngine {

    private const val TAG = "OcrEngine"

    data class Box(val text: String, val rect: Rect)

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    fun recognize(bitmap: Bitmap, timeoutMs: Long = 30_000): List<Box> {
        val image = InputImage.fromBitmap(bitmap, 0)
        val latch = CountDownLatch(1)
        var boxes = emptyList<Box>()
        var failure: String? = null
        recognizer.process(image)
            .addOnSuccessListener { result: Text ->
                boxes = result.textBlocks.flatMap { block ->
                    block.lines.mapNotNull { line ->
                        line.boundingBox?.let { Box(line.text, it) }
                    }
                }
                latch.countDown()
            }
            .addOnFailureListener { e ->
                failure = e.message
                latch.countDown()
            }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "OCR 超时 ${timeoutMs}ms（首次运行可能要下载模型）")
            return emptyList()
        }
        failure?.let { Log.w(TAG, "OCR 失败: $it") }
        Log.i(TAG, "OCR 识别到 ${boxes.size} 行")
        return boxes
    }

    fun find(boxes: List<Box>, keyword: String): Box? =
        boxes.firstOrNull { it.text.contains(keyword, true) }
            ?: boxes.firstOrNull { keyword.contains(it.text.trim(), true) }
}
