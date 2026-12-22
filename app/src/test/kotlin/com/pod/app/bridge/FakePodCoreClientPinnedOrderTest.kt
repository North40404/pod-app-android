package com.pod.app.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking

/**
 * H4：FakePodCoreClient 的 canonical comparator 镜像（测试对 core SQL 的镜像，不是第二 policy）与 hidden 分区。
 * pinned 通过 Fake-only seeding helper 注入（本轮无 pin setter/FFI 变化）。
 */
class FakePodCoreClientPinnedOrderTest {

    private fun summary(
        id: String,
        lastMessageAt: Long,
        pinnedAt: Long? = null,
    ): ConversationSummary = ConversationSummary(
        conversationId = id,
        type = ConversationType.DM_AGENT,
        title = "会话 $id",
        unreadCount = 0,
        lastMessageAt = lastMessageAt,
        pinnedAt = pinnedAt,
    )

    @Test
    fun `fake comparator is pinned_at desc then lastMessageAt desc then conversationId asc and limit is canonical prefix`() = runBlocking {
        val client = FakePodCoreClient()
        try {
            client.start()
            client.seedConversationsForOrderForTest(
                listOf(
                    summary("u2", 500L),
                    summary("p1", 500L, pinnedAt = 100L),
                    summary("c2", 500L),
                    summary("p2", 100L, pinnedAt = 200L),
                    summary("u1", 900L),
                    summary("p3", 0L, pinnedAt = 150L),
                    summary("c10", 500L),
                ),
            )
            assertEquals(
                listOf("p2", "p3", "p1", "u1", "c10", "c2", "u2"),
                client.conversations(200).map { it.conversationId },
                "pinned_at DESC → lastMessageAt DESC → conversationId ASC（c10 < c2 < u2）",
            )
            assertEquals(listOf("p2", "p3", "p1"), client.conversations(3).map { it.conversationId }, "limit 是 canonical prefix")
            assertEquals(
                client.conversations(200).map { it.conversationId },
                client.refreshConversations(200).map { it.conversationId },
                "refreshConversations 输出同 canonical 序",
            )
        } finally {
            client.stop()
        }
    }

    @Test
    fun `fake hidden_at partition dominates pinned and time and hide preserves pinned for unhide`() = runBlocking {
        val client = FakePodCoreClient()
        try {
            client.start()
            client.seedConversationsForOrderForTest(
                listOf(
                    summary("h1", 1_000L, pinnedAt = 300L),
                    summary("h2", 2_000L),
                    summary("v1", 100L),
                ),
            )
            client.hideConversation("h1", atMs = 500L)
            client.hideConversation("h2", atMs = 400L)
            assertEquals(listOf("v1"), client.conversations(200).map { it.conversationId }, "visible 不含 hidden")
            assertEquals(
                listOf("v1", "h2", "h1"),
                client.conversationsIncludingHidden(200).map { it.conversationId },
                "hidden 区按 hidden_at ASC，hidden_at 主导 pinned/time",
            )
            assertEquals(300L, client.conversationsIncludingHidden(200).single { it.conversationId == "h1" }.pinnedAt, "hide 保留 pinned_at")

            client.unhideConversation("h1")
            assertEquals(listOf("h1", "v1"), client.conversations(200).map { it.conversationId }, "unhide 回 pinned 组（pinned_at 仍为 300）")
            assertEquals(
                listOf("h1", "v1", "h2"),
                client.conversationsIncludingHidden(200).map { it.conversationId },
                "visible 全部在前，hidden h2 在后",
            )
        } finally {
            client.stop()
        }
    }

    @Test
    fun `fake pinned helper emits snapshot refresh and simulate incoming emits ConversationsChanged`() = runBlocking {
        val client = FakePodCoreClient()
        val recorder = CoreEventRecorder(client)
        try {
            client.start()
            recorder.clear()
            client.setPinnedAtForTest("c2", 100L)
            assertEquals(listOf("c2", "c1"), client.conversations(200).map { it.conversationId })
            assertNotNull(recorder.events.ofType<CoreEvent.ConversationsChanged>().lastOrNull())
            recorder.clear()
            client.simulateIncomingMessage("c1", "新消息")
            assertEquals(listOf("c2", "c1"), client.conversations(200).map { it.conversationId }, "pinned c2 仍在最新 c1 前")
            assertNotNull(recorder.events.ofType<CoreEvent.ConversationsChanged>().lastOrNull(), "simulateIncomingMessage 必须发排序刷新事件")
            Unit
        } finally {
            recorder.close()
            client.stop()
        }
    }
}
