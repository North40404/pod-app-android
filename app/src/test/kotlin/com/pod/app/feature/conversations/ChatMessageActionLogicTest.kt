package com.pod.app.feature.conversations

import com.pod.app.R
import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessageSender
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.SenderKind
import com.pod.app.ui.text.resolveForTest
import com.pod.app.ui.text.uiText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** task-125：长按消息 → 消息操作菜单（引用 | 复制文本）的纯逻辑/文案测试。 */
class ChatMessageActionLogicTest {

    private fun message(
        id: String = "m1",
        seq: Long = 1L,
        text: String = "hello",
        state: MessageState = MessageState.SYNCED,
        senderKind: SenderKind = SenderKind.ACCOUNT,
        senderName: String? = null,
        isMine: Boolean = false,
        attachments: List<AttachmentInfo> = emptyList(),
    ): Message = Message(
        rowId = seq,
        conversationId = "c1",
        messageId = id,
        clientMsgId = if (state == MessageState.PENDING || state == MessageState.FAILED) "cm-$id" else null,
        seq = seq,
        atMs = 10_000L,
        sender = MessageSender(kind = senderKind, id = "s1", displayName = senderName),
        text = text,
        state = state,
        isMine = isMine,
        attachments = attachments,
    )

    @Test
    fun `quote enabled synced text message exposes quote then copy`() {
        val synced = message(id = "own1", seq = 3L, text = "你好", isMine = true)
        assertEquals(
            listOf(ChatMessageAction.QUOTE, ChatMessageAction.COPY_TEXT),
            ChatMessageActionLogic.actions(synced, quoteEnabled = true),
        )
        assertEquals(
            listOf(ChatMessageAction.COPY_TEXT),
            ChatMessageActionLogic.actions(synced, quoteEnabled = false),
            "只读 DM/transient：quoteEnabled=false 不显示引用，但文字仍可复制",
        )
    }

    @Test
    fun `failed pending and readOnly text only get copy not quote`() {
        val failed = message(id = "f1", seq = 0L, text = "发送失败的文字", state = MessageState.FAILED)
        assertEquals(listOf(ChatMessageAction.COPY_TEXT), ChatMessageActionLogic.actions(failed, quoteEnabled = true))
        val pending = message(id = "p1", seq = 0L, text = "待发送文字", state = MessageState.PENDING)
        assertEquals(listOf(ChatMessageAction.COPY_TEXT), ChatMessageActionLogic.actions(pending, quoteEnabled = true))
        val readOnlyOwn = message(id = "r1", seq = 4L, text = "只读 DM 文字", state = MessageState.SYNCED, isMine = true)
        assertEquals(listOf(ChatMessageAction.COPY_TEXT), ChatMessageActionLogic.actions(readOnlyOwn, quoteEnabled = false))
        // transient 只读窗口：quoteEnabled=false；即使 synced/有 id 也不显示引用。
        assertEquals(listOf(ChatMessageAction.COPY_TEXT), ChatMessageActionLogic.actions(message(id = "t1", text = "历史上下文"), quoteEnabled = false))
    }

    @Test
    fun `text empty pure attachment does not offer copy and unquotable gives no menu`() {
        val pureAttachmentUnquotable = message(
            id = "a1",
            seq = 0L,
            text = "",
            state = MessageState.FAILED,
            attachments = listOf(AttachmentInfo(fileId = "f1", kind = "chat", name = "x.pdf")),
        )
        assertTrue(ChatMessageActionLogic.actions(pureAttachmentUnquotable, quoteEnabled = true).isEmpty(), "纯附件且不可引用 → 无长按菜单")
        assertTrue(ChatMessageActionLogic.actions(pureAttachmentUnquotable, quoteEnabled = false).isEmpty())

        val syncedPureAttachment = message(
            id = "a2",
            seq = 2L,
            text = "",
            state = MessageState.SYNCED,
            attachments = listOf(AttachmentInfo(fileId = "f1", kind = "chat", name = "x.pdf")),
        )
        assertEquals(
            listOf(ChatMessageAction.QUOTE),
            ChatMessageActionLogic.actions(syncedPureAttachment, quoteEnabled = true),
            "synced 纯附件可引用但无文本 → 只有引用、不显示复制文本",
        )
        assertTrue(ChatMessageActionLogic.actions(syncedPureAttachment, quoteEnabled = false).isEmpty())
        assertNull(ChatMessageActionLogic.copyText(syncedPureAttachment))
    }

    @Test
    fun `copy text returns exact raw message text including markdown and whitespace`() {
        val raw = "  # 标题\n\n**粗体**与 `code`  \n- 列表\n"
        val md = message(id = "md1", text = raw)
        assertEquals(raw, ChatMessageActionLogic.copyText(md), "原文 Markdown，不 trim/不折叠；不含 quote/sender/time")
        assertTrue(ChatMessageActionLogic.actions(md, quoteEnabled = false).contains(ChatMessageAction.COPY_TEXT))
        assertNull(ChatMessageActionLogic.copyText(message(text = "")))

        // 有引用块的消息复制的是 message.text 原文，不把引用摘要拼进去。
        val quoted = md.copy(replyToId = "orig", replyToSeq = 1L)
        assertEquals(raw, ChatMessageActionLogic.copyText(quoted))
    }

    @Test
    fun `system message text can copy but never quote and labels are accessible Chinese`() {
        val system = message(id = "s1", text = "系统提示", senderKind = SenderKind.SYSTEM)
        assertEquals(listOf(ChatMessageAction.COPY_TEXT), ChatMessageActionLogic.actions(system, quoteEnabled = true))
        assertTrue(ChatMessageActionLogic.actions(message(id = "s2", text = "", senderKind = SenderKind.SYSTEM), quoteEnabled = true).isEmpty())

        assertEquals("引用", uiText(ChatMessageActionLogic.labelRes(ChatMessageAction.QUOTE)).resolveForTest())
        assertEquals("复制文本", uiText(ChatMessageActionLogic.labelRes(ChatMessageAction.COPY_TEXT)).resolveForTest())
        assertEquals("已复制", uiText(R.string.chat_message_copied).resolveForTest())
        assertEquals("Pod 消息", uiText(R.string.chat_copy_clip_label).resolveForTest())
    }
}
