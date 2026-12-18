package com.pod.app.feature.attachments

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import coil3.compose.SubcomposeAsyncImage
import coil3.compose.SubcomposeAsyncImageContent
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.R
import com.pod.app.bridge.AttachmentDownloadProgress
import com.pod.app.bridge.AttachmentInfo
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSpacing
import java.io.File
import kotlin.math.roundToInt

/**
 * 聊天消息行内附件区所需的状态与回调（[com.pod.app.feature.conversations.ChatScreen] 构造并注入
 * `ChatMessageRow`）。
 *
 * [state] 是 Compose `State`：卡片按 `fileId` 用 `derivedStateOf` 只读自己的那份状态，
 * 其他 `fileId` 的进度/状态变化不会重组本卡片；回调对象本身在聊天页重组间保持稳定
 * （`remember(attachmentViewModel, state)`）。
 */
class AttachmentRowCallbacks(
    val state: State<AttachmentUiState>,
    /** 图片卡点击→查看器；文件卡右侧下载/重试→下载后就绪弹动作；不可下载/非法 id 由 VM 给 notice。 */
    val onClick: (AttachmentInfo) -> Unit,
    /** 文件卡主体点击：可预览文本→全屏阅读器；其他类型只给「暂不支持预览」notice。 */
    val onPreviewClick: (AttachmentInfo) -> Unit,
    /** 卡片/查看器的「重试」。 */
    val onRetry: (AttachmentInfo) -> Unit,
    /** 图片卡进入可见（自动下载判定在 VM：仅聊天图片且 1..5MiB）。 */
    val onVisible: (AttachmentInfo) -> Unit,
    /** 图片解码失败（Coil error）→ VM 置 `imageDecodeFailed`，等待重试。 */
    val onDecodeFailed: (String) -> Unit,
    /** 文件卡下载中的「取消」：按 fileId 取消活跃下载（立即回可下载态）。 */
    val onCancelDownload: (String) -> Unit,
)

/**
 * 消息气泡内附件区：按 `Message.attachments` 顺序纵向排列（协议 ≤10）。
 * 图片 → 缩略图卡；其它（文件/语音/未知）→ 文件卡；`kind=drive`/未知 kind 只展示不下载。
 */
@Composable
internal fun AttachmentArea(
    attachments: List<AttachmentInfo>,
    callbacks: AttachmentRowCallbacks,
    modifier: Modifier = Modifier,
) {
    if (attachments.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(PodSpacing.x6),
    ) {
        attachments.forEach { attachment ->
            if (AttachmentLogic.isImageAttachment(attachment)) {
                AttachmentImageCard(attachment = attachment, callbacks = callbacks)
            } else {
                AttachmentFileCard(attachment = attachment, callbacks = callbacks)
            }
        }
    }
}

/**
 * 图片缩略图卡：
 * - 进入可见时请求自动下载（`LaunchedEffect`；仅聊天图片且 1..5MiB，VM 去重）；
 * - 占位/下载中（骨架 + spinner）/失败（原因 + 重试）/解码失败（「图片无法显示」+ 重试）；
 * - READY 用 Coil `SubcomposeAsyncImage` 显示**本地缓存文件** `File(path)`（不加载网络）；
 *   缩略图宽度固定 [AttachmentTokens.imageWidth]（≤ 气泡），失败槽与占位同尺寸；
 * - 点击：打开全屏查看器（下载中显示 spinner；失败显示原因 + 重试）。
 */
