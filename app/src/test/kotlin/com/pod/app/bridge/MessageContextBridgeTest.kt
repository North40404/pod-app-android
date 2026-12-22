package com.pod.app.bridge

import com.pod.core.FfiAttachmentInfo
import com.pod.core.FfiMemberRef
import com.pod.core.FfiMessageContextWindow
import com.pod.core.FfiMessageSender
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** FFI19 bridge 契约：replyToSeq / FfiContextMessage / FfiMessageContextWindow 全字段映射。 */
class MessageContextBridgeTest {

    @Test
    fun `ffi message replyToSeq roundtrips bridge and notification input`() {
        val ffi = ffiMessage(
            messageId = "m9",
            seq = 9L,
            replyToId = "m1",
            replyToSeq = 3L,
        )
        val bridge = ffi.toBridge()
        assertEquals("m1", bridge.replyToId)
        assertEquals(3L, bridge.replyToSeq)
        val notificationFfi = bridge.toFfiNotificationMessage()
        assertEquals("m1", notificationFfi.replyToId)
        assertEquals(3L, notificationFfi.replyToSeq)
    }

    @Test
    fun `context window maps all transient fields including reply pointer`() {
        val ffi = FfiMessageContextWindow(
            messages = listOf(
                ffiContextMessage(
                    messageId = "ctx-1",
                    conversationId = "c1",
                    seq = 7L,
                    atMs = 1_700_000_000_000L,
                    sender = FfiMessageSender(kind = "account", id = "acc1", name = "我"),
                    text = "上下文",
                    attachments = listOf(
                        FfiAttachmentInfo(
                            fileId = "f1",
                            kind = "chat",
                            name = "x.png",
                            mime = "image/png",
                            size = 3L,
                            durationMs = null,
                        ),
                    ),
                    mentions = listOf(FfiMemberRef(kind = "agent", id = "a1", name = "小助手")),
                    isMine = true,
                    replyToId = "m1",
                    replyToSeq = 2L,
                ),
            ),
            targetFound = true,
            afterLoaded = false,
            afterErrorCode = "transport.timeout",
        )
        val window = ffi.toBridge()
        assertEquals(true, window.targetFound)
        assertEquals(false, window.afterLoaded)
        assertEquals("transport.timeout", window.afterErrorCode)
        val message = window.messages.single()
        assertEquals("ctx-1", message.messageId)
        assertEquals("c1", message.conversationId)
        assertEquals(7L, message.seq)
        assertEquals(1_700_000_000_000L, message.atMs)
        assertEquals(SenderKind.ACCOUNT, message.sender.kind)
        assertEquals("acc1", message.sender.id)
        assertEquals("我", message.sender.displayName)
        assertEquals("上下文", message.text)
        assertEquals("x.png", message.attachments.single().name)
        assertEquals("a1", message.mentions.single().id)
        assertEquals(true, message.isMine)
        assertEquals("m1", message.replyToId)
        assertEquals(2L, message.replyToSeq)
    }

    @Test
    fun `empty context window maps target missing with null after code`() {
        val window = FfiMessageContextWindow(emptyList(), targetFound = false, afterLoaded = false, afterErrorCode = null).toBridge()
        assertEquals(false, window.targetFound)
        assertEquals(false, window.afterLoaded)
        assertNull(window.afterErrorCode)
        assertEquals(emptyList(), window.messages)
    }
}
