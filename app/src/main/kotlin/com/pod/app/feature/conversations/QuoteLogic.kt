package com.pod.app.feature.conversations

import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.ContextMessage
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessageSender
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.SenderKind

/** 引用目标（只存 id+seq，UI 内存；持久 pointer 在 Message.replyToId/replyToSeq）。 */
data class QuoteTarget(val messageId: String, val seq: Long)

/**
 * 引用摘要（从原文派生，不落库/不进协议/通知）；sender 原始用于 UI 走与气泡相同的 senderName 兜底。
 * [isMine] 保留原文的「自己发出」事实：自己消息的 sender.displayName 可能为空（core/乐观行），
 * 若只走 senderName 兜底会误显「对方」；引用块/composer 预览必须优先按 isMine 显示「我」。
 */
data class QuotePreview(
    val sender: MessageSender,
    val timeLabel: String,
    val summary: String,
    val isMine: Boolean,
)

/** 一条消息的引用块解析结果。 */
sealed interface QuoteBlock {
    val canJump: Boolean

    data class Resolved(
        val preview: QuotePreview,
        val targetSeq: Long,
        override val canJump: Boolean = true,
    ) : QuoteBlock

    data class Unavailable(
        val targetSeq: Long?,
        override val canJump: Boolean,
    ) : QuoteBlock
}

/**
 * 引用的 host-only 纯逻辑（D4/D8/D9；同一套测试向量）：
 * - 摘要仅原文派生：空白折叠为单空格 + 前 80 Unicode scalar（超出加 …）；
 * - 纯附件：[附件] 首名（去空白/空名→未命名文件）；多个：`[附件] 首名 等 N 个文件`；
 * - 解析优先级：主窗口 messageId（seq 必须匹配）→ quoteSources 缓存 → 原文不可用；
 * - 主窗口命中但 SYSTEM/非 synced 的 target 不采用摘要且不可跳转（H-4 host 侧）；
 * - 无 reply 指针返回 null；有 seq 但原文不可用才可点击发起 jump（replyToSeq != null）。
 */
object QuoteLogic {
    const val SUMMARY_MAX_SCALARS: Int = 80
    const val UNAVAILABLE_TEXT: String = "原文不可用"
    private const val ATTACHMENT_UNNAMED: String = "未命名文件"

    /** 可引用入口条件：已结算、有 messageId、seq>0、非 SYSTEM。 */
    fun targetOf(message: Message): QuoteTarget? {
        if (message.state != MessageState.SYNCED) return null
        val id = message.messageId?.takeIf { it.isNotBlank() } ?: return null
        if (message.seq <= 0L) return null
        if (message.sender.kind == SenderKind.SYSTEM) return null
        return QuoteTarget(messageId = id, seq = message.seq)
    }

    /** 由原文派生摘要；无文本且无附件 → null（协议不允许 → 原文不可用兜底）。 */
    fun summaryText(text: String, attachments: List<AttachmentInfo>): String? {
        val normalized = collapseWhitespace(text)
        if (normalized.isNotEmpty()) return truncateScalars(normalized)
        if (attachments.isNotEmpty()) {
            val first = attachments.first().name.trim().ifEmpty { ATTACHMENT_UNNAMED }
            val raw = if (attachments.size == 1) {
                "[附件] $first"
            } else {
                "[附件] $first 等 ${attachments.size} 个文件"
            }
            return truncateScalars(collapseWhitespace(raw))
        }
        return null
    }

    /** 可引用 target 的摘要（仅 synced / seq>0 / 非 SYSTEM / 有 id）。 */
    fun previewOf(message: Message): QuotePreview? {
        targetOf(message) ?: return null
        val summary = summaryText(message.text, message.attachments) ?: return null
        return QuotePreview(
            sender = message.sender,
            timeLabel = ConversationTime.messageTime(message.atMs),
            summary = summary,
            isMine = message.isMine,
        )
    }

