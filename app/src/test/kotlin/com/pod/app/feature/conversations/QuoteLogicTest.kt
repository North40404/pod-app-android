package com.pod.app.feature.conversations

import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.ContextMessage
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessageSender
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

/** ** task-113 引用摘要/解析纯逻辑（80 Unicode scalar、空白折叠、附件-only、原文不可用、H-4 host 侧）。 */
class QuoteLogicTest {

    private fun message(
        id: String = "m1",
        seq: Long = 1L,
        text: String = "hello",
        state: MessageState = MessageState.SYNCED,
        senderKind: SenderKind = SenderKind.AGENT,
        senderName: String? = "小助手",
        atMs: Long = 10_000L,
        attachments: List<AttachmentInfo> = emptyList(),
        replyToId: String? = null,
        replyToSeq: Long? = null,
        isMine: Boolean = false,
    ): Message = Message(
        rowId = seq,
        conversationId = "c1",
        messageId = id,
        clientMsgId = null,
        seq = seq,
        atMs = atMs,
        sender = MessageSender(kind = senderKind, id = "s1", displayName = senderName),
        text = text,
        state = state,
        isMine = isMine,
        attachments = attachments,
        replyToId = replyToId,
        replyToSeq = replyToSeq,
    )

    @Test
    fun `summary collapses whitespace keeps zero width and truncates by unicode scalar`() {
        assertEquals("你好 世界\u200B new", QuoteLogic.collapseWhitespace(" 你好\u3000世界\u200B\n new  "))
        assertEquals("a b", QuoteLogic.collapseWhitespace(" a\t\r\n b "))

        val emoji80 = "😀".repeat(80)
        assertEquals(80, emoji80.codePointCount(0, emoji80.length))
        assertEquals(emoji80, QuoteLogic.summaryText(emoji80, emptyList()), "80 scalar 不截断/不裂 emoji")
        val emoji81 = "😀".repeat(81)
        val truncated = assertNotNull(QuoteLogic.summaryText(emoji81, emptyList()))
        assertEquals(emoji80 + "…", truncated, "超出 80 scalar 追加 …，不按 UTF-16 code unit")
        assertEquals(81, truncated.codePointCount(0, truncated.length))
        assertFalse(truncated.contains("\uFFFD"), "不产生替换字符（emoji 未裂）")

        val bmp = "汉".repeat(81)
        assertEquals("汉".repeat(80) + "…", QuoteLogic.summaryText(bmp, emptyList()))
        assertEquals("汉".repeat(80), QuoteLogic.summaryText("汉".repeat(80), emptyList()))
    }

    @Test
    fun `attachment only summaries match H2 format and whitespace text uses attachments`() {
        val one = listOf(AttachmentInfo(fileId = "f1", kind = "chat", name = "  报告.pdf  "))
        assertEquals("[附件] 报告.pdf", QuoteLogic.summaryText("  ", one))
        assertEquals(
            "[附件] 未命名文件",
            QuoteLogic.summaryText("", listOf(AttachmentInfo(fileId = "f1", kind = "chat", name = "  "))),
        )
        val three = listOf(
            AttachmentInfo(fileId = "f1", kind = "chat", name = "a.png"),
            AttachmentInfo(fileId = "f2", kind = "chat", name = "b.png"),
            AttachmentInfo(fileId = "f3", kind = "chat", name = "c.png"),
        )
        assertEquals("[附件] a.png 等 3 个文件", QuoteLogic.summaryText("\n", three))
        assertNull(QuoteLogic.summaryText("   ", emptyList()), "text/attachments 都空 → 原文不可用兜底")
        assertEquals("普通文本", QuoteLogic.summaryText("  普通文本  ", three), "有文本优先文本")
    }

    @Test
    fun `only synced non-system messages with id and seq are quotable`() {
        assertNotNull(QuoteLogic.targetOf(message()))
        assertNull(QuoteLogic.targetOf(message(state = MessageState.PENDING)))
        assertNull(QuoteLogic.targetOf(message(state = MessageState.FAILED)))
        assertNull(QuoteLogic.targetOf(message(state = MessageState.ABANDONED)))
        assertNull(QuoteLogic.targetOf(message(senderKind = SenderKind.SYSTEM)))
        assertNull(QuoteLogic.targetOf(message(seq = 0L)))
        assertNull(QuoteLogic.targetOf(message(id = "")))
        val own = message(senderKind = SenderKind.ACCOUNT, isMine = true)
        assertEquals(QuoteTarget("m1", 1L), QuoteLogic.targetOf(own), "自己的 synced 消息可引用")
    }

