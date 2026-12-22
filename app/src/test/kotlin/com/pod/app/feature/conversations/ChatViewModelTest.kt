package com.pod.app.feature.conversations

import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.ConnectionPhase
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.FakePodCoreConfig
import com.pod.app.bridge.MemberKind
import com.pod.app.bridge.MemberRef
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessagePage
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.OlderHistoryOutcome
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.resolveForTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ChatViewModel 状态机单测：初始分页、beforeSeq 前插、乐观发送结算、失败重试、
 * 事件合并（新消息/已读/typing/连接）。
 *
 * 全部走 [com.pod.app.bridge.FakePodCoreClient]（内存实现，不发网络），
 * 用注入的 `Dispatchers.Unconfined` scope 获得确定性时序。
 */
class ChatViewModelTest {

    @Test
    fun initialPageLoadsLatestWindowAndMarksRead() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)

            var state = viewModel.state.value
            assertEquals(ChatPhase.CONTENT, state.phase)
            assertEquals("小助手", state.title)
            // c1 种子 45 条 < 50：一次拿全，没有更早的页
            assertEquals(45, state.messages.size)
            assertEquals(1L, state.messages.first().seq)
            assertEquals(45L, state.messages.last().seq)
            assertFalse(state.hasMore)
            // headSeq 是窗口内**最小**已确认 seq（下一次 beforeSeq 的锚点）：1..45 → 1
            assertEquals(1L, state.headSeq)
            assertTrue(state.messages.none { it.seq <= 0L })

            // 首屏加载完成但尚未 RESUMED：不得自动已读。
            assertEquals(43L, state.readSeq)
            assertEquals(2, state.unreadCount)

            // 进入 RESUMED 后才已读（本地立即清未读 + 上报 core）。
            viewModel.onScreenResumed()
            state = viewModel.state.value
            assertEquals(0, state.unreadCount)
            assertEquals(45L, state.readSeq)
            val conversation = client.conversations().single { it.conversationId == "c1" }
            assertEquals(45L, conversation.readSeq)
            assertEquals(0, conversation.unreadCount)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun firstPageFinishingAfterScreenPausedDoesNotMarkRead() = runBlocking {
        val scope = testScope()
        val fake = startedClient()
        val client = FirstPageGateClient(fake)
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            // 进入页面并 RESUMED，随后首屏返回前退到后台。
            viewModel.onScreenResumed()
            viewModel.onScreenPaused()
            assertEquals(43L, fake.conversations().single { it.conversationId == "c1" }.readSeq)
            assertEquals(2, fake.conversations().single { it.conversationId == "c1" }.unreadCount)

            client.firstPageGate.complete(Unit)

            val state = viewModel.state.value
            assertEquals(45, state.messages.size, "首屏消息照常加载")
            assertEquals(43L, state.readSeq, "后台完成的首屏不能推进已读游标")
            assertEquals(2, state.unreadCount, "后台完成的首屏不能把未读清零")
            val conversation = fake.conversations().single { it.conversationId == "c1" }
            assertEquals(43L, conversation.readSeq, "不能向 core 上报已读")
            assertEquals(2, conversation.unreadCount)
        } finally {
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun loadOlderPrependsEarlierPageAndStopsAtFloor() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            // 补到 55 条，让首屏 50 条窗口之外还有 5 条更早消息
            repeat(10) { index -> client.simulateIncomingMessage("c1", "补充消息 $index") }

            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            var state = viewModel.state.value
            assertEquals(50, state.messages.size)
            assertTrue(state.hasMore)
            assertEquals(6L, state.headSeq)

            viewModel.loadOlder()
            state = viewModel.state.value
            assertEquals(55, state.messages.size)
            assertEquals(1L, state.headSeq, "翻到本地最早一页")
            assertFalse(state.hasMore)
            assertEquals((1L..55L).toList(), state.messages.map { it.seq })
            assertEquals(55, state.messages.map { it.listKey }.toSet().size, "前插不能产生重复行")

            // hasMore=false 后不再请求，窗口保持稳定
            viewModel.loadOlder()
            assertEquals(55, viewModel.state.value.messages.size)
            assertFalse(viewModel.state.value.loadingOlder)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun sendShowsOptimisticRowThenSettlesInPlace() = runBlocking {
        val scope = testScope()
        // 结算延迟 50ms：验证「先显示 PENDING、后原地变 SYNCED」
        val client = startedClient(FakePodCoreConfig(sendSettleDelayMs = 50L))
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)

            val clientMsgId = viewModel.send("你好，Pod")
            assertNotNull(clientMsgId)
            val pending = viewModel.state.value.messages.single { it.clientMsgId == clientMsgId }
            assertEquals(MessageState.PENDING, pending.state)
            assertEquals(0L, pending.seq)
            assertTrue(pending.isMine)
            assertEquals("你好，Pod", pending.text)

            val settled = awaitChatState(viewModel) { state ->
                state.messages.any { it.clientMsgId == clientMsgId && it.state == MessageState.SYNCED }
            }
            val rows = settled.messages.filter { it.clientMsgId == clientMsgId }
            assertEquals(1, rows.size, "结算后仍是同一行")
            assertEquals(46L, rows.single().seq)
            assertNotNull(rows.single().messageId)
            assertEquals(46, settled.messages.size)
            assertEquals(46L, settled.messages.last().seq, "自己的新消息排在窗口末尾")
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun failedSendKeepsRowAndRetryReusesClientMsgId() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            client.failNextSend = CoreFailure.Transport(
                kind = TransportKind.CONNECT,
                detail = "fake network down",
                retryable = true,
            )
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)

            val clientMsgId = viewModel.send("会失败的消息")
            assertNotNull(clientMsgId)
            val failed = viewModel.state.value
            val failedRow = failed.messages.single { it.clientMsgId == clientMsgId }
            assertEquals(MessageState.FAILED, failedRow.state)
            assertEquals(0L, failedRow.seq)
            assertEquals("会失败的消息", failedRow.text)
            assertEquals(46, failed.messages.size, "失败行保留，不重复追加")
            assertEquals("transport.connect", failed.notice?.code)
            assertNotNull(failed.notice)
            assertEquals(
                "网络连接失败，请检查网络后重试",
                failed.notice?.message?.resolveForTest(),
                "发送失败横幅文案应来自资源映射",
            )

            viewModel.retry(clientMsgId)
            val retried = viewModel.state.value
            val rows = retried.messages.filter { it.clientMsgId == clientMsgId }
            assertEquals(1, rows.size, "重试复用同 clientMsgId，不能新增行")
            assertEquals(MessageState.SYNCED, rows.single().state)
            assertEquals(46L, rows.single().seq)
            assertEquals(46, retried.messages.size)
            assertNull(retried.notice, "重试成功后清掉错误横幅")
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun eventsMergeNewMessageAndDriveUnreadTypingAndConnection() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            // 先经历真实页面生命周期：RESUMED 后进入后台；后台期间新消息不得自动已读。
            viewModel.onScreenResumed()
            viewModel.onScreenPaused()

            // 新消息（对端）：窗口追加 + 会话按下发快照更新未读数（页面未 RESUMED，不自动已读）
            client.simulateIncomingMessage("c1", "新来的消息")
            var state = viewModel.state.value
            assertEquals(46, state.messages.size)
            assertEquals("新来的消息", state.messages.last().text)
            assertEquals(46L, state.messages.last().seq)
            assertEquals(1, state.unreadCount)

            // 页面 RESUMED → 自动已读（本地立即清 + 上报 core）
            viewModel.onScreenResumed()
            state = awaitChatState(viewModel) { it.readSeq >= 46L }
            assertEquals(46L, state.readSeq)
            assertEquals(0, state.unreadCount)

            // typing：按 expiresAt 展示，typing=false 立即清除
            client.simulatePeerTyping("c1", typing = true, durationMs = 5_000L)
            state = viewModel.state.value
            assertEquals("小助手", state.peerTyping?.displayName)
            client.simulatePeerTyping("c1", typing = false)
            assertNull(viewModel.state.value.peerTyping)

            // 连接阶段
            client.setConnectionPhaseForTest(ConnectionPhase.OFFLINE)
            assertEquals(ConnectionPhase.OFFLINE, viewModel.state.value.connectionPhase)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun screenResumeMarksReadAndPauseStopsAutoRead() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            viewModel.onScreenResumed() // 进入页面，清掉种子未读
            viewModel.onScreenPaused()

            client.simulateIncomingMessage("c1", "后台收到的消息")
            assertEquals(1, viewModel.state.value.unreadCount, "非 RESUMED 不自动已读")

            viewModel.onScreenResumed()
            assertEquals(0, viewModel.state.value.unreadCount)
            assertEquals(46L, viewModel.state.value.readSeq)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun replayMessageDoesNotMarkReadButNormalIncomingDoes() = runBlocking {
        val scope = testScope()
        val fake = startedClient()
        val client = MarkReadRecordingClient(fake)
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            viewModel.onScreenResumed()
            assertEquals(listOf("c1" to 45L), client.markReadCalls, "进入页面照常已读初始窗口")
            assertEquals(45L, viewModel.state.value.readSeq)
            val markCallsBeforeReplay = client.markReadCalls.size

            // I-07：warm/backfill/loadOlder 来的 replay 消息只合并窗口，不能触发已读上报。
            fake.simulateIncomingMessage("c1", "历史回放消息", replay = true)
            var state = viewModel.state.value
            assertEquals(46, state.messages.size)
            assertEquals(45L, state.readSeq, "replay 的 MessageAppended 不得推进 readSeq")
            assertEquals(markCallsBeforeReplay, client.markReadCalls.size, "replay 的 MessageAppended 不得调 markReadLatest")
            assertEquals(45L, fake.conversations().single { it.conversationId == "c1" }.readSeq)

            // 普通新消息仍按 RESUMED 自动已读（不能把整个自动已读一刀切掉）。
            fake.simulateIncomingMessage("c1", "真正的新消息")
            state = awaitChatState(viewModel) { it.readSeq >= 47L }
            assertEquals(47L, state.readSeq)
            assertTrue(client.markReadCalls.size > markCallsBeforeReplay)
            assertEquals(47L, client.markReadCalls.last().second)
        } finally {
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun nonFatalErrorEventShowsResourceNotice() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)

            client.simulateError(scope = "sync", debugMessage = "debug-only detail")
            val notice = viewModel.state.value.notice
            assertNotNull(notice)
            assertEquals("event.sync", notice.code)
            assertTrue(notice.retryable)
            assertEquals(
                "同步出现异常，稍后会自动重试",
                notice.message.resolveForTest(),
                "同步异常提示应由资源文案承载",
            )
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun typingRateLimitErrorEventIsIgnored() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)

            // 连续 start/stop 可能被服务端限流 429；typing 是尽力而为的瞬时状态，不弹“同步异常”横幅。
            client.simulateError(scope = "net.typing", debugMessage = "rate_limited")

            assertNull(viewModel.state.value.notice, "typing 429 不应显示同步异常横幅")
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun peerTypingWithoutDisplayNameLeavesFallbackToUiResource() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)

            client.simulatePeerTyping(
                conversationId = "c1",
                typing = true,
                member = MemberRef(MemberKind.AGENT, "a1", displayName = null),
                durationMs = 5_000L,
            )
            val typing = viewModel.state.value.peerTyping
            assertNotNull(typing)
            assertEquals(
                "",
                typing.displayName,
                "缺展示名时不在 ViewModel 里硬编码兜底文案，由 UI 资源兜底",
            )
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun incomingMessageWithAttachmentsKeepsMetadataAcrossMergeAndReload() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            val image = AttachmentInfo(
                fileId = "a".repeat(32),
                kind = "chat",
                name = "cat.png",
                mime = "image/png",
                size = 48L,
            )
            val file = AttachmentInfo(
                fileId = "b".repeat(32),
                kind = "drive",
                name = "report.pdf",
                mime = "application/pdf",
                size = 1024L,
            )

            client.simulateIncomingMessage(
                conversationId = "c1",
                text = "看图",
                attachments = listOf(image, file),
            )

            var last = viewModel.state.value.messages.last()
            assertEquals(46L, last.seq)
            assertEquals("看图", last.text)
            assertEquals(listOf(image, file), last.attachments, "事件合并不应丢附件元数据")

            // 重新加载首屏窗口：Fake 存了附件快照，消息仍有附件（附件 UI 依赖该元数据）。
            viewModel.retryInitial()
            last = viewModel.state.value.messages.single { it.seq == 46L }
            assertEquals(listOf(image, file), last.attachments)
            assertEquals(46, viewModel.state.value.messages.size)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun deletedContactConversationIsReadOnlyButHistoryStaysVisible() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            // 联系人删除后 Fake 只移除 agentStore，保留会话与消息（与真 core 语义一致）。
            client.deleteAgent("a1")
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)

            val state = viewModel.state.value
            assertTrue(state.readOnly, "已删联系人的 DM 应派生为只读")
            assertEquals(45, state.messages.size, "历史消息仍然可见")
            assertEquals("小助手", state.title, "会话标题与历史保留")

            // 只读态被 ViewModel 兜底：即使绕过隐藏输入框直接调用，也不会发消息/插乐观行。
            assertNull(viewModel.send("不应发送"))
            assertEquals(45, viewModel.state.value.messages.size)
            assertTrue(viewModel.state.value.messages.none { it.text == "不应发送" })
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun warmPendingEmptyWindowShowsLoadingThenEmptyAfterConversationsChanged() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            client.clearConversationMessages("c1")
            client.seedWarmPendingForTest("c1")
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            assertEquals(ChatPhase.LOADING, viewModel.state.value.phase)
            assertTrue(viewModel.state.value.awaitingWarmStart, "warm_pending 空窗口必须显示加载态，不能误报空态")
            assertTrue(viewModel.state.value.messages.isEmpty())

            val outcome = client.warmStartConversation("c1")
            assertFalse(outcome.stale)
            client.simulateConversationsChanged()
            val settled = awaitChatState(viewModel) { !it.awaitingWarmStart }
            assertEquals(ChatPhase.EMPTY, settled.phase)
            assertTrue(settled.messages.isEmpty())
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun conversationsChangedRechecksPendingForAnInitiallyEmptyChat() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            client.clearConversationMessages("c1")
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            assertEquals(ChatPhase.EMPTY, viewModel.state.value.phase)
            assertFalse(viewModel.state.value.awaitingWarmStart)

            client.seedWarmPendingForTest("c1")
            client.simulateConversationsChanged()
            val awaiting = awaitChatState(viewModel) { it.awaitingWarmStart }
            assertEquals(ChatPhase.LOADING, awaiting.phase, "新标记 pending 的空会话必须从空态切到加载态")
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun warmStartReplayMessageRefreshesEmptyWaitingChat() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            client.clearConversationMessages("c1")
            client.seedWarmPendingForTest("c1")
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            assertEquals(ChatPhase.LOADING, viewModel.state.value.phase)

            client.warmStartConversation("c1")
            client.simulateIncomingMessage("c1", "窗口回放消息", replay = true)
            assertEquals(ChatPhase.CONTENT, viewModel.state.value.phase)
            assertEquals(1, viewModel.state.value.messages.size)
            client.simulateConversationsChanged()
            val settled = awaitChatState(viewModel) { !it.awaitingWarmStart }
            assertEquals(ChatPhase.CONTENT, settled.phase)
            assertEquals("窗口回放消息", settled.messages.single().text)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun remoteOlderRequiresUserGestureAndNeverWritesServerHasMoreToLocalPage() = runBlocking {
        val scope = testScope()
        val client = olderBoundaryClient()
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            var state = viewModel.state.value
            assertEquals(20, state.messages.size)
            assertFalse(state.hasMore)
            assertEquals(26L, state.headSeq)
            assertTrue(state.canRequestRemoteOlder)

            // 自动布局/首屏（userInitiated=false）不能回源；只有用户显式上滑才可。
            viewModel.loadOlder(userInitiated = false)
            assertTrue(client.loadOlderCalls.isEmpty())

            viewModel.loadOlder(userInitiated = true)
            assertEquals(listOf(Triple("c1", 26L, 50)), client.loadOlderCalls)
            state = viewModel.state.value
            assertEquals(30, state.messages.size)
            assertFalse(state.hasMore, "serverHasMore=true 不能写回本地 MessagePage.hasMore")
            assertEquals(true, state.remoteHasMore)
            assertEquals(RemoteOlderState.IDLE, state.remoteOlderState)
            assertEquals(16L, state.headSeq)

            viewModel.loadOlder(userInitiated = true)
            state = viewModel.state.value
            assertEquals(2, client.loadOlderCalls.size)
            assertEquals((1L..45L).toList(), state.messages.map { it.seq })
            assertFalse(state.hasMore)
            assertEquals(false, state.remoteHasMore)
            assertEquals(RemoteOlderState.COMPLETED, state.remoteOlderState)

            // 已完成：再次上滑不再回源。
            viewModel.loadOlder(userInitiated = true)
            assertEquals(2, client.loadOlderCalls.size)
            assertEquals(RemoteOlderState.COMPLETED, viewModel.state.value.remoteOlderState)
        } finally {
            scope.cancel()
            client.fake.stop()
        }
    }

    @Test
    fun remoteOlderFailureRetriesOnExplicitActionAndRetainsLocalWindow() = runBlocking {
        val scope = testScope()
        val client = olderBoundaryClient()
        try {
            client.failOnce = CoreException(CoreFailure.Transport(TransportKind.TIMEOUT, "timeout", true))
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            viewModel.loadOlder(userInitiated = true)
            var state = viewModel.state.value
            assertEquals(1, client.loadOlderCalls.size)
            assertFalse(state.loadingOlder)
            assertEquals(RemoteOlderState.FAILED, state.remoteOlderState)
            assertNotNull(state.remoteOlderError)
            assertNotNull(state.notice)
            assertEquals(20, state.messages.size, "失败不能丢掉本地窗口")
            assertFalse(state.hasMore)

            viewModel.retryRemoteOlder()
            state = viewModel.state.value
            assertEquals(2, client.loadOlderCalls.size)
            assertEquals(30, state.messages.size)
            assertEquals(RemoteOlderState.IDLE, state.remoteOlderState)
            assertEquals(true, state.remoteHasMore)
            assertNull(state.remoteOlderError)
            assertTrue(state.hasMore == false)
        } finally {
            scope.cancel()
            client.fake.stop()
        }
    }

    @Test
    fun remoteOlderResultAfterClearEpochIsDiscarded() = runBlocking {
        val scope = testScope()
        val client = olderBoundaryClient()
        try {
            client.gate = CompletableDeferred()
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            viewModel.loadOlder(userInitiated = true)
            assertTrue(viewModel.state.value.loadingOlder)
            assertEquals(1, client.loadOlderCalls.size)

            viewModel.onMenuAction(ChatMenuAction.CLEAR_MESSAGES)
            viewModel.confirmClearMessages()
            assertEquals(ChatPhase.EMPTY, viewModel.state.value.phase)
            assertTrue(viewModel.state.value.messages.isEmpty())

            client.gate!!.complete(Unit)
            delay(20)
            val state = viewModel.state.value
            assertEquals(ChatPhase.EMPTY, state.phase)
            assertTrue(state.messages.isEmpty(), "清空后迟到的远端页必须按 epoch 丢弃")
            assertEquals(RemoteOlderState.IDLE, state.remoteOlderState)
        } finally {
            scope.cancel()
            client.fake.stop()
        }
    }
}

