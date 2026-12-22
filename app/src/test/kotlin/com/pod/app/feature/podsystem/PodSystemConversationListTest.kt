package com.pod.app.feature.podsystem

import com.pod.app.bridge.AccountInfo
import com.pod.app.bridge.FakePodCoreConfig
import com.pod.app.bridge.SessionState
import com.pod.app.feature.conversations.ConversationsPhase
import com.pod.app.feature.conversations.ConversationsViewModel
import com.pod.app.feature.conversations.startedClient
import com.pod.app.feature.conversations.testScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/**
 * 会话列表 + Pod系统 store 的集成测试（Fake core 提供真实种子会话 c1/c2；store 用可控的
 * PodSystemTestClient/时钟）：
 * - 已认证时系统行始终存在（空线程亦然），标题精确「Pod系统」，永不置顶；
 * - H4：普通行顺序只来自 core canonical 快照；系统行仅在 pinned 段后按 lastMessageAt 单行插入
 *   （相等时间普通行在前），不越过 pinned；
 * - 系统行的未读/最近活动/预览随 DeviceRequest 事件与 markRead 更新，并计入标题总未读；
 * - `ConversationsChanged` 重新加载 core 快照后，mergeSystem 只插 system 不重排普通行；
 * - 登出移除系统行；重新认证恢复（持久化）。
 */
class PodSystemConversationListTest {

    private fun podClient(accountId: String = "acc0000000001"): PodSystemTestClient =
        PodSystemTestClient(
            SessionState.Authenticated(AccountInfo(accountId, "测试用户"), deviceId = "d1"),
        )

