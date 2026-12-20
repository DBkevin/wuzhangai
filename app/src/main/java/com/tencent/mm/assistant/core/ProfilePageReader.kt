package com.tencent.mm.assistant.core

/**
 * 微信「个人资料页」（单聊/好友详情）读取器 —— 纯只读。
 *
 * 用途：当**人工**在微信里点头像进入某个人的资料页时，读取该页展示的微信号，
 * 用于中控做跨客服的同一人匹配。
 *
 * 边界：
 *   * 绝不点击头像、绝不打开页面 —— 页面由人工打开，本类只读已经显示出来的内容；
 *   * 只取「昵称 + 微信号 + 已展示标签/地区/电话」等页面可见文本，不遍历通讯录、不读朋友圈；
 *   * 不是资料页时返回 null，不做任何推断。
 */
data class ProfileInfo(
    /** 资料页顶部的昵称/备注名（WP-28：始终取顶部真实备注，不再被「昵称: xxx」行覆盖）。 */
    val nickname: String?,
    /** 资料页展示的微信号（可能为空：对方未公开或读取失败）。 */
    val wechatId: String?,
    /**
     * 资料页已展示的「标签」（仅读取人工已经打开页面上可见的文本，零点击零输入）。
     * 用于中控把微信标签映射为岚时项目标签（WP-26）。
     */
    val tags: List<String> = emptyList(),
    /** 资料页已展示的「地区」文本（如「河南  驻马店」）。 */
    val region: String? = null,
    /**
     * WP-28：资料页「电话 / 手机 / 描述」栏与备注行里出现的全部 11 位手机号（去重）。
     * 仅用于中控实时查重与建档透传，绝不本地持久化。
     */
    val phones: List<String> = emptyList(),
    /** WP-28：页面若存在「昵称: xxx」行，记录冒号后的原昵称；昵称展示仍以顶部备注为准。 */
    val rawNicknameLine: String? = null,
)

object ProfilePageReader {

    private val WXID_REGEX = Regex("""^wxid_[A-Za-z0-9_-]{3,}$""")

