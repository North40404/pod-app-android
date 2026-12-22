package com.pod.app.feature.conversations

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import com.pod.app.R
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.SenderKind
import com.pod.app.feature.attachments.AttachmentArea
import com.pod.app.feature.attachments.AttachmentRowCallbacks
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.rich.RichMarkdown
import com.pod.app.ui.rich.looksLikeRichMarkdown
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodCorners
import com.pod.app.ui.theme.PodSizes
import com.pod.app.ui.theme.PodSpacing

/**
 * 单条消息。
 *
 * 渲染规则（`docs/pod-app-android/04-富内容.md` §3）：
 * - **agent 消息**走 [RichMarkdown]（Markdown/表格/代码/公式；`enableScroll = false` 给
 *   `LazyColumn`，深色主题显式传入以免代码块配色与正文分裂）；
 * - **用户消息**保持纯文本；
 * - **系统消息**居中、无气泡（语义与桌面端一致）。
 *
 * 失败行（`FAILED`）展示原因 +「重试」；重试**复用原 `clientMsgId`**，不会新增气泡。
 *
 * 附件区（ATT-1）：传入 [attachmentCallbacks] 时按 `message.attachments` 渲染图片缩略图/文件卡片
 * （状态与回调由 `ChatScreen` 的 `AttachmentViewModel` 注入）；未注入时保留旧的 `📎 文件名` 纯文本降级。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatMessageRow(
    message: Message,
    darkTheme: Boolean,
    onRetry: (String) -> Unit,
    modifier: Modifier = Modifier,
    attachmentCallbacks: AttachmentRowCallbacks? = null,
    /** 引用块（null = 该消息无 reply 指针）；由 ChatScreen 用 QuoteLogic 解析主窗口/缓存。 */
    quote: QuoteBlock? = null,
    /** 本地命中/jump 成功后的短时高亮。 */
    highlighted: Boolean = false,
    /** 长按弹出的消息操作菜单项（由 ChatMessageActionLogic.actions 计算；空集=无长按菜单）。 */
    messageActions: List<ChatMessageAction> = emptyList(),
    /** 菜单动作选择（QUOTE 走原 onQuote 流程；COPY_TEXT 由宿主写剪贴板）。 */
    onMessageAction: (ChatMessageAction) -> Unit = {},
    /** 点击引用块 → 本地滚动或远端 context jump；不可跳时传 null。 */
    onQuoteJump: (() -> Unit)? = null,
) {
    var actionMenuExpanded by remember(message.listKey) { mutableStateOf(false) }
    if (message.sender.kind == SenderKind.SYSTEM) {
        SystemMessageRow(
            message = message,
            modifier = modifier,
            messageActions = messageActions,
            onMessageAction = onMessageAction,
            menuExpanded = actionMenuExpanded,
            onMenuExpandedChange = { actionMenuExpanded = it },
        )
        return
    }
    val isMine = message.isMine
    val isAgent = message.sender.kind == SenderKind.AGENT
    val time = ConversationTime.messageTime(message.atMs)
    val senderLabel = UiText.senderName(message.sender.kind, message.sender.displayName).asString()
    val statusLabel = UiText.messageStateLabel(message.state)?.asString()
    val hasText = message.text.isNotBlank()
    val hasQuote = quote != null
    val bubbleColor = when {
        highlighted -> MaterialTheme.colorScheme.tertiaryContainer
        isMine -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val bubbleModifier = Modifier
        .widthIn(max = PodSizes.chatBubbleMaxWidth)
        .then(
            if (messageActions.isNotEmpty()) {
                // 长按只打开消息操作菜单；绝不直接进引用预览（必须点菜单「引用」才 onQuote）。
                Modifier.combinedClickable(onClick = {}, onLongClick = { actionMenuExpanded = true })
            } else {
                Modifier
            },
        )

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = if (isMine) Alignment.End else Alignment.Start,
    ) {
        // 发送者 + 时间（自己的消息不重复显示名字）
        if (!isMine) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = senderLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (time.isNotEmpty()) {
                    Spacer(Modifier.width(PodSpacing.x6))
                    Text(
                        text = time,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.width(PodSpacing.x2))
        }

        Box {
            Surface(
                shape = RoundedCornerShape(
                topStart = PodCorners.bubble,
                topEnd = PodCorners.bubble,
                bottomStart = if (isMine) PodCorners.bubble else PodSpacing.x4,
                bottomEnd = if (isMine) PodSpacing.x4 else PodCorners.bubble,
            ),
            color = bubbleColor,
            modifier = bubbleModifier,
        ) {
            Column(modifier = Modifier.padding(horizontal = PodSpacing.x12, vertical = PodSpacing.x8)) {
                if (quote != null) {
                    QuoteBlockView(
                        quote = quote,
                        onJump = onQuoteJump,
                        modifier = Modifier.padding(bottom = if (hasText || message.attachments.isNotEmpty()) PodSpacing.x6 else PodSpacing.x2),
                    )
                }
                if (hasText && isAgent) {
                    if (looksLikeRichMarkdown(message.text)) {
                        // 富内容只给 agent；RichMarkdown 内部按原文 remember，流式更新只重算变化部分。
                        RichMarkdown(
                            markdown = message.text,
                            darkTheme = darkTheme,
                            enableScroll = false,
                            // task-125：聊天消息统一走「长按→消息操作菜单（引用/复制文本）」，
                            // 不做框选/文本选区 toolbar；关闭 RichMarkdown 自带的 enableSelection。
                            enableSelection = false,
                        )
                    } else {
                        // 纯文本快路径：不启动 Markdown/LaTeX 解析与测量，短消息更跟手。
                        Text(
                            text = message.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                } else if (hasText) {
                    Text(
                        text = message.text,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (message.attachments.isNotEmpty()) {
                    // 纯附件（text 空白且无 quote）：不创建空 Text node，气泡只剩附件区。
                    val attachmentModifier = if (hasText || hasQuote) {
                        Modifier.padding(top = PodSpacing.x6)
                    } else {
                        Modifier
                    }
                    if (attachmentCallbacks != null) {
                        AttachmentArea(
                            attachments = message.attachments,
                            callbacks = attachmentCallbacks,
                            modifier = attachmentModifier,
                        )
                    } else {
                        // 兼容未注入附件回调的调用方（预览/测试）：保留旧的纯文本附件行。
                        message.attachments.forEach { attachment ->
                            Text(
                                text = stringResource(R.string.chat_attachment_label, attachment.name),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = attachmentModifier,
                            )
                        }
                    }
                }
            }
        }
            MessageActionDropdown(
                expanded = actionMenuExpanded,
                onDismiss = { actionMenuExpanded = false },
                actions = messageActions,
                onAction = { action ->
                    actionMenuExpanded = false
                    onMessageAction(action)
                },
            )
        }

        // 自己的消息：时间 + 发送状态（SYNCED 不展示状态），失败可重试
        if (isMine) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (time.isNotEmpty()) {
                    Text(
                        text = time,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (statusLabel != null) {
                    Spacer(Modifier.width(PodSpacing.x6))
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (message.state == MessageState.FAILED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                if (message.state.canRetry) {
                    TextButton(
                        onClick = { message.clientMsgId?.let(onRetry) },
                        contentPadding = PaddingValues(horizontal = PodSpacing.x8),
                    ) {
                        Text(
                            text = stringResource(R.string.conversations_action_retry),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }
}

/** 引用块：细 accent bar + sender/time + 80 scalar 摘要；不可用只显示「原文不可用」；有 seq 且非主窗口可点击 jump。 */
@Composable
private fun QuoteBlockView(
    quote: QuoteBlock,
    onJump: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val jumpable = quote.canJump && onJump != null
    Surface(
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f),
        shape = RoundedCornerShape(PodCorners.bubble),
        modifier = modifier
            .fillMaxWidth()
            .then(if (jumpable) Modifier.clickable(onClick = onJump!!) else Modifier),
    ) {
        Row(modifier = Modifier.padding(vertical = PodSpacing.x6, horizontal = PodSpacing.x8)) {
            Box(
                modifier = Modifier
                    .width(PodSpacing.x2)
                    .height(if (quote is QuoteBlock.Resolved) PodSpacing.x24 else PodSpacing.x16)
                    .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(PodSpacing.x1)),
            )
            Spacer(Modifier.width(PodSpacing.x6))
            when (quote) {
                is QuoteBlock.Resolved -> {
                    val fallbackSender = UiText.senderName(
                        quote.preview.sender.kind,
                        quote.preview.sender.displayName,
                    ).asString()
                    val sender = QuoteLogic.quoteSenderLabel(
                        preview = quote.preview,
                        selfLabel = stringResource(R.string.chat_sender_me),
                        fallbackLabel = fallbackSender,
                    )
                    Column {
                        Text(
                            text = if (quote.preview.timeLabel.isEmpty()) sender else "$sender · ${quote.preview.timeLabel}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                        Text(
                            text = quote.preview.summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                        )
                    }
                }
                is QuoteBlock.Unavailable -> Text(
                    text = stringResource(R.string.chat_quote_unavailable),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SystemMessageRow(
    message: Message,
    modifier: Modifier = Modifier,
    messageActions: List<ChatMessageAction> = emptyList(),
    onMessageAction: (ChatMessageAction) -> Unit = {},
    menuExpanded: Boolean = false,
    onMenuExpandedChange: (Boolean) -> Unit = {},
) {
    Box(modifier = modifier.fillMaxWidth()) {
        Text(
            text = message.text,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = PodSpacing.x4)
                .then(
                    if (messageActions.isNotEmpty()) {
                        // 系统消息无气泡/不可引用，但文本仍可经同一操作菜单复制。
                        Modifier.combinedClickable(onClick = {}, onLongClick = { onMenuExpandedChange(true) })
                    } else {
                        Modifier
                    },
                ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        MessageActionDropdown(
            expanded = menuExpanded,
            onDismiss = { onMenuExpandedChange(false) },
            actions = messageActions,
            onAction = { action ->
                onMenuExpandedChange(false)
                onMessageAction(action)
            },
        )
    }
}

/** Material3 DropdownMenu（锚定气泡/系统消息）；点外/返回触发 onDismissRequest，动作文本可访问。 */
@Composable
private fun MessageActionDropdown(
    expanded: Boolean,
    onDismiss: () -> Unit,
    actions: List<ChatMessageAction>,
    onAction: (ChatMessageAction) -> Unit,
) {
    if (!expanded) return
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        actions.forEach { action ->
            DropdownMenuItem(
                text = { Text(stringResource(ChatMessageActionLogic.labelRes(action))) },
                onClick = { onAction(action) },
                modifier = Modifier
                    .heightIn(min = PodSizes.minTouchTarget)
                    .testTag(SemanticIds.messageAction(action.name.lowercase())),
            )
        }
    }
}