/** 本地窗口止于 headSeq=26 且 hasMore=false；远端两页脚本用于 loadOlderMessages 测试。 */
private class OlderBoundaryClient(
    val fake: FakePodCoreClient,
    private val localPage: MessagePage,
    private val olderPages: Map<Long, MessagePage>,
    private val outcomes: Map<Long, OlderHistoryOutcome>,
) : PodCoreClient by fake {
    val loadOlderCalls = mutableListOf<Triple<String, Long, Int>>()
    var failOnce: CoreException? = null
    var gate: CompletableDeferred<Unit>? = null

    override suspend fun messagesLatest(conversationId: String, limit: Int): MessagePage =
        if (conversationId == "c1") localPage else fake.messagesLatest(conversationId, limit)

    override suspend fun messagesBefore(conversationId: String, beforeSeq: Long, limit: Int): MessagePage {
        if (conversationId == "c1") olderPages[beforeSeq]?.let { return it }
        return fake.messagesBefore(conversationId, beforeSeq, limit)
    }

    override suspend fun loadOlderMessages(
        conversationId: String,
        beforeSeq: Long,
        limit: Int,
    ): OlderHistoryOutcome {
        loadOlderCalls += Triple(conversationId, beforeSeq, limit)
        gate?.await()
        failOnce?.let { failure ->
            failOnce = null
            throw failure
        }
        return outcomes[beforeSeq] ?: error("no scripted older outcome for beforeSeq=$beforeSeq")
    }
}

