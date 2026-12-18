package com.pod.app.feature.auth

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pod.app.R
import com.pod.app.bridge.AuthSession
import com.pod.app.bridge.PodCoreClient
import com.pod.app.platform.AppPrefs
import com.pod.app.platform.InMemoryAppPrefs
import com.pod.app.ui.text.uiText

/**
 * 登录前流程入口（对外唯一的 Compose API）。
 *
 * 内部按 [AuthUiState.screen] 在 Login / Register / Recover / 新设备等待批准之间切换，
 * **不接 Navigation**：流程结束由 [onAuthenticated] 交给根路由。
 *
 * # 登录入口（M4 §0.2）
 *
 * 登录页只保留「登录 / 注册新账号 / 用恢复种子找回」；登录提交遇 `DeviceNotRegistered` 时由
 * [AuthController.login] 自动发起新设备入网并切到等待老设备批准页（无独立新设备填表入口）。
 *
 * # 设备名（M4 设备名规则）
 *
 * 认证页（登录 / 注册 / 找回）只读展示本地缓存 [AppPrefs.deviceName]：`null`（未存）→ Android
 * 平台默认名 `Pod移动端`；本地存了值（含 `""`）→ 原样显示（[resolveAuthDeviceName]）。本组件
 * collect 该缓存并把显示值传给三页的只读设备名框；用户不可在认证页编辑/上传。登录同步刷新缓存
 * 由根路由在进入 `Authenticated` 后调用 `syncDeviceNameCache` 完成；`wipe` 清缓存（AuthController /
 * 设置页两条路径）。
 *
 * # P0 恢复种子门禁（M2）
 *
 * `register` / `recover` 成功时 core 已把 `sessionState` 置为 `Authenticated`，但一次性恢复种子
 * 还要用户确认抄写。根路由（`navigation.PodApp`）因此**持有同一个 [AuthViewModel]** 并观察
 * `state`：只要 `recoverySeedPrompt != null`（种子弹窗未确认）或 `authenticated != null`
 * （一次性结果尚未交接），根路由就继续渲染 `AuthFlow`、**不**组合 `MainShell`，避免种子弹窗
 * 被顶掉、也避免 `MainShell` 在背后预热触发查询。
 *
 * 种子确认（或普通登录 / 新设备完成入网）后，本组件在 `LaunchedEffect(authenticated)` 里：
 * 1. 调 [AuthController.consumeAuthenticatedAndReset] 一次性交接会话并复位登录前状态；
 * 2. 调 [onAuthenticated]（只触发一次；会话已去掉 `recoverySeed`）。
 * 两步完成后根路由的 hold 条件才解除，切到主界面。
 *
 * 约束：
 * - 所有 core 调用都在 [AuthViewModel] 的 `viewModelScope` 里（轮询也在 ViewModel 协程），
 *   本文件只读 [AuthUiState] 并发事件，**不在 composition 里调 FFI/Fake**；
 * - 根路由应把自己的 [AuthViewModel] 实例与 `AppPrefs` 通过 [viewModel] / [appPrefs] 传入
 *   （单测/预览/独立使用可省略，默认绑定当前 `ViewModelStoreOwner` + 内存偏好）。
 *
 * @param core 进程级 [PodCoreClient]（生产从 `AppContainer.podCore` 取；预览/单测可注入 Fake）。
 * @param onAuthenticated 登录成功回调（会话不含恢复种子；种子确认完成才算成功）。
 * @param modifier 外部布局修饰符（通常 `Modifier.fillMaxSize()`）。
 * @param appPrefs App 级偏好（设备名缓存来源；根路由传入 `AndroidAppPrefs`）。
 * @param viewModel 登录前流程的 [AuthViewModel]；根路由传入自己持有的实例以观察种子门禁状态。
 */
@Composable
fun AuthFlow(
    core: PodCoreClient,
    onAuthenticated: (AuthSession) -> Unit,
    modifier: Modifier = Modifier,
    appPrefs: AppPrefs = remember { InMemoryAppPrefs() },
    viewModel: AuthViewModel = authViewModel(core, appPrefs),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val controller = viewModel.controller
    val currentOnAuthenticated by rememberUpdatedState(onAuthenticated)

    // M4 设备名规则：认证页只读展示本地缓存；null（未存）→ `Pod移动端`；"" → 空；其它原样。
    val cachedDeviceName by appPrefs.deviceName.collectAsStateWithLifecycle()
    val deviceName = resolveAuthDeviceName(cachedDeviceName)

    // M2 client-contract §5.2-6：登录页预填 core 当前服务器地址（Real 为持久化 server_base_url；
    // Fake 为开发默认值）。只在表单为空时填，不覆盖用户输入。
    LaunchedEffect(core, controller) {
        controller.prefillServerUrlIfBlank(core.serverBaseUrl)
    }

    val authenticated = state.authenticated
    LaunchedEffect(authenticated) {
        if (authenticated != null) {
            // 先交接（消费一次性结果 + 复位登录前状态）再回调：避免重进页面/重组时重复触发导航；
            // 根路由在回调前因 authenticated 仍非空而继续 hold AuthFlow（见 navigation.PodApp）。
            val handedOff = controller.consumeAuthenticatedAndReset()
            if (handedOff != null) {
                currentOnAuthenticated(handedOff)
            }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        when (state.screen) {
            AuthScreen.LOGIN -> LoginScreen(
                state = state,
                controller = controller,
                deviceName = deviceName,
                modifier = Modifier.fillMaxSize(),
            )

            AuthScreen.REGISTER -> RegisterScreen(
                state = state,
                controller = controller,
                deviceName = deviceName,
                modifier = Modifier.fillMaxSize(),
            )

            AuthScreen.RECOVER -> RecoverScreen(
                state = state,
                controller = controller,
                deviceName = deviceName,
                modifier = Modifier.fillMaxSize(),
            )

            AuthScreen.NEW_DEVICE_PENDING -> {
                val pending = state.pendingApproval
                if (pending != null) {
                    NewDevicePendingScreen(
                        state = state,
                        controller = controller,
                        pending = pending,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    // 防御性回退：进入等待页前必先写入 pending 快照；异常状态下回登录页（表单仍保留）。
                    LoginScreen(
                        state = state,
                        controller = controller,
                        deviceName = deviceName,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        val prompt = state.recoverySeedPrompt
        if (prompt != null) {
            RecoverySeedDialog(
                prompt = prompt,
                onCodeChange = controller::editSeedConfirmInput,
                onConfirm = controller::confirmRecoverySeed,
                onCopied = {
                    controller.noteNotice(uiText(R.string.auth_notice_seed_copied))
                },
            )
        }
    }
}

/** 绑定到当前 `ViewModelStoreOwner` 的 [AuthViewModel]（工厂注入 [PodCoreClient] + [AppPrefs]）。 */
@Composable
private fun authViewModel(core: PodCoreClient, appPrefs: AppPrefs): AuthViewModel {
    val factory = remember(core, appPrefs) { AuthViewModel.Factory(core, appPrefs) }
    return viewModel(factory = factory)
}
