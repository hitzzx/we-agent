package org.myemo.weagent

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import com.blankj.utilcode.util.Utils

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        // utilcodex 的 SPUtils 依赖 Utils 初始化
        Utils.init(this)
        WechatVersion.check(this)
        CommandPoller.start()
        registerDebugReceiver()
        Log.i(TAG, "weAgent 启动 | server=${WeAgentConfig.serverBase} | configured=${WeAgentConfig.configured}")
    }

    /**
     * adb 调试探针，全部只读、不注入点击/输入：
     *  DEBUG_REPORT  模拟一条入站消息，验证 HTTP 链路
     *  NODE_PROBE    节点树 + 微信版本 + 服务启用情况
     *  SCREEN_PROBE  无障碍截图可用性
     *  STATE_PROBE   版本门禁 / 页面状态机 / 节点数 / 截图能力汇总自检
     *  OCR_PROBE     截图 + 中文 OCR 关键词定位（只读，不点击）
     *  CONTACT_PROBE 只走「微信主界面右上角放大镜 → 搜联系人 → 进聊天页」，不写入也不发送任何文本
     */
    private fun registerDebugReceiver() {
        runCatching {
            val filter = IntentFilter().apply {
                addAction(ACTION_DEBUG_REPORT)
                addAction(ACTION_NODE_PROBE)
                addAction(ACTION_SCREEN_PROBE)
                addAction(ACTION_STATE_PROBE)
                addAction(ACTION_OCR_PROBE)
                addAction(ACTION_CONTACT_PROBE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(debugReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(debugReceiver, filter)
            }
            Log.i(TAG, "调试探针接收器已注册")
        }.onFailure { Log.w(TAG, "调试接收器注册失败: ${it.message}") }
    }

    private val debugReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val app = context.applicationContext
            when (intent.action) {
                ACTION_DEBUG_REPORT -> {
                    val sender = intent.getStringExtra("sender") ?: "调试探针"
                    val content = intent.getStringExtra("content") ?: "测试上报消息"
                    Log.i(TAG, "收到调试上报广播: $sender | $content")
                    Bridge.enqueueInbound(sender, content)
                }
                ACTION_NODE_PROBE -> Thread { NodeProbe.run(app) }.start()
                ACTION_SCREEN_PROBE -> Thread { ScreenProbe.capture(app) }.start()
                ACTION_STATE_PROBE -> Thread { StateProbe.run(app) }.start()
                // OCR 首次加载中文模型可达数十秒，必须放后台线程，否则阻塞主线程
                // 会被系统判定为无障碍服务无响应并解绑（真机已复现）。
                ACTION_OCR_PROBE -> Thread { OcrFallback.probe(app, intent.getStringExtra("keyword").orEmpty()) }.start()
                ACTION_CONTACT_PROBE -> Thread {
                    val name = intent.getStringExtra("contact").orEmpty()
                    val ok = WechatOperator.runExclusive { WechatOperator.openChat(name) }
                    Log.i(TAG, "联系人探测 contact=$name | 进入聊天页=$ok | ${WechatPage.describe()}")
                    // 探测结束退回桌面，不留微信在前台（微信前台不产生系统通知）
                    Thread.sleep(300)
                    NodeUtils.goHome()
                }.start()
            }
        }
    }

    companion object {
        private const val TAG = "weAgent"
        const val ACTION_DEBUG_REPORT = "org.myemo.weagent.DEBUG_REPORT"
        const val ACTION_NODE_PROBE = "org.myemo.weagent.NODE_PROBE"
        const val ACTION_SCREEN_PROBE = "org.myemo.weagent.SCREEN_PROBE"
        const val ACTION_STATE_PROBE = "org.myemo.weagent.STATE_PROBE"
        const val ACTION_OCR_PROBE = "org.myemo.weagent.OCR_PROBE"
        const val ACTION_CONTACT_PROBE = "org.myemo.weagent.CONTACT_PROBE"
    }
}
