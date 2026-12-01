package org.myemo.weagent

import android.util.Log
import kotlin.concurrent.thread

/**
 * 单线程轮询：重试未成功的上报 + 拉取并执行服务端下发的代发指令。
 *
 * 可靠性约定：
 *  - 指令只有执行成功才 ack；失败则不 ack，服务端租约到期后重新下发。
 *  - 已成功执行但 ack 丢失的 id 记在 handled 里，下轮只补 ack、不重复发消息。
 */
object CommandPoller {

    private const val TAG = "CommandPoller"

    @Volatile
    private var running = false
    private val handled = HashSet<String>()
    private val handledLock = Any()

    fun start() {
        synchronized(this) {
            if (running) return
            running = true
        }
        thread(name = "weagent-poll", isDaemon = true) {
            Log.i(TAG, "轮询线程启动")
            while (running) {
                try {
                    if (WeAgentConfig.configured) {
                        Bridge.flushInbound()
                        // 补偿微信合并通知 / MIUI 通知更新不回调导致的漏消息
                        WeNotificationListener.pollActive()
                        pollOnce()
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "轮询异常: ${t.message}")
                }
                Thread.sleep(WeAgentConfig.pollIntervalMs)
            }
        }
    }

    fun stop() {
        running = false
    }

    private fun pollOnce() {
        val commands = Bridge.fetchCommands()
        if (commands.isEmpty()) return
        Log.i(TAG, "收到 ${commands.size} 条待发指令")

        val done = ArrayList<String>()
        for (cmd in commands) {
            val already = synchronized(handledLock) { !handled.add(cmd.id) }
            if (already) {
                // ack 丢失导致的重发：只补确认，不再执行
                done.add(cmd.id)
                continue
            }
            val ok = runCatching {
                WechatOperator.runExclusive { WechatOperator.sendText(cmd.title, cmd.content) }
            }.onFailure { Log.w(TAG, "指令 ${cmd.id} 异常: ${it.message}") }
                .getOrDefault(false)
            if (ok) {
                done.add(cmd.id)
            } else {
                synchronized(handledLock) { handled.remove(cmd.id) }
                Log.w(TAG, "指令 ${cmd.id} 发送失败，等待下轮重试")
            }
            Thread.sleep(WeAgentConfig.stepIntervalMs)
        }

        if (done.isNotEmpty() && !Bridge.ack(done)) {
            Log.w(TAG, "ack 失败，下轮重传 id（已执行的不重复发送）")
        }
        if (handled.size > 500) synchronized(handledLock) { handled.clear() }
    }
}
