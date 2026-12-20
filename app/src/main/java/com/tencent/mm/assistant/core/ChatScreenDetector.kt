package com.tencent.mm.assistant.core

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 「当前窗口是不是微信单聊界面」的判定器，并负责提取标题 / 消息。
 *
 * 判定顺序（全部为只读观察）：
 *  1. 包名必须是 com.tencent.mm（调用方先行判断，这里再兜一层）。
 *  2. 屏幕顶部 30% 区域内必须"恰好存在一个"候选标题文本节点 —— 多于一个说明是群聊/公众号
 *     等多标题界面或聊天列表，直接放弃；等于零个说明标题读取失败（title=null）。
 *  3. 标题形态排除：群聊（形如 `名称(12)` / `名称[12]`）、服务号/公众号常见后缀（"服务号"、"订阅号"）、
 *     朋友圈入口（"朋友圈"）等。
 *  4. 页面中必须存在"消息列表容器"：面积占屏幕比例高、子节点多、类名含 RecyclerView/ListView，
 *     或位于屏幕中部大片区域的大容器。找不到 -> 判为非单聊（可能是聊天列表页或设置页）。
 *
 * 该类的所有方法都只做只读观察（text / 类名 / 位置 / 子节点遍历），
 * 不包含任何写入或手势注入调用。
 *
 * 性能：主入口 [detect] 只采集一次 [PageSnapshot]，后续所有判定/提取都在快照数组上完成，
 * 将每轮 9~11 次整树 `getChild` 遍历压缩为 1 次。
 */
object ChatScreenDetector {

    const val WECHAT_PACKAGE = "com.tencent.mm"

    /** 标题候选所在的顶部区域占比（微信聊天标题紧贴状态栏下方，实测约在 3%~12%）。 */
    private const val TITLE_REGION_TOP_RATIO = 0.02f
    private const val TITLE_REGION_BOTTOM_RATIO = 0.22f

    /** 标题候选的水平中心允许范围（微信标题是居中的）。 */
    private const val TITLE_CENTER_MIN_RATIO = 0.25f
    private const val TITLE_CENTER_MAX_RATIO = 0.75f

    /**
     * 标题栏文本长度上限。
     *
     * 备注可以很长（实测有人用整句做备注），上限过小会直接丢掉标题。
     * 这里放宽到 64，仅用于排除"整段正文被当成标题"的极端情况。
     */
    private const val MAX_TITLE_LENGTH = 64

    /** 消息容器至少要占屏幕高度这么大。 */
    private const val MESSAGE_CONTAINER_MIN_HEIGHT_RATIO = 0.35f
    private const val MESSAGE_CONTAINER_MIN_CHILDREN = 2

    /** 输入栏判定：中心点位于屏幕该比例以下即视为"底部区域"。 */
    private const val INPUT_BAR_TOP_RATIO = 0.55f

    /** 消息头像 contentDescription 的后缀，形如「张三头像」。 */
    private const val AVATAR_SUFFIX = "头像"

    /** 微信聊天输入栏的 contentDescription 标记（实测值，前缀匹配）。 */
    private val INPUT_BAR_MARKERS = listOf(
        "切换到按住说话",
        "切换到键盘",
        "切换到语音输入",
        "更多功能按钮",
        "表情",
        "听写",
        "按住说话",
    )

    private val GROUP_TITLE_REGEX = Regex(""".*[\(\[（【]\s*\d+\s*[\)\]）】]\s*$""")

    /** 顶部区域必须过滤的输入状态/系统提示文本（不能当成顾客标题）。 */
    private val TYPING_OR_NOTICE_REGEX = Regex(""".*(对方)?正在输入(\.{0,3}|…)?$""")

    /** 群聊系统提示特征（加入/移出群聊、群公告、群主变更等）。 */
    private val GROUP_SYSTEM_NOTICE_REGEX = Regex(
        """.*(加入了群聊|移出了群聊|邀请.*加入了群聊|群公告|修改群名为|群主已转让|成为新群主).*""",
    )

