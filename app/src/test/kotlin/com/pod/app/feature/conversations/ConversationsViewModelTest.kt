package com.pod.app.feature.conversations

import com.pod.app.bridge.FakePodCoreClient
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

            // 对端新消息：ConversationChanged 增量更新预览/未读/最后时间，不重排
            client.simulateIncomingMessage("c2", "来自林小满的新消息")
            state = viewModel.state.value
            val c2 = state.conversations.single { it.conversationId == "c2" }
            assertEquals(1, c2.unreadCount)
            assertEquals("来自林小满的新消息", c2.lastPreview)
            assertEquals(listOf("c1", "c2"), state.conversations.map { it.conversationId })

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
}
