package com.pod.app.feature.attachments

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import coil3.compose.SubcomposeAsyncImage
import coil3.compose.SubcomposeAsyncImageContent
import com.pod.app.ui.accessibility.podAccessibilityRoot
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.R
import com.pod.app.bridge.AttachmentInfo
import com.pod.app.feature.conversations.NoticeBanner
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSpacing
import java.io.File

/**
 * 图片全屏查看器（ATT-1）：盖在聊天页根 Box 上的应用内覆盖层（含顶栏与输入框），
 * 由 [com.pod.app.feature.conversations.ChatScreen] 在 `viewer != null` 时渲染。
 *
 * - 顶栏：关闭、文件名（净化后展示）、保存（跟随下载位置）、分享（仅 `READY 且未解码失败` 可用）；
 * - 内容：`ContentScale.Fit` 显示本地缓存文件；下载中 spinner；失败/解码失败显示原因 + 重试；
 * - 返回键：`BackHandler` 先关查看器（本组件在 ChatScreen 内组合，晚于 MainShell 的 BackHandler → 优先）；
 * - 捏合缩放/放大后平移（1x–4x；`transformable` + `graphicsLayer`），不做多图切换；
 * - 保存/分享结果以一次性 notice 显示在顶栏下方（[NoticeBanner]），不遮挡图片。
 */
@Composable
internal fun AttachmentViewerOverlay(
    viewer: AttachmentViewer,
    attachmentState: State<AttachmentUiState>,
    notice: UiMessage?,
    onClose: () -> Unit,
    onRetry: (AttachmentInfo) -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onDecodeFailed: (String) -> Unit,
    onDismissNotice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onClose)

    // 在查看器自己的组合作用域读取附件状态：下载进度更新只重组查看器，不重组整页消息列表。
    val state = attachmentState.value.stateOf(viewer.attachment.fileId)
    val attachment = viewer.attachment
    val displayName = AttachmentLogic.sanitizeFileName(attachment.name)
        .ifEmpty { stringResource(R.string.attachment_untitled) }
    val readyPath = state.path
    val canSaveOrShare = state.transfer == AttachmentTransfer.READY &&
        !state.imageDecodeFailed &&
        readyPath != null

    Surface(
        modifier = modifier.fillMaxSize().testTag(SemanticIds.attachment(attachment.fileId, "viewer")),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = AttachmentTokens.viewerTopBarMinHeight)
                    .padding(horizontal = PodSpacing.x4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onClose,
                    modifier = Modifier.testTag(SemanticIds.attachment(attachment.fileId, "viewer.close")),
                ) {
                    Text(stringResource(R.string.attachment_action_close))
                }
                Text(
                    text = displayName,
                    modifier = Modifier.weight(1f).padding(horizontal = PodSpacing.x4),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = onSave,
                    enabled = canSaveOrShare,
                    modifier = Modifier.testTag(SemanticIds.attachment(attachment.fileId, "viewer.save")),
                ) {
                    Text(stringResource(R.string.attachment_action_save))
                }
                TextButton(
                    onClick = onShare,
                    enabled = canSaveOrShare,
                    modifier = Modifier.testTag(SemanticIds.attachment(attachment.fileId, "viewer.share")),
                ) {
                    Text(stringResource(R.string.attachment_action_share))
                }
            }
            notice?.let { current ->
                NoticeBanner(message = current.asString(), onDismiss = onDismissNotice)
            }
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    state.transfer == AttachmentTransfer.READY &&
                        !state.imageDecodeFailed &&
                        readyPath != null -> ZoomableAttachmentImage(
                        path = readyPath,
                        contentDescription = stringResource(
                            R.string.attachment_image_content_description,
                            displayName,
                        ),
                        onDecodeFailed = { onDecodeFailed(attachment.fileId) },
                        onRetry = { onRetry(attachment) },
                    )

                    state.transfer == AttachmentTransfer.READY && state.imageDecodeFailed -> ViewerMessage(
                        message = stringResource(R.string.attachment_image_unavailable),
                        retryable = true,
                        onRetry = { onRetry(attachment) },
                    )

                    state.transfer == AttachmentTransfer.FAILED -> ViewerMessage(
                        message = state.error?.message?.asString()
                            ?: stringResource(R.string.attachment_error_download),
                        retryable = state.error?.retryable == true,
                        onRetry = { onRetry(attachment) },
                    )

                    else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(AttachmentTokens.progressSize),
                            strokeWidth = AttachmentTokens.progressStroke,
                        )
                        Spacer(Modifier.height(PodSpacing.x8))
                        Text(
                            text = stringResource(R.string.attachment_action_downloading),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 可捏合缩放/平移的本地图片：`File(path)` 仅来自附件缓存（不接受 URL）；
 * Coil 只在本地解码，失败时通过 `onDecodeFailed` 让卡片刻视图进入「图片无法显示」+ 重试。
 */
@Composable
private fun ZoomableAttachmentImage(
    path: String,
    contentDescription: String,
    onDecodeFailed: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var scale by remember(path) { mutableStateOf(1f) }
    var offset by remember(path) { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        val newScale = (scale * zoomChange).coerceIn(1f, AttachmentTokens.maxViewerZoom)
        val maxX = (containerSize.width * (newScale - 1f)) / 2f
        val maxY = (containerSize.height * (newScale - 1f)) / 2f
        val moved = if (newScale <= 1f) {
            Offset.Zero
        } else {
            Offset(offset.x + panChange.x, offset.y + panChange.y)
        }
        offset = Offset(
            moved.x.coerceIn(-maxX, maxX),
            moved.y.coerceIn(-maxY, maxY),
        )
        scale = newScale
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
            .transformable(state = transformState),
        contentAlignment = Alignment.Center,
    ) {
        SubcomposeAsyncImage(
            model = File(path),
            contentDescription = contentDescription,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
            contentScale = ContentScale.Fit,
            loading = {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(AttachmentTokens.progressSize),
                        strokeWidth = AttachmentTokens.progressStroke,
                    )
                }
            },
            success = { SubcomposeAsyncImageContent() },
            error = {
                LaunchedEffect(Unit) { onDecodeFailed() }
                ViewerMessage(
                    message = stringResource(R.string.attachment_image_unavailable),
                    retryable = true,
                    onRetry = onRetry,
                )
            },
        )
    }
}