    private val COUNT_ONLY_REGEX = Regex("""^[\(\[（【]\s*\d+\s*[\)\]）】]$""")

    private val PROFILE_WXID_REGEX = Regex("""^wxid_[A-Za-z0-9_-]+$""")

    /** 这些文本出现在顶部区域时，说明不是普通单聊界面。 */
    private val NON_SINGLE_CHAT_TITLE_EXACTS = setOf(
        "微信", "通讯录", "发现", "我", "朋友圈", "聊天信息", "搜索",
        "订阅号消息", "服务通知", "微信团队", "新的朋友", "群聊", "标签",
        "收藏", "相册", "卡包", "表情", "设置",
        "文件传输助手", "微信支付", "微信运动", "腾讯新闻", "QQ邮箱提醒",
    )

    private val NON_SINGLE_CHAT_TITLE_SUFFIXES = listOf(
        "服务号", "订阅号", "公众号", "企业微信",
    )

    // ---------------------------------------------------------------- 顶层判定

    /** 基于单遍快照的主入口：所有判定/提取都在 [PageSnapshot.nodes] 上完成。 */
    fun detect(snapshot: PageSnapshot, maxMessages: Int = 20): ExtractResult {
        val screenWidth = snapshot.screenRight - snapshot.screenLeft
        val screenHeight = snapshot.screenBottom - snapshot.screenTop
        if (screenWidth <= 0 || screenHeight <= 0) return ExtractResult.NotSingleChat("bad_screen")

        val containerIndex = findMessageContainerIndex(snapshot)
        if (containerIndex < 0) {
            // 没有消息列表容器：聊天列表页 / 详情页 / 朋友圈等，一律跳过。
            return ExtractResult.NotSingleChat("no_container")
        }

        // 必须有"底部输入栏"，否则多半是会话列表页（它同样有 RecyclerView 占满屏幕）。
        // 这是区分「单聊页」与「会话列表页」最可靠的结构特征。
        if (!hasInputBar(snapshot)) {
            return ExtractResult.NotSingleChat("no_input_bar")
        }

        val title = findTitleTextInSnapshot(snapshot, containerIndex)

        // 头像昵称：微信聊天页标题栏文本不在无障碍树里，但每条消息左侧头像的
        // contentDescription 形如「XXX头像」，可据此还原会话对象。
        // 左侧出现多个不同昵称 => 群聊，一律跳过。
        // 同一遍扫描同步取得左右头像带与右侧本人昵称 selfNickname。
        val avatars = collectAvatars(snapshot, containerIndex)
        if (avatars.leftNames.size > 1) {
            return ExtractResult.NotSingleChat("group_multi_avatar")
        }
        // T5-P1-5：保守拦截单头像/群结构特征（群系统提示、发送者昵称标签等）。
        if (hasGroupChatEvidence(snapshot, containerIndex, avatars)) {
            return ExtractResult.NotSingleChat("group_structure")
        }

        // 群聊/公众号标题特征优先按顶部标题判定（即使头像侧只有一位可见成员）。
        title?.let { rawTitle ->
            isNonSingleChatCategory(rawTitle)?.let { category ->
                return ExtractResult.NotSingleChat(
                    "non_single_title:" + category + ":len=" + rawTitle.length,
                )
            }
        }

        val selfNickname = avatars.rightNames.singleOrNull()

        // T5-P1-5：单聊左侧唯一头像昵称优先于顶部区域的泛化文本/消息气泡。
        val resolvedTitle = avatars.leftNames.firstOrNull() ?: title

        // 标题缺失：属"单聊界面成立但读取失败"，按 PRD 要求 title=null + partial。
        if (resolvedTitle == null) {
            val messageItems = extractMessageItems(snapshot, containerIndex, maxMessages, avatars)
            return ExtractResult.TitleUnreadable(
                recentMessages = messageItems.map { it.text },
                sessionKey = SESSION_KEY_UNKNOWN,
                messages = messageItems,
                selfNickname = selfNickname,
            )
        }

        val chatTitle: String = resolvedTitle

        // 群聊 / 公众号 / 服务号 等一律跳过（判定放在标题拿到之后，避免误伤）。
        // 日志只记分类与长度，不记标题原文（PRD：本地日志不含聊天文本）。
        isNonSingleChatCategory(chatTitle)?.let { category ->
            return ExtractResult.NotSingleChat(
                "non_single_title:" + category + ":len=" + chatTitle.length,
            )
        }

        val messageItems = extractMessageItems(snapshot, containerIndex, maxMessages, avatars)
        val messages = messageItems.map { it.text }

        // 仅当一条消息都没取到时才统计文本候选节点（正常聊天直接跳过，减少扫描）。
        if (messages.isEmpty()) {
            val messageNodesPresent = countTextCandidateNodes(snapshot, containerIndex) > 0
            // 消息节点被混淆：树里有节点但取不到任何文本 -> 只回传标题。
            if (!messageNodesPresent) {
                return ExtractResult.MessagesObfuscated(
                    title = chatTitle,
                    sessionKey = sessionKeyOf(chatTitle),
                    selfNickname = selfNickname,
                )
            }
        }

        return ExtractResult.Success(
            title = chatTitle,
            recentMessages = messages,
            sessionKey = sessionKeyOf(chatTitle),
            messages = messageItems,
            selfNickname = selfNickname,
        )
    }