    @Test
    fun `view model always merges system row when authenticated and includes unread in header total`() = runBlocking {
        val scope = testScope()
        val fake = startedClient()
        val pod = podClient()
        var clock = 1_760_001_000_000L
        val store = PodSystemStore(pod, InMemoryPodSystemStorage(), scope, now = { clock })
        try {
            val vm = ConversationsViewModel(client = fake, externalScope = scope, podSystem = store)
            var state = vm.state.value
            assertEquals(ConversationsPhase.CONTENT, state.phase)
            // c1 = 1_760_002_700_000 > system = 0 (无活动)？系统行 0 应排最后；c2 = 1_760_000_540_000。
            // 初始无记录 → 系统行时间 0 → 排在 c1、c2 之后（普通排序，不置顶）。
            assertEquals(listOf("c1", "c2", "pod_system"), state.conversations.map { it.conversationId })

            var system = state.conversations.single { it.conversationId == "pod_system" }
            assertEquals("Pod系统", system.title)
            assertEquals("暂无系统通知", system.lastPreview)
            assertEquals(0L, system.lastMessageAt)
            assertEquals(0, system.unreadCount)
            assertNull(system.pinnedAt, "系统行是普通会话：不置顶")
            assertEquals(2, state.totalUnread, "c1 种子 2 + 系统 0")

            // created → 系统行活动时间更新为最近活动、未读++，按普通会话时间排到最前。
            clock = 1_760_003_000_000L
            pod.emit(
                deviceRequestEvent(
                    requestId = "dr-new",
                    expiresAt = clock + 600_000L,
                    serverTime = clock,
                ),
            )
            state = vm.state.value
            assertEquals(listOf("pod_system", "c1", "c2"), state.conversations.map { it.conversationId })
            system = state.conversations.first()
            assertEquals(1, system.unreadCount)
            assertEquals(clock, system.lastMessageAt, "系统行时间 = 最近系统活动")
            assertEquals("新设备请求待批准：未命名设备", system.lastPreview)
            assertEquals("Pod系统", system.title)
            assertNull(system.pinnedAt)
            assertEquals(3, state.totalUnread, "标题总未读含系统行未读：c1 2 + 系统 1")

            // 打开/阅读 → store.markRead → 行未读归零、总未读下降；系统行保留在原位。
            store.markRead()
            state = vm.state.value
            assertEquals(0, state.conversations.first().unreadCount)
            assertEquals(2, state.totalUnread)
            assertEquals(listOf("pod_system", "c1", "c2"), state.conversations.map { it.conversationId })

            // resolved → 预览更新为终态、时间更新，未读仍 0；仍按普通时间排序。
            clock = 1_760_004_000_000L
            pod.emit(
                deviceRequestEvent(
                    requestId = "dr-new",
                    event = PodSystemContract.EVENT_RESOLVED,
                    state = PodSystemContract.STATE_APPROVED,
                    serverTime = clock,
                    expiresAt = clock + 600_000L,
                ),
            )
            state = vm.state.value
            system = state.conversations.first()
            assertEquals("已批准新设备：未命名设备", system.lastPreview)
            assertEquals(clock, system.lastMessageAt)
            assertEquals(0, system.unreadCount)
            assertEquals(2, state.totalUnread)

            // 登出 → 系统行消失（旧账号不再显示）。
            pod.signOut()
            yield()
            state = vm.state.value
            assertEquals(listOf("c1", "c2"), state.conversations.map { it.conversationId })
            assertEquals(2, state.totalUnread)
            assertTrue(state.conversations.none { it.title == "Pod系统" })

            // 重新认证 → 系统行回来（持久化恢复；pendingRequests 为空，不改变已批准终态）。
            pod.authenticate("acc0000000001")
            yield()
            state = vm.state.value
            assertEquals(listOf("pod_system", "c1", "c2"), state.conversations.map { it.conversationId })
            system = state.conversations.first()
            assertEquals("Pod系统", system.title)
            assertEquals("已批准新设备：未命名设备", system.lastPreview)
            assertEquals(clock, system.lastMessageAt)
            assertEquals(0, system.unreadCount)
            assertEquals(2, state.totalUnread)
        } finally {
            store.close()
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun `view model applies ordinary ordering after conversation changed when system store present`() = runBlocking {
        val scope = testScope()
        var now = 1_760_002_600_000L
        val fake = startedClient(FakePodCoreConfig(now = { now }))
        val pod = podClient()
        var clock = 1_760_002_600_000L
        val store = PodSystemStore(pod, InMemoryPodSystemStorage(), scope, now = { clock })
        try {
            // 系统活动时间 1_760_002_600_000：c1 (1_760_002_700_000) > 系统 > c2 (1_760_000_540_000)。
            pod.emit(
                deviceRequestEvent(
                    requestId = "dr1",
                    expiresAt = clock + 600_000L,
                    serverTime = clock,
                ),
            )
            val vm = ConversationsViewModel(client = fake, externalScope = scope, podSystem = store)
            var state = vm.state.value
            assertEquals(listOf("c1", "pod_system", "c2"), state.conversations.map { it.conversationId })
            assertEquals(3, state.totalUnread, "c1 2 + c2 0 + 系统 1")

            // c2 收到新消息（atMs = now = 系统行时间）：同一时间稳定排序 → 普通会话在系统行前。
            fake.simulateIncomingMessage("c2", "来自林小满的新消息")
            state = vm.state.value
            assertEquals(listOf("c1", "c2", "pod_system"), state.conversations.map { it.conversationId })
            val c2 = assertNotNull(state.conversations.firstOrNull { it.conversationId == "c2" })
            assertEquals(1, c2.unreadCount)
            assertEquals("来自林小满的新消息", c2.lastPreview)
            assertEquals(4, state.totalUnread, "c1 2 + c2 1 + 系统 1")

            // 时间前移，c2 再来一条：c2 比 c1 / 系统行都新 → 排最前（普通排序，含系统行一起比较）。
            now = 1_760_003_000_000L
            fake.simulateIncomingMessage("c2", "更新的一条")
            state = vm.state.value
            assertEquals(listOf("c2", "c1", "pod_system"), state.conversations.map { it.conversationId })
            assertEquals(now, state.conversations.first().lastMessageAt)
            assertEquals(5, state.totalUnread, "c1 2 + c2 2 + 系统 1")

            // markRead 只清系统行未读（普通会话的未读仍由 core 读游标控制）。
            store.markRead()
            state = vm.state.value
            assertEquals(4, state.totalUnread)
            assertEquals(0, state.conversations.first { it.conversationId == "pod_system" }.unreadCount)
            assertEquals(2, state.conversations.first { it.conversationId == "c2" }.unreadCount)
            assertEquals(2, state.conversations.first { it.conversationId == "c1" }.unreadCount)
        } finally {
            store.close()
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun `pod system is inserted after pinned prefix even when its activity is newest`() = runBlocking {
        val scope = testScope()
        val fake = startedClient()
        val pod = podClient()
        var clock = 1_760_003_000_000L
        val store = PodSystemStore(pod, InMemoryPodSystemStorage(), scope, now = { clock })
        try {
            val vm = ConversationsViewModel(client = fake, externalScope = scope, podSystem = store)
            fake.setPinnedAtForTest("c2", pinnedAt = 100L)
            assertEquals(
                listOf("c2", "c1", "pod_system"),
                vm.state.value.conversations.map { it.conversationId },
                "c2 pinned 在前；c1 时间 > 系统 0；system 末位",
            )

            // 系统活动最新（1_760_003_000_000 > c1 lastMessageAt），仍只能插在 pinned 段之后。
            pod.emit(
                deviceRequestEvent(
                    requestId = "dr-pinned-boundary",
                    expiresAt = clock + 600_000L,
                    serverTime = clock,
                ),
            )
            val state = vm.state.value
            assertEquals(listOf("c2", "pod_system", "c1"), state.conversations.map { it.conversationId })
            assertNull(state.conversations.single { it.conversationId == "pod_system" }.pinnedAt, "PodSystem 永不置顶")
            assertEquals("c2", state.conversations.first().conversationId)
            assertEquals("pod_system", state.conversations[1].conversationId)
            assertEquals(100L, state.conversations.first().pinnedAt)

            // 新 pin c1(pinned_at=200) → pinned 组按 pinned_at DESC [c1,c2]；全 pinned → system 末尾。
            fake.setPinnedAtForTest("c1", pinnedAt = 200L)
            assertEquals(listOf("c1", "c2", "pod_system"), vm.state.value.conversations.map { it.conversationId })
        } finally {
            store.close()
            scope.cancel()
            fake.stop()
        }
    }

}
