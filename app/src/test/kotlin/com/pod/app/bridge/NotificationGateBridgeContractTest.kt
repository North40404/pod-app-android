package com.pod.app.bridge

import com.pod.core.FfiNotificationAction
import com.pod.core.FfiNotificationContent
import com.pod.core.FfiNotificationConversation
import com.pod.core.FfiNotificationHost
import com.pod.core.FfiNotificationInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** H2 / FFI18 bridge contract：NotificationGate 输入/输出和 host/meta/action 的全字段映射。 */
class NotificationGateBridgeContractTest {

    private fun message(): Message = Message(
        rowId = 7L,
        conversationId = "c9",
        messageId = "m-9",
        clientMsgId = "cm-9",
        seq = 12L,
        atMs = 1_700_000_000_123L,
        sender = MessageSender(kind = SenderKind.AGENT, id = "a1", displayName = "小助手"),
        text = "你好，Pod",
        state = MessageState.SYNCED,
        isMine = false,
        attachments = listOf(AttachmentInfo(fileId = "f1", kind = "chat", name = "photo.jpg", mime = "image/jpeg", size = 9L)),
        mentions = emptyList(),
        replyToId = "m-1",
        replyToSeq = 11L,
    )

    private val conversation = NotificationGateConversation(
        isGroup = true,
        title = "三人小组",
        unreadCount = 5L,
        muted = true,
    )

    private val host = NotificationGateHost(
        authenticated = true,
        notificationsEnabled = true,
        systemEnabled = false,
        appVisible = true,
        activeConversationId = "c9",
    )

    @Test
    fun `message appended maps bridge message replay and conversation to generated input`() {
        val mapped = NotificationGateInput.MessageAppended(message(), replay = true, conversation = conversation).toFfi()
        val ffi = assertIs<FfiNotificationInput.MessageAppended>(mapped)
        assertEquals(7L, ffi.message.rowId)
        assertEquals("c9", ffi.message.conversationId)
        assertEquals("m-9", ffi.message.messageId)
        assertEquals("cm-9", ffi.message.clientMsgId)
        assertEquals(12L, ffi.message.seq)
        assertEquals(1_700_000_000_123L, ffi.message.atMs)
        assertEquals("agent", ffi.message.sender.kind)
        assertEquals("a1", ffi.message.sender.id)
        assertEquals("小助手", ffi.message.sender.name)
        assertEquals("你好，Pod", ffi.message.text)
        assertEquals("synced", ffi.message.state)
        assertEquals(false, ffi.message.isMine)
        assertEquals(listOf("photo.jpg"), ffi.message.attachments.map { it.name })
        assertEquals("m-1", ffi.message.replyToId)
        assertEquals(11L, ffi.message.replyToSeq, "FFI19 pointer 进 FfiNotificationInput 但 gate 不读取")
        assertEquals(true, ffi.replay)
        assertEquals(FfiNotificationConversation(isGroup = true, title = "三人小组", unreadCount = 5L, muted = true), ffi.conversation)
    }

    @Test
    fun `device request read updated and reset map all fields exactly`() {
        val device = assertIs<FfiNotificationInput.DeviceRequest>(
            NotificationGateInput.DeviceRequest(event = "created", requestId = "dr-1", serverTimeMs = 42L).toFfi(),
        )
        assertEquals("created", device.event)
        assertEquals("dr-1", device.requestId)
        assertEquals(42L, device.serverTimeMs)

        val read = assertIs<FfiNotificationInput.ReadUpdated>(
            NotificationGateInput.ReadUpdated(conversationId = "c1", readSeq = 9L, peer = true).toFfi(),
        )
        assertEquals("c1", read.conversationId)
        assertEquals(9L, read.readSeq)
        assertEquals(true, read.peer)

        assertIs<FfiNotificationInput.Reset>(NotificationGateInput.Reset.toFfi())
    }

    @Test
    fun `host flags and all nullable active conversation mapping`() {
        val ffi = host.toFfi()
        assertEquals(true, ffi.authenticated)
        assertEquals(true, ffi.notificationsEnabled)
        assertEquals(false, ffi.systemEnabled)
        assertEquals(true, ffi.appVisible)
        assertEquals("c9", ffi.activeConversationId)
        assertNull(host.copy(activeConversationId = null).toFfi().activeConversationId)
        assertEquals(false, host.copy(authenticated = false).toFfi().authenticated)
    }

    @Test
    fun `generated action variants map to bridge None Show Cancel`() {
        assertEquals(NotificationGateAction.None, FfiNotificationAction.None.toBridge())
        val content = FfiNotificationContent(
            conversationId = "c9",
            title = "三人小组",
            body = "Alice：你好",
            unreadCount = 6L,
            whenMs = 123L,
        )
        val show = FfiNotificationAction.Show(content).toBridge()
        assertEquals(
            NotificationGateAction.Show(
                NotificationGateContent("c9", "三人小组", "Alice：你好", 6L, 123L),
            ),
            show,
        )
        assertEquals(
            NotificationGateAction.Cancel("c9"),
            FfiNotificationAction.Cancel("c9").toBridge(),
        )
    }

    @Test
    fun `conversation summary meta uses type for isGroup and preserves raw title flags`() {
        val group = ConversationSummary(
            conversationId = "g1",
            type = ConversationType.GROUP,
            title = " 原始标题 ",
            unreadCount = 3,
            muted = true,
        ).toNotificationGateConversation()
        assertEquals(NotificationGateConversation(isGroup = true, title = " 原始标题 ", unreadCount = 3L, muted = true), group)
        val dm = ConversationSummary(conversationId = "c1", type = ConversationType.DM_AGENT, title = "", unreadCount = -2).toNotificationGateConversation()
        assertEquals(NotificationGateConversation(isGroup = false, title = "", unreadCount = -2L, muted = false), dm)
        assertEquals(false, EmptyNotificationGateConversation.isGroup)
        assertEquals("", EmptyNotificationGateConversation.title)
        assertEquals(0L, EmptyNotificationGateConversation.unreadCount)
        assertTrue(!EmptyNotificationGateConversation.muted)
    }
}
