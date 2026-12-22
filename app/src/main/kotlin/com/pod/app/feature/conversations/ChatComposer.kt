package com.pod.app.feature.conversations

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.pod.app.R
import com.pod.app.feature.attachments.outgoing.AttachmentSendGate
import com.pod.app.feature.attachments.outgoing.PendingAttachment
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodCorners
import com.pod.app.ui.theme.PodSpacing

/** 添加附件加号（自绘 ImageVector，不新增 material-icons 依赖）。 */
private val ChatAddAttachmentIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "ChatAddAttachment",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(11f, 5f)
            lineTo(13f, 5f)
            lineTo(13f, 11f)
            lineTo(19f, 11f)
            lineTo(19f, 13f)
            lineTo(13f, 13f)
            lineTo(13f, 19f)
            lineTo(11f, 19f)
            lineTo(11f, 13f)
            lineTo(5f, 13f)
            lineTo(5f, 11f)
            lineTo(11f, 11f)
            close()
        }
    }.build()
}

/**
 * 聊天输入框 + 待发附件条。
 *
 * - 多行（最多 5 行后内部滚动）；**发送键始终 enabled/主色可点，无禁用态**（task-59/Windows task-58）；
 * - 点击/IME/硬件 Enter 总是走 `onSend` → ChatViewModel.send 守卫（空文本/未 Ready/只读均 return null）；
 * - 待发附件未全部 Ready/失败/过期时发送条上仍显示 gate reason；不自动发送；
 * - 软键盘 IME 动作是「发送」，硬件键盘 Enter 发送、Shift+Enter 换行；
 * - 合法发送后**保持焦点**并重新请求一次焦点（与既有行为一致）；
 * - 附件按钮调 SAF 多选；回调只回传 URI locator，由 staging 在 IO 复制；
 * - IME insets 由聊天页根布局的 `imePadding()` 处理。
 */
@Composable
internal fun ChatComposer(
    draft: String,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    pendingAttachments: List<PendingAttachment> = emptyList(),
    attachmentGate: AttachmentSendGate = AttachmentSendGate.Open,
    attachmentNotice: UiMessage? = null,
    onAddAttachment: () -> Unit = {},
    onCancelAttachment: (String) -> Unit = {},
    onRetryAttachment: (String) -> Unit = {},
    onRemoveAttachment: (String) -> Unit = {},
    onDismissAttachmentNotice: () -> Unit = {},
    /** 输入区引用预览（由 QuoteLogic 从原文派生）；null 且 quoteUnavailable=false 时不占位。 */
    quotePreview: QuotePreview? = null,
    quoteUnavailable: Boolean = false,
    onCancelQuote: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    val addAttachmentLabel = stringResource(R.string.attachment_upload_add)
    val hasReadyAttachments = pendingAttachments.isNotEmpty() && attachmentGate.isOpen
    val sendState = chatComposerSendUiState(
        draft = draft,
        attachmentGate = attachmentGate,
        hasReadyAttachments = hasReadyAttachments,
    )
    val send: () -> Unit = {
        // task-59：发送键 always clickable；空文本/未 Ready/只读一律交给 ChatViewModel.send 守卫，
        // 不让 UI 把 disabled 态当作隐式前置条件。仅合法发送成功路径保留原 requestFocus 行为。
        if (sendState.dispatchOnClick) onSend()
        if (sendState.requestFocusAfterValidSend) focusRequester.requestFocus()
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = PodSpacing.x3,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (quotePreview != null || quoteUnavailable) {
                QuotePreviewRow(
                    preview = quotePreview,
                    unavailable = quoteUnavailable,
                    onCancel = onCancelQuote,
                )
            }
            PendingAttachmentsBar(
                items = pendingAttachments,
                gate = attachmentGate,
                notice = attachmentNotice,
                onCancel = onCancelAttachment,
                onRetry = onRetryAttachment,
                onRemove = onRemoveAttachment,
                onDismissNotice = onDismissAttachmentNotice,
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = PodSpacing.x8, vertical = PodSpacing.x6),
                verticalAlignment = Alignment.Bottom,
            ) {
                IconButton(
                    onClick = onAddAttachment,
                    modifier = Modifier
                        .padding(bottom = PodSpacing.x4)
                        .testTag(SemanticIds.CHAT_ATTACHMENT_ADD)
                        .semantics { contentDescription = addAttachmentLabel },
                ) {
                    Icon(
                        imageVector = ChatAddAttachmentIcon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier
                        .weight(1f)
                        .testTag(SemanticIds.CHAT_INPUT)
                        .focusRequester(focusRequester)
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown &&
                                event.key == Key.Enter &&
                                !event.isShiftPressed
                            ) {
                                send()
                                true
                            } else {
                                false
                            }
                        },
                    placeholder = { Text(stringResource(R.string.chat_composer_placeholder)) },
                    maxLines = 5,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                    shape = RoundedCornerShape(PodCorners.textField),
                )
                Spacer(Modifier.width(PodSpacing.x8))
                Button(
                    onClick = send,
                    // task-59：始终 enabled；不再传 enabled=canSend（主色/可点，与其他 Button 同款）。
                    enabled = sendState.buttonEnabled,
                    modifier = Modifier
                        .padding(bottom = PodSpacing.x4)
                        .testTag(SemanticIds.CHAT_SEND),
                ) {
                    Text(stringResource(R.string.chat_action_send))
                }
            }
        }
    }
}

/** Composer 上方的引用预览行：sender · time + 80 scalar 摘要 + 取消引用。 */
@Composable
private fun QuotePreviewRow(
    preview: QuotePreview?,
    unavailable: Boolean,
    onCancel: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        tonalElevation = PodSpacing.x1,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = PodSpacing.x12, end = PodSpacing.x4, top = PodSpacing.x4, bottom = PodSpacing.x4),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(PodSpacing.x2)
                    .height(PodSpacing.x24)
                    .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(PodSpacing.x1)),
            )
            Spacer(Modifier.width(PodSpacing.x8))
            Column(modifier = Modifier.weight(1f)) {
                if (preview != null) {
                    val fallbackSender = UiText.senderName(preview.sender.kind, preview.sender.displayName).asString()
                    val sender = QuoteLogic.quoteSenderLabel(
                        preview = preview,
                        selfLabel = stringResource(R.string.chat_sender_me),
                        fallbackLabel = fallbackSender,
                    )
                    Text(
                        text = if (preview.timeLabel.isEmpty()) sender else "$sender · ${preview.timeLabel}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                    Text(
                        text = preview.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.chat_quote_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            TextButton(
                onClick = onCancel,
                modifier = Modifier.testTag(SemanticIds.CHAT_QUOTE_CANCEL),
            ) {
                Text(stringResource(R.string.chat_quote_cancel))
            }
        }
    }
}
