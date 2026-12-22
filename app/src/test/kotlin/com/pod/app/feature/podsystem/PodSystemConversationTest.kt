package com.pod.app.feature.podsystem

import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType
import com.pod.app.feature.conversations.ConversationsLogic
import com.pod.app.navigation.ChatRoute
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pod系统 作为**普通会话**的列表映射/插入/未读纯逻辑测试（M4 §4.2 + H4）：
 * - 已认证才存在；标题精确「Pod系统」（无空格，不是「服务器」）；永不置顶；
 * - 普通行顺序由 core canonical 决定（本测试 fixture 已按 pinned_at DESC→lastMessageAt DESC→id 排序）；
 *   mergeSystem 只做 PodSystem 单行插入：永在 pinned 后，按 lastMessageAt 插入 unpinned 段（相等普通行在前）；
 * - 系统行时间 = 最近活动，无活动 0；空线程仍存在；未读计入总未读。
 */
class PodSystemConversationTest {

    private fun coreConversation(
        id: String,
        lastMessageAt: Long,
        pinnedAt: Long? = null,
        unread: Int = 0,
    ): ConversationSummary = ConversationSummary(
        conversationId = id,
        type = ConversationType.DM_AGENT,
        title = id,
        unreadCount = unread,
        lastMessageAt = lastMessageAt,
        pinnedAt = pinnedAt,
    )

    private fun systemState(
        entries: List<PodSystemEntry> = emptyList(),
        accountId: String? = "acc1",
    ): PodSystemState = PodSystemState(accountId = accountId, entries = entries)

    private fun entry(
        requestId: String = "dr1",
        state: String = PodSystemContract.STATE_PENDING,
        updatedAt: Long = 5_000L,
        expiresAt: Long = 0L,
        unread: Boolean = true,
        deviceName: String = "iPad Air",
    ): PodSystemEntry = PodSystemEntry(
        requestId = requestId,
        state = state,
        deviceId = "d3",
        updatedAt = updatedAt,
        createdAt = updatedAt,
        expiresAt = expiresAt,
        unread = unread,
        deviceName = deviceName,
    )

    @Test
    fun `system conversation exists only when authenticated with exact title`() {
        assertNull(PodSystemConversation.summary(PodSystemState(), nowMs = 1_000L), "未认证不显示系统会话")

        val empty = assertNotNull(
            PodSystemConversation.summary(systemState(), nowMs = 1_000L),
            "已认证即始终存在（即使没有任何通知）",
        )
        assertEquals(PodSystemContract.CONVERSATION_ID, empty.conversationId)
        assertEquals("pod_system", empty.conversationId)
        assertEquals("Pod系统", empty.title)
        assertEquals("Pod系统", PodSystemContract.TITLE)
        assertFalse(empty.title.contains(' '), "标题必须精确「Pod系统」，不能带空格")
        assertFalse(empty.title.contains("服务器"), "不能叫「服务器」")
        assertEquals("Pod系统", PodSystemContract.SENDER_NAME)
        assertNull(empty.pinnedAt, "普通会话：不置顶")
        assertEquals(0L, empty.lastMessageAt, "无活动 → 时间 0")
        assertEquals(0, empty.unreadCount)
        assertEquals("暂无系统通知", empty.lastPreview, "空线程仍是真实普通会话（空态预览）")
        assertEquals(0L, empty.lastSeq)
        assertEquals(0L, empty.readSeq)
        assertTrue(empty.members.isEmpty())
    }

