package com.pod.app.feature.auth

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.R
import com.pod.app.ui.theme.PodSpacing

/**
 * 找回页：服务器地址（可编辑）+ 恢复种子 + 新密码 + 只读设备名。
 *
 * 服务器地址可在此页直接填写/修改（与登录页共享 `state.login.serverUrl`）：全新安装时登录页
 * 地址为空也能从登录页直接进入本页填写并提交；返回登录页保留输入。
 *
 * 设备名只读展示本地缓存（[AuthFlow] 计算传入；认证页不可编辑、不上传）；找回不再上送设备名
 * （服务端按 platform 分配默认名，M4 设备名规则）。
 *
 * 成功后 core 返回**新**恢复种子，[AuthFlow] 会弹一次性 [RecoverySeedDialog]；
 * 失败时保留用户输入（用户不用重抄 26 位种子），只在页面内展示映射后的中文错误。
 */
@Composable
internal fun RecoverScreen(
    state: AuthUiState,
    controller: AuthController,
    deviceName: String,
    modifier: Modifier = Modifier,
) {
    val form = state.recover
    val enabled = !state.submitting
    AuthScaffold(
        title = stringResource(R.string.auth_recover_title),
        subtitle = stringResource(R.string.auth_recover_subtitle),
        errorText = state.errorText,
        noticeText = state.noticeText,
        onBack = controller::showLogin,
        modifier = modifier,
    ) {
        AuthServerUrlField(
            state = state,
            controller = controller,
            modifier = Modifier.testTag(SemanticIds.AUTH_RECOVER_SERVER),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        AuthTextField(
            value = form.recoverySeed,
            onValueChange = controller::editRecoverySeed,
            label = stringResource(R.string.auth_recovery_seed_label),
            placeholder = stringResource(
                R.string.auth_recovery_seed_placeholder,
                AuthController.RECOVERY_SEED_LENGTH,
            ),
            supportingText = stringResource(
                R.string.auth_recovery_seed_hint,
                AuthController.RECOVERY_SEED_LENGTH,
            ),
            keyboardType = KeyboardType.Ascii,
            imeAction = ImeAction.Next,
            fontFamily = FontFamily.Monospace,
            enabled = enabled,
            modifier = Modifier.testTag(SemanticIds.AUTH_RECOVER_SEED),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        AuthPasswordField(
            value = form.newPassword,
            onValueChange = controller::editRecoverPassword,
            label = stringResource(R.string.auth_new_password_label),
            supportingText = stringResource(
                R.string.auth_password_min_hint,
                AuthController.MIN_PASSWORD_LENGTH,
            ),
            enabled = enabled,
            modifier = Modifier.testTag(SemanticIds.AUTH_RECOVER_PASSWORD),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        AuthDeviceNameField(
            deviceName = deviceName,
            modifier = Modifier.testTag(SemanticIds.AUTH_RECOVER_DEVICE_NAME),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x24))
        AuthPrimaryButton(
            text = stringResource(R.string.auth_recover_submit),
            submitting = state.submitting,
            onClick = controller::submitRecover,
            modifier = Modifier.testTag(SemanticIds.AUTH_RECOVER_SUBMIT),
        )
    }
}