@Composable
private fun AttachmentImageCard(
    attachment: AttachmentInfo,
    callbacks: AttachmentRowCallbacks,
    modifier: Modifier = Modifier,
) {
    // 只订阅本 fileId 的状态：其它文件的进度/状态变化（AttachmentState 相等）不会重组这张卡。
    val state by remember(callbacks, attachment.fileId) {
        derivedStateOf { callbacks.state.value.stateOf(attachment.fileId) }
    }
    val displayName = AttachmentLogic.sanitizeFileName(attachment.name)
        .ifEmpty { stringResource(R.string.attachment_untitled) }
    val readyPath = state.path

    // 进入可见（含滚回可见）：VM 侧仅对「聊天图片 + 1..5MiB」自动下载，且不自动重试失败项。
    LaunchedEffect(attachment.fileId, attachment.size, attachment.kind, attachment.mime) {
        callbacks.onVisible(attachment)
    }

    val shape = RoundedCornerShape(AttachmentTokens.imageCorner)
    Column(
        modifier = modifier
            .width(AttachmentTokens.imageWidth)
            .clip(shape)
            .clickable { callbacks.onClick(attachment) }
            .testTag(SemanticIds.attachment(attachment.fileId, "view")),
    ) {
        if (state.transfer == AttachmentTransfer.READY && !state.imageDecodeFailed && readyPath != null) {
            SubcomposeAsyncImage(
                model = File(readyPath),
                contentDescription = stringResource(
                    R.string.attachment_image_content_description,
                    displayName,
                ),
                modifier = Modifier.fillMaxWidth().heightIn(max = AttachmentTokens.imageMaxHeight),
                contentScale = ContentScale.Fit,
                loading = {
                    ImagePlaceholderBox {
                        CircularProgressIndicator(
                            modifier = Modifier.size(AttachmentTokens.progressSize),
                            strokeWidth = AttachmentTokens.progressStroke,
                        )
                    }
                },
                success = { SubcomposeAsyncImageContent() },
                error = {
                    // 字节存在但无法解码（mime 声称图片 / 文件损坏）：标记后等待「重试」删缓存重下。
                    LaunchedEffect(Unit) { callbacks.onDecodeFailed(attachment.fileId) }
                    ImagePlaceholderBox {
                        ImageErrorContent(
                            message = stringResource(R.string.attachment_image_unavailable),
                            retryable = true,
                            onRetry = { callbacks.onRetry(attachment) },
                        )
                    }
                },
            )
        } else {
            ImagePlaceholderBox {
                when (state.transfer) {
                    AttachmentTransfer.DOWNLOADING -> CircularProgressIndicator(
                        modifier = Modifier.size(AttachmentTokens.progressSize),
                        strokeWidth = AttachmentTokens.progressStroke,
                    )
                    AttachmentTransfer.READY -> ImageErrorContent(
                        message = stringResource(R.string.attachment_image_unavailable),
                        retryable = true,
                        onRetry = { callbacks.onRetry(attachment) },
                    )
                    AttachmentTransfer.FAILED -> ImageErrorContent(
                        message = state.error?.message?.asString()
                            ?: stringResource(R.string.attachment_error_download),
                        retryable = state.error?.retryable == true,
                        onRetry = { callbacks.onRetry(attachment) },
                    )
                    AttachmentTransfer.IDLE -> Text(
                        // >5MiB 或 size 未知：点击卡片（打开查看器并开始下载）；这里只给可点提示。
                        text = stringResource(R.string.attachment_action_download),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** 图片占位/加载/错误统一尺寸（4:3 骨架，避免加载完成时列表跳动）。 */
@Composable
private fun ImagePlaceholderBox(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(AttachmentTokens.placeholderRatio)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun ImageErrorContent(
    message: String,
    retryable: Boolean,
    onRetry: () -> Unit,
) {
    Column(
        modifier = Modifier.padding(horizontal = PodSpacing.x8),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (retryable) {
            TextButton(onClick = onRetry) {
                Text(
                    text = stringResource(R.string.attachment_action_retry),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

/**
 * 文件卡片（非图片、非语音播放）：类型图标 + 名称（≤2 行省略）+ 大小/状态 + 动作。
 * **主体点击 = 文本预览**（可预览→全屏阅读器；其他类型只给「暂不支持预览」notice，不联网）；
 * 右侧「下载」/「重试」入口仍走既有下载→就绪后弹动作弹窗（用其他应用打开 / 分享 / 取消）；
 * 失败显示原因（404 说明不存在）且仅 `retryable` 给「重试」；`kind=drive`/未知只展示「暂不支持下载」。
 */
@Composable
private fun AttachmentFileCard(
    attachment: AttachmentInfo,
    callbacks: AttachmentRowCallbacks,
    modifier: Modifier = Modifier,
) {
    // 只订阅本 fileId 的状态：其它文件的进度/状态变化（AttachmentState 相等）不会重组这张卡。
    val state by remember(callbacks, attachment.fileId) {
        derivedStateOf { callbacks.state.value.stateOf(attachment.fileId) }
    }
    val downloadable = AttachmentLogic.isDownloadable(attachment)
    val displayName = AttachmentLogic.sanitizeFileName(attachment.name)
        .ifEmpty { stringResource(R.string.attachment_untitled) }
    val sizeLabel = AttachmentLogic.formatFileSize(attachment.size)
        ?: stringResource(R.string.attachment_size_unknown)
    val shape = RoundedCornerShape(AttachmentTokens.cardCorner)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable { callbacks.onPreviewClick(attachment) }
            .testTag(SemanticIds.attachment(attachment.fileId, "preview")),
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PodSpacing.x10, vertical = PodSpacing.x8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = AttachmentLogic.fileGlyph(attachment.mime),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.width(AttachmentTokens.iconBox),
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.width(PodSpacing.x8))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(PodSpacing.x2))
                when {
                    !downloadable -> Text(
                        text = stringResource(R.string.attachment_status_unsupported),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    state.transfer == AttachmentTransfer.FAILED -> Text(
                        text = state.error?.message?.asString()
                            ?: stringResource(R.string.attachment_error_download),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    else -> Text(
                        text = sizeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.width(PodSpacing.x8))
            when {
                !downloadable -> Unit
                state.transfer == AttachmentTransfer.DOWNLOADING -> DownloadingFileActions(
                    progress = state.downloadProgress,
                    onCancel = { callbacks.onCancelDownload(attachment.fileId) },
                )
                // 已下载后仍可再点开既有动作弹窗（打开/分享）；与主体点击=预览互不冲突。
                state.transfer == AttachmentTransfer.READY -> TextButton(
                    onClick = { callbacks.onClick(attachment) },
                    modifier = Modifier
                        .heightIn(min = AttachmentTokens.touchTarget)
                        .widthIn(min = AttachmentTokens.touchTarget),
                ) {
                    Text(
                        text = stringResource(R.string.attachment_status_downloaded),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                state.transfer == AttachmentTransfer.FAILED && state.error?.retryable == true ->
                    TextButton(onClick = { callbacks.onRetry(attachment) }) {
                        Text(
                            text = stringResource(R.string.attachment_action_retry),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                // 不可重试失败（如 404）：错误文案已显示在左侧，不能再露出可点却永久无动作的下载按钮。
                state.transfer == AttachmentTransfer.FAILED -> Unit
                else -> DownloadFileButton(onClick = { callbacks.onClick(attachment) }, fileId = attachment.fileId)
            }
        }
    }
}

/** 文件卡可下载/可重下的「下载」入口（touch target ≥ 48dp；文案走资源）。 */
@Composable
private fun DownloadFileButton(
    onClick: () -> Unit,
    fileId: String,
) {
    val label = stringResource(R.string.attachment_action_download)
    TextButton(
        onClick = onClick,
        modifier = Modifier
            .heightIn(min = AttachmentTokens.touchTarget)
            .widthIn(min = AttachmentTokens.touchTarget)
            .testTag(SemanticIds.attachment(fileId, "download")),
    ) {
        Text(text = label, style = MaterialTheme.typography.labelSmall)
    }
}

/**
 * 文件卡下载中：进度弧（`total` 未知 → 不确定进度）+「取消」按钮。
 * 取消按钮是独立可点区域（touch target ≥ 48dp），带资源化 contentDescription，不依赖卡片主体。
 */
@Composable
private fun DownloadingFileActions(
    progress: AttachmentDownloadProgress?,
    onCancel: () -> Unit,
) {
    val fraction = progress?.fraction
    val progressDescription = if (fraction != null) {
        stringResource(
            R.string.attachment_download_progress_description,
            (fraction * 100f).roundToInt(),
        )
    } else {
        stringResource(R.string.attachment_action_downloading)
    }
    val cancelDescription = stringResource(R.string.attachment_action_cancel_download)
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (fraction != null) {
            CircularProgressIndicator(
                progress = { fraction },
                modifier = Modifier
                    .size(AttachmentTokens.progressSize)
                    .semantics { contentDescription = progressDescription },
                strokeWidth = AttachmentTokens.progressStroke,
            )
        } else {
            CircularProgressIndicator(
                modifier = Modifier
                    .size(AttachmentTokens.progressSize)
                    .semantics { contentDescription = progressDescription },
                strokeWidth = AttachmentTokens.progressStroke,
            )
        }
        TextButton(
            onClick = onCancel,
            modifier = Modifier
                .heightIn(min = AttachmentTokens.touchTarget)
                .widthIn(min = AttachmentTokens.touchTarget)
                .semantics { contentDescription = cancelDescription },
        ) {
            Text(
                text = stringResource(R.string.attachment_action_cancel),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}
