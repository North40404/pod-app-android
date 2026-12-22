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
    fun `notification host resources format correctly after H2 core copy move`() {
        assertEquals(
            "3 条未读",
            uiText(R.string.notification_unread_count, 3).resolveForTest(),
        )
        // 消息标题/正文/设备请求文案已归 core NotificationGate；这里只保留 host 展示资源。
        for (id in listOf(
            R.string.notification_channel_name,
            R.string.notification_channel_description,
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
