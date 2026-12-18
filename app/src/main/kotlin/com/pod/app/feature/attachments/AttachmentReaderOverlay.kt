package com.pod.app.feature.attachments

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.R
import com.pod.app.bridge.AttachmentInfo
import com.pod.app.ui.rich.RichMarkdown
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSpacing

/**
 * 文本附件全屏预览阅读器（与桌面 `ui/reader.rs` 同口径）：
 * - 顶栏：关闭按钮 + 「预览 · 文件名」；返回键/关闭都走 [onClose]；
 * - 未缓存 loading：spinner + 「正在加载预览…」；关闭即让 VM cancel（不落盘/不缓存）；
 * - Ready：可滚动；≤256 KiB 走 [RichMarkdown]（`.txt` 同样），超出退回纯文本；
 * - Failed：阅读器内显示资源化错误原因，关闭即清理。
 *
 * 这里只读 [com.pod.app.feature.attachments.AttachmentUiState.reader]（当前打开的 reader），
 * 不读取/改写 [com.pod.app.feature.attachments.AttachmentState] 的文件下载状态或进度。
 */
@Composable
internal fun AttachmentReaderOverlay(
    attachment: AttachmentInfo,
    attachmentState: State<AttachmentUiState>,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onClose)

    // 在阅读器自己的组合作用域读取 reader 状态：Loading→Ready 只重组阅读器，不重组整页消息列表。
    val reader = attachmentState.value.reader
        ?.takeIf { it.attachment.fileId == attachment.fileId }
        ?: return
    val displayName = AttachmentLogic.sanitizeFileName(attachment.name)
        .ifEmpty { stringResource(R.string.attachment_untitled) }
    val closeLabel = stringResource(R.string.attachment_action_close)
    val closeDescription = stringResource(R.string.attachment_preview_close_description)
    val title = stringResource(R.string.attachment_preview_title, displayName)
    val darkTheme = isSystemInDarkTheme()

    Surface(
        modifier = modifier.fillMaxSize().testTag(SemanticIds.attachment(attachment.fileId, "reader")),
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
                    modifier = Modifier
                        .semantics { contentDescription = closeDescription }
                        .testTag(SemanticIds.attachment(attachment.fileId, "reader.close")),
                ) {
                    Text(closeLabel)
                }
                Text(
                    text = title,
                    modifier = Modifier.weight(1f).padding(horizontal = PodSpacing.x4),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            when (val content = reader.content) {
                AttachmentReaderContent.Loading -> ReaderLoading(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                is AttachmentReaderContent.Failed -> ReaderFailure(
                    content = content,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                is AttachmentReaderContent.Ready -> ReaderBody(
                    content = content,
                    darkTheme = darkTheme,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun ReaderLoading(modifier: Modifier = Modifier) {
    val label = stringResource(R.string.attachment_preview_loading)
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(
                modifier = Modifier
                    .size(AttachmentTokens.progressSize)
                    .semantics { contentDescription = label },
                strokeWidth = AttachmentTokens.progressStroke,
            )
            Spacer(Modifier.height(PodSpacing.x8))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ReaderFailure(
    content: AttachmentReaderContent.Failed,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.padding(horizontal = PodSpacing.x24),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = content.error.message.asString(),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ReaderBody(
    content: AttachmentReaderContent.Ready,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    Box(modifier = modifier, contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = AttachmentTokens.readerMaxWidth)
                .fillMaxWidth()
                .verticalScroll(scrollState)
                .padding(horizontal = PodSpacing.x16, vertical = PodSpacing.x12),
        ) {
            when (content.render) {
                AttachmentReaderRender.RICH_MARKDOWN -> RichMarkdown(
                    markdown = content.text,
                    darkTheme = darkTheme,
                    modifier = Modifier.fillMaxWidth(),
                    externalScrollState = scrollState,
                    enableScroll = false,
                    enableSelection = true,
                    maxBytes = AttachmentLogic.PREVIEW_RICH_MAX_BYTES,
                    maxLines = Int.MAX_VALUE,
                )
                AttachmentReaderRender.PLAIN_TEXT -> Text(
                    text = content.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
