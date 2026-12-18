package com.pod.app.feature.notifications

import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.SenderKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 通知判定/内容构建纯函数单测（NOTIF-1 + 已拍板决定）。 */
class NotificationPolicyTest {

    private val meta = NotificationPolicy.ConversationMeta(
        conversationId = "c1",
        title = "小助手",
        unreadCount = 2,
        muted = false,
    )

    private fun event(
        message: com.pod.app.bridge.Message = testMessage(),
        replay: Boolean = false,
    ) = CoreEvent.MessageAppended(message = message, replay = replay)

    @Test
    fun `eligible only for live incoming synced non-system messages`() {
        assertTrue(NotificationPolicy.isEligible(event()))
        // 回放/补拉/重连回放：不通知
        assertFalse(NotificationPolicy.isEligible(event(replay = true)))
        // 自己发的消息（含其它设备同账号）：不通知
        assertFalse(NotificationPolicy.isEligible(event(testMessage(isMine = true))))
        // 未结算/失败/放弃：不通知
        assertFalse(NotificationPolicy.isEligible(event(testMessage(state = MessageState.PENDING))))
        assertFalse(NotificationPolicy.isEligible(event(testMessage(state = MessageState.FAILED))))
        assertFalse(NotificationPolicy.isEligible(event(testMessage(state = MessageState.ABANDONED))))
        // seq=0（未确认）：不通知
        assertFalse(NotificationPolicy.isEligible(event(testMessage(seq = 0L))))
        // 系统消息：不通知
        assertFalse(
            NotificationPolicy.isEligible(event(testMessage(senderKind = SenderKind.SYSTEM))),
        )
        // 对方账号 / 自己的 agent 都算 incoming：通知
        assertTrue(NotificationPolicy.isEligible(event(testMessage(senderKind = SenderKind.ACCOUNT))))
        assertTrue(NotificationPolicy.isEligible(event(testMessage(conversationId = "c2"))))
    }

    @Test
    fun `foreground suppression only for the conversation being viewed`() {
        // 应用可见 + 正在看该会话 → 抑制
        assertTrue(NotificationPolicy.isSuppressedByForeground(true, "c1", "c1"))
        // 应用可见 + 在其它 Tab / 没开聊天 → 不抑制（通知）
        assertFalse(NotificationPolicy.isSuppressedByForeground(true, null, "c1"))
        assertFalse(NotificationPolicy.isSuppressedByForeground(true, "c2", "c1"))
        assertFalse(NotificationPolicy.isSuppressedByForeground(true, "", "c1"))
        // 后台：即使 openChatId 仍指向该会话也通知（回到前台后才已读）
        assertFalse(NotificationPolicy.isSuppressedByForeground(false, "c1", "c1"))
    }

    @Test
    fun `shouldNotify respects switch system state muted and foreground`() {
        fun check(
            enabled: Boolean = true,
            system: Boolean = true,
            meta: NotificationPolicy.ConversationMeta? = this.meta,
            visible: Boolean = false,
            active: String? = null,
        ) = NotificationPolicy.shouldNotify(
            conversationId = "c1",
            meta = meta,
            appVisible = visible,
            activeConversationId = active,
            notificationsEnabled = enabled,
            systemEnabled = system,
        )

        assertTrue(check())
        assertFalse(check(enabled = false), "通知开关关闭不通知")
        assertFalse(check(system = false), "系统通知不可用不通知")
        assertFalse(check(meta = meta.copy(muted = true)), "muted 会话不通知")
        assertFalse(check(visible = true, active = "c1"), "正在查看该会话不通知")
        assertTrue(check(visible = true, active = "c2"), "可见但看的是别的会话 → 通知")
        assertTrue(check(visible = true, active = null), "可见但在其它 Tab → 通知")
        assertTrue(check(visible = false, active = "c1"), "后台 → 通知")
        assertTrue(check(meta = null), "标题缓存缺失不影响通知")
    }

    @Test
    fun `notification key prefers messageId and falls back to seq`() {
        assertEquals("id:m1", NotificationPolicy.notificationKey(testMessage(messageId = "m1")))
        assertEquals("seq:46", NotificationPolicy.notificationKey(testMessage(messageId = null)))
        assertEquals("seq:46", NotificationPolicy.notificationKey(testMessage(messageId = "  ")))
    }

