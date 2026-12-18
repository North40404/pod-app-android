package com.pod.app.feature.auth

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.DialogProperties
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.accessibility.podAccessibilityRoot
import com.pod.app.R
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSpacing
import com.pod.app.ui.theme.PodTypeScale
import kotlinx.coroutines.launch

/**
 * 一次性恢复种子弹窗（注册 / 找回成功后立即展示，`AuthSession.recoverySeed` 的唯一去向）。
 *
 * 规则（需求 + bridge §4.12）：
 * - **不允许点外部/返回关闭**：必须完成本地 6 位数字抄写确认才可关闭（只防误触，不是安全边界）；
 * - 支持「复制」到剪贴板；
 * - 种子不落盘、不写日志、不进预览参数；确认后由 [AuthController.confirmRecoverySeed] 立即丢弃。
 */
@Composable
internal fun RecoverySeedDialog(
    prompt: RecoverySeedPrompt,
    onCodeChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onCopied: () -> Unit,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val confirmEnabled = prompt.input.length == AuthController.SEED_CONFIRM_CODE_LENGTH
    val clipboardLabel = stringResource(R.string.auth_clipboard_seed_label)
    val inputError = prompt.inputError
    // 剪贴板内容标记为敏感：Android 13+ 的系统剪贴板预览不显示种子明文。
    val seedClip: ClipData = remember(prompt.seed, clipboardLabel) {
        ClipData.newPlainText(clipboardLabel, prompt.seed).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        }
    }
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        // 必须本地确认：点外部/返回键都不关闭。
        onDismissRequest = { },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
        title = { Text(text = stringResource(R.string.auth_seed_dialog_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = stringResource(R.string.auth_seed_dialog_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(modifier = Modifier.height(PodSpacing.x12))
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
                ) {
                    SelectionContainer {
                        Text(
                            text = prompt.seed,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(PodSpacing.x12),
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontFamily = FontFamily.Monospace,
                                letterSpacing = PodTypeScale.trackingNormal,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(PodSpacing.x8))
                TextButton(
                    onClick = {
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(seedClip))
                            onCopied()
                        }
                    },
                modifier = Modifier.testTag(SemanticIds.AUTH_RECOVERY_SEED_COPY),
                ) {
                    Text(text = stringResource(R.string.auth_seed_copy))
                }
                Spacer(modifier = Modifier.height(PodSpacing.x8))
                Text(
                    text = stringResource(
                        R.string.auth_seed_confirm_prompt,
                        AuthController.SEED_CONFIRM_CODE_LENGTH,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(modifier = Modifier.height(PodSpacing.x4))
                Text(
                    text = prompt.confirmCode,
                    style = MaterialTheme.typography.headlineSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = PodTypeScale.trackingWide,
                    ),
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(modifier = Modifier.height(PodSpacing.x8))
                OutlinedTextField(
                    value = prompt.input,
                    onValueChange = onCodeChange,
                    modifier = Modifier.fillMaxWidth().testTag(SemanticIds.AUTH_RECOVERY_SEED_INPUT),
                    label = {
                        Text(
                            text = stringResource(
                                R.string.auth_seed_confirm_label,
                                AuthController.SEED_CONFIRM_CODE_LENGTH,
                            ),
                        )
                    },
                    singleLine = true,
                    isError = inputError != null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                        imeAction = ImeAction.Done,
                    ),
                    supportingText = if (inputError != null) {
                        {
                            Text(
                                text = inputError.asString(),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    } else {
                        {
                            Text(
                                text = stringResource(R.string.auth_seed_confirm_hint),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = confirmEnabled,
                modifier = Modifier.testTag(SemanticIds.AUTH_RECOVERY_SEED_CONFIRM),
            ) {
                Text(text = stringResource(R.string.auth_seed_confirm_action))
            }
        },
        dismissButton = null,
    )
}
