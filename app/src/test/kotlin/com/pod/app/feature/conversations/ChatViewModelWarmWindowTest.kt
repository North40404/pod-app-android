package com.pod.app.feature.conversations

import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessagePage
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.WarmStartOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * task-12 I-01：warm 成功后 core 已 DELETE 旧窗口；已打开的 ChatViewModel 必须重读
 * messagesLatest 并替换 state.messages，不能靠 replay 事件 merge 把旧岛留在屏上。
 */
class ChatViewModelWarmWindowTest {

    @Test
    fun warmSuccessReplacesOpenedOldWindowInsteadOfMergingOldIsland() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fake = startedClient()
        try {
            val oldWindow = windowPage(fake, 801L..1000L, prefix = "old", hasMore = false, lastSeq = 1000L, floor = 800L)
            // 新窗口 latest limit=200，warm 后 messagesLatest(limit=50) 只取最新 50 条，hasMore 仍 true（1301..1450 本地还有）。
            val newLatestWindow = windowPage(fake, 1451L..1500L, prefix = "new", hasMore = true, lastSeq = 1500L, floor = 1300L)
            val client = WarmWindowClient(fake, oldWindow, newLatestWindow)
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)

            var state = viewModel.state.value
            assertEquals((801L..1000L).toList(), state.messages.map { it.seq })
            assertEquals(801L, state.headSeq)
            assertFalse(state.hasMore)
            assertEquals(1, client.messagesLatestCalls, "首屏只读一次")

            // 模拟 core warm_start 成功：新窗口 replay 先到（若旧实现会 merge 成 801..1000 + 1451..1500）。
            client.completeWarmSuccess()

            state = awaitChatState(viewModel) { it.messages.firstOrNull()?.seq == 1451L }
            assertEquals((1451L..1500L).toList(), state.messages.map { it.seq })
            assertTrue(state.messages.none { it.seq in 801L..1000L }, "旧 801..1000 窗口不能仍与 1451..1500 同屏")
            assertEquals(1451L, state.headSeq)
            assertTrue(state.hasMore, "hasMore 必须来自新 messagesLatest 页（新 floor 仍有本地更早窗口）")
            assertEquals(1500L, state.lastSeq)
            assertEquals(ChatPhase.CONTENT, state.phase)
            assertEquals(2, client.messagesLatestCalls, "warm 成功必须再读一次 messagesLatest")
        } finally {
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun staleWarmOutcomeDoesNotReloadOrTouchOpenedWindow() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fake = startedClient()
        try {
            val oldWindow = windowPage(fake, 801L..1000L, prefix = "old", hasMore = false, lastSeq = 1000L, floor = 800L)
            val newLatestWindow = windowPage(fake, 1451L..1500L, prefix = "new", hasMore = true, lastSeq = 1500L, floor = 1300L)
            val client = WarmWindowClient(fake, oldWindow, newLatestWindow)
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            assertEquals(1, client.messagesLatestCalls)

            client.emitStaleWarm()

            assertEquals(1, client.messagesLatestCalls, "stale outcome 不得触发重读")
            assertEquals((801L..1000L).toList(), viewModel.state.value.messages.map { it.seq })
            assertEquals(ChatPhase.CONTENT, viewModel.state.value.phase)
        } finally {
            scope.cancel()
            fake.stop()
        }
    }
}

private class WarmWindowClient(
    private val fake: FakePodCoreClient,
    private val oldWindow: MessagePage,
    private val newLatestWindow: MessagePage,
) : PodCoreClient by fake {
    private val eventFlow = MutableSharedFlow<CoreEvent>(extraBufferCapacity = 256)
    private val warmFlow = MutableSharedFlow<WarmStartOutcome>(extraBufferCapacity = 16)
    override val events: Flow<CoreEvent> = eventFlow
    override val warmStartResults: Flow<WarmStartOutcome> = warmFlow

    private var warmed = false
    var messagesLatestCalls: Int = 0
        private set

    override suspend fun messagesLatest(conversationId: String, limit: Int): MessagePage {
        if (conversationId != "c1") return fake.messagesLatest(conversationId, limit)
        messagesLatestCalls += 1
        return if (warmed) newLatestWindow else oldWindow
    }

    /** 先 replay 新窗口消息（旧实现会 merge 旧岛），再发 ConversationsChanged，最后发 host warm 成功通知。 */
    suspend fun completeWarmSuccess() {
        warmed = true
        for (message in newLatestWindow.messages) {
            eventFlow.emit(CoreEvent.MessageAppended(message, replay = true))
        }
        eventFlow.emit(CoreEvent.ConversationsChanged(1))
        warmFlow.emit(
            WarmStartOutcome(
                conversationId = "c1",
                fetched = 200,
                applied = 200,
                headSeq = 1301L,
                lastSeq = 1500L,
                recvSeq = 1500L,
                syncedSeq = 1500L,
                localFloorSeq = 1300L,
                stale = false,
            ),
        )
    }

    /** stale 回包：core 不写窗口也不 emit 事件；host 也不得 reload。 */
    suspend fun emitStaleWarm() {
        warmFlow.emit(
            WarmStartOutcome(
                conversationId = "c1",
                fetched = 0,
                applied = 0,
                headSeq = null,
                lastSeq = 0L,
                recvSeq = 0L,
                syncedSeq = 0L,
                localFloorSeq = 0L,
                stale = true,
            ),
        )
    }
}

private suspend fun windowPage(
    fake: FakePodCoreClient,
    seqRange: LongRange,
    prefix: String,
    hasMore: Boolean,
    lastSeq: Long,
    floor: Long,
): MessagePage {
    val template: Message = fake.messagesLatest("c1", 1).messages.first()
    val messages = seqRange.map { seq ->
        template.copy(
            rowId = seq,
            messageId = "$prefix-$seq",
            clientMsgId = null,
            seq = seq,
            text = "$prefix $seq",
        )
    }
    return MessagePage(
        messages = messages,
        hasMore = hasMore,
        headSeq = messages.first().seq,
        tailSeq = messages.last().seq,
        lastSeq = lastSeq,
        localFloorSeq = floor,
    )
}
