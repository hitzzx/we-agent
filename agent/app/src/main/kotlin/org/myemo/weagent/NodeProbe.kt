package org.myemo.weagent

import android.content.Context
import android.provider.Settings
import android.util.Log

/**
 * 可行性闸门探针（纯只读，不注入任何点击/输入）。
 *
 * 对齐个微版 WorkTool 4.3.9.8 的两个前置判断：
 *  1) 微信版本是否在适配白名单内（商业版内置 8.0.56~8.0.77）；
 *  2) 伪装白名单服务是否真的出现在「已启用无障碍服务」列表里；
 * 然后量出当前窗口节点数，决定要不要继续出站。
 *
 * 触发：adb shell am broadcast -a org.myemo.weagent.NODE_PROBE -p org.myemo.weagent
 */
object NodeProbe {

    private const val TAG = "NodeProbe"
    private const val MAIN_COMPONENT = "org.myemo.weagent/com.android.switchaccess.SwitchAccessService"

    fun run(context: Context) {
        WechatVersion.check(context)
        val enabled = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrDefault("").orEmpty()
        val caps = runCatching { NodeUtils.service()?.serviceInfo?.capabilities }.getOrNull() ?: 0
        val roots = NodeUtils.waitRoots(1500)
        val nodes = NodeUtils.flatten(roots)

        Log.i(TAG, "========== 可行性闸门自检 ==========")
        Log.i(TAG, "微信版本=${WechatVersion.current} | 商业版适配=${WechatVersion.adapted()}")
        Log.i(TAG, "主服务（开关访问类名）已启用=${enabled.contains(MAIN_COMPONENT)}")
        Log.i(TAG, "已启用无障碍服务=$enabled")
        Log.i(TAG, "服务实例=${NodeUtils.service()?.javaClass?.name} capability=$caps（含 128 才可截图）")
        Log.i(TAG, "原生 rootInActiveWindow: 根=${roots.size} 节点=${nodes.size}")
        Log.i(TAG, "页面状态=${WechatPage.current} / ${WechatPage.activity}")
        Log.i(TAG, "截图能力=${ScreenCapture.available()}")
        Log.i(
            TAG,
            "节点树判定=${if (nodes.size > 5) "PASS：可执行出站状态机" else "FAIL：节点树为空，检查服务绑定 / 微信前台 / 白名单类名"}"
        )
        for (n in nodes.take(40)) {
            runCatching {
                Log.i(
                    TAG,
                    "  ${n.className} id=${NodeUtils.viewId(n)} txt=${NodeUtils.txt(n)} " +
                        "des=${NodeUtils.des(n)} click=${n.isClickable} edit=${n.isEditable}"
                )
            }
        }
        Log.i(TAG, "===================================")
    }
}
