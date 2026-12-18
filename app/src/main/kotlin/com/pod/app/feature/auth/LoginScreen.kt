package com.pod.app.feature.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import com.pod.app.R
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.theme.PodSpacing

/**
 * 登录页：服务器地址 + 账号 ID + 密码 + 只读设备名。
 *
 * - 服务器地址默认空、只在本进程内记住（不写死域名、不落盘）；
 * - 提交顺序由 [AuthController.login] 保证：先 `configureServer` 再 `login`；本机没有可用设备身份
 *   （`LoginResult.DeviceNotRegistered`）时**自动发起新设备入网** → 进入「等待老设备批准」页
 *   （M4 §0.2 对齐桌面：不再只报错、也没有独立的新设备入口）；
 * - 提交中按钮禁用并显示进度（防重复提交）；
 * - 设备名只读展示本地缓存（`appPrefs.deviceName`，由 [AuthFlow] 用 `resolveAuthDeviceName` 计算并
 *   传入；未存 → `Pod移动端`，存了 `""` → 空），不可编辑、不上传；
 * - 只保留「登录」「注册新账号」「用恢复种子找回」三个入口；
 * - 页脚提供低干扰的「清空本机数据」二次确认入口（D7：本机绑定其他账号时 register 会 NotReady）。
 */
@Composable
internal fun LoginScreen(
    state: AuthUiState,
    controller: AuthController,
    deviceName: String,
    modifier: Modifier = Modifier,
) {
    val form = state.login
    val enabled = !state.submitting
    AuthScaffold(
        title = stringResource(R.string.auth_login_title),
        subtitle = stringResource(R.string.auth_login_subtitle),
        errorText = state.errorText,
        noticeText = state.noticeText,
        footer = { AuthWipeSection(state = state, controller = controller) },
        modifier = modifier,
    ) {
        AuthServerUrlField(
            state = state,
            controller = controller,
            modifier = Modifier.testTag(SemanticIds.AUTH_LOGIN_SERVER),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        AuthTextField(
            value = form.accountId,
            onValueChange = controller::editAccountId,
            label = stringResource(R.string.auth_account_id_label),
            supportingText = stringResource(R.string.auth_account_id_hint),
            keyboardType = KeyboardType.Ascii,
            imeAction = ImeAction.Next,
            enabled = enabled,
            modifier = Modifier.testTag(SemanticIds.AUTH_LOGIN_ACCOUNT),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        AuthPasswordField(
            value = form.password,
            onValueChange = controller::editLoginPassword,
            label = stringResource(R.string.auth_password_label),
            enabled = enabled,
            modifier = Modifier.testTag(SemanticIds.AUTH_LOGIN_PASSWORD),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        AuthDeviceNameField(
            deviceName = deviceName,
            modifier = Modifier.testTag(SemanticIds.AUTH_LOGIN_DEVICE_NAME),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x24))
        AuthPrimaryButton(
            text = stringResource(R.string.auth_login_submit),
            submitting = state.submitting,
            onClick = controller::submitLogin,
            modifier = Modifier.testTag(SemanticIds.AUTH_LOGIN_SUBMIT),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x8))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(PodSpacing.x8),
        ) {
            TextButton(
                onClick = controller::showRegister,
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = PodSpacing.x4)
                    .testTag(SemanticIds.AUTH_LOGIN_TO_REGISTER),
                enabled = enabled,
            ) {
                Text(text = stringResource(R.string.auth_login_register_action))
            }
            TextButton(
                onClick = controller::showRecover,
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = PodSpacing.x4)
                    .testTag(SemanticIds.AUTH_LOGIN_TO_RECOVER),
                enabled = enabled,
            ) {
                Text(text = stringResource(R.string.auth_login_recover_action))
            }
        }
    }
}
