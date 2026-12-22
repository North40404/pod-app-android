package com.pod.app.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** FFI19 Fake 镜像：pin/mute setter 事件顺序、单调 token、幂等；reply pointer 校验 + replyToSeq。 */
class FakeConversationPreferenceTest {

    @Test
    fun `pin setter is monotonic idempotent and emits pref then ConversationsChanged`() = runBlocking {
        val client = FakePodCoreClient()
        val recorder = CoreEventRecorder(client)
        try {
            client.start()
            recorder.clear()
            val before = client.conversations().first { it.conversationId == "c1" }
            client.setConversationPinned("c1", true, atMs = 100L)
            val first = client.conversations().first { it.conversationId == "c1" }
            assertEquals(100L, first.pinnedAt)
            assertEquals(before.unreadCount, first.unreadCount)
            assertEquals(before.readSeq, first.readSeq)
            assertEquals(before.lastMessageAt, first.lastMessageAt)
            val events1 = recorder.events.drop(recorder.events.indexOfFirst { it is CoreEvent.ConversationPreferenceChanged })
            val pref1 = events1.first()
            assertTrue(pref1 is CoreEvent.ConversationPreferenceChanged && pref1.pinnedAt == 100L && !pref1.muted)
            assertTrue(events1.drop(1).first() is CoreEvent.ConversationsChanged, "pref 必须先于 ConversationsChanged")

            // 已 pinned 再 true：保持 token，不 bump；仍发 pref+changed。
            recorder.clear()
            client.setConversationPinned("c1", true, atMs = 9_999L)
            assertEquals(100L, client.conversations().first { it.conversationId == "c1" }.pinnedAt)
            assertTrue(recorder.events.any { it is CoreEvent.ConversationPreferenceChanged })
            assertTrue(recorder.events.any { it is CoreEvent.ConversationsChanged })

            // 新 pin 严格最前：c2 atMs=50 → max(50, 100+1)=101，canonical 排 c1 前。
            client.setConversationPinned("c2", true, atMs = 50L)
            assertEquals(101L, client.conversations().first { it.conversationId == "c2" }.pinnedAt)
            assertEquals(listOf("c2", "c1"), client.conversations().map { it.conversationId })

            // unpin：回 unpinned 组按 core time；其它字段保持不变。
            val c1BeforeUnpin = client.conversations().first { it.conversationId == "c1" }
            client.setConversationPinned("c1", false, atMs = 0L)
            val c1After = client.conversations().first { it.conversationId == "c1" }
            assertNull(c1After.pinnedAt)
            assertEquals(c1BeforeUnpin.unreadCount, c1After.unreadCount)
            assertEquals(c1BeforeUnpin.muted, c1After.muted)
            assertEquals(c1BeforeUnpin.lastMessageAt, c1After.lastMessageAt)
        } finally {
            recorder.close()
            client.stop()
        }
    }

    @Test
    fun `mute setter is idempotent and leaves unread and pinned untouched`() = runBlocking {
        val client = FakePodCoreClient()
        val recorder = CoreEventRecorder(client)
        try {
            client.start()
            client.setConversationPinned("c1", true, atMs = 10L)
            recorder.clear()
            val before = client.conversations().first { it.conversationId == "c1" }
            client.setConversationMuted("c1", true)
            val muted = client.conversations().first { it.conversationId == "c1" }
            assertTrue(muted.muted)
            assertEquals(before.pinnedAt, muted.pinnedAt)
            assertEquals(before.unreadCount, muted.unreadCount)
            assertEquals(before.readSeq, muted.readSeq)
            assertEquals(before.lastMessageAt, muted.lastMessageAt)
            assertTrue(recorder.events.first() is CoreEvent.ConversationPreferenceChanged)
            val pref = recorder.events.first() as CoreEvent.ConversationPreferenceChanged
            assertEquals(true, pref.muted)
            assertEquals(10L, pref.pinnedAt)
            assertTrue(recorder.events.getOrNull(1) is CoreEvent.ConversationsChanged)

            recorder.clear()
            client.setConversationMuted("c1", true)
            assertTrue(recorder.events.any { it is CoreEvent.ConversationPreferenceChanged }, "幂等同值也发 pref")
            assertTrue(recorder.events.any { it is CoreEvent.ConversationsChanged })
            client.setConversationMuted("c1", false)
            val afterUnmute = client.conversations().first { it.conversationId == "c1" }
            assertEquals(10L, afterUnmute.pinnedAt, "mute 不改 pinned_at")
            assertTrue(!afterUnmute.muted)

            // PodSystem 无 core 行：setter 必须 NotFound（不是成功/不是静默）。
            val pod = assertFailsWith<CoreException> { client.setConversationMuted("pod_system", true) }
            assertEquals(CoreErrorCodes.CONVERSATION_NOT_FOUND, (pod.failure as CoreFailure.Protocol).code)
        } finally {
            recorder.close()
            client.stop()
        }
    }

