package com.pod.app.feature.conversations

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import com.pod.app.R
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.SenderKind
import com.pod.app.feature.attachments.AttachmentArea
import com.pod.app.feature.attachments.AttachmentRowCallbacks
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
@Composable
internal fun ChatMessageRow(
    message: Message,
    darkTheme: Boolean,
    onRetry: (String) -> Unit,
    modifier: Modifier = Modifier,
    attachmentCallbacks: AttachmentRowCallbacks? = null,
) {
    if (message.sender.kind == SenderKind.SYSTEM) {
        SystemMessageRow(message = message, modifier = modifier)
        return
    }
    val isMine = message.isMine
    val isAgent = message.sender.kind == SenderKind.AGENT
    val time = ConversationTime.messageTime(message.atMs)
    val senderLabel = UiText.senderName(message.sender.kind, message.sender.displayName).asString()
    val statusLabel = UiText.messageStateLabel(message.state)?.asString()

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

        Surface(
            shape = RoundedCornerShape(
                topStart = PodCorners.bubble,
                topEnd = PodCorners.bubble,
                bottomStart = if (isMine) PodCorners.bubble else PodSpacing.x4,
                bottomEnd = if (isMine) PodSpacing.x4 else PodCorners.bubble,
            ),
            color = if (isMine) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
            modifier = Modifier.widthIn(max = PodSizes.chatBubbleMaxWidth),
        ) {
            Column(modifier = Modifier.padding(horizontal = PodSpacing.x12, vertical = PodSpacing.x8)) {
                if (isAgent) {
                    if (looksLikeRichMarkdown(message.text)) {
                        // 富内容只给 agent；RichMarkdown 内部按原文 remember，流式更新只重算变化部分。
                        RichMarkdown(
                            markdown = message.text,
                            darkTheme = darkTheme,
                            enableScroll = false,
                        )
                    } else {
                        // 纯文本快路径：不启动 Markdown/LaTeX 解析与测量，短消息更跟手。
                        Text(
                            text = message.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                } else {
                    Text(
                        text = message.text,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (message.attachments.isNotEmpty()) {
                    val attachmentModifier = if (message.text.isNotBlank()) {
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

@Composable
private fun SystemMessageRow(message: Message, modifier: Modifier = Modifier) {
    Text(
        text = message.text,
        modifier = modifier.fillMaxWidth().padding(vertical = PodSpacing.x4),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}
