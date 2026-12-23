package com.tencent.mm.assistant

import com.tencent.mm.assistant.net.CandidateFeedback
import com.tencent.mm.assistant.net.CenterAction
import com.tencent.mm.assistant.net.CenterResponse
import com.tencent.mm.assistant.overlay.SupplementDeveloperUi
import com.tencent.mm.assistant.overlay.SupplementPhoneUi
import com.tencent.mm.assistant.overlay.SupplementWxUi
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 岚时双口径开发人 + 三类缺失项显式补录（手机号 / 微信号 / 开发人）纯 JVM 单测。
 *
 * 全部使用合成数据，不依赖 Android 运行时，也不含任何真实顾客信息。
 */
class LanshiSupplementUiAndProtocolTest {

    // ------------------------------------------------------------ 协议解析

    @Test
    fun `archive parses his develop name separately from seats`() {
        val json = """
            {
              "action": "show_hint",
              "request_id": "req-dual-dev-1",
              "archive": {
                "customer_no": "261200000001",
                "name": "测试顾客",
                "available_points": "10",
                "his_bound": true,
                "his_develop_name": "岚时当前开发",
                "seats": [
                  {"role": "develop", "name": "中枢归属开发"},
                  {"role": "traffic_ops", "name": "中枢运营"}
                ]
              }
            }
        """.trimIndent()
        val response = CenterResponse.parse(json)
        assertNotNull(response)
        val archive = response!!.archive
        assertNotNull(archive)
        assertEquals("岚时当前开发", archive!!.hisDevelopName)
        assertEquals(2, archive.seats.size)
        assertEquals("develop", archive.seats[0].role)
        assertEquals("中枢归属开发", archive.seats[0].name)
    }

    @Test
    fun `show hint parses pending wx and developer fields`() {
        val json = """
            {
              "action": "show_hint",
              "request_id": "req-supplement-1",
              "hint": "请核对补录项",
              "pending_phone": "session_cached",
              "pending_mask": "138****5678",
              "phone_slot": "main",
              "pending_wx": "session_cached",
              "pending_wx_mask": "wxid****89ab",
              "pending_developer": "测试员工"
            }
        """.trimIndent()
        val response = CenterResponse.parse(json)
        assertNotNull(response)
        val parsed = response!!
        assertEquals(CenterAction.SHOW_HINT, parsed.action)
        assertEquals("session_cached", parsed.pendingPhone)
        assertEquals("138****5678", parsed.pendingMask)
        assertEquals("main", parsed.phoneSlot)
        assertEquals("session_cached", parsed.pendingWx)
        assertEquals("wxid****89ab", parsed.pendingWxMask)
        assertEquals("测试员工", parsed.pendingDeveloper)
    }

    @Test
    fun `legacy center response keeps new fields null`() {
        val json = """
            {
              "action": "show_hint",
              "request_id": "req-legacy-1",
              "hint": "旧版中控提示",
              "archive": {
                "customer_no": "261200000002",
                "name": "旧版顾客",
                "available_points": "0",
                "his_bound": true,
                "seats": [
                  {"role": "develop", "name": "旧版归属开发"}
                ]
              }
            }
        """.trimIndent()
        val response = CenterResponse.parse(json)
        assertNotNull(response)
        val parsed = response!!
        assertNull(parsed.pendingWx)
        assertNull(parsed.pendingWxMask)
        assertNull(parsed.pendingDeveloper)
        assertNotNull(parsed.archive)
        assertNull(parsed.archive!!.hisDevelopName)
        assertEquals(1, parsed.archive!!.seats.size)
        assertEquals("旧版归属开发", parsed.archive!!.seats[0].name)
    }

    @Test
    fun `blank new string fields normalize to null`() {
        val json = """
            {
              "action": "show_hint",
              "request_id": "req-blank-1",
              "hint": "空串兼容",
              "pending_wx": "",
              "pending_wx_mask": "   ",
              "pending_developer": "",
              "archive": {
                "customer_no": "261200000003",
                "name": "空串顾客",
                "available_points": "",
                "his_bound": true,
                "his_develop_name": ""
              }
            }
        """.trimIndent()
        val parsed = CenterResponse.parse(json)!!
        assertNull(parsed.pendingWx)
        assertNull(parsed.pendingWxMask)
        assertNull(parsed.pendingDeveloper)
        assertNull(parsed.archive!!.hisDevelopName)
        assertEquals("0", parsed.archive!!.availablePoints)
    }

    // ------------------------------------------------------------ 补录按钮展示纯逻辑

