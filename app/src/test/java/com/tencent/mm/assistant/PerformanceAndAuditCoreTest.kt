package com.tencent.mm.assistant

import android.graphics.Rect
import com.tencent.mm.assistant.core.ChatScreenDetector
import com.tencent.mm.assistant.core.ExtractResult
import com.tencent.mm.assistant.core.MessageTextFilter
import com.tencent.mm.assistant.core.NodeBounds
import com.tencent.mm.assistant.core.NodeTree
import com.tencent.mm.assistant.core.PageSnapshot
import com.tencent.mm.assistant.core.ProfileLinker
import com.tencent.mm.assistant.core.ProfilePageReader
import com.tencent.mm.assistant.core.forEachNodeWhile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 1 核心单遍快照引擎与核心解析/关联 P0 修复的纯 JVM 回归测试。
 *
 * 全部使用合成数据与纯内存 NodeTree 假节点，不依赖 Android 运行时，
 * 也不包含任何点击、输入或界面操控。
 */
class PerformanceAndAuditCoreTest {

    // ------------------------------------------------------------ 测试假节点

    private class FakeNode(
        override val text: CharSequence? = null,
        override val contentDescription: CharSequence? = null,
        override val viewIdResourceName: String? = null,
        override val className: String? = null,
        private val boundsValue: NodeBounds = NodeBounds(0, 0, 0, 0),
        override val isVisibleToUser: Boolean = true,
        private val children: List<FakeNode> = emptyList(),
    ) : NodeTree {
        override val bounds: Rect
            get() = throw UnsupportedOperationException("JVM 单测通过 nodeBounds 读取边界")
        override val nodeBounds: NodeBounds get() = boundsValue
        override val childCount: Int get() = children.size
        override fun child(index: Int): FakeNode? = children.getOrNull(index)
    }

    /** 带 child() 调用计数器的包装树，用于验证单遍采集。 */
    private class CountingNode(
        private val delegate: FakeNode,
        private val counter: IntArray,
    ) : NodeTree {
        override val text: CharSequence? get() = delegate.text
        override val contentDescription: CharSequence? get() = delegate.contentDescription
        override val viewIdResourceName: String? get() = delegate.viewIdResourceName
        override val className: String? get() = delegate.className
        override val bounds: Rect
            get() = throw UnsupportedOperationException("JVM 单测通过 nodeBounds 读取边界")
        override val nodeBounds: NodeBounds get() = delegate.nodeBounds
        override val childCount: Int get() = delegate.childCount
        override val isVisibleToUser: Boolean get() = delegate.isVisibleToUser
        override fun child(index: Int): NodeTree? {
            counter[0]++
            return delegate.child(index)?.let { CountingNode(it, counter) }
        }
    }

