package org.myemo.weagent

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log

/**
 * 版本门禁。白名单来自反编译 chat-latest.apk 得到的个微版内置适配表
 * （8.0.56 ~ 8.0.77）。真机 8.0.80 不在表内，出站默认走「试验模式」放行，
 * 可用 wa_skip_version_gate=false 关闭。
 */
object WechatVersion {

    private const val TAG = "WechatVersion"

    val ADAPTED = listOf(
        "8.0.56", "8.0.58", "8.0.60", "8.0.62", "8.0.63", "8.0.64",
        "8.0.65", "8.0.66", "8.0.67", "8.0.68", "8.0.69", "8.0.70",
        "8.0.72", "8.0.74", "8.0.76", "8.0.77"
    )

    @Volatile
    var current: String = "未读取"

    fun check(context: Context) {
        current = read(context)
        val adapted = ADAPTED.contains(current)
        Log.i(
            TAG,
            "微信版本=$current | 商业个微版适配结论=${if (adapted) "已适配" else "未兼容（白名单最高 8.0.77）"}"
        )
        if (!adapted) {
            Log.w(TAG, "当前微信超出商业版适配范围，节点结构与关键词可能全部失效；出站由 wa_skip_version_gate 控制")
        }
    }

    fun adapted(): Boolean = ADAPTED.contains(current)

    fun outboundAllowed(): Boolean {
        if (adapted()) return true
        val skip = WeAgentConfig.skipVersionGate
        Log.w(TAG, "出站版本门禁: adapted=false 试验模式=$skip → ${if (skip) "放行" else "拦截"}")
        return skip
    }

    fun read(context: Context): String = runCatching {
        val pm = context.packageManager
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(WechatRules.PACKAGE, PackageManager.PackageInfoFlags.of(0L)).versionName
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(WechatRules.PACKAGE, 0).versionName
        }
        name.orEmpty()
    }.getOrDefault("未安装或不可读")
}