    @Test
    fun `supplement wx only shows mask and never renders sentinel`() {
        val response = CenterResponse(
            action = CenterAction.SHOW_HINT,
            hint = "请补录微信号",
            candidates = emptyList(),
            requestId = "req-wx-ui-1",
            pendingWx = "session_cached",
            pendingWxMask = "wxid****89ab",
        )
        assertEquals("wxid****89ab", SupplementWxUi.displayMask(response))
        assertFalse(SupplementWxUi.displayMask(response)!!.contains("session_cached"))
        assertEquals("session_cached", SupplementWxUi.feedbackWx(response))

        // 缺少 pending_wx_mask 时绝不能把哨兵值当文案展示。
        assertNull(SupplementWxUi.displayMask(response.copy(pendingWxMask = null)))
        assertNull(SupplementWxUi.displayMask(response.copy(pendingWxMask = "session_cached")))
        // 不存在 pending_wx 时即便有 mask 也不展示按钮。
        assertNull(SupplementWxUi.displayMask(response.copy(pendingWx = null)))
        assertNull(SupplementWxUi.feedbackWx(response.copy(pendingWx = null)))
    }

    @Test
    fun `supplement developer extracts only displayable pending developer`() {
        val response = CenterResponse(
            action = CenterAction.SHOW_HINT,
            hint = "请补录岚时开发人",
            candidates = emptyList(),
            requestId = "req-dev-ui-1",
            pendingDeveloper = "测试员工",
        )
        assertEquals("测试员工", SupplementDeveloperUi.displayName(response))
        assertEquals("测试员工", SupplementDeveloperUi.displayName(response.copy(pendingDeveloper = " 测试员工 ")))
        assertNull(SupplementDeveloperUi.displayName(response.copy(pendingDeveloper = null)))
        assertNull(SupplementDeveloperUi.displayName(response.copy(pendingDeveloper = "  ")))
        assertNull(SupplementDeveloperUi.displayName(response.copy(pendingDeveloper = "session_cached")))
    }

    @Test
    fun `supplement phone never turns sentinel into mask text`() {
        val sentinelOnly = CenterResponse(
            action = CenterAction.SHOW_HINT,
            hint = "请补录手机号",
            candidates = emptyList(),
            requestId = "req-phone-ui-1",
            pendingPhone = "session_cached",
            pendingMask = null,
        )
        assertNull(SupplementPhoneUi.displayMask(sentinelOnly))
        assertEquals("session_cached", SupplementPhoneUi.feedbackPhone(sentinelOnly))

        val masked = sentinelOnly.copy(pendingMask = "138****5678")
        assertEquals("138****5678", SupplementPhoneUi.displayMask(masked))
        assertFalse(SupplementPhoneUi.displayMask(masked)!!.contains("session_cached"))

        val sentinelMask = sentinelOnly.copy(pendingMask = "session_cached")
        assertNull(SupplementPhoneUi.displayMask(sentinelMask))
    }

    // ------------------------------------------------------------ 反馈序列化契约

    @Test
    fun `supplement wx feedback carries required contract fields`() {
        val feedback = CandidateFeedback(
            requestId = "req-wx-fb-1",
            serviceAccountId = "svc_test",
            deviceId = "dev_test",
            title = "来源会话",
            label = "supplement_his_wx",
            candidateIndex = 0,
            accepted = true,
            ts = 1_764_065_400_000L,
            event = "supplement_his_wx",
            linkedTitle = "来源会话",
            contactWechatId = "session_cached",
            wechatId = "kf_wx_test",
            selfNickname = "测试顾问",
        )
        val json = JSONObject(feedback.toJson())
        assertEquals("supplement_his_wx", json.getString("event"))
        assertEquals("来源会话", json.getString("title"))
        assertEquals("来源会话", json.getString("linked_title"))
        assertEquals("session_cached", json.getString("contact_wechat_id"))
        assertEquals("kf_wx_test", json.getString("wechat_id"))
        assertEquals("测试顾问", json.getString("self_nickname"))
        assertEquals("svc_test", json.getString("service_account_id"))
        assertEquals("dev_test", json.getString("device_id"))
        assertEquals("req-wx-fb-1", json.getString("request_id"))
        assertTrue(json.isNull("phone"))
    }

    @Test
    fun `supplement developer feedback carries required contract fields`() {
        val feedback = CandidateFeedback(
            requestId = "req-dev-fb-1",
            serviceAccountId = "svc_test",
            deviceId = "dev_test",
            title = "来源会话",
            label = "supplement_his_developer",
            candidateIndex = 0,
            accepted = true,
            ts = 1_764_065_400_100L,
            event = "supplement_his_developer",
            linkedTitle = "来源会话",
            contactWechatId = "wxid_sim_001",
            wechatId = "kf_wx_test",
            selfNickname = "测试顾问",
        )
        val json = JSONObject(feedback.toJson())
        assertEquals("supplement_his_developer", json.getString("event"))
        assertEquals("来源会话", json.getString("title"))
        assertEquals("来源会话", json.getString("linked_title"))
        assertEquals("wxid_sim_001", json.getString("contact_wechat_id"))
        assertEquals("kf_wx_test", json.getString("wechat_id"))
        assertEquals("测试顾问", json.getString("self_nickname"))
        assertEquals("svc_test", json.getString("service_account_id"))
        assertEquals("dev_test", json.getString("device_id"))
        assertEquals("req-dev-fb-1", json.getString("request_id"))
        assertTrue(json.isNull("phone"))
    }
}
