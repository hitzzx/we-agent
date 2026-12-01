package org.myemo.weagent

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * 唯一的无障碍服务实现（原生 AccessibilityService）。
 *
 * 对齐个微版 WorkTool：不引入任何第三方无障碍框架的全局单例，服务实例自己持有，
 * 避免「多服务并存时拿到 capability=0 占位服务」导致节点与截图能力全丢。
 * 系统里实际注册的组件是 com.android.switchaccess.SwitchAccessService（白名单类名）。
 */
open class WeAgentService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
        super.onServiceConnected()
        Log.i(TAG, "无障碍服务已连接 | capabilities=${runCatching { serviceInfo?.capabilities }.getOrNull()}")
        WechatVersion.check(applicationContext)
        CommandPoller.start()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val className = event.className?.toString().orEmpty()
        WechatPage.onEvent(event, className)
        WechatMessageObserver.onAccessibilityEvent(event, className)
    }

    override fun onInterrupt() {
        Log.w(TAG, "无障碍服务被中断")
    }

    override fun onDestroy() {
        CommandPoller.stop()
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "WeAgentService"

        @Volatile
        var instance: WeAgentService? = null
    }
}