    @Test
    fun `quote block resolves main window then cache and marks unavailable boundaries`() {
        val target = message(id = "t1", seq = 10L, text = "被引用原文", atMs = 3_600_000L)
        val quoteMsg = message(id = "m2", seq = 11L, replyToId = "t1", replyToSeq = 10L)
        val mainBlock = assertIs<QuoteBlock.Resolved>(
            QuoteLogic.blockFor(quoteMsg, listOf(target, quoteMsg), emptyMap()),
        )
        assertEquals("被引用原文", mainBlock.preview.summary)
        assertEquals("小助手", mainBlock.preview.sender.displayName)
        assertEquals(ConversationTime.messageTime(3_600_000L), mainBlock.preview.timeLabel)
        assertEquals(10L, mainBlock.targetSeq)
        assertTrue(mainBlock.canJump)

        // 主窗口不在 → 缓存可解析。
        val cached = assertIs<QuoteBlock.Resolved>(
            QuoteLogic.blockFor(quoteMsg, listOf(quoteMsg), mapOf("t1" to target)),
        )
        assertEquals("被引用原文", cached.preview.summary)

        // 主窗口 messageId 命中但 seq 不一致 → 不算命中（转缓存/不可用），不把另一条当原文。
        val wrongSeq = message(id = "t1", seq = 99L, text = "另一条同名 id")
        assertIs<QuoteBlock.Unavailable>(QuoteLogic.blockFor(quoteMsg, listOf(wrongSeq, quoteMsg), emptyMap()))

        // 本地没有目标：有 seq 可点 jump；无 seq 不可点。
        val noLocal = QuoteLogic.blockFor(quoteMsg, listOf(quoteMsg), emptyMap())
        val unavailable = assertIs<QuoteBlock.Unavailable>(noLocal)
        assertTrue(unavailable.canJump)
        assertEquals(10L, unavailable.targetSeq)
        val legacy = quoteMsg.copy(replyToSeq = null)
        val legacyBlock = assertIs<QuoteBlock.Unavailable>(QuoteLogic.blockFor(legacy, listOf(legacy), emptyMap()))
        assertFalse(legacyBlock.canJump, "legacy 无 seq 只能本地 messageId 命中，否则不可跳")
        assertNull(QuoteLogic.blockFor(message(id = "none"), listOf(message(id = "none")), emptyMap()))
    }

    @Test
    fun `system or unsettled main target is unavailable and not jumpable`() {
        val quoteMsg = message(id = "m2", seq = 11L, replyToId = "sys", replyToSeq = 10L)
        val systemTarget = message(id = "sys", seq = 10L, senderKind = SenderKind.SYSTEM, text = "系统")
        val block = assertIs<QuoteBlock.Unavailable>(QuoteLogic.blockFor(quoteMsg, listOf(systemTarget, quoteMsg), emptyMap()))
        assertFalse(block.canJump, "SYSTEM target 不采用摘要也不发起 jump")

        val pending = message(id = "p1", seq = 9L, state = MessageState.PENDING)
        val pendingQuote = message(id = "m3", seq = 12L, replyToId = "p1", replyToSeq = 0L)
        val pb = assertIs<QuoteBlock.Unavailable>(QuoteLogic.blockFor(pendingQuote, listOf(pending, pendingQuote), emptyMap()))
        assertFalse(pb.canJump)
    }