    /** 兼容旧入口：NodeTree + 纯 JVM 边界，内部先采集单遍快照再委托主入口。 */
    fun detect(
        root: NodeTree,
        screen: NodeBounds,
        maxMessages: Int = 20,
    ): ExtractResult {
        if (screen.width <= 0 || screen.height <= 0) return ExtractResult.NotSingleChat("bad_screen")
        val snapshot = PageSnapshot.fromNodeTree(root, screen.left, screen.top, screen.right, screen.bottom)
        return detect(snapshot, maxMessages)
    }

    /** 兼容旧入口：NodeTree + Android Rect。 */
    fun detect(
        root: NodeTree,
        screen: Rect,
        maxMessages: Int = 20,
    ): ExtractResult {
        if (screen.width() <= 0 || screen.height() <= 0) return ExtractResult.NotSingleChat("bad_screen")
        val snapshot = PageSnapshot.fromNodeTree(root, screen.left, screen.top, screen.right, screen.bottom)
        return detect(snapshot, maxMessages)
    }

    /** 兼容旧入口：直接给 AccessibilityNodeInfo 的调用点，单遍采集快照。 */
    fun detect(node: AccessibilityNodeInfo, screen: Rect, maxMessages: Int = 20): ExtractResult =
        detect(PageSnapshot.fromAccessibilityRoot(node, screen), maxMessages)

    fun sessionKeyOf(title: String?): String =
        title?.takeIf { it.isNotBlank() } ?: SESSION_KEY_UNKNOWN

    /** 从头像 contentDescription 还原出的会话对象信息。 */
    data class AvatarContact(val name: String?, val isGroup: Boolean)

    private class AvatarScan(
        val leftNames: LinkedHashSet<String>,
        val rightNames: LinkedHashSet<String>,
        val bands: List<AvatarBand>,
    )

    /**
     * 单遍扫描快照收集头像信息：
     *  * 左右昵称集合（用于群聊判定 / 会话标题 / selfNickname）；
     *  * 容器子树内的头像纵向范围（用于消息方向重叠匹配）。
     */
    private fun collectAvatars(snapshot: PageSnapshot, containerIndex: Int): AvatarScan {
        val half = snapshot.contentCenterX
        val leftNames = LinkedHashSet<String>()
        val rightNames = LinkedHashSet<String>()
        val bands = ArrayList<AvatarBand>(8)
        val nodes = snapshot.nodes
        val hasContainer = containerIndex in nodes.indices
        val containerEnd = if (hasContainer) snapshot.subtreeEndOf(containerIndex) else -1
        for (i in nodes.indices) {
            val node = nodes[i]
            val cd = node.contentDescription ?: continue
            if (cd.length <= AVATAR_SUFFIX.length || !cd.endsWith(AVATAR_SUFFIX)) continue
            if (node.width <= 0 || node.height <= 0) continue
            val isRight = node.centerX >= half
            if (hasContainer && i in containerIndex..containerEnd) {
                bands.add(AvatarBand(node.top, node.bottom, isRight, inContainer = true))
            }
            val name = cd.removeSuffix(AVATAR_SUFFIX).trim()
            if (name.isEmpty()) continue
            if (isRight) rightNames.add(name) else leftNames.add(name)
        }
        return AvatarScan(leftNames, rightNames, bands)
    }

