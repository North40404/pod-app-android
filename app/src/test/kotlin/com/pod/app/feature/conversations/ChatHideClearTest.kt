package com.pod.app.feature.conversations

import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.MessagePage
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.resolveForTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ChatViewModel 隐藏会话 / 清空聊天记录（sync-conversations §4.2）单测。
 *
 * [FakePodCoreClient] 没有 hide/clear 的失败/挂起钩子（bridge 不可改），所以这里用接口委托
 * 包一层 [HideClearTestClient]：既记录入参，也注入失败/门控，并可制造「清空前发出的旧分页在
 * 清空成功后才返回」的时序。
 */
class ChatHideClearTest {

    @Test
    fun hideSuccessUsesInjectedNowAndSignalsHostToClose() = runBlocking {
        val scope = testScope()
        val fake = startedClient()
        val client = HideClearTestClient(fake)
        try {
            val viewModel = ChatViewModel(
                conversationId = "c1",
                client = client,
                externalScope = scope,
                now = { 1_700_000_000_000L },
            )
            assertFalse(viewModel.state.value.hidden)
            assertTrue(viewModel.state.value.menuActionsEnabled)

            viewModel.onMenuAction(ChatMenuAction.HIDE_CONVERSATION)

            val state = viewModel.state.value
            assertTrue(state.hidden, "隐藏成功要把一次性导航信号置位，ChatScreen 据此回调 onHidden")
            assertFalse(state.hideInFlight)
            assertEquals(listOf("c1" to 1_700_000_000_000L), client.hideCalls, "atMs 必须取注入的 now()")
            assertTrue(state.messages.isNotEmpty(), "隐藏不清本机历史")
            assertTrue(
                fake.conversations().none { it.conversationId == "c1" },
                "隐藏成功后普通会话列表快照不再包含该会话",
            )
            assertTrue(
                fake.conversationsIncludingHidden().any { it.conversationId == "c1" },
                "隐藏只是本机列表软隐藏，历史仍在",
            )
        } finally {
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun hideFailureShowsNoticeAndCanRetry() = runBlocking {
        val scope = testScope()
        val fake = startedClient()
        val client = HideClearTestClient(fake)
        try {
            client.hideFailure = CoreFailure.Transport(
                kind = TransportKind.CONNECT,
                detail = "fake offline",
                retryable = true,
            )
            val viewModel = ChatViewModel("c1", client, externalScope = scope)

            viewModel.onMenuAction(ChatMenuAction.HIDE_CONVERSATION)

            val failed = viewModel.state.value
            assertFalse(failed.hidden, "隐藏失败不能关页")
            assertFalse(failed.hideInFlight)
            assertEquals("transport.connect", failed.notice?.code)
            assertEquals("网络连接失败，请检查网络后重试", failed.notice?.message?.resolveForTest())
            assertEquals(45, failed.messages.size, "失败后仍停留在当前聊天页")
            assertTrue(fake.conversations().any { it.conversationId == "c1" })

            // 失败后解除 in-flight，用户可以再次点击并成功。
            client.hideFailure = null
            viewModel.onMenuAction(ChatMenuAction.HIDE_CONVERSATION)
            assertTrue(viewModel.state.value.hidden)
            assertFalse(viewModel.state.value.hideInFlight)
            assertEquals(2, client.hideCalls.size)
        } finally {
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun hideInFlightIgnoresRepeatedClicks() = runBlocking {
        val scope = testScope()
        val fake = startedClient()
        val client = HideClearTestClient(fake)
        try {
            val gate = CompletableDeferred<Unit>()
            client.hideGate = gate
            val viewModel = ChatViewModel("c1", client, externalScope = scope)

            viewModel.onMenuAction(ChatMenuAction.HIDE_CONVERSATION)
            assertTrue(viewModel.state.value.hideInFlight)
            assertFalse(viewModel.state.value.menuActionsEnabled, "隐藏进行中菜单事项应禁用")

            viewModel.onMenuAction(ChatMenuAction.HIDE_CONVERSATION)
            viewModel.onMenuAction(ChatMenuAction.CLEAR_MESSAGES)
            assertEquals(1, client.hideCalls.size, "隐藏进行中重复点击不能再次调用 core")
            assertTrue(client.clearCalls.isEmpty())
            assertEquals(ChatClearDialogState.NONE, viewModel.state.value.clearDialog)

            gate.complete(Unit)
            assertTrue(viewModel.state.value.hidden)
            assertFalse(viewModel.state.value.hideInFlight)
            assertEquals(1, client.hideCalls.size)
        } finally {
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun clearNeedsConfirmationAndCancelDoesNotCallCore() = runBlocking {
        val scope = testScope()
        val fake = startedClient()
        val client = HideClearTestClient(fake)
        try {
            val viewModel = ChatViewModel("c1", client, externalScope = scope)
            assertEquals(ChatClearDialogState.NONE, viewModel.state.value.clearDialog)

            // 未经二次确认直接 confirm 是 no-op。
            viewModel.confirmClearMessages()
            assertTrue(client.clearCalls.isEmpty())
            assertEquals(45, viewModel.state.value.messages.size)

            viewModel.onMenuAction(ChatMenuAction.CLEAR_MESSAGES)
            assertEquals(ChatClearDialogState.CONFIRM, viewModel.state.value.clearDialog)
            assertTrue(client.clearCalls.isEmpty(), "只打开确认弹窗，不调用 core")
            assertEquals(45, viewModel.state.value.messages.size)
            assertFalse(viewModel.state.value.canClearMessages, "确认弹窗打开时不再接受新的菜单动作")

            viewModel.dismissClearDialog()
            assertEquals(ChatClearDialogState.NONE, viewModel.state.value.clearDialog)
            assertTrue(client.clearCalls.isEmpty(), "取消不调用 core")
            assertEquals(45, viewModel.state.value.messages.size)
            assertTrue(viewModel.state.value.canClearMessages)
        } finally {
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun clearSuccessShowsEmptyStateAndDiscardsStaleOlderPage() = runBlocking {
        val scope = testScope()
        val fake = startedClient()
        val client = HideClearTestClient(fake)
        try {
            // 55 条本地消息：首屏只拿 50 条，hasMore=true，可挂起一个更早分页请求。
            repeat(10) { index -> fake.simulateIncomingMessage("c1", "补充消息 $index") }
            val viewModel = ChatViewModel("c1", client, externalScope = scope)
            viewModel.onScreenResumed() // 进入页面先已读种子消息
            viewModel.onScreenPaused() // 再退后台，才能验证后台期间的新未读
            assertEquals(50, viewModel.state.value.messages.size)
            assertTrue(viewModel.state.value.hasMore)
            assertEquals(0L, viewModel.state.value.clearRevision, "清空前附件层不应该收到清空通知")

            // 页面不在 RESUMED：新消息让未读变成 1（验证清空成功后未读归零）。
            fake.simulateIncomingMessage("c1", "未读消息")
            assertEquals(1, viewModel.state.value.unreadCount)

            val gate = CompletableDeferred<Unit>()
            client.olderPageGate = gate
            viewModel.loadOlder()
            assertTrue(viewModel.state.value.loadingOlder)

            viewModel.onMenuAction(ChatMenuAction.CLEAR_MESSAGES)
            assertEquals(ChatClearDialogState.CONFIRM, viewModel.state.value.clearDialog)
            viewModel.confirmClearMessages()

            var state = viewModel.state.value
            assertTrue(state.messages.isEmpty(), "清空成功后必须立即 0 条")
            assertEquals(ChatPhase.EMPTY, state.phase)
            assertFalse(state.hasMore)
            assertFalse(state.loadingOlder, "在途分页的 loading 标记必须复位，不能卡住")
            assertEquals(0, state.unreadCount, "未读归零")
            assertEquals(ChatClearDialogState.NONE, state.clearDialog)
            assertEquals(1L, state.clearRevision, "清空成功必须递增 revision，ChatScreen 据此通知 AttachmentViewModel")
            assertEquals(listOf("c1"), client.clearCalls)
            assertTrue(fake.messagesLatest("c1").messages.isEmpty(), "本机 core 已删除该会话消息")
            assertEquals(0, fake.conversations().single { it.conversationId == "c1" }.unreadCount)

            // 清空前已请求、清空后才返回的旧分页不能把旧消息写回来。
            gate.complete(Unit)
            state = viewModel.state.value
            assertTrue(state.messages.isEmpty(), "清空后迟到的旧分页必须被丢弃")
            assertEquals(ChatPhase.EMPTY, state.phase)
            assertFalse(state.hasMore)
            assertFalse(state.loadingOlder)

            // 清空后再次拉首屏也不会复活旧消息（Fake 已删）。
            viewModel.retryInitial()
            state = viewModel.state.value
            assertTrue(state.messages.isEmpty())
            assertEquals(ChatPhase.EMPTY, state.phase)

            // 无本地消息后「清空聊天记录」置灰（再点也不会打开确认框/调用 core）。
            assertFalse(state.canClearMessages)
            viewModel.onMenuAction(ChatMenuAction.CLEAR_MESSAGES)
            assertEquals(ChatClearDialogState.NONE, viewModel.state.value.clearDialog)
            assertEquals(1, client.clearCalls.size)
            assertTrue(state.menuActionsEnabled, "清空完成仍可隐藏会话")
        } finally {
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun clearIgnoresLateMessageReadAndConversationEventsQueuedBeforeClear() = runBlocking {
        val scope = testScope()
        val fake = startedClient()
        val client = LateEventTestClient(fake)
        try {
            val viewModel = ChatViewModel("c1", client, externalScope = scope)
            viewModel.onScreenResumed()
            viewModel.onScreenPaused()
            fake.simulateIncomingMessage("c1", "清空前未读")
            val before = viewModel.state.value
            assertEquals(1, before.unreadCount, "先有 1 条未读，才能验证旧事件不会把它复活")
            val oldMessage = before.messages.last()
            val oldSummary = fake.conversations().single { it.conversationId == "c1" }
            val oldReadSeq = before.readSeq

            viewModel.onMenuAction(ChatMenuAction.CLEAR_MESSAGES)
            viewModel.confirmClearMessages()
            assertTrue(viewModel.state.value.messages.isEmpty())
            assertEquals(0, viewModel.state.value.unreadCount)

            // 这些事件在清空前已经排队，清空成功后才被 ChatViewModel 收到。
            client.emitLate(CoreEvent.MessageAppended(oldMessage, replay = false))
            assertTrue(
                viewModel.state.value.messages.isEmpty(),
                "迟到的旧 MessageAppended 不得把旧消息写回空窗口",
            )
            client.emitLate(CoreEvent.MessageUpdated(oldMessage.copy(text = "旧编辑"), replay = false))
            assertTrue(
                viewModel.state.value.messages.isEmpty(),
                "迟到的旧 MessageUpdated 不得把旧消息写回空窗口",
            )
            client.emitLate(CoreEvent.ReadUpdated("c1", oldReadSeq, 7, peer = false))
            assertEquals(
                0,
                viewModel.state.value.unreadCount,
                "迟到的旧 ReadUpdated 不得复活未读",
            )
            client.emitLate(CoreEvent.ConversationChanged(oldSummary))
            assertEquals(
                0,
                viewModel.state.value.unreadCount,
                "迟到的旧 ConversationChanged 不得复活未读",
            )
            assertTrue(viewModel.state.value.messages.isEmpty())

            // 清空后真正的新消息必须仍然能进入当前聊天窗口。
            fake.simulateIncomingMessage("c1", "清空后新消息")
            assertEquals("清空后新消息", viewModel.state.value.messages.single().text)
            assertEquals(1, viewModel.state.value.unreadCount)
        } finally {
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun clearFailureShowsNoticeAndKeepsMessages() = runBlocking {
        val scope = testScope()
        val fake = startedClient()
        val client = HideClearTestClient(fake)
        try {
            client.clearFailure = CoreFailure.Transport(
                kind = TransportKind.CONNECT,
                detail = "fake offline",
                retryable = true,
            )
            val viewModel = ChatViewModel("c1", client, externalScope = scope)
            viewModel.onMenuAction(ChatMenuAction.CLEAR_MESSAGES)
            viewModel.confirmClearMessages()

            val state = viewModel.state.value
            assertEquals(45, state.messages.size, "失败后旧消息保留")
            assertEquals(ChatPhase.CONTENT, state.phase)
            assertEquals(0L, state.clearRevision, "清空失败不得通知附件层清理")
            assertEquals(ChatClearDialogState.NONE, state.clearDialog, "失败后关闭确认框并显示 notice")
            val notice = state.notice
            assertNotNull(notice)
            assertEquals("transport.connect", notice.code)
            assertEquals("网络连接失败，请检查网络后重试", notice.message.resolveForTest())
            assertEquals(listOf("c1"), client.clearCalls)

            // 失败后可重试成功。
            client.clearFailure = null
            viewModel.onMenuAction(ChatMenuAction.CLEAR_MESSAGES)
            viewModel.confirmClearMessages()
            assertTrue(viewModel.state.value.messages.isEmpty())
            assertEquals(ChatPhase.EMPTY, viewModel.state.value.phase)
            assertEquals(2, client.clearCalls.size)
        } finally {
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun clearInFlightIgnoresRepeatedSubmitAndCannotBeCancelled() = runBlocking {
        val scope = testScope()
        val fake = startedClient()
        val client = HideClearTestClient(fake)
        try {
            val gate = CompletableDeferred<Unit>()
            client.clearGate = gate
            val viewModel = ChatViewModel("c1", client, externalScope = scope)

            viewModel.onMenuAction(ChatMenuAction.CLEAR_MESSAGES)
            viewModel.confirmClearMessages()
            assertEquals(ChatClearDialogState.CLEARING, viewModel.state.value.clearDialog)
            assertEquals(1, client.clearCalls.size)

            // 在途重复提交/取消/其它菜单动作都被忽略。
            viewModel.confirmClearMessages()
            viewModel.confirmClearMessages()
            viewModel.dismissClearDialog()
            viewModel.onMenuAction(ChatMenuAction.CLEAR_MESSAGES)
            viewModel.onMenuAction(ChatMenuAction.HIDE_CONVERSATION)
            assertEquals(1, client.clearCalls.size)
            assertTrue(client.hideCalls.isEmpty())
            assertEquals(ChatClearDialogState.CLEARING, viewModel.state.value.clearDialog)

            gate.complete(Unit)
            val state = viewModel.state.value
            assertTrue(state.messages.isEmpty())
            assertEquals(ChatPhase.EMPTY, state.phase)
            assertEquals(ChatClearDialogState.NONE, state.clearDialog)
            assertFalse(state.hideInFlight)
        } finally {
            scope.cancel()
            fake.stop()
        }
    }
}

/** ChatViewModel 的事件来自 fake 真实 flow 或测试手工追加的 late flow，用来模拟清空后才送达的旧事件。 */
private class LateEventTestClient(
    private val fake: FakePodCoreClient,
) : PodCoreClient by fake {
    private val late = MutableSharedFlow<CoreEvent>(extraBufferCapacity = 64)
    override val events: Flow<CoreEvent> = merge(fake.events, late)

    suspend fun emitLate(event: CoreEvent) {
        late.emit(event)
    }
}

/** 包在 Fake 外层的测试专用 PodCoreClient（接口委托，只覆写 hide/clear/分页）。 */
private class HideClearTestClient(
    private val fake: FakePodCoreClient,
) : PodCoreClient by fake {
    val hideCalls = mutableListOf<Pair<String, Long>>()
    val clearCalls = mutableListOf<String>()

    var hideFailure: CoreFailure? = null
    var clearFailure: CoreFailure? = null
    var hideGate: CompletableDeferred<Unit>? = null
    var clearGate: CompletableDeferred<Unit>? = null

    /** 非 null 时：先向 fake 取到旧页，再等门控完成才把旧页返回给 ViewModel。 */
    var olderPageGate: CompletableDeferred<Unit>? = null

    override suspend fun hideConversation(conversationId: String, atMs: Long) {
        hideCalls += conversationId to atMs
        hideGate?.await()
        hideFailure?.let { throw CoreException(it) }
        fake.hideConversation(conversationId, atMs)
    }

    override suspend fun clearConversationMessages(conversationId: String): Int {
        clearCalls += conversationId
        clearGate?.await()
        clearFailure?.let { throw CoreException(it) }
        return fake.clearConversationMessages(conversationId)
    }

    override suspend fun messagesBefore(
        conversationId: String,
        beforeSeq: Long,
        limit: Int,
    ): MessagePage {
        val gate = olderPageGate ?: return fake.messagesBefore(conversationId, beforeSeq, limit)
        val page = fake.messagesBefore(conversationId, beforeSeq, limit)
        gate.await()
        return page
    }
}
