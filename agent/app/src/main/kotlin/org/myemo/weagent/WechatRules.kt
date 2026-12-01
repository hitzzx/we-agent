package org.myemo.weagent

import com.blankj.utilcode.util.SPUtils

/**
 * 个人微信 UI 识别规则（可配置，便于真机校准）。
 *
 * 微信各版本的控件 id 经过混淆、Activity 类名也有差异，因此统一采用
 * 「文本关键词 + 类名片段 + 可覆盖配置」的宽松匹配，而不是硬编码 resource-id。
 *
 * 所有关键词都能通过 SPUtils 覆盖，配合 AssistsX 节点分析在真机看到实际文本后写入，
 * 无需重新编译。例如：
 *   SPUtils.getInstance().put("wc_accept_button_texts", "通过验证,接受,同意")
 *
 * 校准流程见本工程 README.md。
 */
object WechatRules {

    const val PACKAGE = "com.tencent.mm"
    const val LAUNCHER_ACTIVITY = "com.tencent.mm.ui.LauncherUI"

    private fun cfg(key: String, default: String): String =
        SPUtils.getInstance().getString(key, "")?.takeIf { it.isNotBlank() } ?: default

    private fun list(key: String, default: String): List<String> =
        cfg(key, default).split(",", "，").map { it.trim() }.filter { it.isNotEmpty() }

    /** 聊天页类名片段 */
    val chatPageHints: List<String> get() = list("wc_chat_page_hints", "chatting,ChattingUI")

    /** 主页类名片段 */
    val homePageHints: List<String> get() = list("wc_home_page_hints", "LauncherUI")

    /** 「新的朋友」入口文本 */
    val newFriendEntryTexts: List<String> get() = list("wc_new_friend_entry", "新的朋友")

    /** 好友申请通知 / 申请列表页关键词 */
    val friendRequestHints: List<String>
        get() = list("wc_friend_request_hints", "请求添加你为朋友,申请添加你为朋友,添加你为好友")

    /** 「通过 / 接受」按钮文本 */
    val acceptButtonTexts: List<String>
        get() = list("wc_accept_button_texts", "通过验证,接受,同意,添加")

    /** 发送按钮文本 */
    val sendButtonTexts: List<String> get() = list("wc_send_button_texts", "发送")

    /** 搜索入口文本或 contentDescription */
    val searchHints: List<String> get() = list("wc_search_hints", "搜索")

    /** 通讯录页入口文本 */
    val contactsHints: List<String> get() = list("wc_contacts_hints", "通讯录")

    /** 明显不是消息正文的文本（按钮、占位符、时间戳等） */
    val noiseTexts: List<String>
        get() = list(
            "wc_noise_texts",
            "发送,按住 说话,按住说话,输入消息,轻触输入,搜索,通讯录,微信,发现,我,返回,更多,语音,表情," +
                // 聊天页「+」面板 / 消息类型占位文本，真机 09:08 被节点树兜底误当消息上报
                "文件,个人名片,收藏,转账,位置,红包,拍摄,相册,语音通话,视频通话,语音输入,更多功能"
        )

    /** 输入框 contentDescription 兜底关键词 */
    val inputHints: List<String> get() = list("wc_input_hints", "输入,消息,text")

    fun matchesAny(text: CharSequence?, candidates: List<String>): Boolean {
        if (text.isNullOrBlank()) return false
        val value = text.toString()
        return candidates.any { value.contains(it, ignoreCase = true) }
    }

    /**
     * 是否「明显不是消息正文」。
     *
     * 这里必须**整串相等**才算噪声：旧实现用 contains 匹配 noiseTexts，而词表里
     * 有「我」「微信」「发送」等常用字，导致「我是贤小哥」「发我微信」这类正常消息
     * 被当成 UI 按钮文本误杀（真机 08:33 已复现）。单字消息（「好」「1」）同样应放行，
     * 因此也不再按长度过滤。matchesAny 保持 contains 语义，供按钮/入口关键词查找使用。
     */
    fun isNoise(text: CharSequence?): Boolean {
        if (text.isNullOrBlank()) return true
        val value = text.toString().trim()
        if (noiseTexts.any { value.equals(it, ignoreCase = true) }) return true
        if (TIME_REGEX.matches(value)) return true
        return false
    }

    private val TIME_REGEX = Regex(
        """^(上午|下午|凌晨|晚上|中午|昨天|今天|前天|星期[一二三四五六日天])?\s*\d{1,2}:\d{2}$"""
    )

    /**
     * 节点树兜底通道里，聊天页的「时间戳 / 时间分隔条 / 消息计数」常被误取为聊天标题，
     * 进而当成发送者上报（真机 09:21 出现 sender=「昨天 下午5:18」、sender=「14」）。
     * 这里只用于判定**发送者是否可信**，不用于过滤消息正文，避免误杀正常中文消息。
     */
    private val NON_SENDER_REGEX = Regex(
        """^(昨天|今天|前天|星期[一二三四五六日天]|上午|下午|凌晨|晚上|中午|\d{1,2}:\d{2}|\d{1,4}|\[\d+条\]).*"""
    )

    fun looksLikeNonSender(text: CharSequence?): Boolean {
        val value = text?.toString()?.trim().orEmpty()
        return value.isEmpty() || value.length > 40 || NON_SENDER_REGEX.matches(value)
    }
}
