package com.pod.app.feature.conversations

import com.pod.app.bridge.ContextMessage
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessageContextWindow
import com.pod.app.bridge.MessageSender
import com.pod.app.bridge.SenderKind
import com.pod.app.bridge.TransportKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** FFI19 引用发送 / 本地 jump / readMessageContext transient / after partial / 只读 回归。 */
class ChatQuoteFlowTest {

    private fun quotePointerTo(target: Message): Message = target.copy(
        rowId = -999L,
        messageId = "quote-click-only",
        clientMsgId = null,
        seq = 0L,
        text = "",
        state = com.pod.app.bridge.MessageState.SYNCED,
        replyToId = target.messageId,
        replyToSeq = target.seq,
        isMine = false,
    )

    @Test
    fun `quote text send carries reply pointer clears preview and retry keeps persisted pointer`() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val vm = ChatViewModel(conversationId = "c1", client = client, externalScope = scope, now = { 1_760_000_000_000L })
            val loaded = awaitChatState(vm) { it.phase == ChatPhase.CONTENT && it.messages.isNotEmpty() && it.titleResolved }
            val target = loaded.messages.first { it.state == com.pod.app.bridge.MessageState.SYNCED && it.messageId != null && it.sender.kind != com.pod.app.bridge.SenderKind.SYSTEM }

            vm.onQuote(target)
            assertNotNull(vm.state.value.quoteTarget)
            val preview = assertNotNull(vm.state.value.quotePreview)
            assertEquals(QuoteLogic.summaryText(target.text, target.attachments), preview.summary)
            assertEquals(target.messageId, vm.state.value.quoteTarget?.messageId)
            assertEquals(target.seq, vm.state.value.quoteTarget?.seq)
            vm.cancelQuote()
            assertNull(vm.state.value.quoteTarget, "取消引用预览")
            vm.onQuote(target)
            assertNotNull(vm.state.value.quotePreview)

            // 发送失败：乐观 failed 行保留引用块与指针，composer 预览已清。
            client.failNextSend = CoreFailure.Transport(TransportKind.TIMEOUT, "timeout", true)
            val failedId = assertNotNull(vm.send("带引用的回复"))
            assertNull(vm.state.value.quoteTarget, "提交后清引用预览")
            assertNull(vm.state.value.quotePreview)
            val failed = awaitChatState(vm) { state -> state.messages.any { it.clientMsgId == failedId && it.state == com.pod.app.bridge.MessageState.FAILED } }
            val failedRow = failed.messages.single { it.clientMsgId == failedId }
            assertEquals(target.messageId, failedRow.replyToId)
            assertEquals(target.seq, failedRow.replyToSeq)

            // 重试：不重新选择引用；core/Fake existing-row 路径保留 pointer。
            vm.retry(failedId)
            val settled = awaitChatState(vm) { state -> state.messages.any { it.clientMsgId == failedId && it.state == com.pod.app.bridge.MessageState.SYNCED } }
            val row = settled.messages.single { it.clientMsgId == failedId }
            assertEquals(target.messageId, row.replyToId)
            assertEquals(target.seq, row.replyToSeq)
            val dbRow = client.messagesLatest("c1", 200).messages.single { it.clientMsgId == failedId }
            assertEquals(target.messageId, dbRow.replyToId, "wire/Fake 持久 pointer 来自 messages row")
            assertEquals(target.seq, dbRow.replyToSeq)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun `local main window hit jumps without network and highlights target`() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val vm = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            val loaded = awaitChatState(vm) { it.phase == ChatPhase.CONTENT && it.messages.isNotEmpty() }
            val target = loaded.messages.last { it.messageId != null && it.seq > 0L }
            vm.jumpToQuote(quotePointerTo(target))
            val state = vm.state.value
            assertEquals(target.messageId, state.highlightMessageKey)
            assertTrue(state.highlightNonce > 0L)
            assertNull(state.quoteJump, "本地命中 0 network，不进入 transient")
            assertTrue(client.readMessageContextCalls.isEmpty(), "本地命中不得调用 readMessageContext")
            assertNull(state.notice)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    /** 造 55 条本地消息；新建 VM 的 latest 窗口=seq6..55（seq1 在主窗口外）。 */
    private suspend fun seededWideClient(): com.pod.app.bridge.FakePodCoreClient {
        val client = startedClient()
        repeat(10) { i -> client.simulateIncomingMessage("c1", "seed-$i") }
        return client
    }