    @Test
    fun `preview for target and context message mapping preserve pointer and transient shape`() {
        val target = message(id = "t1", seq = 4L, text = "原文")
        val targetQuote = assertNotNull(QuoteLogic.targetOf(target))
        assertEquals("原文", QuoteLogic.previewForTarget(targetQuote, listOf(target), emptyMap())?.summary)
        assertNull(QuoteLogic.previewForTarget(QuoteTarget("t1", 5L), listOf(target), emptyMap()), "seq 不匹配")

        val context = ContextMessage(
            messageId = "ctx-1",
            conversationId = "c1",
            seq = 9L,
            atMs = 123L,
            sender = MessageSender(SenderKind.AGENT, "a1", "Agent"),
            text = "",
            attachments = listOf(AttachmentInfo("f1", "chat", "x.png")),
            isMine = false,
            replyToId = "t1",
            replyToSeq = 4L,
        )
        val display = QuoteLogic.toDisplayMessage(context)
        assertEquals(-9L, display.rowId)
        assertEquals("ctx-1", display.messageId)
        assertEquals(MessageState.SYNCED, display.state)
        assertNull(display.clientMsgId)
        assertEquals("t1", display.replyToId)
        assertEquals(4L, display.replyToSeq)
        assertEquals("[附件] x.png", QuoteLogic.summaryText(display.text, display.attachments))
    }

    @Test
    fun `own quote preview keeps isMine through main cache and context and labels me instead of fallback`() {
        // 用户截图根因：自己消息 sender.displayName 为空 → senderName(ACCOUNT, null) 兜底「对方」。
        val own = message(
            id = "own1",
            seq = 3L,
            text = "",
            senderKind = SenderKind.ACCOUNT,
            senderName = null,
            isMine = true,
            attachments = listOf(AttachmentInfo("f1", "chat", "my.pdf")),
        )
        val ownPreview = assertNotNull(QuoteLogic.previewOf(own))
        assertTrue(ownPreview.isMine, "QuotePreview 必须保留 own message.isMine")
        assertEquals("[附件] my.pdf", ownPreview.summary, "own 附件-only 引用摘要仍正确")
        val fallback = UiText.senderName(SenderKind.ACCOUNT, null).resolveForTest()
        assertEquals("对方", fallback, "无 isMine 时旧 senderName 兜底确实会得到「对方」")
        assertEquals("我", QuoteLogic.quoteSenderLabel(ownPreview, "我", fallback))

        val reply = message(id = "r-own", seq = 4L, replyToId = "own1", replyToSeq = 3L)
        val mainBlock = assertIs<QuoteBlock.Resolved>(QuoteLogic.blockFor(reply, listOf(own, reply), emptyMap()))
        assertTrue(mainBlock.preview.isMine, "主窗口解析保留 isMine")
        assertEquals("我", QuoteLogic.quoteSenderLabel(mainBlock.preview, "我", fallback))

        val cacheBlock = assertIs<QuoteBlock.Resolved>(QuoteLogic.blockFor(reply, listOf(reply), mapOf("own1" to own)))
        assertTrue(cacheBlock.preview.isMine, "quoteSources cache 解析保留 isMine")
        assertEquals("我", QuoteLogic.quoteSenderLabel(cacheBlock.preview, "我", fallback))

        val contextOwn = ContextMessage(
            messageId = "ctx-own",
            conversationId = "c1",
            seq = 8L,
            atMs = 10_000L,
            sender = MessageSender(SenderKind.ACCOUNT, "acc1", null),
            text = "自己的上下文原文",
            isMine = true,
        )
        val displayOwn = QuoteLogic.toDisplayMessage(contextOwn)
        assertTrue(displayOwn.isMine, "ContextMessage → 临时 Message 保留 isMine")
        val contextPreview = assertNotNull(QuoteLogic.previewOf(displayOwn))
        assertTrue(contextPreview.isMine, "transient context 的 QuotePreview 也保留 isMine")
        assertEquals("我", QuoteLogic.quoteSenderLabel(contextPreview, "我", fallback))

        // 非 own（agent）保持 senderName 兜底，不被误标「我」。
        val agent = message(id = "agent1", seq = 2L, text = "agent 原文", senderKind = SenderKind.AGENT, senderName = "小助手", isMine = false)
        val agentPreview = assertNotNull(QuoteLogic.previewOf(agent))
        assertFalse(agentPreview.isMine)
        assertEquals("小助手", QuoteLogic.quoteSenderLabel(agentPreview, "我", "小助手"))
    }

}
