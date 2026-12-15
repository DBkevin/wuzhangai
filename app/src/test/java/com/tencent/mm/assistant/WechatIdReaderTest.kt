package com.tencent.mm.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * T5-P1-4：微信号读取器仅在确认「我」页时取值。
 *
 * 纯 JVM 构造轻量节点快照，验证聊天页/伪造标记不会把聊天内容误抓成当前登录微信号。
 * 不涉及任何 Android 点击、输入或微信界面操作。
 */
class WechatIdReaderTest {

    private fun node(
        text: String = "",
        desc: String = "",
        top: Int = 0,
        bottom: Int = 80,
        left: Int = 80,
        right: Int = 900,
    ): WechatIdReader.PageNode = WechatIdReader.PageNode(
        text = text,
        contentDescription = desc,
        left = left,
        top = top,
        right = right,
        bottom = bottom,
    )

    private fun root(): WechatIdReader.PageNode =
        node(left = 0, right = 1080, top = 0, bottom = 2400)

    @Test
    fun `chat page with markers and fake wechat label is rejected`() {
        // 旧缺陷：聊天消息里出现「朋友圈」「收藏」+「微信号: ...」会被整页误抓。
        val nodes = listOf(
            root(),
            node("顾客A", top = 120, bottom = 200),
            node("朋友圈", top = 800, bottom = 880),
            node("收藏", top = 900, bottom = 980),
            node("微信号: wxid_chatfake", top = 1200, bottom = 1280),
        )
        assertNull(WechatIdReader.parseProfilePage(nodes))
    }

    @Test
    fun `chat page with me-like title far below header is rejected`() {
        val nodes = listOf(
            root(),
            node("顾客A", top = 120, bottom = 200),
            // 即使消息气泡里出现「我」+ 三个菜单词 + 微信号标签，也不在顶部标题区/强结构不成立。
            node("我", top = 700, bottom = 780),
            node("朋友圈", top = 800, bottom = 880),
            node("收藏", top = 900, bottom = 980),
            node("设置", top = 1000, bottom = 1080),
            node("微信号: wxid_chatfake", top = 1200, bottom = 1280),
        )
        assertNull(WechatIdReader.parseProfilePage(nodes))
    }

    @Test
    fun `chat page with only two markers and no header is rejected`() {
        val nodes = listOf(
            root(),
            node("顾客A", top = 120, bottom = 200),
            node("朋友圈", top = 300, bottom = 380),
            node("收藏", top = 400, bottom = 480),
            node("微信号: wxid_chatfake", top = 500, bottom = 580),
        )
        assertNull(WechatIdReader.parseProfilePage(nodes))
    }

    @Test
    fun `me page reads labeled wechat id`() {
        val nodes = listOf(
            root(),
            node("我", top = 120, bottom = 200),
            node("微信号: __LINXIAO", top = 360, bottom = 440),
            node("朋友圈", top = 900, bottom = 980),
            node("收藏", top = 1000, bottom = 1080),
            node("设置", top = 2000, bottom = 2080),
        )
        assertEquals("__LINXIAO", WechatIdReader.parseProfilePage(nodes))
    }

    @Test
    fun `me page reads wechat id on next line`() {
        val nodes = listOf(
            root(),
            node("我", top = 120, bottom = 200),
            node("微信号", top = 360, bottom = 440),
            node("wxid_abc123", top = 450, bottom = 530),
            node("朋友圈", top = 900, bottom = 980),
            node("收藏", top = 1000, bottom = 1080),
            node("服务", top = 1100, bottom = 1180),
        )
        assertEquals("wxid_abc123", WechatIdReader.parseProfilePage(nodes))
    }
}