    /**
     * 从消息头像的 contentDescription 还原会话对象。
     *
     * 背景：微信聊天页的标题栏文本不在无障碍树里（实测标题栏只有"聊天信息"按钮），
     * 但每条消息的头像会带 contentDescription，形如「XXX头像」。
     * 左侧（屏幕左半）头像属于对方，右侧属于自己。
     *
     * 判定：
     *   * 左侧只有 1 个不同昵称 -> 单聊，取该昵称
     *   * 左侧出现 >= 2 个不同昵称 -> 群聊
     *   * 没有左侧头像 -> 无法判断，返回 name=null（后续走 title=null 分支）
     */
    fun readContactNameFromAvatars(root: NodeTree, screen: Rect): AvatarContact {
        val snapshot = PageSnapshot.fromNodeTree(root, screen.left, screen.top, screen.right, screen.bottom)
        val leftNames = collectAvatars(snapshot, -1).leftNames
        return when {
            leftNames.size == 1 -> AvatarContact(leftNames.first(), false)
            leftNames.size > 1 -> AvatarContact(null, true)
            else -> AvatarContact(null, false)
        }
    }

    /**
     * 群聊结构保守证据：
     *  * 消息区出现群聊系统提示（加入/移出群聊、群公告、群主变更等）；
     *  * 单头像群聊场景：消息区出现与左侧头像昵称一致的独立发送者昵称标签。
     * 任一证据成立即判群聊并跳过采集。
     */
    private fun hasGroupChatEvidence(
        snapshot: PageSnapshot,
        containerIndex: Int,
        avatars: AvatarScan,
    ): Boolean {
        val nodes = snapshot.nodes
        if (containerIndex !in nodes.indices) return false
        val end = snapshot.subtreeEndOf(containerIndex)
        val leftName = if (avatars.leftNames.size == 1) avatars.leftNames.first() else null
        val checkSenderLabel = leftName != null && leftName.isNotBlank()
        var groupNotice = false
        var senderLabelSeen = false
        for (i in containerIndex..end) {
            val node = nodes[i]
            val raw = node.text ?: continue
            if (!groupNotice && GROUP_SYSTEM_NOTICE_REGEX.matches(raw)) groupNotice = true
            if (!senderLabelSeen && checkSenderLabel && raw == leftName && node.isVisibleToUser) {
                senderLabelSeen = true
            }
            if (groupNotice || senderLabelSeen) return true
        }
        return false
    }

    /**
     * 判断页面底部是否存在聊天输入栏。
     *
     * 微信输入栏不是 EditText（实测是自定义控件），底部区域实际暴露的是这些标记：
     *   content-desc = "切换到按住说话" / "切换到键盘" / "表情" / "更多功能按钮，已折叠" / "听写"
     *   或文本 = "按住 说话"
     * 会话列表页没有这些标记，因此这条判据能把"列表页"从"单聊页"里剔除。
     * 阈值取 0.55：键盘弹起时输入栏会整体上移，留足余量。
     */
    fun hasInputBar(snapshot: PageSnapshot): Boolean {
        val screenHeight = snapshot.screenBottom - snapshot.screenTop
        val bottomStart = snapshot.screenTop + (screenHeight * INPUT_BAR_TOP_RATIO).toInt()
        for (node in snapshot.nodes) {
            if (node.bottom - node.top <= 0) continue
            if (node.centerY < bottomStart) continue
            val cls = node.className.orEmpty()
            if (cls.contains("EditText")) return true
            val text = node.text
            if (text == "按住 说话" || text == "按住说话" || text == "发送") return true
            val cd = node.contentDescription
            if (cd != null && INPUT_BAR_MARKERS.any { cd == it || cd.startsWith(it) }) return true
        }
        return false
    }

