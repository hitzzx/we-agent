package org.myemo.weagent

import android.content.Context
import android.provider.Settings
import android.util.Log

/** 只读架构自检：版本门禁 / 页面状态 / 节点树 / 截图能力 / 节流配置。 */
object StateProbe {

    private const val TAG = "StateProbe"
    private const val COMPONENT = "org.myemo.weagent/com.android.switchaccess.SwitchAccessService"

    fun run(context: Context) {
        val enabled = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrDefault("").orEmpty()
        val caps = runCatching { NodeUtils.service()?.serviceInfo?.capabilities }.getOrNull() ?: 0
        val roots = NodeUtils.waitRoots(1500)
        val nodes = NodeUtils.flatten(roots)

        Log.i(TAG, "========== 架构自检 ==========")
        Log.i(TAG, "服务实例=${NodeUtils.service()?.javaClass?.name} capability=$caps（含 128 才可截图）")
        Log.i(TAG, "白名单组件已启用=${enabled.contains(COMPONENT)}")
        Log.i(TAG, "已启用无障碍服务=$enabled")
        Log.i(TAG, "微信版本=${WechatVersion.current} 已适配=${WechatVersion.adapted()} 出站允许=${WechatVersion.outboundAllowed()}")
        Log.i(TAG, "页面状态=${WechatPage.describe()}")
        Log.i(TAG, "根节点=${roots.size} 节点总数=${nodes.size}")
        Log.i(TAG, "节点树判定=${if (nodes.size > 5) "PASS：可执行出站状态机" else "FAIL：节点树为空"}")
        Log.i(TAG, "截图能力=${ScreenCapture.available()}")
        Log.i(TAG, "节流配置：${Throttle.describe()}")
        Log.i(TAG, "==============================")
    }
}
