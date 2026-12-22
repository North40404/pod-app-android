package com.pod.app.feature.conversations

import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.SenderKind
import com.pod.app.ui.text.resolveForTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * task-123：群聊 quote 全流程回归（此前零 group quote 测试）。
 * 覆盖 group conversationType、自己消息 isMine=true / agent 消息 isMine=false 的 sender 标签、
 * 长按 target（ViewModel onQuote）、composer preview、send 带 replyToMessageId/seq、群聊 quote block。
 */
class GroupQuoteFlowTest {

    @Test
    fun `group quote flow works for own and agent messages and labels me only for isMine`() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val group = client.createGroup("项目组", listOf("a1"))
            assertEquals(ConversationType.GROUP, group.type)
            val vm = ChatViewModel(conversationId = group.conversationId, client = client, externalScope = scope)
            val loaded = awaitChatState(vm) { it.isGroup && it.title == "项目组" && it.titleResolved }
            assertEquals(ConversationType.GROUP, loaded.conversationType)
            assertTrue(loaded.isGroup)

            // 1) 自己（本账号）在群里发消息：isMine=true；引用预览应显示「我」而不是 senderName 的兜底。
            val ownId = assertNotNull(vm.send("我在群里的消息"))
            val sentState = awaitChatState(vm) { s ->
                s.messages.any { it.clientMsgId == ownId && it.state == MessageState.SYNCED }
            }
            val own = sentState.messages.single { it.clientMsgId == ownId }
            assertTrue(own.isMine, "自己群消息 isMine=true")
            assertEquals(MessageState.SYNCED, own.state)
            assertEquals(SenderKind.ACCOUNT, own.sender.kind)

            vm.onQuote(own)
            val ownPreview = assertNotNull(vm.state.value.quotePreview, "群聊 composer 预览")
            assertTrue(ownPreview.isMine, "群聊 own 引用预览保留 isMine")
            val ownFallback = UiText.senderName(ownPreview.sender.kind, ownPreview.sender.displayName).resolveForTest()
            assertEquals("我", QuoteLogic.quoteSenderLabel(ownPreview, "我", ownFallback), "own 引用 sender → 我")
            assertEquals(own.messageId, vm.state.value.quoteTarget?.messageId)
            assertEquals(own.seq, vm.state.value.quoteTarget?.seq)

            val ownReplyId = assertNotNull(vm.send("引用自己的群回复"))
            assertNull(vm.state.value.quoteTarget, "提交后清 composer 预览")
            val afterOwnReply = awaitChatState(vm) { s ->
                s.messages.any { it.clientMsgId == ownReplyId && it.state == MessageState.SYNCED }
            }
            val ownReply = afterOwnReply.messages.single { it.clientMsgId == ownReplyId }
            assertEquals(own.messageId, ownReply.replyToId)
            assertEquals(own.seq, ownReply.replyToSeq)
            val storedOwnReply = client.messagesLatest(group.conversationId, 200).messages.single { it.clientMsgId == ownReplyId }
            assertEquals(ConversationType.GROUP, client.conversations().single { it.conversationId == group.conversationId }.type)
            assertEquals(own.messageId, storedOwnReply.replyToId, "群聊 replyToMessageId 写回 group message row")
            assertEquals(own.seq, storedOwnReply.replyToSeq)
            val ownBlock = assertIs<QuoteBlock.Resolved>(vm.state.value.quoteBlockFor(ownReply))
            assertTrue(ownBlock.preview.isMine, "群聊 quote block 保留 own isMine")
            assertEquals("我", QuoteLogic.quoteSenderLabel(ownBlock.preview, "我", ownFallback))
            assertEquals(QuoteLogic.summaryText(own.text, own.attachments), ownBlock.preview.summary)

            // 2) 群里 agent 的 incoming 消息 isMine=false：预览/quote block 用 senderName（非「我」）。
            val agentMessage = client.simulateIncomingMessage(group.conversationId, "agent 群回复")
            val withAgent = awaitChatState(vm) { s -> s.messages.any { it.messageId == agentMessage.messageId } }
            val agent = withAgent.messages.single { it.messageId == agentMessage.messageId }
            assertFalse(agent.isMine, "群聊 agent 消息 isMine=false")
            assertEquals(SenderKind.AGENT, agent.sender.kind)
            vm.onQuote(agent)
            val agentPreview = assertNotNull(vm.state.value.quotePreview)
            assertFalse(agentPreview.isMine)
            val agentFallback = UiText.senderName(agentPreview.sender.kind, agentPreview.sender.displayName).resolveForTest()
            assertEquals(agentFallback, QuoteLogic.quoteSenderLabel(agentPreview, "我", agentFallback))
            assertTrue(agentFallback != "我", "非 own 引用不被误标为我（${agent.sender.displayName}）")

            val agentReplyId = assertNotNull(vm.send("引用 agent 的群回复"))
            val afterAgentReply = awaitChatState(vm) { s ->
                s.messages.any { it.clientMsgId == agentReplyId && it.state == MessageState.SYNCED }
            }
            val agentReply = afterAgentReply.messages.single { it.clientMsgId == agentReplyId }
            assertEquals(agent.messageId, agentReply.replyToId)
            assertEquals(agent.seq, agentReply.replyToSeq)
            val storedAgentReply = client.messagesLatest(group.conversationId, 200).messages.single { it.clientMsgId == agentReplyId }
            assertEquals(agent.messageId, storedAgentReply.replyToId)
            assertEquals(agent.seq, storedAgentReply.replyToSeq)
            val agentBlock = assertIs<QuoteBlock.Resolved>(vm.state.value.quoteBlockFor(agentReply))
            assertFalse(agentBlock.preview.isMine)
            assertEquals(agentFallback, QuoteLogic.quoteSenderLabel(agentBlock.preview, "我", agentFallback))
            assertEquals(agentFallback, UiText.senderName(agentBlock.preview.sender.kind, agentBlock.preview.sender.displayName).resolveForTest())
        } finally {
            scope.cancel()
            client.stop()
        }
    }
}