    /** 兼容旧入口：NodeTree + Android Rect。 */
    fun hasInputBar(root: NodeTree, screen: Rect): Boolean {
        val snapshot = PageSnapshot.fromNodeTree(root, screen.left, screen.top, screen.right, screen.bottom)
        return hasInputBar(snapshot)
    }

    const val SESSION_KEY_UNKNOWN = "__unknown_title__"

    // ---------------------------------------------------------------- 标题

    /**
     * 在顶部区域找"唯一"的候选标题。
     *
     * 微信单聊标题栏结构稳定：一个居中的 TextView。群聊标题形如 `名称(12)`，
     * 公众号/服务号标题通常带后缀，且这类界面顶部往往还有其它文本（如"关注"），
     * 因此"候选数量 > 1 即放弃"这条既保守又有效。
     */
    fun findTitleText(root: NodeTree, screen: Rect): String? {
        return findTitleText(root, screen, null)
    }

    internal fun findTitleText(root: NodeTree, screen: Rect, messageContainer: NodeTree?): String? {
        val snapshot = PageSnapshot.fromNodeTree(root, screen.left, screen.top, screen.right, screen.bottom)
        if (messageContainer == null) return findTitleTextCore(snapshot, null, null)
        val b = messageContainer.bounds
        return findTitleTextCore(snapshot, b.top, b.bottom)
    }

    private fun findTitleTextInSnapshot(snapshot: PageSnapshot, containerIndex: Int): String? {
        val container = if (containerIndex in snapshot.nodes.indices) snapshot.nodes[containerIndex] else null
        return findTitleTextCore(snapshot, container?.top, container?.bottom)
    }

    private fun findTitleTextCore(
        snapshot: PageSnapshot,
        containerTop: Int?,
        containerBottom: Int?,
    ): String? {
        val screenWidth = snapshot.screenRight - snapshot.screenLeft
        val screenHeight = snapshot.screenBottom - snapshot.screenTop
        if (screenWidth <= 0 || screenHeight <= 0) return null
        val top = snapshot.screenTop + (screenHeight * TITLE_REGION_TOP_RATIO).toInt()
        val bottom = snapshot.screenTop + (screenHeight * TITLE_REGION_BOTTOM_RATIO).toInt()
        val minCenterX = snapshot.screenLeft + (screenWidth * TITLE_CENTER_MIN_RATIO).toInt()
        val maxCenterX = snapshot.screenLeft + (screenWidth * TITLE_CENTER_MAX_RATIO).toInt()
        // 仅当消息容器起点位于标题区之下时才用容器范围排除顶部文本；
        // 避免把整页包装容器误判为消息容器后吞掉真实标题。
        val excludeByContainer = containerTop != null && containerBottom != null && containerTop > top

        val candidates = ArrayList<String>(4)
        for (node in snapshot.nodes) {
            val raw = node.text ?: continue
            if (raw.length > MAX_TITLE_LENGTH) continue
            if (raw.contains('\n') || raw.contains('\r')) continue
            if (!node.isVisibleToUser) continue

            if (node.bottom - node.top <= 0 || node.right - node.left <= 0) continue
            val centerY = node.centerY
            if (centerY < top || centerY > bottom) continue
            // 消息容器内的文本（消息气泡/时间条）绝不当作标题。
            if (excludeByContainer && containerTop != null && containerBottom != null &&
                centerY >= containerTop && centerY <= containerBottom
            ) {
                continue
            }

            val centerX = node.centerX
            if (centerX < minCenterX || centerX > maxCenterX) continue

            // 纯时间/电量等状态栏噪声、时间戳、系统提示、占位符、输入状态文案全部过滤。
            if (StatusBarFilter.isStatusBarNoise(raw)) continue
            if (MessageTextFilter.isTimestamp(raw)) continue
            if (MessageTextFilter.isPlaceholder(raw)) continue
            if (MessageTextFilter.isSystemHint(raw)) continue
            if (MessageTextFilter.isUiNoise(raw)) continue
            if (TYPING_OR_NOTICE_REGEX.matches(raw)) continue

            if (!candidates.contains(raw)) candidates.add(raw)
        }

        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates.first()

        // 多个候选时，剔除明显不是人名的（保留词/群人数括注），只剩一个才采信。
        val filtered = candidates.filter { isNonSingleChatCategory(it) == null }
        return if (filtered.size == 1) filtered.first() else null
    }

