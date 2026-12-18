package com.pod.app.feature.conversations

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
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
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSpacing

/**
 * 会话列表 / 聊天页共用的小组件：加载、空态、错误态、可关闭提示横幅。
 *
 * 只做渲染，不含业务状态（状态由 [ConversationsViewModel] / [ChatViewModel] 持有）。
 */

/** 居中状态块：标题 + 说明 + 可选主操作（空态/错误态复用）。 */
@Composable
internal fun StatusMessageBlock(
    title: String,
    hint: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier.fillMaxSize().padding(horizontal = PodSpacing.x32),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(PodSpacing.x8))
        Text(
            text = hint,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(PodSpacing.x16))
            Button(onClick = onAction) { Text(actionLabel) }
        }
    }
}

/** 加载中（首屏/整页）。 */
@Composable
internal fun LoadingBlock(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

/**
 * 错误态：`retryable` 时给「重试」；不可重试（如登录失效）只提示下一步操作。
 * 文案来自 [UiError.message]（资源维护，不展示 core 的 debug 文案）。
 */
@Composable
internal fun ErrorBlock(
    error: UiError?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val retryable = error?.retryable == true
    val title = if (error != null) {
        error.message.asString()
    } else {
        stringResource(R.string.conversations_error_load_failed)
    }
    StatusMessageBlock(
        title = title,
        hint = stringResource(
            if (retryable) {
                R.string.conversations_error_retry_hint
            } else {
                R.string.conversations_error_non_retryable_hint
            },
        ),
        modifier = modifier,
        actionLabel = if (retryable) stringResource(R.string.conversations_action_retry) else null,
        onAction = if (retryable) onRetry else null,
    )
}

/** 非阻塞提示横幅（发送/已读上报/刷新失败），可关闭，不遮挡内容。 */
@Composable
internal fun NoticeBanner(
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = PodSpacing.x16,
                    end = PodSpacing.x8,
                    top = PodSpacing.x2,
                    bottom = PodSpacing.x2,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = message,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            TextButton(onClick = onDismiss) {
                Text(
                    text = stringResource(R.string.conversations_action_dismiss),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}
