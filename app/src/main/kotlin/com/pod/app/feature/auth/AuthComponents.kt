package com.pod.app.feature.auth

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.accessibility.podAccessibilityRoot
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import com.pod.app.R
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSizes
import com.pod.app.ui.theme.PodSpacing
import com.pod.app.ui.theme.PodTypeScale

/**
 * 登录前页面的统一骨架：标题 + 可选说明 + 内容 + 错误/提示。
 *
 * - edge-to-edge：用 `safeDrawingPadding` 避让系统栏，`imePadding` 贴键盘（需求：IME insets）；
 * - 小屏/大字号：整页可纵向滚动，字号缩放不截断；
 * - 触摸目标：所有按钮使用 Material3 默认最小交互尺寸（≥48dp），
 *   或显式 `heightIn(min = PodSizes.minTouchTarget)`。
 *
 * @param footer 页面最底部的低干扰入口（如登录/注册页的「清空本机数据」），渲染在错误/提示之后。
 */
@Composable
internal fun AuthScaffold(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    errorText: UiMessage? = null,
    noticeText: UiMessage? = null,
    onBack: (() -> Unit)? = null,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = PodSpacing.x24, vertical = PodSpacing.x16),
    ) {
        if (onBack != null) {
            TextButton(
                onClick = onBack,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(text = stringResource(R.string.auth_back_to_login))
            }
            Spacer(modifier = Modifier.height(PodSpacing.x8))
        }
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (subtitle != null) {
            Spacer(modifier = Modifier.height(PodSpacing.x8))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.height(PodSpacing.x24))
        content()
        if (errorText != null) {
            Spacer(modifier = Modifier.height(PodSpacing.x16))
            AuthErrorBanner(text = errorText.asString())
        }
        if (noticeText != null) {
            Spacer(modifier = Modifier.height(PodSpacing.x12))
            Text(
                text = noticeText.asString(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (footer != null) {
            Spacer(modifier = Modifier.height(PodSpacing.x16))
            footer()
        }
        Spacer(modifier = Modifier.height(PodSpacing.x24))
    }
}

/** 页面内错误条：已映射的中文文案（不展示 core 原始 message）。 */
@Composable
internal fun AuthErrorBanner(
    text: String,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(PodSpacing.x12),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
    }
}

/** 主操作按钮：提交中显示进度并禁用（防重复提交）。 */
@Composable
internal fun AuthPrimaryButton(
    text: String,
    submitting: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = PodSizes.minTouchTarget),
        enabled = enabled && !submitting,
    ) {
        if (submitting) {
            CircularProgressIndicator(
                modifier = Modifier.size(PodSizes.iconMedium),
                strokeWidth = PodSpacing.x2,
                color = MaterialTheme.colorScheme.onPrimary,
            )
            Spacer(modifier = Modifier.width(PodSpacing.x8))
            Text(text = stringResource(R.string.auth_submitting))
        } else {
            Text(text = text)
        }
    }
}

/** 通用文本输入框（Material3 [OutlinedTextField] 的薄封装，统一 48dp 高度与说明位）。 */
@Composable
internal fun AuthTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    placeholder: String? = null,
    supportingText: String? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Next,
    fontFamily: FontFamily? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = PodSizes.minTouchTarget),
        enabled = enabled,
        singleLine = true,
        label = { Text(text = label) },
        placeholder = if (placeholder != null) {
            { Text(text = placeholder) }
        } else {
            null
        },
        supportingText = if (supportingText != null) {
            {
                Text(
                    text = supportingText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            null
        },
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
        textStyle = if (fontFamily != null) {
            TextStyle(fontFamily = fontFamily, letterSpacing = PodTypeScale.trackingTight)
        } else {
            MaterialTheme.typography.bodyLarge
        },
    )
}

/**
 * 登录前各页共用的「服务器地址」可编辑输入框（绑定 `state.login.serverUrl`）。
 *
 * 登录页、注册页、找回页、新设备入网填表页共用同一份 `AuthUiState.login.serverUrl`：
 * - 全新安装时登录页地址为空，用户可直接进入注册/找回/新设备入网页并在这里填写后提交；
 * - 在子页面修改后返回登录页，输入保留（`editServerUrl` 更新的是同一字段）。
 * 空地址的「必填」校验仍在提交时由 `AuthFormRules`（AuthController 调用的共用规则）给出。
 */
@Composable
internal fun AuthServerUrlField(
    state: AuthUiState,
    controller: AuthController,
    modifier: Modifier = Modifier,
) {
    AuthTextField(
        value = state.login.serverUrl,
        onValueChange = controller::editServerUrl,
        label = stringResource(R.string.auth_server_url_label),
        placeholder = stringResource(R.string.auth_server_url_placeholder),
        supportingText = stringResource(R.string.auth_server_url_hint),
        keyboardType = KeyboardType.Uri,
        imeAction = ImeAction.Next,
        enabled = !state.submitting,
        modifier = modifier,
    )
}

