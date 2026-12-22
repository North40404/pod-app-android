package com.pod.app.bridge

/**
 * FFI19 `readMessageContext` 的只读 transient 上下文窗口（不写 DB、不进主窗口、不可 send/retry/read）：
 * `messages` seq 升序（before ∪ after 去重）；没有 rowId/clientMsgId/state。
 */
data class MessageContextWindow(
    val messages: List<ContextMessage>,
    val targetFound: Boolean,
    val afterLoaded: Boolean,
    /** 仅 after 非 auth 失败时非空：稳定错误 code；不含正文。 */
    val afterErrorCode: String? = null,
)

/** transient context message（仅引用目标页展示）。 */
data class ContextMessage(
    val messageId: String,
    val conversationId: String,
    val seq: Long,
    val atMs: Long,
    val sender: MessageSender,
    val text: String,
    val attachments: List<AttachmentInfo> = emptyList(),
    val mentions: List<MemberRef> = emptyList(),
    val isMine: Boolean,
    val replyToId: String? = null,
    val replyToSeq: Long? = null,
)