    /**
     * 构造一个 150 节点的合法单聊界面树：
     * 根 -> 标题容器/内容容器（RecyclerView 容器 + 底部输入栏）；容器内包含
     * 左头像+消息、右头像+消息与大量无文本填充节点。
     */
    private fun buildSingleChatTree(
        leftName: String = "顾客A",
        selfName: String = "顾问小陈",
        totalNodes: Int = 150,
    ): FakeNode {
        val title = FakeNode(
            text = leftName,
            className = "android.widget.TextView",
            boundsValue = NodeBounds(400, 80, 680, 140),
        )
        val titleWrap = FakeNode(
            className = "android.widget.FrameLayout",
            boundsValue = NodeBounds(0, 50, 1080, 180),
            children = listOf(title),
        )
        val avatarOther = FakeNode(
            contentDescription = "${leftName}头像",
            className = "android.widget.ImageView",
            boundsValue = NodeBounds(20, 350, 120, 450),
        )
        val msgOther = FakeNode(
            text = "你好",
            className = "android.widget.TextView",
            boundsValue = NodeBounds(140, 360, 700, 440),
        )
        val avatarSelf = FakeNode(
            contentDescription = "${selfName}头像",
            className = "android.widget.ImageView",
            boundsValue = NodeBounds(960, 550, 1060, 650),
        )
        val msgSelf = FakeNode(
            text = "您好",
            className = "android.widget.TextView",
            boundsValue = NodeBounds(300, 560, 900, 640),
        )
        val inputBar = FakeNode(
            className = "android.widget.LinearLayout",
            boundsValue = NodeBounds(0, 2180, 1080, 2360),
            children = listOf(
                FakeNode(
                    className = "android.widget.EditText",
                    boundsValue = NodeBounds(100, 2220, 800, 2320),
                ),
                FakeNode(
                    text = "发送",
                    className = "android.widget.Button",
                    boundsValue = NodeBounds(820, 2220, 1000, 2320),
                ),
            ),
        )
        // 固定节点：root + titleWrap + title + contentWrap + container + 4 条消息/头像 + inputBar + 2 输入栏子节点
        val fixedCount = 12
        val fillerCount = (totalNodes - fixedCount).coerceAtLeast(0)
        val containerChildren = ArrayList<FakeNode>(4 + fillerCount)
        containerChildren.add(avatarOther)
        containerChildren.add(msgOther)
        containerChildren.add(avatarSelf)
        containerChildren.add(msgSelf)
        repeat(fillerCount) { containerChildren.add(FakeNode()) }
        val container = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            boundsValue = NodeBounds(0, 200, 1080, 2150),
            children = containerChildren,
        )
        val contentWrap = FakeNode(
            className = "android.widget.FrameLayout",
            boundsValue = NodeBounds(0, 200, 1080, 2360),
            children = listOf(container, inputBar),
        )
        return FakeNode(
            className = "android.widget.FrameLayout",
            boundsValue = NodeBounds(0, 0, 1080, 2400),
            children = listOf(titleWrap, contentWrap),
        )
    }

    private fun buildProfileTree(): FakeNode {
        val texts = listOf(
            "朋友资料",
            "赵黄金微针美团13800001062",
            "昵称: 小赵",
            "微信号: wxid_13800138000",
            "电话: 13900002222",
            "描述: 老客，怕疼",
            "标签: 眼整形、双眼皮",
            "地区: 河南 驻马店",
            "发消息",
            "音视频通话",
        )
        val children = texts.mapIndexed { index, value ->
            FakeNode(
                text = value,
                className = "android.widget.TextView",
                boundsValue = NodeBounds(80, 100 + index * 90, 900, 160 + index * 90),
            )
        }
        return FakeNode(
            className = "android.widget.FrameLayout",
            boundsValue = NodeBounds(0, 0, 1080, 2400),
            children = children,
        )
    }

    // ------------------------------------------------------------ 1. 快照 + 单聊识别

    @Test
    fun `snapshot detects single chat extracts messages and self nickname`() {
        val root = buildSingleChatTree()
        val snapshot = PageSnapshot.fromNodeTree(root, 0, 0, 1080, 2400)
        assertEquals(150, snapshot.nodes.size)
        assertFalse(snapshot.truncated)

        val result = ChatScreenDetector.detect(snapshot, maxMessages = 20)
        assertTrue(result is ExtractResult.Success)
        val success = result as ExtractResult.Success
        assertEquals("顾客A", success.title)
        assertEquals(listOf("你好", "您好"), success.recentMessages)
        assertEquals("顾问小陈", success.selfNickname)
        assertEquals(2, success.messages.size)
        assertEquals("other", success.messages[0].sender)
        assertEquals("你好", success.messages[0].text)
        assertEquals(0, success.messages[0].order)
        assertEquals("self", success.messages[1].sender)
        assertEquals("您好", success.messages[1].text)
        assertEquals(1, success.messages[1].order)

        val truncated = PageSnapshot.fromNodeTree(root, 0, 0, 1080, 2400, maxNodes = 30)
        assertTrue(truncated.truncated)
        assertTrue(truncated.nodes.size in 1..30)
    }

    // ------------------------------------------------------------ 2. 单遍遍历计数

    @Test
    fun `detect over NodeTree calls child only once per edge`() {
        val root = buildSingleChatTree()
        val counter = intArrayOf(0)
        val counted = CountingNode(root, counter)
        val result = ChatScreenDetector.detect(counted, NodeBounds(0, 0, 1080, 2400), 20)
        assertTrue(result is ExtractResult.Success)
        val calls = counter[0]
        // 改造前每轮 9~11 次整树遍历 >1000 次；单遍快照应为 N-1 条边 = 149 次（≤155）。
        assertTrue("child() calls = $calls", calls <= 155)
        assertEquals(149, calls)
    }

    @Test
    fun `forEachNodeWhile stops immediately when visitor returns false`() {
        val root = buildSingleChatTree()
        var visited = 0
        root.forEachNodeWhile { _, _ ->
            visited++
            visited < 5
        }
        assertEquals(5, visited)
    }

    // ------------------------------------------------------------ 3. 聊天页伪造资料页

    @Test
    fun `chat page with fake profile texts and input bar is not profile`() {
        val chatChildren = listOf(
            FakeNode(
                text = "顾客A",
                className = "android.widget.TextView",
                boundsValue = NodeBounds(400, 80, 680, 140),
            ),
            FakeNode(
                text = "发消息",
                className = "android.widget.Button",
                boundsValue = NodeBounds(100, 300, 400, 380),
            ),
            FakeNode(
                text = "微信号: wxid_fake123",
                className = "android.widget.TextView",
                boundsValue = NodeBounds(100, 420, 700, 500),
            ),
            FakeNode(
                className = "android.widget.EditText",
                boundsValue = NodeBounds(100, 2200, 900, 2300),
            ),
        )
        val root = FakeNode(
            className = "android.widget.FrameLayout",
            boundsValue = NodeBounds(0, 0, 1080, 2400),
            children = chatChildren,
        )
        val snapshot = PageSnapshot.fromNodeTree(root, 0, 0, 1080, 2400)
        // 同时含「发消息」「微信号:」和底部 EditText：必须判定为聊天页，绝不误判为资料页。
        assertNull(ProfilePageReader.find(snapshot))
        assertNull(ProfilePageReader.find(root))
    }

    // ------------------------------------------------------------ 4. 手机号边界与电话栏优先级

    @Test
    fun `profile snapshot rejects wxid digits as phone and prioritizes phone field`() {
        val root = buildProfileTree()
        val snapshot = PageSnapshot.fromNodeTree(root, 0, 0, 1080, 2400)

        val info = ProfilePageReader.find(snapshot)
        assertNotNull(info)
        assertEquals("赵黄金微针美团13800001062", info!!.nickname)
        assertEquals("小赵", info.rawNicknameLine)
        assertEquals("wxid_13800138000", info.wechatId)
        // wxid_13800138000 不得被提取为手机号；电话栏新号必须排在备注栏旧号之前。
        assertFalse(info.phones.contains("13800138000"))
        assertEquals(listOf("13900002222", "13800001062"), info.phones)
        assertEquals(listOf("眼整形", "双眼皮"), info.tags)
        assertEquals("河南 驻马店", info.region)

        // 旧 parse(texts) 保持既有断言兼容（手机号仍不误提 wxid 数字）。
        val parsed = ProfilePageReader.parse(
            listOf(
                "朋友资料",
                "赵黄金微针美团13800001062",
                "昵称: 小赵",
                "微信号: wxid_13800138000",
                "电话: 13900002222",
                "发消息",
            ),
        )
        assertNotNull(parsed)
        assertFalse(parsed!!.phones.contains("13800138000"))
        assertEquals("wxid_13800138000", parsed.wechatId)

        // 聊天句子「微信号是什么」不能触发微信号标签。
        assertNull(ProfilePageReader.parse(listOf("张三", "发消息", "微信号是什么")))
    }

    // ------------------------------------------------------------ 5. 文件传输助手拒绝

    @Test
    fun `file transfer assistant single chat is rejected`() {
        val root = buildSingleChatTree(leftName = "文件传输助手", selfName = "顾问小陈")
        val snapshot = PageSnapshot.fromNodeTree(root, 0, 0, 1080, 2400)
        val result = ChatScreenDetector.detect(snapshot, maxMessages = 20)
        assertTrue(result is ExtractResult.NotSingleChat)
        if (result is ExtractResult.NotSingleChat) {
            assertTrue(result.reason, result.reason.startsWith("non_single_title:"))
        }
    }

    // ------------------------------------------------------------ 6. 消息过滤高频回归

    @Test
    fun `message filter handles 5000 hot path calls correctly and quickly`() {
        assertTrue(MessageTextFilter.isDisplayableMessage("我想问下订单12345"))
        assertTrue(MessageTextFilter.isDisplayableMessage("17605957601"))
        assertTrue(MessageTextFilter.isDisplayableMessage("他说\"好的\""))
        assertFalse(MessageTextFilter.isDisplayableMessage("12345"))
        assertFalse(MessageTextFilter.isDisplayableMessage("12:30"))
        assertFalse(MessageTextFilter.isDisplayableMessage("[动画表情]"))
        assertFalse(MessageTextFilter.isDisplayableMessage("3\""))
        assertFalse(MessageTextFilter.isDisplayableMessage("你撤回了一条消息"))
        assertTrue(MessageTextFilter.isSystemHint("张三邀请了李四加入了群聊"))
        assertFalse(MessageTextFilter.isSystemHint("在吗"))

        val samples = arrayOf("我想问下订单12345", "17605957601", "12:30", "你撤回了一条消息")
        val expected = booleanArrayOf(true, true, false, false)
        val startNs = System.nanoTime()
        var mismatches = 0
        repeat(5000) { i ->
            val idx = i and 3
            if (MessageTextFilter.isDisplayableMessage(samples[idx]) != expected[idx]) {
                mismatches++
            }
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
        assertEquals(0, mismatches)
        assertTrue("MessageTextFilter 5000 次调用耗时过长: ${elapsedMs}ms", elapsedMs < 5_000)
    }

    // ------------------------------------------------------------ 附加：快照版微信号读取 + 关联器

    @Test
    fun `wechat id reader uses snapshot and rejects chat page`() {
        val chatSnapshot = PageSnapshot.fromNodeTree(buildSingleChatTree(), 0, 0, 1080, 2400)
        assertEquals("顾问小陈", WechatIdReader.findSelfNickname(chatSnapshot))
        assertNull(WechatIdReader.find(chatSnapshot))

        val meRoot = FakeNode(
            className = "android.widget.FrameLayout",
            boundsValue = NodeBounds(0, 0, 1080, 2400),
            children = listOf(
                FakeNode(text = "我", boundsValue = NodeBounds(80, 120, 900, 200)),
                FakeNode(text = "微信号: __LINXIAO", boundsValue = NodeBounds(80, 360, 900, 440)),
                FakeNode(text = "朋友圈", boundsValue = NodeBounds(80, 900, 900, 980)),
                FakeNode(text = "收藏", boundsValue = NodeBounds(80, 1000, 900, 1080)),
                FakeNode(text = "设置", boundsValue = NodeBounds(80, 2000, 900, 2080)),
            ),
        )
        val meSnapshot = PageSnapshot.fromNodeTree(meRoot, 0, 0, 1080, 2400)
        assertEquals("__LINXIAO", WechatIdReader.find(meSnapshot))
    }

    @Test
    fun `profile linker consume and last seen title`() {
        val t0 = 1_700_000_000_000L
        val linker = ProfileLinker()
        assertNull(linker.lastSeenTitle())

        linker.onChatSeen("会话A", t0)
        assertEquals("会话A", linker.lastSeenTitle())
        assertEquals("会话A", linker.sourceTitleFor(t0 + 1_000, profileNickname = "不同昵称", consume = true))
        assertNull(linker.sourceTitleFor(t0 + 2_000))
        assertNull(linker.lastSeenTitle())

        linker.onChatSeen("会话B", t0 + 3_000)
        assertEquals("会话B", linker.consumeSourceTitle(t0 + 4_000))
        assertNull(linker.consumeSourceTitle(t0 + 5_000))

        linker.onChatSeen("会话C", t0 + 6_000)
        linker.reset()
        assertNull(linker.lastSeenTitle())
    }
}