    fun isNonSingleChatTitle(title: String): Boolean = isNonSingleChatCategory(title) != null

    /**
     * 返回"为什么不是单聊"的分类码（用于诊断日志），单聊返回 null。
     * 分类码不含标题原文，符合"本地日志不记录聊天文本"。
     */
    fun isNonSingleChatCategory(title: String): String? {
        val t = title.trim()
        if (t.isEmpty()) return "empty"
        if (NON_SINGLE_CHAT_TITLE_EXACTS.contains(t)) return "reserved"
        if (GROUP_TITLE_REGEX.matches(t)) return "group_count"
        if (NON_SINGLE_CHAT_TITLE_SUFFIXES.any { t.endsWith(it) }) return "official_suffix"
        // "(12)" 这类纯人数括注
        if (COUNT_ONLY_REGEX.matches(t)) return "count_only"
        return null
    }

    // ---------------------------------------------------------------- 消息容器

    /**
     * 找消息列表容器：优先类名含 RecyclerView/ListView 且竖向占据屏幕中部大片区域的大节点；
     * 退化为"高度占比足够且子节点数达标"的最大节点。
     */
    fun findMessageContainer(root: NodeTree, screen: Rect): NodeTree? {
        val minHeight = (screen.height() * MESSAGE_CONTAINER_MIN_HEIGHT_RATIO).toInt()

        var best: NodeTree? = null
        var bestScore = 0

        root.forEachNode { node, depth ->
            // 标题栏本身在顶部，跳过过浅的节点
            if (depth < 2) return@forEachNode
            if (!node.isVisibleToUser) return@forEachNode
            if (node.childCount < MESSAGE_CONTAINER_MIN_CHILDREN) return@forEachNode

            val b = node.bounds
            if (b.height() < minHeight) return@forEachNode
            // 消息区必须在中部偏下，避免把整页根节点当成容器
            if (b.top < screen.top) return@forEachNode

            val cls = node.className.orEmpty()
            var score = b.height()
            if (cls.contains("RecyclerView")) score += screen.height()
            else if (cls.contains("ListView")) score += screen.height() / 2

            if (score > bestScore) {
                bestScore = score
                best = node
            }
        }

        return best
    }

    /** 快照版容器查找：返回容器节点在 [PageSnapshot.nodes] 中的下标（找不到返回 -1）。 */
    internal fun findMessageContainerIndex(snapshot: PageSnapshot): Int {
        val screenHeight = snapshot.screenBottom - snapshot.screenTop
        if (screenHeight <= 0) return -1
        val minHeight = (screenHeight * MESSAGE_CONTAINER_MIN_HEIGHT_RATIO).toInt()

        var bestIndex = -1
        var bestScore = 0
        val nodes = snapshot.nodes
        for (i in nodes.indices) {
            val node = nodes[i]
            if (node.depth < 2) continue
            if (!node.isVisibleToUser) continue
            if (node.childCount < MESSAGE_CONTAINER_MIN_CHILDREN) continue

            val height = node.bottom - node.top
            if (height < minHeight) continue
            // 消息区必须在中部偏下，避免把整页根节点当成容器
            if (node.top < snapshot.screenTop) continue

            val cls = node.className.orEmpty()
            var score = height
            if (cls.contains("RecyclerView")) score += screenHeight
            else if (cls.contains("ListView")) score += screenHeight / 2

            if (score > bestScore) {
                bestScore = score
                bestIndex = i
            }
        }
        return bestIndex
    }

    // ---------------------------------------------------------------- 消息

