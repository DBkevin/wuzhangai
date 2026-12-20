package com.tencent.mm.assistant

import com.tencent.mm.assistant.net.CenterAction
import com.tencent.mm.assistant.net.CenterResponse
import com.tencent.mm.assistant.util.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 2 审计单测：
 *  * SettingsStore.deriveFeedbackUrl 的路径段 token / 尾斜杠 / query 丢弃 / 非法 scheme；
 *  * CenterResponse.parse 的 PEEK 快速路径、容错、confidence clamp 与未知 action 降级。
 *
 * 纯 JVM JUnit 4，不依赖 Android 运行时，也不触碰任何微信数据。
 */
class CenterAndSettingsAuditTest {

    // ------------------------------------------------------------ deriveFeedbackUrl

    @Test
    fun `feedback url keeps path segment token and replaces last segment`() {
        assertEquals(
            "https://center.example.com/api/hub/kf/dev_token_123/feedback",
            SettingsStore.deriveFeedbackUrl("https://center.example.com/api/hub/kf/dev_token_123/ingest"),
        )
        // 内网 HTTP 联调地址仍允许
        assertEquals(
            "http://10.0.0.5:8080/feedback",
            SettingsStore.deriveFeedbackUrl("http://10.0.0.5:8080/ingest"),
        )
    }

    @Test
    fun `feedback url normalizes trailing slash on ingest path`() {
        assertEquals(
            "https://center.example.com/api/hub/kf/dev_token_123/feedback",
            SettingsStore.deriveFeedbackUrl("https://center.example.com/api/hub/kf/dev_token_123/ingest/"),
        )
        assertEquals(
            "https://center.example.com/feedback",
            SettingsStore.deriveFeedbackUrl("https://center.example.com/ingest/"),
        )
    }

    @Test
    fun `feedback url discards query string`() {
        assertEquals(
            "https://center.example.com/api/hub/kf/dev_token_123/feedback",
            SettingsStore.deriveFeedbackUrl(
                "https://center.example.com/api/hub/kf/dev_token_123/ingest?ts=123&sig=abc",
            ),
        )
    }

    @Test
    fun `feedback url rejects non http scheme`() {
        assertEquals(
            "",
            SettingsStore.deriveFeedbackUrl("ftp://center.example.com/api/hub/kf/dev_token_123/ingest"),
        )
        assertEquals("", SettingsStore.deriveFeedbackUrl("ws://center.example.com/ingest"))
        assertEquals("", SettingsStore.deriveFeedbackUrl(""))
    }

    // ------------------------------------------------------------ CenterResponse.parse

    @Test
    fun `peek fast path parses badge request id and optional hint only`() {
        val json = """
            {
              "action": "peek",
              "badge": "phone",
              "request_id": "req-peek-1",
              "hint": null,
              "candidates": [
                {"label": "should-not-parse", "confidence": 0.9, "evidence": "x"}
              ],
              "his_draft": {"customer_name": "skip"},
              "channel_options": [{"source_one": "A", "source_two": "B"}],
              "operator_options": [{"id": "1", "name": "op"}],
              "archive": {"customer_no": "123", "name": "skip"},
              "remain_deduct_summary": [{"item_name": "x", "remain_count": 1}]
            }
        """.trimIndent()

        val response = CenterResponse.parse(json)
        assertNotNull(response)
        val peek = response!!
        assertEquals(CenterAction.PEEK, peek.action)
        assertEquals("phone", peek.badge)
        assertEquals("req-peek-1", peek.requestId)
        assertNull(peek.hint)
        assertTrue(peek.candidates.isEmpty())
        assertNull(peek.hisDraft)
        assertTrue(peek.channelOptions.isEmpty())
        assertTrue(peek.operatorOptions.isEmpty())
        assertNull(peek.archive)

        val withHint = CenterResponse.parse(
            """{"action":"peek","badge":"conflict","request_id":"r2","hint":"提示"}""",
        )
        assertNotNull(withHint)
        val hinted = withHint!!
        assertEquals(CenterAction.PEEK, hinted.action)
        assertEquals("conflict", hinted.badge)
        assertEquals("r2", hinted.requestId)
        assertEquals("提示", hinted.hint)
    }

    @Test
    fun `malformed or empty json yields null`() {
        assertNull(CenterResponse.parse(""))
        assertNull(CenterResponse.parse("not-json{"))
        assertNull(CenterResponse.parse("{broken"))
    }

    @Test
    fun `confidence is clamped to zero one`() {
        val json = """
            {
              "action": "show_candidates",
              "request_id": "req-clamp",
              "candidates": [
                {"label": "high", "confidence": 1.8, "evidence": "e1"},
                {"label": "low", "confidence": -0.4, "evidence": "e2"},
                {"label": "mid", "confidence": 0.5, "evidence": "e3"}
              ]
            }
        """.trimIndent()
        val response = CenterResponse.parse(json)
        assertNotNull(response)
        val candidates = response!!.candidates
        assertEquals(3, candidates.size)
        assertEquals(1.0, candidates[0].confidence, 0.0001)
        assertEquals(0.0, candidates[1].confidence, 0.0001)
        assertEquals(0.5, candidates[2].confidence, 0.0001)
    }

    @Test
    fun `unknown action falls back to none`() {
        val response = CenterResponse.parse(
            """{"action":"future_action","request_id":"req-future","hint":"提示"}""",
        )
        assertNotNull(response)
        val unknown = response!!
        assertEquals(CenterAction.NONE, unknown.action)
        assertEquals("req-future", unknown.requestId)
        assertEquals("提示", unknown.hint)

        val bare = CenterResponse.parse("""{"action":"unknown_action"}""")
        assertNotNull(bare)
        val bareResponse = bare!!
        assertEquals(CenterAction.NONE, bareResponse.action)
    }
}