    @Test
    fun `summarize collapses whitespace and truncates`() {
        assertEquals("第一行 第二行", NotificationPolicy.summarize("  第一行\n\n第二行  "))
        assertEquals("", NotificationPolicy.summarize("   \n  "))
        val long = "字".repeat(NotificationPolicy.MAX_BODY_CHARS + 10)
        val summary = NotificationPolicy.summarize(long)
        assertEquals(NotificationPolicy.MAX_BODY_CHARS + 1, summary.length)
        assertTrue(summary.endsWith("…"))
        assertEquals("短消息", NotificationPolicy.summarize("短消息"))
    }

    @Test
    fun `buildContent uses conversation title sender fallback and body rules`() {
        val content = NotificationPolicy.buildContent(testMessage(), meta, TestNotificationCopy)
        assertEquals("小助手", content.title)
        assertEquals("你好，Pod", content.body)
        assertEquals(3, content.unreadCount, "缓存未读 2 + 本条 1")
        assertEquals(1_700_000_000_000L, content.whenMs)

        // 会话标题缺失 → 发送者展示名。
        val noTitle = NotificationPolicy.buildContent(
            testMessage(senderName = "林小满", senderKind = SenderKind.ACCOUNT),
            meta.copy(title = ""),
            TestNotificationCopy,
        )
        assertEquals("林小满", noTitle.title)

        // 发送者也无名字 → 类型兜底。
        val noSender = NotificationPolicy.buildContent(
            testMessage(senderName = null, senderKind = SenderKind.AGENT),
            null,
            TestNotificationCopy,
        )
        assertEquals("Agent", noSender.title)
        assertEquals(1, noSender.unreadCount)

        // 多行正文折叠为单行摘要。
        val multiLine = NotificationPolicy.buildContent(
            testMessage(text = "第一行\n第二行"),
            meta,
            TestNotificationCopy,
        )
        assertEquals("第一行 第二行", multiLine.body)

        // 超长正文截断加省略号。
        val long = NotificationPolicy.buildContent(
            testMessage(text = "长".repeat(NotificationPolicy.MAX_BODY_CHARS + 20)),
            meta,
            TestNotificationCopy,
        )
        assertTrue(long.body.endsWith("…"))
        assertEquals(NotificationPolicy.MAX_BODY_CHARS + 1, long.body.length)
    }

    @Test
    fun `buildContent attachment-only and empty bodies`() {
        val one = NotificationPolicy.buildContent(
            testMessage(
                text = "",
                attachments = listOf(
                    AttachmentInfo(
                        fileId = "0123456789abcdef0123456789abcdef",
                        kind = "chat",
                        name = "photo.jpg",
                        mime = "image/jpeg",
                        size = 1024L,
                    ),
                ),
            ),
            meta,
            TestNotificationCopy,
        )
        assertEquals("[附件] photo.jpg", one.body)

        val multi = NotificationPolicy.buildContent(
            testMessage(
                text = "",
                attachments = listOf(
                    AttachmentInfo(
                        fileId = "0123456789abcdef0123456789abcdef",
                        kind = "chat",
                        name = "report.pdf",
                        mime = "application/pdf",
                        size = 2048L,
                    ),
                    AttachmentInfo(
                        fileId = "fedcba9876543210fedcba9876543210",
                        kind = "chat",
                        name = "photo.jpg",
                        mime = "image/jpeg",
                        size = 1024L,
                    ),
                ),
            ),
            meta,
            TestNotificationCopy,
        )
        assertEquals("[附件] report.pdf 等 2 个文件", multi.body)

        // 正文优先于附件名。
        val both = NotificationPolicy.buildContent(
            testMessage(
                text = "看这个",
                attachments = listOf(
                    AttachmentInfo(
                        fileId = "0123456789abcdef0123456789abcdef",
                        kind = "chat",
                        name = "photo.jpg",
                        mime = "image/jpeg",
                        size = 1024L,
                    ),
                ),
            ),
            meta,
            TestNotificationCopy,
        )
        assertEquals("看这个", both.body)

        // 正文与附件都为空 → 兜底。
        val empty = NotificationPolicy.buildContent(testMessage(text = ""), meta, TestNotificationCopy)
        assertEquals("收到一条新消息", empty.body)

        // 附件名为空 → 文案依赖兜底（Android copy 用“未命名文件”）。
        val unnamed = NotificationPolicy.buildContent(
            testMessage(
                text = "",
                attachments = listOf(
                    AttachmentInfo(
                        fileId = "0123456789abcdef0123456789abcdef",
                        kind = "chat",
                        name = "",
                        mime = "application/octet-stream",
                        size = 1L,
                    ),
                ),
            ),
            meta,
            TestNotificationCopy,
        )
        assertEquals("[附件] 未命名文件", unnamed.body)
    }
}