    /** 引用块 / composer 预览的 sender 文案：自己消息固定 selfLabel（「我」），否则走与气泡相同的 fallbackLabel。 */
    fun quoteSenderLabel(preview: QuotePreview, selfLabel: String, fallbackLabel: String): String =
        if (preview.isMine) selfLabel else fallbackLabel

    /** 引用块：无 reply 指针 → null；可解析则 Resolved；否则 Unavailable(canJump 规则见 KDoc)。 */
    fun blockFor(
        message: Message,
        mainMessages: List<Message>,
        quoteSources: Map<String, Message>,
    ): QuoteBlock? {
        val replyId = message.replyToId?.takeIf { it.isNotBlank() }
        val replySeq = message.replyToSeq
        if (replyId == null && replySeq == null) return null
        if (replyId == null) return QuoteBlock.Unavailable(replySeq, canJump = false)

        val mainCandidate = mainMessages.firstOrNull { it.messageId == replyId }
        if (mainCandidate != null && (replySeq == null || mainCandidate.seq == replySeq)) {
            val preview = previewOf(mainCandidate)
            return if (preview != null) {
                QuoteBlock.Resolved(preview = preview, targetSeq = mainCandidate.seq, canJump = true)
            } else {
                // 主窗口命中但 SYSTEM/unsettled/空内容：不采用摘要，也不发起 jump。
                QuoteBlock.Unavailable(replySeq, canJump = false)
            }
        }

        val cached = quoteSources[replyId]
        if (cached != null && (replySeq == null || cached.seq == replySeq)) {
            val preview = previewOf(cached)
            return if (preview != null) {
                QuoteBlock.Resolved(preview = preview, targetSeq = cached.seq, canJump = true)
            } else {
                QuoteBlock.Unavailable(replySeq, canJump = false)
            }
        }

        return QuoteBlock.Unavailable(
            targetSeq = replySeq,
            canJump = replySeq != null && replySeq > 0L,
        )
    }

    /** 输入区引用预览：target 必须仍可在主窗口/缓存解析为可引用原文；否则 null。 */
    fun previewForTarget(
        target: QuoteTarget,
        mainMessages: List<Message>,
        quoteSources: Map<String, Message>,
    ): QuotePreview? {
        val mainCandidate = mainMessages.firstOrNull { it.messageId == target.messageId }
        if (mainCandidate != null && mainCandidate.seq == target.seq) {
            previewOf(mainCandidate)?.let { return it }
            return null
        }
        val cached = quoteSources[target.messageId]
        if (cached != null && cached.seq == target.seq) return previewOf(cached)
        return null
    }

    /** ContextMessage（无 rowId/clientMsgId/state）→ 临时只读展示 Message（rowId=-seq；仅 transient 页用）。 */
    fun toDisplayMessage(message: ContextMessage): Message = Message(
        rowId = -message.seq,
        conversationId = message.conversationId,
        messageId = message.messageId,
        clientMsgId = null,
        seq = message.seq,
        atMs = message.atMs,
        sender = message.sender,
        text = message.text,
        state = MessageState.SYNCED,
        isMine = message.isMine,
        attachments = message.attachments,
        mentions = message.mentions,
        replyToId = message.replyToId,
        replyToSeq = message.replyToSeq,
    )

    /** 折叠一切空白（含 Unicode 空格，不含零宽字符）为单个 ASCII 空格；trim。 */
    fun collapseWhitespace(raw: String): String {
        if (raw.isEmpty()) return ""
        val out = StringBuilder()
        var pendingSpace = false
        for (cp in raw.codePoints().toArray()) {
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                if (out.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                out.appendCodePoint(cp)
            }
        }
        return out.toString()
    }

    /** 按 Unicode scalar 截断；只有超过 [max] 才追加 …（不按 UTF-16 code unit，不裂 emoji）。 */
    fun truncateScalars(normalized: String, max: Int = SUMMARY_MAX_SCALARS): String {
        val cps = normalized.codePoints().toArray()
        if (cps.size <= max) return normalized
        return String(cps, 0, max) + "…"
    }
}