    /**
     * 自定义微信号。
     *
     * 实测微信允许**下划线开头**（例如 `__LINXIAO`），因此首位字符集为字母或下划线。
     * 长度按微信规则 6~20，字符集 字母/数字/下划线/减号。
     */
    private val CUSTOM_ID_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_-]{5,19}$""")

    /** `微信号` 标签行严格匹配（避免聊天句子如「微信号是什么」误触发）。 */
    private val WECHAT_ID_LABEL_REGEX = Regex("""^(微信号|微信號|WeChat ID)\s*(?:[:：]\s*(.*))?$""")

    /** 资料页上的固定标签与按钮，不能当作昵称。 */
    private val LABELS = setOf(
        "微信号", "微信號", "WeChat ID", "地区", "备注", "标签", "来源", "个性签名", "更多", "返回",
        "发消息", "音视频通话", "添加到通讯录", "设置备注和标签", "朋友权限",
        "投诉", "删除", "朋友圈", "视频号", "转账", "语音通话", "分享",
        "置顶聊天", "消息免打扰", "查找聊天内容", "清空聊天记录",
        // WP-28：资料页固定词，避免被误当成昵称/标签。
        "朋友资料", "更多信息", "电话", "电话号码", "手机", "手机号", "联系电话", "描述", "共同群聊",
    )

    /** 带冒号前缀的字段（"昵称: xxx" / "地区: xxx"），不参与昵称候选。 */
    private val FIELD_PREFIXES = listOf(
        "微信号", "微信號", "WeChat ID", "昵称", "地区", "备注", "标签", "来源", "个性签名",
        "电话", "手机", "联系电话", "描述", "更多信息", "共同群聊",
    )

    /**
     * 11 位中国大陆手机号：前后不得紧邻 ASCII 字母/数字/下划线（避免从 `wxid_13800138000`
     * 中误提手机号），但允许中文紧邻（如 `赵黄金微针美团13800001062`）。
     */
    private val PHONE_REGEX = Regex("""(?<![A-Za-z0-9_])(1[3-9]\d{9})(?![A-Za-z0-9_])""")

    /** 资料页的电话栏标签行（同行或紧邻下一行）。 */
    private val PHONE_LABEL_LINE_REGEX = Regex(
        """^(电话号码|联系电话|手机号|电话|手机)\s*(?:[:：]\s*(.*))?$""",
    )

    /** 资料页的手机号字段名。 */
    private val PHONE_FIELD_PREFIXES = listOf("电话", "电话号码", "手机", "手机号", "联系电话")

    /** 资料页上必须出现的动作按钮（用于确认"这确实是资料页"）。 */
    private val ACTION_TEXTS = setOf(
        "发消息", "音视频通话", "添加到通讯录", "语音通话", "视频通话",
    )

    /**
     * 基于单遍快照读取资料页（零额外 getChild IPC）。
     *
     * P0：若快照同时具备聊天输入栏（底部 EditText / 按住 说话 等），直接返回 null，
     * 绝不把含「发消息」「微信号:」的聊天页面误判成资料页。
     */
    fun find(snapshot: PageSnapshot): ProfileInfo? {
        if (snapshot.nodes.isEmpty()) return null
        if (hasChatInputBar(snapshot)) return null
        val texts = ArrayList<String>(64)
        for (node in snapshot.nodes) {
            val t = node.text ?: continue
            if (t.length <= MAX_COLLECTED_TEXT_LEN) texts.add(t)
        }
        if (texts.isEmpty()) return null
        return parseInternal(texts, prioritizePhoneField = true)
    }

    /**
     * @return 资料页信息；当前界面不是资料页时返回 null
     */
    fun find(root: NodeTree): ProfileInfo? {
        val snapshot = try {
            val b = root.nodeBounds
            PageSnapshot.fromNodeTree(root, b.left, b.top, b.right, b.bottom, PROBE_DEPTH, PROBE_NODES)
        } catch (_: Throwable) {
            return null
        }
        return find(snapshot)
    }

    /**
     * 纯解析：从资料页上按顺序收集到的文本行中提取昵称与微信号。
     *
     * 与 Android API 解耦，便于 JVM 单测（真实页面样本见 ProfilePageReaderTest）。
     */
    fun parse(texts: List<String>): ProfileInfo? = parseInternal(texts, prioritizePhoneField = false)

    private fun parseInternal(texts: List<String>, prioritizePhoneField: Boolean): ProfileInfo? {
        if (texts.isEmpty()) return null

        // 必须同时具备：资料页动作按钮 + 微信号标签（否则不是资料页）
        val hasAction = texts.any { ACTION_TEXTS.contains(it) }
        if (!hasAction) return null

        var labelIndex = -1
        var labelSameLine: String? = null
        for (i in texts.indices) {
            val match = WECHAT_ID_LABEL_REGEX.matchEntire(texts[i].trim()) ?: continue
            labelIndex = i
            labelSameLine = match.groups[2]?.value?.trim()?.takeIf { it.isNotEmpty() }
            break
        }
        if (labelIndex < 0) return null

        // 微信号可能在同一行（"微信号：wxid_xxx"），也可能在下一行
        var wechatId: String? = null
        val sameLineValue = labelSameLine
        if (sameLineValue != null && looksLikeWechatId(sameLineValue)) {
            wechatId = sameLineValue
        } else if (labelIndex + 1 < texts.size) {
            val next = texts[labelIndex + 1].trim()
            if (looksLikeWechatId(next)) wechatId = next
        }

        val nickname = texts.firstOrNull { t ->
            t.length in 1..MAX_NICKNAME_LEN &&
                !LABELS.contains(t) &&
                !isFieldLine(t) &&
                !looksLikeWechatId(t) &&
                !isPhoneFieldLine(t) &&
                !PHONE_REGEX.matches(t.trim())
        }

        // WP-28：资料页「电话 / 手机 / 描述」栏或备注里的 11 位手机号（去重保序）。
        val phones = extractPhones(texts, prioritizePhoneField)

        // 「昵称: xxx」行只作为原昵称留痕，展示名仍以顶部真实备注为准。
        val rawNicknameLine = texts.firstOrNull { it.startsWith("昵称") }
            ?.removePrefix("昵称")
            ?.trimStart(':', '：', ' ')
            ?.trim()
            ?.ifEmpty { null }

        return ProfileInfo(
            nickname = nickname,
            wechatId = wechatId,
            tags = parseTags(texts),
            region = parseRegion(texts),
            phones = phones,
            rawNicknameLine = rawNicknameLine,
        )
    }

    /**
     * 聊天输入栏判定：先复用 ChatScreenDetector 的底部区域判定；
     * 若节点 bounds 缺失但明确出现 EditText / 按住说话 文案，同样视为聊天页（P0 防伪造资料页）。
     */
    private fun hasChatInputBar(snapshot: PageSnapshot): Boolean {
        if (ChatScreenDetector.hasInputBar(snapshot)) return true
        for (node in snapshot.nodes) {
            if (node.className.orEmpty().contains("EditText")) return true
            val text = node.text
            if (text == "按住 说话" || text == "按住说话" || text == "发送") return true
        }
        return false
    }

    private fun collectPhones(text: String, out: MutableList<String>, seen: MutableSet<String>) {
        var match = PHONE_REGEX.find(text)
        while (match != null) {
            val value = match.groupValues[1]
            if (seen.add(value)) out.add(value)
            match = match.nextMatch()
        }
    }

    /**
     * 提取全部手机号并去重保序。
     *
     * [prioritizePhoneField] 为 true 时，若存在「电话 / 手机 / 联系电话」标签，
     * 先把其同行/紧邻下一行的号码排在最前面（资料页电话栏新号优先于备注栏旧号）。
     */
    private fun extractPhones(texts: List<String>, prioritizePhoneField: Boolean): List<String> {
        val collected = ArrayList<String>(4)
        val seen = HashSet<String>(4)
        if (prioritizePhoneField) {
            for (i in texts.indices) {
                val trimmed = texts[i].trim()
                val match = PHONE_LABEL_LINE_REGEX.matchEntire(trimmed) ?: continue
                val before = collected.size
                val sameLine = match.groups[2]?.value?.trim().orEmpty()
                if (sameLine.isNotEmpty()) collectPhones(sameLine, collected, seen)
                if (collected.size == before && i + 1 < texts.size) {
                    collectPhones(texts[i + 1], collected, seen)
                }
            }
        }
        for (text in texts) {
            collectPhones(text, collected, seen)
        }
        return collected
    }

    /** 「电话 / 手机 / 电话号码」字段行。 */
    private fun isPhoneFieldLine(text: String): Boolean {
        val trimmed = text.trim()
        return PHONE_FIELD_PREFIXES.any { trimmed == it || trimmed.startsWith("$it:") || trimmed.startsWith("$it：") }
    }

    /**
     * 解析资料页「标签」：兼容同行（`标签: A、B`）与下一行两种布局。
     * 只读取已展示文本，绝不点击「设置备注和标签」。
     */
    private fun parseTags(texts: List<String>): List<String> {
        val index = texts.indexOfFirst { it == "标签" || it.startsWith("标签:") || it.startsWith("标签：") }
        if (index < 0) return emptyList()
        val sameLine = texts[index].removePrefix("标签").trimStart(':', '：', ' ').trim()
        val raw = when {
            sameLine.isNotEmpty() -> sameLine
            index + 1 < texts.size -> texts[index + 1].trim()
            else -> return emptyList()
        }
        if (raw.isEmpty() || ACTION_TEXTS.contains(raw) || LABELS.contains(raw)) return emptyList()
        // 单遍解析 + Linked 顺序去重，避免 map/filter/distinct 的多份中间集合。
        val result = ArrayList<String>(4)
        val seen = HashSet<String>(4)
        var start = 0
        while (start <= raw.length) {
            var end = start
            while (end < raw.length && !isTagSeparator(raw[end])) end++
            val piece = raw.substring(start, end).trim()
            if (piece.isNotEmpty() && piece.length <= MAX_TAG_LEN &&
                !ACTION_TEXTS.contains(piece) && !LABELS.contains(piece)
            ) {
                if (seen.add(piece)) result.add(piece)
            }
            if (end >= raw.length) break
            start = end + 1
        }
        return result
    }

    private fun isTagSeparator(c: Char): Boolean =
        c == ',' || c == '，' || c == '、' || c == '/' || c == '|'

    private fun parseRegion(texts: List<String>): String? {
        val line = texts.firstOrNull { it == "地区" || it.startsWith("地区:") || it.startsWith("地区：") } ?: return null
        val value = line.removePrefix("地区").trimStart(':', '：', ' ').trim()
        return value.ifEmpty { null }
    }

    /** 是否是"字段行"，如 `昵称:  小小林` / `地区:  河南  驻马店`。 */
    private fun isFieldLine(text: String): Boolean =
        FIELD_PREFIXES.any { text.startsWith(it) }

    fun looksLikeWechatId(value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty() || v.length > 32) return false
        if (LABELS.contains(v)) return false
        // 纯数字/纯符号不当作微信号
        if (!v.any { it.isLetter() }) return false
        return WXID_REGEX.matches(v) || CUSTOM_ID_REGEX.matches(v)
    }

    private const val PROBE_DEPTH = 25
    private const val PROBE_NODES = 260

    /**
     * 收集文本行的长度上限。
     *
     * 微信允许超长备注（实测有人用整句做备注），过小的上限会把长备注整行丢掉，
     * 导致昵称解析失败。200 足够覆盖正常备注，同时仍能排除异常长文本。
     */
    private const val MAX_COLLECTED_TEXT_LEN = 200

    /** 昵称/备注长度上限：放宽到 64，避免长备注被丢弃。 */
    private const val MAX_NICKNAME_LEN = 64

    /** 单个标签长度上限（过滤异常长文本）。 */
    private const val MAX_TAG_LEN = 32
}
