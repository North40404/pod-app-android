package com.pod.app.feature.conversations

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pod.app.R
import com.pod.app.feature.attachments.AttachmentLogic
import com.pod.app.feature.attachments.outgoing.AttachmentSendBlockReason
import com.pod.app.feature.attachments.outgoing.AttachmentSendGate
import com.pod.app.feature.attachments.outgoing.PendingAttachment
import com.pod.app.feature.attachments.outgoing.PendingAttachmentState
import com.pod.app.feature.attachments.outgoing.toUiMessage
import com.pod.app.feature.attachments.outgoing.uploadErrorUiMessage
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSpacing

/**
 * Composer 上方的待发附件条（T6）。
 *
 * - name/size/状态 Queued/Uploading+进度/Ready/Failed/Expired；失败显示原因 + Retry；
 * - 取消/移除按钮 + per-item stable testTag/contentDescription；
 * - gate 阻断时显示稳定原因；notice（队列满/超限/quota/读取失败）可关闭。
 */
@Composable
internal fun PendingAttachmentsBar(
    items: List<PendingAttachment>,
    gate: AttachmentSendGate,
    notice: UiMessage?,
    onCancel: (String) -> Unit,
    onRetry: (String) -> Unit,
    onRemove: (String) -> Unit,
    onDismissNotice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sectionDescription = stringResource(R.string.attachment_upload_section_description, items.size)
    if (items.isEmpty() && notice == null) return
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = PodSpacing.x1,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = PodSpacing.x12, vertical = PodSpacing.x8)) {
            if (items.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.attachment_upload_section_description, items.size),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .testTag(SemanticIds.CHAT_ATTACHMENT_PENDING_LIST)
                        .semantics { contentDescription = sectionDescription },
                )
                Spacer(Modifier.height(PodSpacing.x4))
                for (item in items) {
                    PendingAttachmentRow(
                        item = item,
                        onCancel = { onCancel(item.localId) },
                        onRetry = { onRetry(item.localId) },
                        onRemove = { onRemove(item.localId) },
                    )
                    Spacer(Modifier.height(PodSpacing.x4))
                }
                gate.blockedReason?.let { reason ->
                    Text(
                        text = attachmentGateReasonText(reason),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(SemanticIds.CHAT_ATTACHMENT_GATE_REASON),
                    )
                }
            }
            if (notice != null) {
                Row(
                    modifier = Modifier.fillMaxWidth().testTag(SemanticIds.CHAT_ATTACHMENT_NOTICE),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = notice.asString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onDismissNotice,
                        modifier = Modifier
                            .heightIn(min = PodSpacing.x48)
                            .testTag(SemanticIds.CHAT_ATTACHMENT_NOTICE_DISMISS),
                    ) {
                        Text(stringResource(R.string.attachment_upload_dismiss_notice))
                    }
                }
            }
        }
    }
}

@Composable
private fun PendingAttachmentRow(
    item: PendingAttachment,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onRemove: () -> Unit,
) {
    val description = attachmentItemDescription(item)
    val cancelDescription = stringResource(R.string.attachment_upload_cancel_description, item.displayName)
    val retryDescription = stringResource(R.string.attachment_upload_retry_description, item.displayName)
    val removeDescription = stringResource(R.string.attachment_upload_remove_description, item.displayName)
    val size = AttachmentLogic.formatFileSize(item.sizeBytes)
        ?: stringResource(R.string.attachment_size_unknown)
    val stateText = when (item.state) {
        PendingAttachmentState.PREPARING -> stringResource(R.string.attachment_upload_state_preparing)
        PendingAttachmentState.QUEUED -> stringResource(R.string.attachment_upload_state_queued)
        PendingAttachmentState.UPLOADING ->
            stringResource(R.string.attachment_upload_state_uploading, item.progressPercent)
        PendingAttachmentState.READY -> stringResource(R.string.attachment_upload_state_ready)
        PendingAttachmentState.FAILED -> stringResource(R.string.attachment_upload_state_failed)
        PendingAttachmentState.EXPIRED -> stringResource(R.string.attachment_upload_state_expired)
        PendingAttachmentState.CANCELLED -> stringResource(R.string.attachment_upload_state_expired)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(SemanticIds.chatAttachmentItem(item.localId))
            .semantics { contentDescription = description },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "$size · $stateText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (item.state == PendingAttachmentState.FAILED && item.error != null) {
                    Text(
                        text = uploadErrorUiMessage(item.error.code).asString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (item.canCancel) {
                TextButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .heightIn(min = PodSpacing.x48)
                        .testTag(SemanticIds.chatAttachmentCancel(item.localId))
                        .semantics { contentDescription = cancelDescription },
                ) {
                    Text(stringResource(R.string.attachment_upload_cancel))
                }
            } else {
                if (item.canRetry) {
                    TextButton(
                        onClick = onRetry,
                        modifier = Modifier
                            .heightIn(min = PodSpacing.x48)
                            .testTag(SemanticIds.chatAttachmentRetry(item.localId))
                            .semantics { contentDescription = retryDescription },
                    ) {
                        Text(stringResource(R.string.attachment_upload_retry))
                    }
                }
                TextButton(
                    onClick = onRemove,
                    modifier = Modifier
                        .heightIn(min = PodSpacing.x48)
                        .testTag(SemanticIds.chatAttachmentRemove(item.localId))
                        .semantics { contentDescription = removeDescription },
                ) {
                    Text(stringResource(R.string.attachment_upload_remove))
                }
            }
        }
        if (item.state == PendingAttachmentState.UPLOADING) {
            LinearProgressIndicator(
                progress = { item.progressPercent / 100f },
                modifier = Modifier.fillMaxWidth().height(4.dp),
            )
        }
    }
}

@Composable
private fun attachmentItemDescription(item: PendingAttachment): String {
    val name = item.displayName
    return when (item.state) {
        PendingAttachmentState.PREPARING -> stringResource(R.string.attachment_upload_item_preparing, name)
        PendingAttachmentState.QUEUED -> stringResource(R.string.attachment_upload_item_queued, name)
        PendingAttachmentState.UPLOADING ->
            stringResource(R.string.attachment_upload_item_uploading, name, item.progressPercent)
        PendingAttachmentState.READY -> stringResource(R.string.attachment_upload_item_ready, name)
        PendingAttachmentState.FAILED -> {
            val reason = item.error?.toUiMessage()?.asString()
                ?: stringResource(R.string.attachment_upload_error_unknown)
            stringResource(R.string.attachment_upload_item_failed, name, reason)
        }
        PendingAttachmentState.EXPIRED -> stringResource(R.string.attachment_upload_item_expired, name)
        PendingAttachmentState.CANCELLED -> stringResource(R.string.attachment_upload_item_expired, name)
    }
}

@Composable
private fun attachmentGateReasonText(reason: AttachmentSendBlockReason): String = when (reason) {
    AttachmentSendBlockReason.WAITING_UPLOAD -> stringResource(R.string.attachment_upload_gate_waiting)
    AttachmentSendBlockReason.UPLOAD_FAILED -> stringResource(R.string.attachment_upload_gate_failed)
    AttachmentSendBlockReason.EXPIRED -> stringResource(R.string.attachment_upload_gate_expired)
    AttachmentSendBlockReason.NOT_READY -> stringResource(R.string.attachment_upload_gate_not_ready)
}
