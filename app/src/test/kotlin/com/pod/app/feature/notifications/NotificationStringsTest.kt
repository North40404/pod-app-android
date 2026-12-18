package com.pod.app.feature.notifications

import com.pod.app.R
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.resolveForTest
import com.pod.app.ui.text.uiText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 通知/根提示文案资源自检（格式参数可解析、非空；资源存在性由 `UiMessageTest` 全量兜底）。 */
class NotificationStringsTest {

    @Test
    fun `notification copy resources format correctly`() {
        assertEquals(
            "[附件] photo.jpg",
            uiText(R.string.notification_body_attachment_single, "photo.jpg").resolveForTest(),
        )
        assertEquals(
            "[附件] report.pdf 等 2 个文件",
            uiText(R.string.notification_body_attachment_multiple, "report.pdf", 2).resolveForTest(),
        )
        assertEquals(
            "3 条未读",
            uiText(R.string.notification_unread_count, 3).resolveForTest(),
        )
        for (id in listOf(
            R.string.notification_channel_name,
            R.string.notification_channel_description,
            R.string.notification_fallback_title,
            R.string.notification_sender_fallback_account,
            R.string.notification_sender_fallback_agent,
            R.string.notification_sender_fallback_system,
            R.string.notification_body_empty,
            R.string.notification_attachment_unnamed,
            R.string.notification_public_title,
            R.string.notification_public_body,
            R.string.notification_test_title,
            R.string.notification_test_body,
        )) {
            assertTrue(uiText(id).resolveForTest().isNotBlank(), "资源文案不应为空：$id")
        }
    }

    @Test
    fun `root and drive shell strings are present`() {
        assertEquals(
            "登录状态已失效：原因",
            uiText(R.string.shell_auth_notice, UiMessage.Raw("原因")).resolveForTest(),
        )
        assertEquals(
            "服务器已切换，请重新登录；如需其它账号请先清空本机数据",
            uiText(R.string.shell_server_switched_notice).resolveForTest(),
        )
        assertTrue(uiText(R.string.drive_empty_title).resolveForTest().isNotBlank())
        assertTrue(uiText(R.string.drive_empty_hint).resolveForTest().contains("1.0"))
        assertTrue(uiText(R.string.settings_notifications_hint).resolveForTest().contains("FCM"))
    }
}
