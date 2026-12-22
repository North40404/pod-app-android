package com.pod.app.feature.conversations

import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.awaitUntil
import com.pod.app.ui.text.resolveForTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ConversationsViewModel 单测：快照加载、增量事件、未读/已读、错误与重试。 */
class ConversationsViewModelTest {

    @Test
    fun loadsSnapshotThenAppliesIncrementalEvents() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val viewModel = ConversationsViewModel(client = client, externalScope = scope)

            var state = viewModel.state.value
            assertEquals(ConversationsPhase.CONTENT, state.phase)
            assertEquals(listOf("c1", "c2"), state.conversations.map { it.conversationId })
            assertEquals(2, state.totalUnread, "c1 种子未读 2")

            // H4：对端新消息 → ConversationChanged 增量更新 + ConversationsChanged 触发 core 完整快照重查；
            // c2 变为最新 lastMessageAt，canonical 顺序应为 c2 → c1（host 不自行 sort）。
            client.simulateIncomingMessage("c2", "来自林小满的新消息")
            state = viewModel.state.value
            val c2 = state.conversations.single { it.conversationId == "c2" }
            assertEquals(1, c2.unreadCount)
            assertEquals("来自林小满的新消息", c2.lastPreview)
            assertEquals(listOf("c2", "c1"), state.conversations.map { it.conversationId }, "必须采用 core 新 canonical 顺序")

            // 本机已读：ReadUpdated + ConversationChanged 双路径，未读归零
            client.markRead("c2", 9L)
            state = viewModel.state.value
            assertEquals(0, state.conversations.single { it.conversationId == "c2" }.unreadCount)
            assertEquals(9L, state.conversations.single { it.conversationId == "c2" }.readSeq)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun notReadyShowsRetryableErrorThenRecoversAfterStart() = runBlocking {
        val scope = testScope()
        val client = FakePodCoreClient() // 故意不 start()
        try {
            val viewModel = ConversationsViewModel(client = client, externalScope = scope)
            var state = viewModel.state.value
            assertEquals(ConversationsPhase.ERROR, state.phase)
            val error = state.error
            assertNotNull(error)
            assertEquals("not_ready", error.code)
            assertTrue(error.retryable)
            assertEquals(
                "内核尚未就绪，请稍后重试",
                error.message.resolveForTest(),
                "错误文案应来自资源映射",
            )

            // core 启动（正常情况下由根层调用 start()），页面自动补一次快照
            client.start()
            state = viewModel.state.value
            assertEquals(ConversationsPhase.CONTENT, state.phase)
            assertEquals(2, state.conversations.size)
            assertNull(state.error)

            // 手动重试路径也可用
            viewModel.refresh()
            state = viewModel.state.value
            assertEquals(ConversationsPhase.CONTENT, state.phase)
            assertEquals(false, state.refreshing)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun refreshFailureKeepsContentAndShowsMappedBanner() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val viewModel = ConversationsViewModel(client = client, externalScope = scope)
            assertEquals(ConversationsPhase.CONTENT, viewModel.state.value.phase)

            // core 停止后刷新：保留已有列表，错误以资源文案横幅展示（不覆盖内容）。
            client.stop()
            viewModel.refresh()
            val state = viewModel.state.value
            assertEquals(ConversationsPhase.CONTENT, state.phase, "刷新失败不应清空已有会话")
            assertEquals(2, state.conversations.size)
            val error = state.error
            assertNotNull(error)
            assertEquals("not_ready", error.code)
            assertTrue(error.retryable)
            assertEquals("内核尚未就绪，请稍后重试", error.message.resolveForTest())
            assertEquals(false, state.refreshing)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun `pinned order is reloaded from core snapshot and stays pinned before newer unpinned`() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val viewModel = ConversationsViewModel(client = client, externalScope = scope)
            assertEquals(listOf("c1", "c2"), viewModel.state.value.conversations.map { it.conversationId })

            // H4b 前置：Fake-only pin seeding 发 ConversationsChanged → VM 重取 core canonical 快照。
            client.setPinnedAtForTest("c2", pinnedAt = 100L)
            assertEquals(
                listOf("c2", "c1"),
                viewModel.state.value.conversations.map { it.conversationId },
                "pinned c2 在 latest unpinned c1 前（host 不排序）",
            )

            // c1 新消息后 lastMessageAt 变最新，但 pinned c2 仍在前；顺序来自 core 完整快照。
            client.simulateIncomingMessage("c1", "pinned 之后的新消息")
            assertEquals(listOf("c2", "c1"), viewModel.state.value.conversations.map { it.conversationId })
            assertTrue(viewModel.state.value.conversations.first { it.conversationId == "c1" }.unreadCount >= 2, "未读增加且保留")

            // 更高 pinned_at 的新 pin 排最前（pinned_at DESC 由 core SQL 决定）。
            client.setPinnedAtForTest("c1", pinnedAt = 200L)
            assertEquals(listOf("c1", "c2"), viewModel.state.value.conversations.map { it.conversationId })

            // 取消 pin：回 unpinned，由 core canonical（c1 最新时间）决定。
            client.setPinnedAtForTest("c2", pinnedAt = null)
            client.setPinnedAtForTest("c1", pinnedAt = null)
            assertEquals(listOf("c1", "c2"), viewModel.state.value.conversations.map { it.conversationId })
        } finally {
            scope.cancel()
            client.stop()
        }
    }


    @Test
    fun `preference changes update row pin mute and muted unread still counts in total`() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val vm = ConversationsViewModel(client = client, externalScope = scope)
            assertEquals(listOf("c1", "c2"), vm.state.value.conversations.map { it.conversationId })

            client.setConversationPinned("c2", pinned = true, atMs = 100L)
            awaitUntil(description = "pinned row canonical reload") {
                vm.state.value.conversations.map { it.conversationId } == listOf("c2", "c1")
            }
            assertEquals(100L, vm.state.value.conversations.first().pinnedAt)

            client.setConversationMuted("c2", true)
            awaitUntil(description = "muted row pref update") {
                vm.state.value.conversations.first { it.conversationId == "c2" }.muted
            }
            val c2Before = vm.state.value.conversations.first { it.conversationId == "c2" }
            assertTrue(c2Before.muted)
            assertTrue(ConversationsLogic.showsMutedUnreadDot(c2Before.copy(unreadCount = 1)))

            // muted 新消息：未读保留/增加，仍计入标题 totalUnread；行内灰点（无红数字）由纯谓词判定。
            client.simulateIncomingMessage("c2", "免打扰新消息")
            awaitUntil(description = "muted new message unread") {
                vm.state.value.conversations.first { it.conversationId == "c2" }.unreadCount > 0
            }
            val state = vm.state.value
            val c2 = state.conversations.first { it.conversationId == "c2" }
            assertTrue(c2.muted)
            assertTrue(ConversationsLogic.showsMutedUnreadDot(c2), "muted + unread>0 → 灰点（无红数字）")
            assertEquals(state.conversations.sumOf { it.unreadCount }, state.totalUnread, "totalUnread 保持含 muted")
            assertTrue(state.totalUnread >= c2.unreadCount && c2.unreadCount > 0)
            assertEquals(listOf("c2", "c1"), state.conversations.map { it.conversationId }, "mute 不换序；pin 仍由 core canonical")
        } finally {
            scope.cancel()
            client.stop()
        }
    }

}
