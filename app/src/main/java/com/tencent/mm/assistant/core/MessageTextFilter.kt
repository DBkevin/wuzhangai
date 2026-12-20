package com.tencent.mm.assistant.core

/**
 * 消息文本过滤器：把"看起来是消息、其实不是用户说的话"的节点剔除。
 *
 * 只做只读文本判断，不涉及任何界面操作。
 */
object MessageTextFilter {

    /** 纯时间戳，如 12:30 / 12:30:45 / 今天 12:30 / 昨天 / 周三 15:44 / 3月5日 等。 */
    private val TIMESTAMP_REGEXES = listOf(
        Regex("""^\d{1,2}:\d{2}(:\d{2})?$"""),
        Regex("""^(上午|下午|凌晨|中午|晚上)\s*\d{1,2}:\d{2}$"""),
        Regex("""^今天\s*\d{1,2}:\d{2}$"""),
        Regex("""^昨天\s*\d{1,2}:\d{2}$"""),
        Regex("""^前天\s*\d{1,2}:\d{2}$"""),
        // 微信聊天里的"周X HH:mm"分隔（实测出现形式）
        Regex("""^周[一二三四五六日天]\s*\d{1,2}:\d{2}$"""),
        Regex("""^星期[一二三四五六日天]\s*\d{1,2}:\d{2}$"""),
        Regex("""^\d{1,2}月\d{1,2}日\s*(\d{1,2}:\d{2})?$"""),
        Regex("""^\d{4}年\d{1,2}月\d{1,2}日\s*(\d{1,2}:\d{2})?$"""),
        Regex("""^(今天|昨天|前天|周[一二三四五六日天]|星期[一二三四五六日天])$"""),
        Regex("""^\d{4}-\d{2}-\d{2}\s*(\d{2}:\d{2})?$"""),
        Regex("""^\d{1,2}/\d{1,2}\s*\d{1,2}:\d{2}$"""),
    )

    /** 纯占位符，如 [图片] / [语音] / [动画表情]。 */
    private val PLACEHOLDER_REGEXES = listOf(
        Regex("""^\[[^\[\]]{1,8}]$"""),
        Regex("""^【[^【】]{1,8}】$"""),
        // 微信语音消息在 bkl 节点里的 text 是时长，如 3" / 15" / 3'
        Regex("""^\d{1,3}\s*["'″']$"""),
    )

    /**
     * 纯包含型系统提示：用线性 `contains` 替代 15 个 `.*keyword.*` 回溯正则。
     */
    private val SYSTEM_HINT_SUBSTRINGS = listOf(
        "撤回了一条消息",
        "开启了朋友验证",
        "通过了好友验证",
        "以上是打招呼的内容",
        "加入了群聊",
        "移出了群聊",
        "你已添加了",
        "消息已发出，但被对方拒收了",
        "对方开启了好友验证",
        "该消息类型暂不能展示",
        "此消息已过期",
        "拍了拍",
    )

    /** 仍需正则顺序约束的复杂系统提示（如「已添加...为好友」）。 */
    private val SYSTEM_HINT_REGEXES = listOf(
        Regex(""".*已添加.*为好友.*"""),
        Regex(""".*现在是.*的朋友.*"""),
    )

    private val SYSTEM_HINT_EXACTS = setOf(
        "查看更多消息", "以下为新消息", "更多消息", "对方正在输入",
        "该内容不支持展示", "无法查看", "复制", "转发", "引用",
    )

    /** 微信底部输入栏 / 工具栏常见文案，避免误当消息。 */
    private val UI_NOISE_EXACTS = setOf(
        "按住 说话", "按住说话", "按住 说话 ", "发送", "表情", "语音",
        "更多", "聊天信息", "返回", "关闭", "搜索", "取消", "确定",
    )

    /**
     * 纯数字噪声要过滤，但微信里顾客单独发来的 11 位大陆手机号是核心线索，
     * 必须放行，否则中控拿不到手机号就无法自动匹配/补录档案。
     */
    private val MAINLAND_MOBILE_RE = Regex("""^(?:\+?86)?1[3-9]\d{9}$""")

    fun isTimestamp(text: String): Boolean =
        TIMESTAMP_REGEXES.any { it.matches(text) }

    fun isPlaceholder(text: String): Boolean =
        PLACEHOLDER_REGEXES.any { it.matches(text) }

    fun isSystemHint(text: String): Boolean {
        if (SYSTEM_HINT_EXACTS.contains(text)) return true
        for (keyword in SYSTEM_HINT_SUBSTRINGS) {
            if (text.contains(keyword)) return true
        }
        for (regex in SYSTEM_HINT_REGEXES) {
            if (regex.matches(text)) return true
        }
        return false
    }

    fun isUiNoise(text: String): Boolean = UI_NOISE_EXACTS.contains(text)

    /**
     * 是否可以作为一条"顾客/客服说的话"回传。
     *
     * 热路径全部使用对象级预编译正则与纯字符循环，零临时 Regex 编译/零临时对象。
     */
    fun isDisplayableMessage(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.length > MAX_MESSAGE_LENGTH) return false
        if (isTimestamp(t)) return false
        if (isPlaceholder(t)) return false
        if (isSystemHint(t)) return false
        if (isUiNoise(t)) return false
        // 纯数字/空格/标点串（如红点计数、未读角标）；11 位大陆手机号例外
        if (isNumericOnlyNoise(t) && !MAINLAND_MOBILE_RE.matches(t)) return false
        if (isSymbolOnly(t)) return false
        return true
    }

    /** 等价于 `^[\d\s.,:;\-+%]+$`，用纯字符循环零分配实现（与 Java 默认 \d/\s 的 ASCII 语义一致）。 */
    private fun isNumericOnlyNoise(s: String): Boolean {
        for (i in 0 until s.length) {
            val c = s[i]
            val allowed = (c in '0'..'9') ||
                c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C' ||
                c == '.' || c == ',' || c == ':' || c == ';' || c == '-' || c == '+' || c == '%'
            if (!allowed) return false
        }
        return true
    }

    /** 等价于 `^[^\p{L}\p{N}]+$`（字符串非空由调用方保证）。 */
    private fun isSymbolOnly(s: String): Boolean {
        for (i in 0 until s.length) {
            if (isLetterOrNumber(s[i])) return false
        }
        return true
    }

    private fun isLetterOrNumber(c: Char): Boolean {
        if (Character.isLetter(c)) return true
        return when (Character.getType(c)) {
            Character.DECIMAL_DIGIT_NUMBER.toInt(),
            Character.LETTER_NUMBER.toInt(),
            Character.OTHER_NUMBER.toInt() -> true
            else -> false
        }
    }

    const val MAX_MESSAGE_LENGTH = 500
}

/** 状态栏 / 导航栏噪声过滤（电量、时间、运营商等）。 */
object StatusBarFilter {

    private val NOISE_REGEXES = listOf(
        Regex("""^\d{1,2}:\d{2}$"""),
        Regex("""^\d{1,3}%$"""),
        Regex("""^\d+(\.\d+)?\s*(KB/s|MB/s|M|K|G|KB|MB)$"""),
        Regex("""^(WIFI|Wi-Fi|4G|5G|3G|2G|LTE|HD|VoLTE|NR)$"""),
        Regex("""^[★☆•·.\s]*$"""),
    )

    private val NOISE_EXACTS = setOf(
        "中国移动", "中国联通", "中国电信", "无服务", "仅限紧急呼叫",
    )

    fun isStatusBarNoise(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        if (NOISE_EXACTS.contains(t)) return true
        return NOISE_REGEXES.any { it.matches(t) }
    }
}