/**
 * 密码输入框：右侧 48×48dp 的「显示/隐藏」触摸区（不依赖 Material Icons 依赖）。
 */
@Composable
internal fun AuthPasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    supportingText: String? = null,
) {
    var visible by rememberSaveable { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = PodSizes.minTouchTarget),
        enabled = enabled,
        singleLine = true,
        label = { Text(text = label) },
        visualTransformation = if (visible) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Done,
        ),
        trailingIcon = {
            Box(
                modifier = Modifier
                    .size(PodSizes.minTouchTarget)
                    .clickable(enabled = enabled) { visible = !visible },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (visible) {
                        stringResource(R.string.auth_password_hide)
                    } else {
                        stringResource(R.string.auth_password_show)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center,
                )
            }
        },
        supportingText = if (supportingText != null) {
            {
                Text(
                    text = supportingText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            null
        },
    )
}

/**
 * 认证页（登录 / 注册 / 找回）的设备名只读展示框（M4 设备名规则）。
 *
 * - **居中、灰色只读输入框**：`enabled = false` + `readOnly = true`（不可聚焦/不可编辑，默认禁用色
 *   即灰色）；只保留极简「设备名」标签，**不加 supporting/hint 说明文案**；
 * - 展示值由 `AuthFlow` 用 `resolveAuthDeviceName(appPrefs.deviceName)` 计算后传入：
 *   本地未存 → 平台默认名 `Pod移动端`；本地存了 `""` → 显示空；其它 → 原样显示。
 *   认证页不可编辑设备名（改名只在设置 → 信任设备；权威在服务端，登录同步刷新缓存）。
 */
@Composable
internal fun AuthDeviceNameField(
    deviceName: String,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = deviceName,
        onValueChange = {},
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = PodSizes.minTouchTarget),
        enabled = false,
        readOnly = true,
        singleLine = true,
        label = { Text(text = stringResource(R.string.auth_device_name_label)) },
        textStyle = MaterialTheme.typography.bodyLarge.copy(textAlign = TextAlign.Center),
    )
}

/** 设备指纹卡片：原样展示 16 位指纹（不截断、不重排），可长按复制。 */
@Composable
internal fun AuthFingerprintCard(
    fingerprint: String,
    deviceName: String,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(PodSpacing.x16),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.auth_fingerprint_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(PodSpacing.x8))
            Text(
                text = fingerprint,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = PodTypeScale.trackingNormal,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(PodSpacing.x8))
            Text(
                text = stringResource(R.string.auth_fingerprint_device_name, deviceName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 等待/检查状态行：可选进度圈 + 中文状态。 */
@Composable
internal fun AuthStatusRow(
    text: String,
    showSpinner: Boolean,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showSpinner) {
            CircularProgressIndicator(
                modifier = Modifier.size(PodSizes.iconMedium),
                strokeWidth = PodSpacing.x2,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.width(PodSpacing.x12))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * 登录/注册页底部的「清空本机数据」低干扰入口 + 二次确认弹窗（D7）。
 *
 * 场景：本机已绑定其他账号时 `register` 会返回 `NotReady`，而登录前又进不了设置页；
 * 这里给一个明确的出口：确认后调 `core.wipe()`（服务端账号不受影响），清空成功后回登录页。
 * 默认登录流程不受影响：入口是页脚的小号文字按钮，弹窗需二次确认才执行。
 */
@Composable
internal fun AuthWipeSection(
    state: AuthUiState,
    controller: AuthController,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        TextButton(
            onClick = controller::requestWipeLocalData,
            enabled = !state.submitting,
            modifier = Modifier
                .heightIn(min = PodSizes.minTouchTarget)
                .testTag(SemanticIds.AUTH_WIPE_ENTRY),
            colors = ButtonDefaults.textButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        ) {
            Text(
                text = stringResource(R.string.auth_wipe_entry),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    if (state.wipeConfirmVisible) {
        AlertDialog(
            modifier = Modifier.podAccessibilityRoot().testTag(SemanticIds.AUTH_WIPE_DIALOG),
            onDismissRequest = controller::dismissWipeLocalData,
            title = { Text(text = stringResource(R.string.auth_wipe_dialog_title)) },
            text = { Text(text = stringResource(R.string.auth_wipe_dialog_message)) },
            confirmButton = {
                TextButton(
                    onClick = controller::confirmWipeLocalData,
                    modifier = Modifier.testTag(SemanticIds.AUTH_WIPE_CONFIRM),
                    enabled = !state.submitting,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text(text = stringResource(R.string.auth_wipe_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = controller::dismissWipeLocalData,
                    modifier = Modifier.testTag(SemanticIds.AUTH_WIPE_CANCEL),
                    enabled = !state.submitting,
                ) {
                    Text(text = stringResource(R.string.auth_wipe_cancel))
                }
            },
        )
    }
}