    /**
     * 从容器中按可见顺序取文本节点，过滤时间戳 / 系统提示 / 表情占位符。
     */
    fun extractMessages(container: NodeTree, maxMessages: Int): List<String> {
        if (maxMessages <= 0) return emptyList()
        val snapshot = PageSnapshot.fromNodeTree(container, 0, 0, 0, 0)
        return extractMessageTexts(snapshot, 0, maxMessages)
    }

    private fun extractMessageTexts(
        snapshot: PageSnapshot,
        containerIndex: Int,
        maxMessages: Int,
    ): List<String> {
        if (maxMessages <= 0) return emptyList()
        if (containerIndex !in snapshot.nodes.indices) return emptyList()
        val nodes = snapshot.nodes
        val end = snapshot.subtreeEndOf(containerIndex)
        val ordered = ArrayList<String>(maxMessages.coerceIn(1, 64) * 3)
        for (i in containerIndex..end) {
            val node = nodes[i]
            val raw = node.text ?: continue
            val cls = node.className.orEmpty()
            // 只取文本类节点，避免把容器的 contentDescription 当消息
            if (cls.isNotEmpty() && !cls.contains("TextView") && !cls.contains("EditText")) {
                continue
            }
            if (!MessageTextFilter.isDisplayableMessage(raw)) continue
            ordered.add(raw)
        }

        // 连续重复去重（列表项复用可能产生同一文本的多个节点）
        val deduped = ArrayList<String>(ordered.size)
        for (item in ordered) {
            if (deduped.isNotEmpty() && deduped.last() == item) continue
            deduped.add(item)
        }

        // 取最近 N 条：可见顺序为旧 -> 新，因此取尾部
        return if (deduped.size <= maxMessages) deduped else deduped.subList(deduped.size - maxMessages, deduped.size).toList()
    }

    /**
     * 抽取带方向归属的消息：左侧头像 → sender=other，右侧头像 → sender=self。
     *
     * 方向由「与文字气泡纵向重叠的头像节点」决定，而不是文字框中心 x：
     * 长消息的气泡会横向占满大半个屏幕，用中心 x 判断容易把右侧本人长消息误判成对方。
     */
    fun extractMessageItems(
        container: NodeTree,
        screen: Rect,
        maxMessages: Int,
    ): List<ChatMessage> {
        if (maxMessages <= 0) return emptyList()
        val snapshot = PageSnapshot.fromNodeTree(container, screen.left, screen.top, screen.right, screen.bottom)
        if (snapshot.nodes.isEmpty()) return emptyList()
        val avatars = collectAvatars(snapshot, 0)
        return extractMessageItems(snapshot, 0, maxMessages, avatars)
    }

    private fun extractMessageItems(
        snapshot: PageSnapshot,
        containerIndex: Int,
        maxMessages: Int,
        avatars: AvatarScan,
    ): List<ChatMessage> {
        if (maxMessages <= 0) return emptyList()
        if (containerIndex !in snapshot.nodes.indices) return emptyList()
        val half = snapshot.contentCenterX

        // 头像按 top 升序排列 + 前缀最大 bottom，支持二分 + 局部窗口重叠匹配。
        val bands = avatars.bands
        val sortedBands = if (bands.size > 1) bands.sortedBy { it.top } else bands
        val prefixMaxBottom = if (sortedBands.isEmpty()) {
            IntArray(0)
        } else {
            IntArray(sortedBands.size).also { arr ->
                var maxBottom = Int.MIN_VALUE
                for (i in sortedBands.indices) {
                    val bottom = sortedBands[i].bottom
                    if (bottom > maxBottom) maxBottom = bottom
                    arr[i] = maxBottom
                }
            }
        }

        val nodes = snapshot.nodes
        val end = snapshot.subtreeEndOf(containerIndex)
        val initialCapacity = maxMessages.coerceIn(4, 64) * 2
        val senders = ArrayList<String>(initialCapacity)
        val texts = ArrayList<String>(initialCapacity)
        var lastSender: String? = null
        var lastText: String? = null
        for (i in containerIndex..end) {
            val node = nodes[i]
            val raw = node.text ?: continue
            val cls = node.className.orEmpty()
            if (cls.isNotEmpty() && !cls.contains("TextView") && !cls.contains("EditText")) {
                continue
            }
            if (!MessageTextFilter.isDisplayableMessage(raw)) continue

            val best = bestOverlapAvatar(sortedBands, prefixMaxBottom, node.top, node.bottom)
            val sender = when {
                best != null -> if (best.isRight) "self" else "other"
                node.left >= half -> "self"
                else -> "other"
            }
            // 连续重复去重（列表项复用可能产生同一文本的多个节点）
            if (texts.isNotEmpty() && lastSender == sender && lastText == raw) continue
            senders.add(sender)
            texts.add(raw)
            lastSender = sender
            lastText = raw
        }

        // 取最近 N 条（可见顺序为旧 -> 新），一次性生成最终 order，避免二次列表拷贝。
        val total = texts.size
        if (total == 0) return emptyList()
        val start = if (total > maxMessages) total - maxMessages else 0
        val result = ArrayList<ChatMessage>(total - start)
        for (i in start until total) {
            result.add(ChatMessage(senders[i], texts[i], i - start))
        }
        return result
    }