private suspend fun olderBoundaryClient(): OlderBoundaryClient {
    val fake = startedClient()
    val all = fake.messagesLatest("c1", 100).messages
    fun page(seqRange: LongRange, hasMore: Boolean = false): MessagePage {
        val messages = all.filter { it.seq in seqRange }
        return MessagePage(
            messages = messages,
            hasMore = hasMore,
            headSeq = messages.firstOrNull()?.seq,
            tailSeq = messages.lastOrNull()?.seq,
            lastSeq = 45L,
            localFloorSeq = 1L,
        )
    }
    val outcomes = mapOf(
        26L to OlderHistoryOutcome("c1", fetched = 10, applied = 10, headSeq = 16, tailSeq = 25, localFloorSeq = 15, serverHasMore = true, retainedFromSeq = 1),
        16L to OlderHistoryOutcome("c1", fetched = 15, applied = 15, headSeq = 1, tailSeq = 15, localFloorSeq = 0, serverHasMore = false, retainedFromSeq = 1),
    )
    return OlderBoundaryClient(
        fake = fake,
        localPage = page(26L..45L),
        olderPages = mapOf(26L to page(16L..25L), 16L to page(1L..15L)),
        outcomes = outcomes,
    )
}

private class MarkReadRecordingClient(
    private val fake: FakePodCoreClient,
) : PodCoreClient by fake {
    val markReadCalls = mutableListOf<Pair<String, Long>>()

    override suspend fun markRead(conversationId: String, readSeq: Long) {
        markReadCalls += conversationId to readSeq
        fake.markRead(conversationId, readSeq)
    }
}

private class FirstPageGateClient(
    private val fake: FakePodCoreClient,
) : PodCoreClient by fake {
    val firstPageGate = CompletableDeferred<Unit>()

    override suspend fun messagesLatest(conversationId: String, limit: Int): MessagePage {
        val page = fake.messagesLatest(conversationId, limit)
        firstPageGate.await()
        return page
    }
}
