package com.tencent.mm.assistant.core

/**
 * 一次"当前前台单聊窗口"的只读快照。
 *
 * 字段严格限定为 PRD 允许回传的四类信息：
 *  1. 客服账号标识（serviceAccountId）
 *  2. 会话标题文本（title，读不到时为 null）
 *  3. 最近 N 条可见消息文本（recentMessages）
 *  4. 时间戳（timestamp）
 *
 * 另外附带 read_status 供中控判断降级，但不含任何其他界面/通讯录/非当前会话内容。
 * 该对象只存在于内存，随会话切换被丢弃，不落盘。
 */
data class SessionSnapshot(
    /** 会话标题：读不到时为 null，由中控决定降级。 */
    val title: String?,
    /** 最近 N 条可见消息文本，按可见顺序（旧 -> 新）。 */
    val recentMessages: List<String>,
    /** full = 标题与消息都按预期取到；partial = 标题缺失或消息节点被混淆。 */
    val readStatus: ReadStatus,
    /** 采集时刻（毫秒）。 */
    val timestamp: Long,
    /** 该快照所属会话的去重键（标题指纹），用于会话切换时清空内存缓存。 */
    val sessionKey: String,
)

enum class ReadStatus(val wireValue: String) {
    FULL("full"),
    PARTIAL("partial"),
    ;

    companion object {
        fun fromWire(value: String?): ReadStatus =
            entries.firstOrNull { it.wireValue == value } ?: PARTIAL
    }
}

/**
 * 一条带方向归属的可见消息（仅内存快照，不落盘）。
 *
 * sender：`other` = 左侧对方气泡；`self` = 右侧本人气泡。
 * 中控只允许用 sender=other 的顾客气泡提取手机号/做身份自动匹配，
 * 因此必须把方向一并上报，不能只发无归属的 recentMessages。
 */
data class ChatMessage(
    val sender: String,
    val text: String,
    val order: Int,
)

/**
 * 采集结果包装：区分「不是单聊界面」「读取失败」「读取成功」三种情况。
 */
sealed interface ExtractResult {

    /**
     * 当前窗口不是单聊界面（群聊 / 公众号 / 服务号 / 朋友圈 / 聊天列表等），直接跳过。
     * [reason] 仅用于本地诊断日志，不参与任何回传。
     */
    data class NotSingleChat(val reason: String) : ExtractResult

    /** 是单聊界面，但标题节点缺失或为空 -> title=null, read_status=partial。 */
    data class TitleUnreadable(
        val recentMessages: List<String>,
        val sessionKey: String,
        /** 带 sender 归属的结构化消息，供中控的顾客气泡识别使用。 */
        val messages: List<ChatMessage> = emptyList(),
        /** 单聊页右半屏唯一的本人气泡头像昵称（双开防串号用）。 */
        val selfNickname: String? = null,
    ) : ExtractResult

    /** 消息节点被混淆（节点存在但文本为空）-> 只回传标题, read_status=partial。 */
    data class MessagesObfuscated(
        val title: String,
        val sessionKey: String,
        /** 单聊页右半屏唯一的本人气泡头像昵称（双开防串号用）。 */
        val selfNickname: String? = null,
    ) : ExtractResult

    /** 正常读取。 */
    data class Success(
        val title: String,
        val recentMessages: List<String>,
        val sessionKey: String,
        /** 带 sender 归属的结构化消息，供中控的顾客气泡识别使用。 */
        val messages: List<ChatMessage> = emptyList(),
        /** 单聊页右半屏唯一的本人气泡头像昵称（双开防串号用）。 */
        val selfNickname: String? = null,
    ) : ExtractResult
}
