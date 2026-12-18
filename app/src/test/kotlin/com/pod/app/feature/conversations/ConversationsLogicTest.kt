package com.pod.app.feature.conversations

import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType
import kotlin.test.Test
import kotlin.test.assertEquals

/** 会话列表增量合并的纯函数单测。 */
class ConversationsLogicTest {

    @Test
    fun upsertReplacesInPlaceAndKeepsCoreOrder() {
        val c1 = summary(id = "c1", unread = 2, readSeq = 43L, lastMessageAt = 200L)
        val c2 = summary(id = "c2", unread = 0, readSeq = 8L, lastMessageAt = 100L)
        val current = listOf(c1, c2)

        val updated = c1.copy(unreadCount = 0, readSeq = 45L, lastMessageAt = 300L)
        val afterUpdate = ConversationsLogic.upsert(current, updated)
        assertEquals(listOf("c1", "c2"), afterUpdate.map { it.conversationId }, "增量更新不重排（顺序以 core 快照为准）")
        assertEquals(0, afterUpdate[0].unreadCount)
        assertEquals(300L, afterUpdate[0].lastMessageAt)

        // 列表里没有的会话：追加到末尾，等 ConversationsChanged 触发的快照刷新定位
        val afterAppend = ConversationsLogic.upsert(afterUpdate, summary(id = "c3", unread = 1, readSeq = 0L, lastMessageAt = 50L))
        assertEquals(listOf("c1", "c2", "c3"), afterAppend.map { it.conversationId })

        // 快照按 conversationId 去重，顺序原样保留
        val snapshot = ConversationsLogic.applySnapshot(listOf(c2, c1, c2))
        assertEquals(listOf("c2", "c1"), snapshot.map { it.conversationId })
    }

    @Test
    fun applyReadIsMonotonicAndIgnoresStaleEvents() {
        val c1 = summary(id = "c1", unread = 2, readSeq = 43L, lastMessageAt = 200L)
        val current = listOf(c1)

        val afterRead = ConversationsLogic.applyRead(current, "c1", readSeq = 45L, unread = 0)
        assertEquals(45L, afterRead.single().readSeq)
        assertEquals(0, afterRead.single().unreadCount)

        // 补发/乱序的旧已读事件不能把未读「复活」
        val afterStale = ConversationsLogic.applyRead(afterRead, "c1", readSeq = 43L, unread = 2)
        assertEquals(45L, afterStale.single().readSeq)
        assertEquals(0, afterStale.single().unreadCount)

        // 未知会话/空列表不崩
        assertEquals(emptyList(), ConversationsLogic.applyRead(emptyList(), "c1", 1L, 0))
        assertEquals(current, ConversationsLogic.applyRead(current, "missing", 1L, 0))
        assertEquals(2, ConversationsLogic.totalUnread(listOf(c1, summary("c2", unread = 0, readSeq = 1L, lastMessageAt = 1L))))
    }

    private fun summary(id: String, unread: Int, readSeq: Long, lastMessageAt: Long): ConversationSummary =
        ConversationSummary(
            conversationId = id,
            type = ConversationType.DM_AGENT,
            title = "会话 $id",
            lastSeq = readSeq,
            readSeq = readSeq,
            unreadCount = unread,
            lastMessageAt = lastMessageAt,
        )
}
