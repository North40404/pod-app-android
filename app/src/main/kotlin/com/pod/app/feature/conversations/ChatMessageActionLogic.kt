package com.pod.app.feature.conversations

import com.pod.app.R
import com.pod.app.bridge.Message

/** 长按消息气泡后的「消息操作菜单」动作。 */
enum class ChatMessageAction {
    /** 引用（仅 quoteEnabled && QuoteLogic.targetOf(message) != null 时出现）。 */
    QUOTE,

    /** 复制文本（message.text 非空即出现；含 failed/readOnly/transient；纯附件无文字不出现）。 */
    COPY_TEXT,
}

/**
 * task-125：长按消息 → 消息操作菜单（不做文本选区/框选）。纯逻辑可单测：
 * - QUOTE 资格严格复用 [QuoteLogic.targetOf]（synced/seq>0/id/非 SYSTEM）+ 调用方 quoteEnabled；
 * - COPY_TEXT 只看 message.text 非空（原文，含 Markdown 源码；不拼 quote/sender/time；不改消息状态）；
 * - 无任何动作 → 不弹菜单（无文字且不可引用）；
 * - 长按本身只计算/打开菜单，绝不直接调用 onQuote；只有点「引用」后才走原 ChatViewModel.onQuote 流程。
 */
object ChatMessageActionLogic {
    fun actions(message: Message, quoteEnabled: Boolean): List<ChatMessageAction> = buildList {
        if (quoteEnabled && QuoteLogic.targetOf(message) != null) add(ChatMessageAction.QUOTE)
        if (copyText(message) != null) add(ChatMessageAction.COPY_TEXT)
    }

    /** 复制原文：原样 message.text（不 trim/不折叠空白/Markdown 源码）；空串不提供复制。 */
    fun copyText(message: Message): String? = message.text.takeIf { it.isNotEmpty() }

    fun labelRes(action: ChatMessageAction): Int = when (action) {
        ChatMessageAction.QUOTE -> R.string.chat_quote_action
        ChatMessageAction.COPY_TEXT -> R.string.chat_message_action_copy
    }
}
