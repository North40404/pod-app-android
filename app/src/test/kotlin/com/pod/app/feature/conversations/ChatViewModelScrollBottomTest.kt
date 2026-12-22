package com.pod.app.feature.conversations

import com.pod.app.bridge.awaitUntil
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** ChatViewModel 的本地 missed 新消息集成：非贴底累计、贴底清零、加载更早/ replay 不计、切会话清零。 */
class ChatViewModelScrollBottomTest {

    @Test
    fun readingAccumulatesNewTailButNotOldUnreadAndBottomClearsWhileMarkReadStaysIndependent() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            awaitUntil(description = "c1 initial content") {
                viewModel.state.value.phase == ChatPhase.CONTENT && viewModel.state.value.messages.isNotEmpty()
            }
            assertEquals(0, viewModel.state.value.missedNewMessages, "进入会话默认 0，即便种子会话有旧 unread")
            assertTrue(viewModel.state.value.unreadCount > 0, "种子会话旧 unread 存在：${viewModel.state.value.unreadCount}")
            assertFalse(viewModel.state.value.showScrollToBottom, "进入会话默认隐藏按钮")

            viewModel.onListPositionChanged(firstVisibleItemIndex = 3, visibleItemCount = 4)
            assertFalse(viewModel.state.value.scrollFollow.isAtBottom)
            assertFalse(viewModel.state.value.showScrollToBottom, "离底未满一屏、missed=0：仍隐藏")

            client.simulateIncomingMessage("c1", "未读提示一")
            awaitUntil(description = "missed=1") { viewModel.state.value.missedNewMessages == 1 }
            client.simulateIncomingMessage("c1", "未读提示二")
            awaitUntil(description = "missed=2") { viewModel.state.value.missedNewMessages == 2 }
            assertTrue(viewModel.state.value.showScrollToBottom)
            assertEquals("2", viewModel.state.value.scrollFollow.missedBadgeText)
            assertTrue(viewModel.state.value.messages.any { it.text == "未读提示二" }, "新消息已进入窗口")

            // markRead 清服务端/会话 unread，但不得影响本地 missed 计数。
            viewModel.onScreenResumed()
            awaitUntil(description = "mark read clears unread") { viewModel.state.value.unreadCount == 0 }
            assertEquals(2, viewModel.state.value.missedNewMessages, "markRead 不改 missed")

            viewModel.onListPositionChanged(firstVisibleItemIndex = 0, visibleItemCount = 4)
            assertTrue(viewModel.state.value.scrollFollow.isAtBottom)
            assertEquals(0, viewModel.state.value.missedNewMessages, "滚回贴底清零")
            assertFalse(viewModel.state.value.showScrollToBottom)

            client.simulateIncomingMessage("c1", "贴底新消息")
            awaitUntil(description = "bottom new message visible") {
                viewModel.state.value.messages.any { it.text == "贴底新消息" }
            }
            assertEquals(0, viewModel.state.value.missedNewMessages, "贴底收到新消息不累计")
            assertTrue(viewModel.state.value.messages.any { it.text == "贴底新消息" })
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun loadOlderAndReplayDoNotAddMissedAndDoNotResetExistingMissed() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            // seed c1 有 45 条；再追加 10 条 → messagesLatest(50) 只取 50，hasMore=true。
            repeat(10) { i -> client.simulateIncomingMessage("c1", "预置新消息$i") }
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            awaitUntil(description = "50-message first page") {
                viewModel.state.value.phase == ChatPhase.CONTENT && viewModel.state.value.messages.size == 50
            }
            assertTrue(viewModel.state.value.hasMore)
            assertEquals(0, viewModel.state.value.missedNewMessages)
            viewModel.onListPositionChanged(firstVisibleItemIndex = 6, visibleItemCount = 3)
            assertTrue(viewModel.state.value.scrollFollow.beyondOneScreen)
            assertTrue(viewModel.state.value.showScrollToBottom, "无 missed 但离底超过一屏 → 箭头")
            assertTrue(viewModel.state.value.scrollFollow.missedBadgeText == null)

            client.simulateIncomingMessage("c1", "阅读中收到的新尾")
            awaitUntil(description = "missed=1 before loadOlder") { viewModel.state.value.missedNewMessages == 1 }
            assertEquals(51, viewModel.state.value.messages.size)

            viewModel.loadOlder()
            awaitUntil(description = "older page merged") {
                viewModel.state.value.messages.size == 56 && !viewModel.state.value.loadingOlder
            }
            assertTrue(viewModel.state.value.messages.any { it.seq == 1L }, "更早的历史已前插")
            assertEquals(1, viewModel.state.value.missedNewMessages, "上滑加载更早不计入 missed")

            // replay=true 的新尾（warm/backfill 补发）也不计入。
            client.simulateIncomingMessage("c1", "回放的新尾", replay = true)
            awaitUntil(description = "replay merged") {
                viewModel.state.value.messages.any { it.text == "回放的新尾" }
            }
            assertEquals(1, viewModel.state.value.missedNewMessages, "replay 帧不计 missed")
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun switchingConversationStartsFreshScrollFollowStateAndJumpClears() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val c1 = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            awaitUntil { c1.state.value.phase == ChatPhase.CONTENT && c1.state.value.messages.isNotEmpty() }
            c1.onListPositionChanged(firstVisibleItemIndex = 5, visibleItemCount = 3)
            client.simulateIncomingMessage("c1", "阅读态新消息")
            awaitUntil { c1.state.value.missedNewMessages == 1 }
            assertEquals(1, c1.state.value.missedNewMessages)

            val c2 = ChatViewModel(conversationId = "c2", client = client, externalScope = scope)
            awaitUntil { c2.state.value.phase == ChatPhase.CONTENT }
            assertEquals("c2", c2.state.value.scrollFollow.conversationId)
            assertEquals(0, c2.state.value.missedNewMessages, "切到另一个会话的 ChatViewModel 从 0 开始")
            assertTrue(c2.state.value.scrollFollow.isAtBottom)
            assertFalse(c2.state.value.showScrollToBottom)

            // 点「回到底部」本地立即清 missed/回贴底（滚动由 ChatScreen 发起）。
            c1.onJumpToBottomClicked()
            assertEquals(0, c1.state.value.missedNewMessages)
            assertTrue(c1.state.value.scrollFollow.isAtBottom)
            assertFalse(c1.state.value.showScrollToBottom)
        } finally {
            scope.cancel()
            client.stop()
        }
    }
}