@Composable
private fun ViewerMessage(
    message: String,
    retryable: Boolean,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = PodSpacing.x24),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (retryable) {
            Spacer(Modifier.height(PodSpacing.x8))
            TextButton(onClick = onRetry) {
                Text(stringResource(R.string.attachment_action_retry))
            }
        }
    }
}

/**
 * 非图片附件的动作弹窗（用其他应用打开 / 分享 / 保存到下载位置 / 取消）。
 * 打开/分享由 [AttachmentViewModel.onFileAction] 执行，保存由 [AttachmentViewModel.onSaveFile] 执行；
 * 失败给一次性 notice。
 */
@Composable
internal fun AttachmentFileActionsDialog(
    attachment: AttachmentInfo,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    val displayName = AttachmentLogic.sanitizeFileName(attachment.name)
        .ifEmpty { stringResource(R.string.attachment_untitled) }
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = displayName,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column {
                TextButton(onClick = onOpen, modifier = Modifier.fillMaxWidth().testTag(SemanticIds.ATTACHMENT_FILE_ACTIONS_OPEN)) {
                    Text(stringResource(R.string.attachment_action_open))
                }
                TextButton(onClick = onShare, modifier = Modifier.fillMaxWidth().testTag(SemanticIds.ATTACHMENT_FILE_ACTIONS_SHARE)) {
                    Text(stringResource(R.string.attachment_action_share))
                }
                TextButton(onClick = onSave, modifier = Modifier.fillMaxWidth().testTag(SemanticIds.ATTACHMENT_FILE_ACTIONS_SAVE)) {
                    Text(stringResource(R.string.attachment_action_save_to_location))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag(SemanticIds.ATTACHMENT_FILE_ACTIONS_CANCEL)) {
                Text(stringResource(R.string.attachment_action_cancel))
            }
        },
    )
}
