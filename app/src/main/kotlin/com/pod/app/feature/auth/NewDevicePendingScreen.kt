package com.pod.app.feature.auth

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.R
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSpacing

/**
 * 新设备等待老设备批准页（指纹等待 / 终态；**没有独立填表入口**）。
 *
 * M4 §0.2 登录入口对齐桌面：登录提交遇 `LoginResult.DeviceNotRegistered` 时，`AuthController.login`
 * 自动 `beginNewDeviceEnrollment(accountId, password)` → 进入本页（显示指纹/设备名）→ ViewModel 协程
 * 每 2 秒 `pollNewDeviceEnrollment` → `approved` 后 `completeNewDeviceEnrollment` 自动登录；
 * `rejected` / `expired` / `invalidated` / 未知 state / 404 / 409 已结束为终态（EX-4）。
 *
 * 页面内容：
 * - 当前服务器地址（有值时只读展示）；
 * - 指纹卡片（16 位指纹 + 设备名，来自 `NewDeviceEnrollment` 快照）；
 * - 等待/完成/终态状态行 + 取消等待 / 重试 / 返回登录 / 重新发起入网。
 *
 * **轮询只发生在 [AuthController]**（协程内），本文件不直接调 core、不在 composition 里轮询。
 * 终态/阻塞错误按钮由 [PendingApprovalUi.isWaiting] / [PendingApprovalUi.canRetry] 决定。
 */
@Composable
internal fun NewDevicePendingScreen(
    state: AuthUiState,
    controller: AuthController,
    pending: PendingApprovalUi,
    modifier: Modifier = Modifier,
) {
    val terminalText = pending.terminalStateText
    val pendingMessage = pending.message
    val pendingError = pending.errorText
    val isLoginSource = pending.source == ApprovalSource.LOGIN
    val serverUrl = state.login.serverUrl.trim()
    AuthScaffold(
        title = stringResource(R.string.auth_pending_title),
        subtitle = stringResource(R.string.auth_pending_subtitle),
        errorText = pendingError ?: state.errorText,
        modifier = modifier,
    ) {
        // 等待批准 / 终态：只读展示当前服务器地址（有值时）；需改地址请返回登录页后修改。
        if (serverUrl.isNotEmpty()) {
            Text(
                text = stringResource(R.string.auth_server_prefix, serverUrl),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(PodSpacing.x12))
        }
        AuthFingerprintCard(
            fingerprint = pending.fingerprint,
            deviceName = pending.deviceName,
        )
        Spacer(modifier = Modifier.height(PodSpacing.x16))
        when {
            pending.checking -> AuthStatusRow(
                text = stringResource(R.string.auth_pending_completing),
                showSpinner = true,
            )

            terminalText != null -> Text(
                text = terminalText.asString(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )

            pending.isWaiting -> AuthStatusRow(
                text = if (isLoginSource) {
                    stringResource(R.string.auth_pending_waiting_login)
                } else {
                    stringResource(R.string.auth_pending_waiting_polling)
                },
                showSpinner = pending.polling,
            )
        }
        if (pendingMessage != null) {
            Spacer(modifier = Modifier.height(PodSpacing.x8))
            Text(
                text = pendingMessage.asString(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
        Spacer(modifier = Modifier.height(PodSpacing.x24))
        when {
            pending.isWaiting && isLoginSource -> TextButton(
                onClick = controller::recheckLoginApproval,
                modifier = Modifier.fillMaxWidth().testTag(SemanticIds.AUTH_PENDING_RECHECK),
            ) {
                Text(text = stringResource(R.string.auth_pending_recheck_action))
            }

            pending.isWaiting -> TextButton(
                onClick = controller::cancelNewDeviceEnrollment,
                modifier = Modifier.fillMaxWidth().testTag(SemanticIds.AUTH_PENDING_CANCEL),
            ) {
                Text(text = stringResource(R.string.auth_pending_cancel_action))
            }

            else -> {
                // 只在非终态且有阻塞错误时给「重试」：404/409 已结束的终态不给可循环 Retry（EX-4）。
                if (pending.canRetry && !isLoginSource) {
                    AuthPrimaryButton(
                        text = stringResource(R.string.auth_retry),
                        submitting = pending.checking,
                        onClick = controller::retryEnrollmentCheck,
                        modifier = Modifier.testTag(SemanticIds.AUTH_PENDING_RETRY),
                    )
                    Spacer(modifier = Modifier.height(PodSpacing.x8))
                }
                AuthPrimaryButton(
                    text = stringResource(R.string.auth_back_to_login),
                    submitting = false,
                    onClick = controller::showLogin,
                    modifier = Modifier.testTag(SemanticIds.AUTH_PENDING_BACK_TO_LOGIN),
                )
                TextButton(
                    onClick = controller::restartNewDeviceEnrollment,
                    modifier = Modifier.fillMaxWidth().testTag(SemanticIds.AUTH_PENDING_RESTART),
                ) {
                    Text(text = stringResource(R.string.auth_pending_restart_action))
                }
            }
        }
    }
}