    private data class AvatarBand(
        val top: Int,
        val bottom: Int,
        val isRight: Boolean,
        val inContainer: Boolean,
    )

    /**
     * 在按 top 升序的头像数组中二分定位最后一个 `top < messageBottom` 的头像，
     * 再借助前缀最大 bottom 向左局部回溯，只检查真正可能纵向重叠的候选。
     */
    private fun bestOverlapAvatar(
        bands: List<AvatarBand>,
        prefixMaxBottom: IntArray,
        top: Int,
        bottom: Int,
    ): AvatarBand? {
        if (bands.isEmpty()) return null
        var lo = 0
        var hi = bands.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (bands[mid].top < bottom) lo = mid + 1 else hi = mid
        }
        var i = lo - 1
        var best: AvatarBand? = null
        var bestOverlap = 0
        while (i >= 0) {
            if (prefixMaxBottom[i] <= top) break
            val av = bands[i]
            val overlap = minOf(bottom, av.bottom) - maxOf(top, av.top)
            if (overlap > bestOverlap) {
                bestOverlap = overlap
                best = av
            }
            i--
        }
        return best
    }

    /**
     * 统计容器内"像是消息文本但取不到文本"的节点数量。
     *
     * 微信混淆后节点仍然存在（有 View、有位置），但 text 为空；
     * 若树里连一个文本类节点都没有，则视为被混淆，read_status=partial。
     */
    fun countTextCandidateNodes(container: NodeTree): Int {
        val snapshot = PageSnapshot.fromNodeTree(container, 0, 0, 0, 0)
        return countTextCandidateNodes(snapshot, 0)
    }

    private fun countTextCandidateNodes(snapshot: PageSnapshot, containerIndex: Int): Int {
        if (containerIndex !in snapshot.nodes.indices) return 0
        val nodes = snapshot.nodes
        val end = snapshot.subtreeEndOf(containerIndex)
        var count = 0
        for (i in containerIndex..end) {
            val node = nodes[i]
            val cls = node.className.orEmpty()
            if (cls.contains("TextView") && node.text != null) count++
        }
        return count
    }

    // ---------------------------------------------------------------- 工具

    /** 从聊天列表首页/会话列表里抓微信号的上层界面判定用：仅做"是否在'我'页"判断。 */
    fun looksLikeProfilePage(root: NodeTree, screen: Rect): Boolean {
        var hasId = false
        var hasQrOrMore = false
        root.forEachNodeWhile { node, _ ->
            val t = node.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) {
                if (t.startsWith("微信号") || PROFILE_WXID_REGEX.matches(t)) hasId = true
                if (t == "朋友圈" || t == "收藏" || t == "拍一拍" || t == "服务") hasQrOrMore = true
            }
            !(hasId || hasQrOrMore)
        }
        return hasId || hasQrOrMore
    }
}
