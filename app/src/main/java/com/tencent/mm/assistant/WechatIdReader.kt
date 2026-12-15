package com.tencent.mm.assistant

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 从微信「我」页读取"当前登录账号的微信号"。
 *
 * 严格的只读行为：
 *  * 仅在确认为「我」页时取一个标识字段（顶部「我」标题 + 至少 3 个固定菜单特征 + 「微信号」标签）；
 *  * 禁止在任意聊天页把聊天消息内容误抓成微信号（不再泛匹配任意独立文本）；
 *  * 不遍历通讯录、不读好友列表、不读会话列表、不读任何聊天内容；
 *  * 找不到就返回 null，调用方回退到设置页里手工填写的客服账号别名。
 *
 * 微信微信号的两种形态：
 *  1. 用户自定义 ID：6~20 位，字母或下划线开头（如 `__LINXIAO`），可含字母/数字/下划线/减号
 *  2. 系统默认 ID：wxid_xxxxxx
 * 「我」页上微信号通常紧邻"微信号"标签，或直接展示为一行文本。
 */
object WechatIdReader {

    private val WXID_REGEX = Regex("""^wxid_[A-Za-z0-9_-]{3,}$""")
    private val CUSTOM_ID_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_-]{5,19}$""")

    /** 明确排除的文案（微信「我」页固有条目，长得像 ID 但不是）。 */
    private val EXCLUDED = setOf(
        "微信号", "朋友圈", "收藏", "卡包", "表情", "设置", "服务", "视频号",
        "拍一拍", "状态", "更多", "微信", "我",
    )

    /** 「我」页特征文案：必须命中至少若干个不同条目才认为当前是「我」页。 */
    private val PROFILE_PAGE_MARKERS = setOf(
        "朋友圈", "收藏", "卡包", "表情", "设置", "服务", "视频号", "拍一拍", "状态",
    )

    /** 页面顶部标题「我」所在区域（占页面高度比例），聊天消息里的「我」不在此区域。 */
    private const val ME_TITLE_TOP_RATIO = 0.18f

    /** 微信号标签/值允许出现的上半屏区域（占页面高度比例）。 */
    private const val UPPER_VALUE_RATIO = 0.65f

    /** 「我」页至少需要命中的不同菜单特征数。 */
    private const val MIN_PROFILE_MARKERS = 3

    /** 无顶部/底部「我」标题时的兜底：至少 4 个不同固定菜单特征。 */
    private const val FALLBACK_PROFILE_MARKERS = 4

    /** 底部 Tab「我」所在区域（占页面高度比例）。 */
    private const val ME_TAB_BOTTOM_RATIO = 0.12f

    /** 单次遍历的最大节点预算，防止复杂页面卡顿。 */
    private const val MAX_NODES = 600

    /** 轻量节点快照（只含只读标量，不长期持有 AccessibilityNodeInfo）。 */
    data class PageNode(
        val text: String = "",
        val contentDescription: String = "",
        val viewIdResourceName: String? = null,
        val className: String? = null,
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
    ) {
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    /**
     * @return 微信号，或 null（不是「我」页 / 未找到）
     */
    fun find(root: AccessibilityNodeInfo): String? {
        val nodes = ArrayList<PageNode>(64)
        try {
            walk(root) { node ->
                val rect = Rect()
                try {
                    node.getBoundsInScreen(rect)
                } catch (_: Throwable) {
                    rect.setEmpty()
                }
                nodes.add(
                    PageNode(
                        text = node.text?.toString()?.trim().orEmpty().take(MAX_TEXT_LEN),
                        contentDescription = node.contentDescription?.toString()?.trim().orEmpty().take(MAX_TEXT_LEN),
                        viewIdResourceName = node.viewIdResourceName,
                        className = node.className?.toString(),
                        left = rect.left,
                        top = rect.top,
                        right = rect.right,
                        bottom = rect.bottom,
                    )
                )
            }
        } catch (_: Throwable) {
            return null
        }
        return parseProfilePage(nodes)
    }

    /**
     * 纯解析：「我」页强特征校验 + 仅从「微信号」标签（同行或紧邻下一行）取值。
     *
     * 与 Android API 解耦，便于 JVM 单测覆盖"聊天页伪造标记不误抓"。
     */
    internal fun parseProfilePage(nodes: List<PageNode>): String? {
        if (nodes.isEmpty()) return null

        val rootNode = nodes.first()
        val measured = nodes.filter { it.height > 0 && it.width > 0 }
        if (measured.isEmpty()) return null
        val pageTop = if (rootNode.height > 0 && rootNode.width > 0) rootNode.top else measured.minOf { it.top }
        val pageBottom = if (rootNode.height > 0 && rootNode.width > 0) rootNode.bottom else measured.maxOf { it.bottom }
        val pageHeight = pageBottom - pageTop
        if (pageHeight <= 0) return null

        val topTitleLimit = pageTop + (pageHeight * ME_TITLE_TOP_RATIO).toInt()
        val bottomTabStart = pageBottom - (pageHeight * ME_TAB_BOTTOM_RATIO).toInt()
        val upperValueLimit = pageTop + (pageHeight * UPPER_VALUE_RATIO).toInt()

        var meTitleSeen = false
        var meTabSeen = false
        var sawWechatIdLabel = false
        var labeledId: String? = null
        var expectLabelValue = false
        val markers = LinkedHashSet<String>()
        val standaloneWxids = ArrayList<String>(2)

        for (node in nodes) {
            val text = node.text.trim()
            val desc = node.contentDescription.trim()
            val centerY = node.centerY
            if (text.isEmpty() && desc.isEmpty()) continue

            // 强特征 1：页面顶部区域存在独立的「我」标题。
            if (text == "我" || desc == "我") {
                if (centerY <= topTitleLimit) meTitleSeen = true
                if (centerY >= bottomTabStart) meTabSeen = true
            }

            // 微信号标签下一行形式：仅接受紧随标签的单个值节点。
            if (expectLabelValue && text.isNotEmpty()) {
                if (centerY <= upperValueLimit && looksLikeWechatId(text)) {
                    labeledId = text
                }
                expectLabelValue = false
            }

            // 强特征 2：统计不同的「我」页固定菜单项（重复出现只算 1 个）。
            if (PROFILE_PAGE_MARKERS.contains(text)) {
                markers.add(text)
                continue
            }

            // 强特征 3：必须存在「微信号」标签，且只接受上半屏标签/紧邻值。
            if (text.startsWith("微信号")) {
                if (centerY <= upperValueLimit) {
                    sawWechatIdLabel = true
                    val sameLine = text.substringAfter("微信号").trimStart(':', '：', ' ').trim()
                    if (sameLine.isEmpty()) {
                        expectLabelValue = true
                    } else if (looksLikeWechatId(sameLine)) {
                        labeledId = sameLine
                    }
                }
                continue
            }

            if (EXCLUDED.contains(text)) continue

            // 兜底仅接受系统默认 wxid_*，且必须位于上半屏；不再泛匹配任意自定义 ID。
            if (text.startsWith("wxid_") && looksLikeWechatId(text) && centerY <= upperValueLimit) {
                standaloneWxids.add(text)
            }
        }

        // 必须是「我」页：微信号标签在上半屏 + 至少 3 个不同固定菜单 +
        // （顶部标题/底部 Tab「我」；无标题栏布局需同时命中「设置」且至少 4 个固定菜单）。
        if (!sawWechatIdLabel || markers.size < MIN_PROFILE_MARKERS) return null
        val strongPage = meTitleSeen || meTabSeen ||
            (markers.size >= FALLBACK_PROFILE_MARKERS && markers.contains("设置"))
        if (!strongPage) return null

        labeledId?.let { return it }
        return standaloneWxids.firstOrNull()
    }

    internal fun looksLikeWechatId(value: String): Boolean {
        if (value.isEmpty() || value.length > 32) return false
        if (EXCLUDED.contains(value)) return false
        return WXID_REGEX.matches(value) || CUSTOM_ID_REGEX.matches(value)
    }

    @Suppress("DEPRECATION")
    private fun walk(root: AccessibilityNodeInfo, action: (AccessibilityNodeInfo) -> Unit) {
        var visited = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > MAX_DEPTH || visited >= MAX_NODES) return
            visited++
            action(node)
            val count = node.childCount.coerceAtMost(MAX_CHILDREN_PER_NODE)
            for (i in 0 until count) {
                if (visited >= MAX_NODES) return
                val child = node.getChild(i) ?: continue
                try {
                    visit(child, depth + 1)
                } finally {
                    try {
                        child.recycle()
                    } catch (_: Throwable) {
                        // 某些 ROM 上不可回收：忽略
                    }
                }
            }
        }
        visit(root, 0)
    }

    private const val MAX_DEPTH = 25
    private const val MAX_CHILDREN_PER_NODE = 30

    /**
     * 从当前单聊页面读取「本人（员工）昵称」。
     *
     * 只读判据（docs/04 §2.2）：右半屏（`centerX >= width/2`）气泡的头像节点，
     * 其 contentDescription 形如 `"<昵称>头像"`；仅取唯一昵称，取不到/多值返回 null，
     * 绝不做任何点击/输入。调用方只在确认进入单聊页后调用。
     */
    fun findSelfNickname(root: AccessibilityNodeInfo, screenWidth: Int): String? {
        if (screenWidth <= 0) return null
        val half = screenWidth / 2
        val rightNames = LinkedHashSet<String>()
        try {
            walk(root) { node ->
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                if (!desc.endsWith(AVATAR_SUFFIX) || desc.length <= AVATAR_SUFFIX.length) return@walk
                val bounds = Rect()
                try {
                    node.getBoundsInScreen(bounds)
                } catch (_: Throwable) {
                    return@walk
                }
                if (bounds.width() <= 0 || bounds.height() <= 0) return@walk
                if (bounds.centerX() < half) return@walk
                val name = desc.removeSuffix(AVATAR_SUFFIX).trim()
                if (name.isNotEmpty()) rightNames.add(name)
            }
        } catch (_: Throwable) {
            return null
        }
        return if (rightNames.size == 1) rightNames.first() else null
    }

    private const val AVATAR_SUFFIX = "头像"
    private const val MAX_TEXT_LEN = 200
}
