package org.myemo.weagent

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 与 wechat-echo 服务端的 HTTP 通道。
 *
 * 入站：POST /callback，body 是服务端 process_callback 认识的标准消息 JSON
 * 出站：GET  /commands 拉取代发指令，成功后 POST /commands/ack 确认
 *
 * 上报失败会留在内存队列，由 CommandPoller 下轮重试；messageId 全程稳定，
 * 服务端据此去重，重试不会产生重复回复。
 */
object Bridge {

    private const val TAG = "Bridge"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val inboundLock = Any()
    private val pendingInbound = LinkedHashMap<String, Inbound>()

    data class Inbound(val id: String, val sender: String, val content: String)
    data class Command(val id: String, val title: String, val content: String)

    private fun endpoint(path: String) = WeAgentConfig.serverBase + path

    private fun builder(path: String) = Request.Builder()
        .url(endpoint(path))
        .header("X-Callback-Token", WeAgentConfig.token)

    private fun jsonBody(obj: JSONObject) = obj.toString().toRequestBody(JSON_MEDIA)

    private fun execute(req: Request): JSONObject? {
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                Log.w(TAG, "HTTP ${resp.code}: $text")
                return null
            }
            return runCatching { JSONObject(text) }.getOrNull() ?: JSONObject()
        }
    }

    /** 连通性自检，走 /health（无需 token） */
    fun ping(): Boolean = runCatching {
        if (!WeAgentConfig.configured) return false
        http.newCall(Request.Builder().url(endpoint("/health")).get().build())
            .execute().use { it.isSuccessful }
    }.onFailure { Log.w(TAG, "ping 失败: ${it.message}") }.getOrDefault(false)

    /** 识别到私聊消息后调用：立即异步上报，失败留在队列里等重试 */
    fun enqueueInbound(sender: String, content: String) {
        if (!WeAgentConfig.notifyEnabled || !WeAgentConfig.configured) return
        val item = Inbound(UUID.randomUUID().toString(), sender, content)
        synchronized(inboundLock) { pendingInbound[item.id] = item }
        thread(name = "weagent-report", isDaemon = true) { flushInbound() }
    }

    @Synchronized
    fun flushInbound() {
        if (!WeAgentConfig.configured) return
        val batch: List<Inbound> = synchronized(inboundLock) { pendingInbound.values.toList() }
        for (item in batch) {
            val payload = JSONObject().apply {
                put("receivedName", item.sender)
                put("spoken", item.content)
                put("roomType", 2)
                put("textType", 1)
                put("messageId", item.id)
                put("groupName", "")
            }
            val ok = runCatching {
                execute(builder("/callback").post(jsonBody(payload)).build()) != null
            }.onFailure { Log.w(TAG, "上报异常: ${it.message}") }.getOrDefault(false)
            if (ok) {
                synchronized(inboundLock) { pendingInbound.remove(item.id) }
                Log.i(TAG, "已上报 ${item.sender}: ${item.content.take(20)}")
            }
        }
    }

    /** 拉取待发指令；服务端会给这些指令加租约，ack 前不会并发下发 */
    fun fetchCommands(limit: Int = 5): List<Command> {
        if (!WeAgentConfig.configured) return emptyList()
        val resp = runCatching {
            execute(builder("/commands?limit=$limit").get().build())
        }.onFailure { Log.w(TAG, "拉取指令异常: ${it.message}") }.getOrNull() ?: return emptyList()

        val arr = resp.optJSONArray("commands") ?: return emptyList()
        val out = ArrayList<Command>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            val title = o.optString("title")
            val content = o.optString("content")
            if (id.isNotBlank() && title.isNotBlank() && content.isNotBlank()) {
                out.add(Command(id, title, content))
            }
        }
        return out
    }

    /** 确认已执行的指令，服务端从队列移除 */
    fun ack(ids: List<String>): Boolean {
        if (ids.isEmpty() || !WeAgentConfig.configured) return false
        val arr = JSONArray()
        ids.forEach { arr.put(it) }
        val payload = JSONObject().put("ids", arr)
        return runCatching {
            execute(builder("/commands/ack").post(jsonBody(payload)).build()) != null
        }.onFailure { Log.w(TAG, "ack 异常: ${it.message}") }.getOrDefault(false)
    }
}