    @Test
    fun `summary previews latest activity and reflects unread and time`() {
        val pendingState = systemState(
            entries = listOf(
                entry(requestId = "dr2", updatedAt = 9_000L, unread = true, deviceName = "Pixel 9"),
                entry(requestId = "dr1", updatedAt = 5_000L, unread = false),
            ),
        )
        val pending = assertNotNull(PodSystemConversation.summary(pendingState, nowMs = 10_000L))
        assertEquals(9_000L, pending.lastMessageAt, "时间 = 最近活动（最新记录 updatedAt）")
        assertEquals(9_000L, pending.updatedAt)
        assertEquals(1, pending.unreadCount)
        assertEquals("新设备请求待批准：Pixel 9", pending.lastPreview)
        assertNull(pending.pinnedAt)

        // 已批准：预览显示结果；时间仍是最近活动。
        val approvedState = systemState(
            entries = listOf(entry(state = PodSystemContract.STATE_APPROVED, updatedAt = 12_000L, unread = false)),
        )
        val approved = assertNotNull(PodSystemConversation.summary(approvedState, nowMs = 20_000L))
        assertEquals("已批准新设备：iPad Air", approved.lastPreview)
        assertEquals(12_000L, approved.lastMessageAt)
        assertEquals(0, approved.unreadCount)

        // 派生过期：pending 且 now >= expiresAt → 预览「已过期」，但活动时间不变。
        val expiringState = systemState(
            entries = listOf(entry(updatedAt = 5_000L, expiresAt = 8_000L, unread = true)),
        )
        val beforeExpiry = assertNotNull(PodSystemConversation.summary(expiringState, nowMs = 7_999L))
        assertTrue(beforeExpiry.lastPreview!!.startsWith("新设备请求待批准"))
        val afterExpiry = assertNotNull(PodSystemConversation.summary(expiringState, nowMs = 8_000L))
        assertTrue(afterExpiry.lastPreview!!.contains("已过期"), "过期由 nowMs 派生：${afterExpiry.lastPreview}")
        assertEquals(5_000L, afterExpiry.lastMessageAt)
        assertEquals(1, afterExpiry.unreadCount, "过期不自动清未读（打开会话/ markRead 才清）")
    }

    @Test
    fun `mergeSystem inserts pod after pinned prefix by core time order and never before pinned`() {
        // canonical core（pinned_at DESC：p2(9), p1(5) → unpinned u1(300), u2(200)）。
        val p1 = coreConversation("p1", lastMessageAt = 100L, pinnedAt = 5L)
        val p2 = coreConversation("p2", lastMessageAt = 500L, pinnedAt = 9L)
        val u1 = coreConversation("u1", lastMessageAt = 300L)
        val u2 = coreConversation("u2", lastMessageAt = 200L)
        val core = listOf(p2, p1, u1, u2)

        fun system(time: Long) = assertNotNull(
            PodSystemConversation.summary(
                systemState(entries = if (time == 0L) emptyList() else listOf(entry(updatedAt = time))),
                nowMs = 1_000_000L,
            ),
        )

        // 系统行 250：pinned 前缀不变；插入 unpinned tail 中 u2(200) 之前（u1(300) 之后）。
        assertEquals(
            listOf("p2", "p1", "u1", "pod_system", "u2"),
            ConversationsLogic.mergeSystem(core, system(250L)).map { it.conversationId },
        )
        // 系统行 500：在 u1(300) 前；系统行 800：在 u1(300) 前（§3.1 strict `<`；非 §6.2 笔误）。
        assertEquals(listOf("p2", "p1", "u1", "pod_system", "u2"), ConversationsLogic.mergeSystem(core, system(300L)).map { it.conversationId }, "time equal u1(300) → u1 在前")
        assertEquals(listOf("p2", "p1", "pod_system", "u1", "u2"), ConversationsLogic.mergeSystem(core, system(800L)).map { it.conversationId })
        // 系统行最新（999）：也只能排在 pinned 组之后，不置顶。
        assertEquals(listOf("p2", "p1", "pod_system", "u1", "u2"), ConversationsLogic.mergeSystem(core, system(999L)).map { it.conversationId })
        // 无活动（0）：排最后（0 与无消息普通行同 0 时普通行在前）。
        assertEquals(listOf("p2", "p1", "u1", "u2", "pod_system"), ConversationsLogic.mergeSystem(core, system(0L)).map { it.conversationId })
        // 系统行构造本身 pinnedAt = null；merge 也强制 pod.pinnedAt=null（不会当作置顶）。
        assertNull(system(999L).pinnedAt)
        val pinnedSystem = system(999L).copy(pinnedAt = 123L)
        assertEquals(listOf("p2", "p1", "pod_system", "u1", "u2"), ConversationsLogic.mergeSystem(core, pinnedSystem).map { it.conversationId })
        assertNull(ConversationsLogic.mergeSystem(core, pinnedSystem).first { it.conversationId == "pod_system" }.pinnedAt)
    }

