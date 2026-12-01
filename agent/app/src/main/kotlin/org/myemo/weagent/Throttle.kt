package org.myemo.weagent

import android.util.Log
import kotlin.random.Random

/**
 * 节流防风控，对齐反编译里的「准实时 / 间隔发送，间隔 @秒」「防卡顿模式」。
 * 所有出站写操作前调用 [waitSlot]，避免短时间密集注入点击。
 */
object Throttle {

    private const val TAG = "Throttle"
    private var lastSendAt = 0L
    private val lock = Any()

    private val intervalMs: Long get() = WeAgentConfig.sendIntervalMs
    private val jitterMs: Long get() = WeAgentConfig.jitterMs
    private val antiLag: Boolean get() = WeAgentConfig.antiLag

    fun waitSlot() = synchronized(lock) {
        val now = System.currentTimeMillis()
        val extra = if (antiLag && jitterMs > 0) Random.nextLong(0, jitterMs + 1) else 0L
        val wait = intervalMs + extra - (now - lastSendAt)
        if (wait > 0) {
            Log.i(TAG, "间隔发送：等待 ${wait}ms（抖动 ${extra}ms，防卡顿=$antiLag）")
            Thread.sleep(wait)
        }
        lastSendAt = System.currentTimeMillis()
    }

    fun describe(): String = "间隔=${intervalMs}ms 抖动=${jitterMs}ms 防卡顿=$antiLag"
}
