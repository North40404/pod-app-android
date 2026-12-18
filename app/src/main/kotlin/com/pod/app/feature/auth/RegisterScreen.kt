package com.pod.app.feature.auth

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.R
import com.pod.app.ui.theme.PodSpacing

/**
 * 注册页：服务器地址（可编辑）+ 密码、昵称（可选）、邀请码（可选）+ 只读设备名。
 *
 * 注册成功后本机即已登录，但 [AuthFlow] 会先弹一次性恢复种子弹窗（[RecoverySeedDialog]）：
 * 用户必须完成本地 6 位数字确认，才会回调 `onAuthenticated`。
 *
 * 服务器地址可在此页直接填写/修改（与登录页共享 `state.login.serverUrl`）：全新安装时登录页
 * 地址为空也能从登录页直接进入本页填写并提交；返回登录页保留输入。
 *
 * 设备名只读展示本地缓存（[AuthFlow] 计算传入；认证页不可编辑、不上传）；注册不再上送设备名
 * （服务端按 platform 分配默认名，M4 设备名规则）。
 *
 * 页脚提供「清空本机数据」二次确认入口（D7）：本机已绑定其他账号时 `register` 返回 `NotReady`，
 * 可在本页直接清空后重新注册；正常注册流程不受影响。
 */
@Composable
internal fun RegisterScreen(
    state: AuthUiState,
    controller: AuthController,
    deviceName: String,
    modifier: Modifier = Modifier,
) {
    val form = state.register
    val enabled = !state.submitting
    AuthScaffold(
        title = stringResource(R.string.auth_register_title),
        subtitle = stringResource(R.string.auth_register_subtitle),
        errorText = state.errorText,
        noticeText = state.noticeText,
        onBack = controller::showLogin,
        footer = { AuthWipeSection(state = state, controller = controller) },
        modifier = modifier,
    ) {
        AuthServerUrlField(
            state = state,
            controller = controller,
            modifier = Modifier.testTag(SemanticIds.AUTH_REGISTER_SERVER),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        AuthPasswordField(
            value = form.password,
            onValueChange = controller::editRegisterPassword,
            label = stringResource(R.string.auth_password_label),
            supportingText = stringResource(
                R.string.auth_password_min_hint,
                AuthController.MIN_PASSWORD_LENGTH,
            ),
            enabled = enabled,
            modifier = Modifier.testTag(SemanticIds.AUTH_REGISTER_PASSWORD),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        AuthTextField(
            value = form.nickname,
            onValueChange = controller::editRegisterNickname,
            label = stringResource(R.string.auth_nickname_optional_label),
            supportingText = stringResource(
                R.string.auth_nickname_hint,
                AuthController.MAX_NICKNAME_CHARS,
            ),
            imeAction = ImeAction.Next,
            enabled = enabled,
            modifier = Modifier.testTag(SemanticIds.AUTH_REGISTER_NICKNAME),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        AuthTextField(
            value = form.inviteCode,
            onValueChange = controller::editRegisterInviteCode,
            label = stringResource(R.string.auth_invite_code_optional_label),
            supportingText = stringResource(R.string.auth_invite_code_hint),
            imeAction = ImeAction.Next,
            enabled = enabled,
            modifier = Modifier.testTag(SemanticIds.AUTH_REGISTER_INVITE),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        AuthDeviceNameField(
            deviceName = deviceName,
            modifier = Modifier.testTag(SemanticIds.AUTH_REGISTER_DEVICE_NAME),
        )
        Spacer(modifier = Modifier.height(PodSpacing.x24))
        AuthPrimaryButton(
            text = stringResource(R.string.auth_register_submit),
            submitting = state.submitting,
            onClick = controller::submitRegister,
            modifier = Modifier.testTag(SemanticIds.AUTH_REGISTER_SUBMIT),
        )
    }
}