    @Test
    fun `mergeSystem is idempotent and upsert never reorders ordinary rows`() {
        // canonical core: c2(200) → c1(100).
        val core = listOf(
            coreConversation("c2", lastMessageAt = 200L),
            coreConversation("c1", lastMessageAt = 100L),
        )
        val system = assertNotNull(
            PodSystemConversation.summary(systemState(entries = listOf(entry(updatedAt = 150L))), nowMs = 1_000L),
        )
        val once = ConversationsLogic.mergeSystem(core, system)
        assertEquals(listOf("c2", "pod_system", "c1"), once.map { it.conversationId })
        // 再次合并（当前列表已含系统行）不会重复。
        val twice = ConversationsLogic.mergeSystem(once, system)
        assertEquals(once, twice, "重复合并不重复添加系统行")
        // upsert 只更新行内字段，不排序（旧实现会重排）；顺序由 ConversationsChanged→core 快照决定。
        val updated = ConversationsLogic.upsert(once, coreConversation("c1", lastMessageAt = 500L))
        assertEquals(listOf("c2", "pod_system", "c1"), updated.map { it.conversationId }, "upsert 不重排")
        // reload canonical core after c1 becomes latest: [c1(500), c2(200)] + system 150 → pod 在末尾之前按 time：c2(200)>150 → pod 末尾。
        val reloadedCore = listOf(coreConversation("c1", lastMessageAt = 500L), coreConversation("c2", lastMessageAt = 200L))
        assertEquals(listOf("c1", "c2", "pod_system"), ConversationsLogic.mergeSystem(reloadedCore, system).map { it.conversationId })
    }

    @Test
    fun `mergeSystem without system removes stale system row and preserves core order`() {
        val current = listOf(
            coreConversation("c2", lastMessageAt = 100L),
            coreConversation("pod_system", lastMessageAt = 999L),
            coreConversation("c1", lastMessageAt = 200L),
        )
        // 未认证/登出：系统行移除；其余保持原顺序（不重排；兼容旧测试语义）。
        val merged = ConversationsLogic.mergeSystem(current, null)
        assertEquals(listOf("c2", "c1"), merged.map { it.conversationId })
        // 防御：core 异常返回同 id 行时去重。
        val duplicated = listOf(coreConversation("c1", 1L), coreConversation("c1", 2L), coreConversation("c2", 3L))
        assertEquals(listOf("c1", "c2"), ConversationsLogic.mergeSystem(duplicated, null).map { it.conversationId })
    }

    @Test
    fun `total unread includes system row unread`() {
        val core = listOf(
            coreConversation("c1", lastMessageAt = 300L, unread = 2),
            coreConversation("c2", lastMessageAt = 100L, unread = 0),
        )
        val system = assertNotNull(
            PodSystemConversation.summary(
                systemState(entries = listOf(entry(updatedAt = 200L, unread = true))),
                nowMs = 1_000L,
            ),
        )
        val merged = ConversationsLogic.mergeSystem(core, system)
        assertEquals(listOf("c1", "pod_system", "c2"), merged.map { it.conversationId })
        assertEquals(3, ConversationsLogic.totalUnread(merged), "2 (c1) + 1 (pod_system) = 3")
    }

    @Test
    fun `system conversation id is routable and never matches real conversation ids`() {
        assertTrue(PodSystemContract.isPodSystemConversation("pod_system"))
        assertTrue(PodSystemContract.isPodSystemConversation(PodSystemContract.CONVERSATION_ID))
        assertFalse(PodSystemContract.isPodSystemConversation("c1"))
        assertFalse(PodSystemContract.isPodSystemConversation("conv_pod_system"))
        assertFalse(PodSystemContract.isPodSystemConversation(null))
        assertFalse(PodSystemContract.isPodSystemConversation(""))
        // 通知深链 extra 里用的就是该 id；即使走既有聊天路由 encode/decode 也能原样往返。
        assertEquals("chat/pod_system", ChatRoute.of(PodSystemContract.CONVERSATION_ID))
        assertEquals(PodSystemContract.CONVERSATION_ID, ChatRoute.conversationIdFrom("pod_system"))
    }

    @Test
    fun `unknown state preview and labels do not crash`() {
        val unknown = entry(state = "mystery", updatedAt = 7_000L, unread = false)
        assertEquals("新设备请求：iPad Air", PodSystemCopy.preview(unknown, 8_000L))
        // 未知状态原样作为 UiMessage.Raw 展示（不丢服务端新增状态）。
        assertEquals("mystery", PodSystemCopy.stateLabelFor("mystery").let { message ->
            if (message is com.pod.app.ui.text.UiMessage.Raw) message.text else "<res>"
        })
        // 空状态有兜底文案。
        assertNotNull(PodSystemCopy.stateLabelFor(""))
    }
}