    @Test
    fun `remote jump opens read-only transient window caches source and return latest reloads main window`() = runBlocking {
        val scope = testScope()
        val client = seededWideClient()
        try {
            val vm = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            val loaded = awaitChatState(vm) { it.phase == ChatPhase.CONTENT && it.messages.size == 50 }
            val target = client.messagesLatest("c1", 200).messages.first { it.seq == 1L }
            assertFalse(loaded.messages.any { it.messageId == target.messageId }, "目标不在主窗口")
            vm.onScreenResumed()
            val beforeRead = vm.state.value.readSeq
            val beforeUnread = vm.state.value.unreadCount
            val mainBefore = vm.state.value.messages.map { it.listKey }

            vm.jumpToQuote(quotePointerTo(target))
            val jumped = awaitChatState(vm) { it.quoteJump != null }
            val jump = assertNotNull(jumped.quoteJump)
            assertEquals(target.messageId, jump.targetMessageId)
            assertEquals(target.seq, jump.targetSeq)
            assertTrue(jump.afterLoaded)
            assertNull(jump.afterErrorCode)
            assertEquals(51, jump.messages.size, "before=T+1 取 seq1；after=T 取 seq2..51（limit50）")
            assertEquals(1L, jump.messages.first().seq)
            assertEquals(51L, jump.messages.last().seq)
            assertEquals(target.messageId, jump.messages.first().messageId)
            assertTrue(jump.messages.all { it.rowId < 0L && it.state == com.pod.app.bridge.MessageState.SYNCED })
            assertEquals(1, client.readMessageContextCalls.size)
            val call = client.readMessageContextCalls.single()
            assertEquals("c1", call.conversationId)
            assertEquals(target.messageId, call.targetMessageId)
            assertEquals(1L, call.targetSeq)
            assertEquals(50, call.limit)
            assertEquals(mainBefore, jumped.messages.map { it.listKey }, "transient 不并入主窗口 messages")
            assertEquals(beforeRead, jumped.readSeq, "jump 不改 readSeq")
            assertEquals(beforeUnread, jumped.unreadCount, "jump 不 markRead/不改 unread")
            assertEquals(target.messageId, jumped.highlightMessageKey)
            assertNotNull(jumped.quoteSources[target.messageId], "context 原文进内存缓存")

            // transient 只读：无 composer/无引用入口/不能重试/不能再 quote/jump。
            assertNull(vm.send("transient 不许发"))
            vm.onQuote(jump.messages.first())
            assertNull(vm.state.value.quoteTarget, "transient 消息不能作为引用目标")
            vm.jumpToQuote(quotePointerTo(target))
            assertEquals(1, client.readMessageContextCalls.size, "transient 内 quote 块不可再 jump")

            vm.returnFromQuoteJump()
            val back = awaitChatState(vm) { it.quoteJump == null && it.phase == ChatPhase.CONTENT && it.messages.size == 50 }
            assertEquals(mainBefore, back.messages.map { it.listKey }, "回最新不合并 transient seq1..5")
            assertNull(back.highlightMessageKey)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun `after non-auth failure yields before-only partial and explicit retry reloads after`() = runBlocking {
        val scope = testScope()
        val client = seededWideClient()
        try {
            val vm = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            val loaded = awaitChatState(vm) { it.phase == ChatPhase.CONTENT && it.messages.size == 50 }
            val target = client.messagesLatest("c1", 200).messages.first { it.seq == 1L }
            client.failReadMessageContextAfter = CoreFailure.Transport(TransportKind.TIMEOUT, "after timeout", true)
            vm.jumpToQuote(quotePointerTo(target))
            val partial = awaitChatState(vm) { it.quoteJump != null }
            val jump = assertNotNull(partial.quoteJump)
            assertTrue(jump.afterLoaded.not())
            assertEquals("transport.timeout", jump.afterErrorCode)
            assertEquals(listOf(1L), jump.messages.map { it.seq }, "after 失败只展示 before 页（含目标）")
            assertEquals(target.messageId, jump.messages.single().messageId)
            assertEquals(1, client.readMessageContextCalls.size)

            vm.retryQuoteJump()
            val complete = awaitChatState(vm) { it.quoteJump?.afterLoaded == true }
            val retried = assertNotNull(complete.quoteJump)
            assertEquals(51, retried.messages.size)
            assertEquals(1L, retried.messages.first().seq)
            assertEquals(2, client.readMessageContextCalls.size, "重试只重做同一 before/after（无第三次链式请求）")
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun `target missing and AuthRequired never open jump window`() = runBlocking {
        val scope = testScope()
        val client = seededWideClient()
        try {
            val vm = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            val loaded = awaitChatState(vm) { it.phase == ChatPhase.CONTENT && it.messages.size == 50 }
            val target = client.messagesLatest("c1", 200).messages.first { it.seq == 1L }
            val missing = quotePointerTo(target).copy(replyToId = "no-such-message")
            vm.jumpToQuote(missing)
            val missingState = awaitChatState(vm) { !it.quoteJumpLoading && it.notice != null }
            assertNull(missingState.quoteJump)
            assertEquals("quote_unavailable", missingState.notice?.code)
            assertEquals(1, client.readMessageContextCalls.size)
            assertTrue(loaded.messages.map { it.listKey } == missingState.messages.map { it.listKey }, "失败保持主窗口")

            // AuthRequired：handler 抛 401 错误 → host 不打开 jump、不 partial；notice 清空。
            vm.dismissNotice()
            client.readMessageContextHandler = { _, _, _, _ -> throw CoreException(CoreFailure.AuthRequired("401")) }
            vm.jumpToQuote(quotePointerTo(target))
            val authState = awaitChatState(vm) { !it.quoteJumpLoading }
            assertNull(authState.quoteJump)
            assertNull(authState.notice, "AuthRequired 由既有会话流处理，不打开 jump/不显示 before-only partial")
            assertEquals(2, client.readMessageContextCalls.size)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun `remote system or empty-content target is treated as unavailable and never opens transient`() = runBlocking {
        val scope = testScope()
        val client = seededWideClient()
        try {
            val vm = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            val loaded = awaitChatState(vm) { it.phase == ChatPhase.CONTENT && it.messages.size == 50 }
            val target = client.messagesLatest("c1", 200).messages.first { it.seq == 1L }
            val pointer = quotePointerTo(target)
            val mainKeys = loaded.messages.map { it.listKey }

            // remote 返回 targetFound=true，但 target sender=SYSTEM：host 侧 H-4 → 原文不可用，不打开 transient。
            client.readMessageContextHandler = { _, _, _, _ ->
                MessageContextWindow(
                    messages = listOf(
                        ContextMessage(
                            messageId = target.messageId!!,
                            conversationId = "c1",
                            seq = 1L,
                            atMs = target.atMs,
                            sender = MessageSender(SenderKind.SYSTEM, id = null, displayName = "系统"),
                            text = "系统提示",
                            isMine = false,
                        ),
                    ),
                    targetFound = true,
                    afterLoaded = true,
                )
            }
            vm.jumpToQuote(pointer)
            val systemState = awaitChatState(vm) { !it.quoteJumpLoading && it.notice != null }
            assertNull(systemState.quoteJump, "SYSTEM target 不得打开只读 transient")
            assertEquals("quote_unavailable", systemState.notice?.code)
            assertNull(systemState.quoteSources[target.messageId], "不可引用 target 不得进入 quote 原文缓存")
            assertNull(systemState.highlightMessageKey)
            assertEquals(mainKeys, systemState.messages.map { it.listKey }, "主窗口保持")
            assertEquals(1, client.readMessageContextCalls.size)

            // 其他不可引用：target 无文本/无附件（previewOf null）也必须 unavailable、不打开 jump。
            vm.dismissNotice()
            client.readMessageContextHandler = { _, _, _, _ ->
                MessageContextWindow(
                    messages = listOf(
                        ContextMessage(
                            messageId = target.messageId!!,
                            conversationId = "c1",
                            seq = 1L,
                            atMs = target.atMs,
                            sender = MessageSender(SenderKind.AGENT, id = "a1", displayName = "小助手"),
                            text = "",
                            attachments = emptyList(),
                            isMine = false,
                        ),
                    ),
                    targetFound = true,
                    afterLoaded = true,
                )
            }
            vm.jumpToQuote(pointer)
            val emptyState = awaitChatState(vm) { !it.quoteJumpLoading && it.notice != null }
            assertNull(emptyState.quoteJump)
            assertEquals("quote_unavailable", emptyState.notice?.code)
            assertNull(emptyState.quoteSources[target.messageId])
            assertEquals(2, client.readMessageContextCalls.size)
            assertEquals(mainKeys, emptyState.messages.map { it.listKey })
        } finally {
            scope.cancel()
            client.stop()
        }
    }

}
