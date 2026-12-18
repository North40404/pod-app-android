package com.pod.app.feature.podsystem

import com.pod.app.R
import com.pod.app.feature.notifications.TestNotificationCopy
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.resolveForTest
import com.pod.app.ui.text.uiText
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pod系统 文案/资源自检：标题精确「Pod系统」（无空格、不是「服务器」）、空态「暂无系统通知」、
 * 状态标签（含派生过期）与通知标题/正文。
 */
class PodSystemCopyTest {

    @Test
    fun `title and sender are exactly pod system without space and never server`() {
        assertEquals("Pod系统", PodSystemContract.TITLE)
        assertEquals("Pod系统", PodSystemContract.SENDER_NAME)
        assertEquals("Pod系统", uiText(R.string.pod_system_title).resolveForTest())
        assertEquals("Pod系统", uiText(R.string.pod_system_sender).resolveForTest())
        assertEquals("Pod系统", uiText(R.string.notification_pod_system_title).resolveForTest())
        assertEquals("Pod系统", TestNotificationCopy.podSystemTitle())
        assertTrue("服务器" !in PodSystemContract.TITLE)
        assertTrue("服务器" !in PodSystemContract.SENDER_NAME)
        assertTrue(" " !in PodSystemContract.TITLE)

        assertEquals("暂无系统通知", PodSystemContract.EMPTY_PREVIEW)
        assertEquals("暂无系统通知", uiText(R.string.pod_system_empty_title).resolveForTest())
        assertNull(PodSystemCopy.preview(null, 1_000L))
        assertEquals(
            "有新设备请求待批准，请核对指纹",
            uiText(R.string.notification_pod_system_request_body).resolveForTest(),
        )
        assertEquals(
            "有新设备请求待批准，请核对指纹",
            TestNotificationCopy.podSystemDeviceRequestBody(),
        )
    }

    @Test
    fun `state labels cover all terminal states and derived expiry`() {
        fun entry(state: String, expiresAt: Long = 0L) = PodSystemEntry(
            requestId = "dr1",
            state = state,
            expiresAt = expiresAt,
        )
        assertEquals("待批准", PodSystemCopy.stateLabel(entry("pending"), 1_000L).resolveForTest())
        assertEquals("已批准", PodSystemCopy.stateLabel(entry("approved"), 1_000L).resolveForTest())
        assertEquals("已拒绝", PodSystemCopy.stateLabel(entry("rejected"), 1_000L).resolveForTest())
        assertEquals("已过期", PodSystemCopy.stateLabel(entry("expired"), 1_000L).resolveForTest())
        assertEquals("已作废", PodSystemCopy.stateLabel(entry("invalidated"), 1_000L).resolveForTest())
        assertEquals("已结束", PodSystemCopy.stateLabel(entry("ended"), 1_000L).resolveForTest())
        assertEquals("未知状态", PodSystemCopy.stateLabel(entry(""), 1_000L).resolveForTest())

        // 派生过期：原始 state 仍是 pending，但 now >= expiresAt → 「已过期」。
        val pending = entry("pending", expiresAt = 5_000L)
        assertEquals("待批准", PodSystemCopy.stateLabel(pending, 4_999L).resolveForTest())
        assertEquals("已过期", PodSystemCopy.stateLabel(pending, 5_000L).resolveForTest())

        // 未知 state 原样透传（UiMessage.Raw）。
        val raw = PodSystemCopy.stateLabel(entry("mystery"), 1_000L)
        assertTrue(raw is UiMessage.Raw && raw.text == "mystery")
    }

    @Test
    fun `preview text describes latest activity for each state`() {
        fun entry(state: String, expiresAt: Long = 0L, deviceName: String = "iPad Air") = PodSystemEntry(
            requestId = "dr1",
            state = state,
            expiresAt = expiresAt,
            deviceName = deviceName,
        )
        assertEquals("新设备请求待批准：iPad Air", PodSystemCopy.preview(entry("pending"), 100L))
        assertEquals("已批准新设备：iPad Air", PodSystemCopy.preview(entry("approved"), 100L))
        assertEquals("已拒绝新设备：iPad Air", PodSystemCopy.preview(entry("rejected"), 100L))
        assertEquals("新设备请求已过期：iPad Air", PodSystemCopy.preview(entry("expired"), 100L))
        assertEquals("新设备请求已作废：iPad Air", PodSystemCopy.preview(entry("invalidated"), 100L))
        assertEquals("新设备请求已结束：iPad Air", PodSystemCopy.preview(entry("ended"), 100L))
        assertEquals("新设备请求：iPad Air", PodSystemCopy.preview(entry("mystery"), 100L))
        // 派生过期：pending 且到期 → 已过期预览。
        assertEquals("新设备请求已过期：iPad Air", PodSystemCopy.preview(entry("pending", expiresAt = 100L), 100L))
        // 无设备名 → 未命名设备兜底。
        assertEquals("新设备请求待批准：未命名设备", PodSystemCopy.preview(entry("pending", deviceName = "  "), 100L))
        assertNull(PodSystemCopy.preview(null, 100L))
    }

    @Test
    fun `platform roles and time helpers`() {
        assertEquals("未知平台", PodSystemCopy.platformLabel(null).resolveForTest())
        assertEquals("未知平台", PodSystemCopy.platformLabel("  ").resolveForTest())
        assertEquals("iOS", PodSystemCopy.platformLabel("ios").resolveForTest())
        assertEquals("Windows", PodSystemCopy.platformLabel(" Windows ").resolveForTest())
        assertEquals("Android", PodSystemCopy.platformLabel("android").resolveForTest())
        assertEquals("macOS", PodSystemCopy.platformLabel("macos").resolveForTest())
        assertEquals("Linux", PodSystemCopy.platformLabel("linux").resolveForTest())
        val unknown = PodSystemCopy.platformLabel("plan9")
        assertTrue(unknown is UiMessage.Raw && unknown.text == "plan9")

        assertEquals("app、harness", PodSystemCopy.rolesValue(listOf(" app ", "harness", "", "  "), "、"))
        assertEquals("app", PodSystemCopy.rolesValue(listOf("app"), "、"))
        assertNull(PodSystemCopy.rolesValue(emptyList(), "、"))
        assertNull(PodSystemCopy.rolesValue(listOf("  "), "、"))

        assertEquals("", PodSystemCopy.formatTime(0L))
        assertEquals("", PodSystemCopy.formatTime(-1L))
        assertEquals(
            "2023-11-14 22:13",
            PodSystemCopy.formatTime(1_700_000_000_000L, ZoneId.of("UTC")),
        )
    }

    @Test
    fun `fingerprint warning strings mention blocking and unavailable cases`() {
        val mismatch = uiText(R.string.pod_system_fingerprint_mismatch).resolveForTest()
        assertTrue(mismatch.contains("禁止批准"), "mismatch 文案必须说明禁止批准：$mismatch")
        val unavailable = uiText(R.string.pod_system_fingerprint_unavailable).resolveForTest()
        assertTrue(unavailable.contains("无法在本机重算指纹"))
        val verified = uiText(R.string.pod_system_fingerprint_verified).resolveForTest()
        assertTrue(verified.contains("核对一致"))
        assertEquals(
            "已批准新设备：iPad Air",
            uiText(R.string.pod_system_notice_approved, "iPad Air").resolveForTest(),
        )
        assertEquals(
            "已拒绝新设备：iPad Air",
            uiText(R.string.pod_system_notice_rejected, "iPad Air").resolveForTest(),
        )
    }
}
