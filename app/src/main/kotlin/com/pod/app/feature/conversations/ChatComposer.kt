package com.pod.app.feature.conversations

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.text.input.ImeAction
import com.pod.app.R
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.theme.PodCorners
import com.pod.app.ui.theme.PodSpacing

/**
 * 聊天输入框。
 *
 * - 多行（最多 5 行后内部滚动），空文本禁用发送；
 * - 软键盘 IME 动作是「发送」，硬件键盘 Enter 发送、Shift+Enter 换行（中文 IME 组合输入不受影响：
 *   组合中的回车由输入法消费，不会走到 key 事件）；
 * - 发送后**保持焦点**并重新请求一次焦点（部分 ROM 在点击按钮后会收起键盘）；
 * - IME insets 由聊天页根布局的 `imePadding()` 处理。
 */
@Composable
internal fun ChatComposer(
    draft: String,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    val canSend = draft.isNotBlank()
    val send: () -> Unit = {
        if (canSend) {
            onSend()
            focusRequester.requestFocus()
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = PodSpacing.x3,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = PodSpacing.x8, vertical = PodSpacing.x6),
            verticalAlignment = Alignment.Bottom,
        ) {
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
                enabled = canSend,
                modifier = Modifier
                    .padding(bottom = PodSpacing.x4)
                    .testTag(SemanticIds.CHAT_SEND),
            ) {
                Text(stringResource(R.string.chat_action_send))
            }
        }
    }
}
