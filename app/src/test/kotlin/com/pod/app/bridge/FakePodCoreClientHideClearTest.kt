package com.pod.app.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * FakePodCoreClient 的隐藏/清空本机语义（docs/pod-app/modules/sync-conversations.md §4.1/§4.2）：
 * - hidden 只影响可见列表，保留摘要/历史/未读/游标；隐藏列表仅在显式查询时可见；
 * - 新尾消息（simulateIncomingMessage）会解除隐藏；
 * - 清空单会话/全部只清本机消息、预览、未读，保留会话/水位/隐藏状态、服务端不动。
 */
class FakePodCoreClientHideClearTest {

    private val now = 1_766_000_000_000L

    private fun fake(): FakePodCoreClient = FakePodCoreClient(FakePodCoreConfig(now = { now }))

    @Test
    fun hideOnlyFiltersVisibleListAndUnhideRestores() = runBlocking {
        val client = fake()
        val recorder = CoreEventRecorder(client)
        try {
            client.start()
            recorder.clear()
            val before = client.conversations().single { it.conversationId == "c1" }
            assertEquals(listOf("c1", "c2"), client.conversations().map { it.conversationId })

            client.hideConversation("c1", now)
            assertEquals(listOf("c2"), client.conversations().map { it.conversationId })
            // H4 hidden_at 分区：visible 全在前，随后 hidden（不可越过 hidden_at）。
            assertEquals(
                listOf("c2", "c1"),
                client.conversationsIncludingHidden().map { it.conversationId },
            )
            assertEquals(
                before,
                client.conversationsIncludingHidden().single { it.conversationId == "c1" },
                "隐藏不得改摘要/未读/游标/预览",
            )
            assertEquals(1, recorder.events.ofType<CoreEvent.ConversationsChanged>().single().count)

            client.unhideConversation("c1")
            assertEquals(listOf("c1", "c2"), client.conversations().map { it.conversationId })
            assertEquals(2, recorder.events.ofType<CoreEvent.ConversationsChanged>().last().count)

            val missing = assertFailsWith<CoreException> { client.hideConversation("c404", now) }
            val protocolFailure = assertIs<CoreFailure.Protocol>(missing.failure)
            assertEquals(CoreErrorCodes.CONVERSATION_NOT_FOUND, protocolFailure.code)
        } finally {
            recorder.close()
            client.stop()
        }
    }

    @Test
    fun newTailMessageUnhidesConversationAndUpdatesPreview() = runBlocking {
        val client = fake()
        val recorder = CoreEventRecorder(client)
        try {
            client.start()
            client.hideConversation("c1", now)
            recorder.clear()

            client.simulateIncomingMessage("c1", "hidden 后又来了新消息")

            val summary = client.conversations().single { it.conversationId == "c1" }
            assertEquals("hidden 后又来了新消息", summary.lastPreview)
            assertTrue(summary.unreadCount > 0, "新尾消息恢复显示且未读保留")
            assertEquals(listOf("c1", "c2"), client.conversations().map { it.conversationId })
            assertTrue(recorder.events.ofType<CoreEvent.ConversationChanged>().any { it.conversation.conversationId == "c1" })
        } finally {
            recorder.close()
            client.stop()
        }
    }

    @Test
    fun clearConversationMessagesClearsOnlyThatConversationLocalWindow() = runBlocking {
        val client = fake()
        val recorder = CoreEventRecorder(client)
        try {
            client.start()
            val before = client.conversations().single { it.conversationId == "c1" }
            val c2Before = client.conversations().single { it.conversationId == "c2" }
            recorder.clear()

            val deleted = client.clearConversationMessages("c1")

            assertEquals(45, deleted)
            assertTrue(client.messagesLatest("c1", 50).messages.isEmpty())
            val after = client.conversations().single { it.conversationId == "c1" }
            assertEquals(before.conversationId, after.conversationId)
            assertEquals(before.lastSeq, after.lastSeq, "lastSeq 保留")
            assertEquals(before.readSeq, after.readSeq, "readSeq 保留")
            assertNull(after.lastPreview)
            assertEquals(0, after.unreadCount)
            assertEquals(c2Before, client.conversations().single { it.conversationId == "c2" })
            assertTrue(recorder.events.ofType<CoreEvent.ConversationsChanged>().isNotEmpty())
            assertEquals(0, client.clearConversationMessages("c1"), "重复清空幂等返回 0")
        } finally {
            recorder.close()
            client.stop()
        }
    }

    @Test
    fun clearAllConversationMessagesKeepsConversationsHiddenFlagsAndWatermarks() = runBlocking {
        val client = fake()
        val recorder = CoreEventRecorder(client)
        try {
            client.start()
            val c1Before = client.conversations().single { it.conversationId == "c1" }
            val c2Before = client.conversations().single { it.conversationId == "c2" }
            client.hideConversation("c2", now)
            recorder.clear()

            val total = client.clearAllConversationMessages()

            assertEquals(54, total, "c1 45 + c2 8 synced + 1 failed")
            assertTrue(client.messagesLatest("c1", 50).messages.isEmpty())
            assertTrue(client.messagesLatest("c2", 50).messages.isEmpty())
            val visible = client.conversations().single { it.conversationId == "c1" }
            assertEquals(c1Before.lastSeq, visible.lastSeq)
            assertEquals(c1Before.readSeq, visible.readSeq)
            assertNull(visible.lastPreview)
            assertEquals(0, visible.unreadCount)
            val hidden = client.conversationsIncludingHidden().single { it.conversationId == "c2" }
            assertEquals(c2Before.lastSeq, hidden.lastSeq)
            assertEquals(c2Before.readSeq, hidden.readSeq)
            assertNull(hidden.lastPreview)
            assertEquals(0, hidden.unreadCount)
            assertFalse(client.conversations().any { it.conversationId == "c2" }, "清空不改隐藏状态")
            assertTrue(recorder.events.ofType<CoreEvent.ConversationsChanged>().isNotEmpty())
            assertEquals(0, client.clearAllConversationMessages(), "重复清空幂等返回 0")
        } finally {
            recorder.close()
            client.stop()
        }
    }

    @Test
    fun hideStateSurvivesLogoutAndWipeClearsIt() = runBlocking {
        val client = fake()
        try {
            client.start()
            client.hideConversation("c1", now)
            client.logout()
            client.autoLogin()
            assertEquals(listOf("c2"), client.conversations().map { it.conversationId })
            assertEquals(2, client.conversationsIncludingHidden().size)
            client.wipe()
            assertTrue(client.conversations().isEmpty())
            assertTrue(client.conversationsIncludingHidden().isEmpty())
        } finally {
            client.stop()
        }
    }
}