    @Test
    fun `send reply pointer stores replyToSeq validates target and preserves on retry`() = runBlocking {
        val client = FakePodCoreClient()
        try {
            client.start()
            val target = client.messagesLatest("c1", 200).messages.first { it.seq == 1L }
            val sent = client.sendText(
                conversationId = "c1",
                text = "引用回复",
                clientMsgId = "quote-send-1",
                replyToMessageId = target.messageId,
            )
            assertEquals(target.messageId, sent.replyToId)
            assertEquals(target.seq, sent.replyToSeq)
            val row = client.messagesLatest("c1", 200).messages.single { it.clientMsgId == "quote-send-1" }
            assertEquals(target.messageId, row.replyToId)
            assertEquals(target.seq, row.replyToSeq)

            val beforeCount = client.messagesLatest("c1", 200).messages.size
            val missing = assertFailsWith<CoreException> {
                client.sendText("c1", "bad reply", "quote-bad-1", replyToMessageId = "no-such-message")
            }
            assertEquals(CoreErrorCodes.INVALID_REPLY, (missing.failure as CoreFailure.Protocol).code)
            assertEquals(beforeCount, client.messagesLatest("c1", 200).messages.size, "invalid_reply 不写 optimistic/outbox")

            // 跨会话目标（c2 的 messageId）同样 invalid_reply。
            val c2 = client.messagesLatest("c2", 200).messages.first { it.messageId != null }
            val wrongConv = assertFailsWith<CoreException> {
                client.sendText("c1", "wrong conv", "quote-bad-2", replyToMessageId = c2.messageId)
            }
            assertEquals(CoreErrorCodes.INVALID_REPLY, (wrongConv.failure as CoreFailure.Protocol).code)

            // 失败行重试：持久 pointer 保留（retry 不带 reply id 参数）。
            client.failNextSend = CoreFailure.Transport(TransportKind.TIMEOUT, "timeout", true)
            val failed = runCatching {
                client.sendText("c1", "will retry", "quote-retry-1", replyToMessageId = target.messageId)
            }.exceptionOrNull()
            assertTrue(failed is CoreException)
            val failedRow = client.messagesLatest("c1", 200).messages.single { it.clientMsgId == "quote-retry-1" }
            assertEquals(target.messageId, failedRow.replyToId)
            assertEquals(target.seq, failedRow.replyToSeq)
            val retried = client.retrySend("quote-retry-1")
            assertEquals(target.messageId, retried.replyToId)
            assertEquals(target.seq, retried.replyToSeq)
            assertEquals(MessageState.SYNCED, retried.state)
        } finally {
            client.stop()
        }
    }

    @Test
    fun `fake readMessageContext before and after limits plus after partial hook`() = runBlocking {
        val client = FakePodCoreClient()
        try {
            client.start()
            repeat(10) { client.simulateIncomingMessage("c1", "seed-$it") }
            val all = client.messagesLatest("c1", 200).messages
            val target = all.first { it.seq == 1L }
            val window = client.readMessageContext("c1", target.messageId!!, target.seq, 5)
            assertTrue(window.targetFound)
            assertTrue(window.afterLoaded)
            assertEquals((1L..6L).toList(), window.messages.map { it.seq }, "before=T+1 取目标；after=T limit5 取 seq2..6")
            assertEquals(1, client.readMessageContextCalls.size)

            client.failReadMessageContextAfter = CoreFailure.Transport(TransportKind.TIMEOUT, "t", true)
            val partial = client.readMessageContext("c1", target.messageId!!, target.seq, 5)
            assertTrue(partial.targetFound)
            assertEquals(false, partial.afterLoaded)
            assertEquals("transport.timeout", partial.afterErrorCode)
            assertTrue(partial.messages.all { it.seq <= target.seq })

            val missing = client.readMessageContext("c1", "missing-id", 1L, 5)
            assertEquals(false, missing.targetFound)
            assertTrue(missing.messages.isEmpty())
            assertEquals(3, client.readMessageContextCalls.size, "missing 也记录一次只读调用")
        } finally {
            client.stop()
        }
    }
}
