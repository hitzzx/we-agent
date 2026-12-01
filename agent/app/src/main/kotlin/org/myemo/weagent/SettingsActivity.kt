package org.myemo.weagent

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/** 极简设置页：填服务端地址与 token，并引导开启无障碍服务。纯代码布局，无 XML 依赖。 */
class SettingsActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val density = resources.displayMetrics.density
        val gap = (12 * density).toInt()
        val pad = (16 * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        fun label(text: String, bold: Boolean = false) {
            root.addView(TextView(this@SettingsActivity).apply {
                this.text = text
                textSize = 14f
                if (bold) setTypeface(null, Typeface.BOLD)
                setPadding(0, gap, 0, (4 * density).toInt())
            })
        }

        fun field(hint: String, value: String, password: Boolean = false): EditText {
            val edit = EditText(this@SettingsActivity).apply {
                this.hint = hint
                setText(value)
                if (password) {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
            }
            root.addView(edit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            return edit
        }

        fun button(text: String, onClick: () -> Unit) {
            root.addView(Button(this@SettingsActivity).apply {
                this.text = text
                setOnClickListener { onClick() }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        label("weAgent · 小号助理", true)
        label("服务地址（手机能访问到的 wechat-echo）")
        val server = field("http://192.168.1.5:8000", WeAgentConfig.serverBase)
        label("回调 token（服务端 CALLBACK_TOKEN）")
        val token = field("CALLBACK_TOKEN", WeAgentConfig.token, password = true)
        label("轮询间隔（毫秒，1000–60000）")
        val poll = field("3000", WeAgentConfig.pollIntervalMs.toString())
        label("大号在小号通讯录里的备注名（可选）")
        val big = field("例如：大号", WeAgentConfig.bigAccountName)

        val status = TextView(this).apply {
            textSize = 13f
            setPadding(0, gap, 0, gap)
        }
        root.addView(status)

        fun statusText(): String = if (WeAgentConfig.configured) {
            "已配置：${WeAgentConfig.serverBase} ｜ 轮询 ${WeAgentConfig.pollIntervalMs}ms"
        } else {
            "未配置：请填服务地址与 token，否则不会上报消息 / 收指令"
        }
        status.text = statusText()

        button("保存配置") {
            WeAgentConfig.serverBase = server.text.toString()
            WeAgentConfig.token = token.text.toString()
            WeAgentConfig.pollIntervalMs =
                poll.text.toString().toLongOrNull()?.coerceIn(1000L, 60000L) ?: 3000L
            WeAgentConfig.bigAccountName = big.text.toString()
            status.text = statusText()
            Toast.makeText(this@SettingsActivity, "已保存，轮询线程自动生效", Toast.LENGTH_SHORT).show()
        }

        button("测试连接") {
            thread(name = "weagent-ping", isDaemon = true) {
                val ok = Bridge.ping()
                runOnUiThread {
                    Toast.makeText(
                        this@SettingsActivity,
                        if (ok) "连接成功，服务端已响应" else "连接失败：检查地址、网络与防火墙",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        button("开启无障碍服务") {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .onFailure {
                    Toast.makeText(this@SettingsActivity, "无法打开设置页", Toast.LENGTH_SHORT).show()
                }
        }

        label("说明", true)
        label(
            "只监听个人微信（com.tencent.mm）。消息上报给 wechat-echo，由服务端负责自动回复、" +
                "通知大号与 @昵称 代发；本 APP 只负责收发消息与自动通过好友。"
        )

        setContentView(ScrollView(this).apply { addView(root) })
    }
}
