package com.pod.app.feature.conversations

import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    private fun summary(
        id: String,
        unread: Int = 0,
        readSeq: Long = 0L,
        lastMessageAt: Long,
        pinnedAt: Long? = null,
    ): ConversationSummary =
        ConversationSummary(
            conversationId = id,
            type = ConversationType.DM_AGENT,
            title = "会话 $id",
            lastSeq = readSeq,
            readSeq = readSeq,
            unreadCount = unread,
            lastMessageAt = lastMessageAt,
            pinnedAt = pinnedAt,
        )

    private fun system(lastActivity: Long): ConversationSummary =
        ConversationSummary(
            conversationId = "pod_system",
            type = ConversationType.DM_AGENT,
            title = "Pod系统",
            lastMessageAt = lastActivity,
            pinnedAt = null,
        )

    // ------------------------------------------------------------------
    // H4：mergeSystem = 唯一 PodSystem 单行 insertion（§3.1 strict `<`）。
    // ------------------------------------------------------------------

    @Test
    fun `mergeSystem follows section 3_1 insertion vectors and never crosses pinned prefix`() {
        // canonical core: pinned p → unpinned c1(500) → c2(300).
        val core = listOf(
            summary("p", lastMessageAt = 1_000L, pinnedAt = 7L),
            summary("c1", lastMessageAt = 500L),
            summary("c2", lastMessageAt = 300L),
        )
        fun ids(t: Long) = ConversationsLogic.mergeSystem(core, system(t)).map { it.conversationId }

        // lead 2026-12-22 确认：system=800 插 c1(500) 前 → [p, system, c1, c2]（§6.2 第10条笔误不采用）。
        assertEquals(listOf("p", "pod_system", "c1", "c2"), ids(800L))
        assertEquals(listOf("p", "pod_system", "c1", "c2"), ids(2_000L), "系统最新也不越过 pinned")
        assertEquals(listOf("p", "c1", "pod_system", "c2"), ids(400L))
        assertEquals(listOf("p", "c1", "pod_system", "c2"), ids(500L), "同 time 普通 c1 在前；插在下一个更旧 unpinned c2 前")
        assertEquals(listOf("p", "c1", "c2", "pod_system"), ids(300L), "与 c2(300) 同 time：普通行在前")
        assertEquals(listOf("p", "c1", "c2", "pod_system"), ids(250L))
        assertEquals(listOf("p", "c1", "c2", "pod_system"), ids(0L), "无活动 0 → 末尾")
    }

    @Test
    fun `mergeSystem all pinned puts system at end and no system returns core order untouched`() {
        // canonical pinned group by pinned_at DESC: p2(200) → p1(100)，即使 p1 的 lastMessageAt 更大。
        val p2 = summary("p2", lastMessageAt = 100L, pinnedAt = 200L)
        val p1 = summary("p1", lastMessageAt = 900L, pinnedAt = 100L)
        val core = listOf(p2, p1)
        assertEquals(listOf("p2", "p1", "pod_system"), ConversationsLogic.mergeSystem(core, system(99_999L)).map { it.conversationId })
        assertEquals(core, ConversationsLogic.mergeSystem(core, null), "无系统 → core 原样")
        val once = ConversationsLogic.mergeSystem(core, system(555L))
        assertEquals(listOf("p2", "p1", "pod_system"), once.map { it.conversationId })
        assertEquals(once, ConversationsLogic.mergeSystem(once, system(555L)), "重复 merge 幂等")
    }

    @Test
    fun `mergeSystem tie ordinary before system id asc and never sorts unsorted core`() {
        val sameTime = listOf(
            summary("c10", lastMessageAt = 500L),
            summary("c2", lastMessageAt = 500L),
        )
        assertEquals(listOf("c10", "c2", "pod_system"), ConversationsLogic.mergeSystem(sameTime, system(500L)).map { it.conversationId }, "同 time 普通行都在系统前")
        assertEquals(listOf("c10", "c2", "pod_system"), ConversationsLogic.mergeSystem(sameTime, system(400L)).map { it.conversationId })
        assertEquals(listOf("pod_system", "c10", "c2"), ConversationsLogic.mergeSystem(sameTime, system(600L)).map { it.conversationId })

        val zeros = listOf(summary("c1", lastMessageAt = 0L), summary("c2", lastMessageAt = 0L))
        assertEquals(listOf("c1", "c2", "pod_system"), ConversationsLogic.mergeSystem(zeros, system(0L)).map { it.conversationId })

        // 输入未排序时 host 不修正：只移除旧 pod、按原相对顺序插 system，不调用任何 sort。
        val unordered = listOf(summary("u2", lastMessageAt = 100L), summary("u1", lastMessageAt = 200L))
        assertEquals(listOf("pod_system", "u2", "u1"), ConversationsLogic.mergeSystem(unordered, system(150L)).map { it.conversationId })
        assertEquals(listOf("u2", "u1"), ConversationsLogic.mergeSystem(unordered, null).map { it.conversationId })

        // distinctBy 防御保持第一次出现顺序。
        val duplicated = listOf(summary("c1", lastMessageAt = 1L), summary("c1", lastMessageAt = 2L), summary("c2", lastMessageAt = 3L))
        assertEquals(listOf("c1", "c2"), ConversationsLogic.mergeSystem(duplicated, null).map { it.conversationId })
    }

    @Test
    fun `muted rows use grey dot while totalUnread still includes muted unread`() {
        val mutedUnread = summary("c1", unread = 4, lastMessageAt = 10L).copy(muted = true)
        val mutedZero = summary("c2", unread = 0, lastMessageAt = 20L).copy(muted = true)
        val normalUnread = summary("c3", unread = 3, lastMessageAt = 30L)
        assertTrue(ConversationsLogic.showsMutedUnreadDot(mutedUnread), "muted + unread>0 → 灰点")
        assertFalse(ConversationsLogic.showsMutedUnreadDot(mutedZero), "muted 无未读 → 无点")
        assertFalse(ConversationsLogic.showsMutedUnreadDot(normalUnread), "非 muted 保持红数字")
        assertEquals(7, ConversationsLogic.totalUnread(listOf(mutedUnread, mutedZero, normalUnread)), "totalUnread 保持含 muted")
    }

}
