package com.pod.app.navigation

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pod.app.R
import com.pod.app.bridge.AppContainer
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LoginResult
import com.pod.app.bridge.PendingRequest
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.feature.auth.AuthFlow
import com.pod.app.feature.auth.AuthUiState
import com.pod.app.feature.auth.AuthViewModel
import com.pod.app.feature.auth.authMessage
import com.pod.app.feature.auth.syncDeviceNameCache
import com.pod.app.feature.notifications.NotificationCoordinator
import com.pod.app.feature.notifications.RootNotice
import com.pod.app.feature.notifications.RootNoticePolicy
import com.pod.app.feature.podsystem.AndroidPodSystemStorage
import com.pod.app.feature.podsystem.PodSystemStore
import com.pod.app.platform.AndroidAppPrefs
import com.pod.app.platform.AndroidNetworkAvailability
import com.pod.app.platform.AppPrefs
import com.pod.app.platform.AppVisibility
import com.pod.app.platform.notifications.AndroidMessageNotifier
import com.pod.app.platform.notifications.AndroidNotificationPermission
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.asString
import com.pod.app.ui.text.uiText
import com.pod.app.ui.theme.PodSpacing
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch

/**
 * 应用根容器：**唯一**的启动/登录门禁 + 主界面 Shell。
 *
 * # 启动与门禁（由 core 的 [PodCoreClient.sessionState] 驱动）
 *
 * 1. 首帧先渲染 Splash，不在 composition 里同步调 core；
 * 2. [LaunchedEffect] 只启动一次：`core.start()` 成功且当前仍是 [SessionState.LoggedOut]
 *    时再尝试一次 `core.autoLogin()`；
 * 3. `start()` 失败 → 可重试的错误页（不白屏、不崩溃）；`autoLogin()` 失败不阻塞登录页，
 *    只在登录页顶部给一条可关闭的提示；
 * 4. `LoggedOut` → [AuthFlow]（内部按状态机切登录/注册/找回/新设备等待批准，**不接额外导航**；
 *    登录遇 `DeviceNotRegistered` 自动发起新设备入网，无独立新设备入口）；
 *    `Authenticated` 且没有待处理的恢复种子 / 登录结果 → [MainShell]；
 *    `PendingApproval` → 等待批准提示页（**Fake-only**：真实 core 不产生，保留兼容可重新检查或
 *    回登录页）；
 * 5. **P0 恢复种子门禁**：`register` / `recover` 成功时 core 已把 `sessionState` 置为
 *    `Authenticated`，但一次性恢复种子确认弹窗还挂在 `AuthFlow` 上。根路由**持有同一个
 *    [AuthViewModel]** 并观察它的状态：只要 `recoverySeedPrompt != null`（种子未确认）或
 *    `authenticated != null`（一次性登录结果尚未被 `AuthFlow` 交接），就继续渲染 [AuthFlow]、
 *    **不组合** [MainShell]——既不会把种子弹窗顶掉，也避免 `MainShell` 的 KeepAliveTabs 预热在
 *    背后触发 conversations/agents/moments/devices 查询。种子确认完成、`AuthFlow` 调
 *    `consumeAuthenticatedAndReset()` 并触发 `onAuthenticated` 后，hold 解除才切主界面；
 * 6. 登录前不渲染主 Shell，因此**不会显示底部栏**。
 * 7. 根级提示（M3）：订阅 `core.events` 的 `AuthRequired(reason)` → `authMessage` → AuthGate 顶部
 *    可关闭提示（`shell_auth_notice`）；异址切换服务器成功回到 `LoggedOut` 时消费
 *    [AndroidAppPrefs] 的一次性标记展示「服务器已切换…」；`Authenticated` 时清空旧提示。
 * 8. 通知（M3）：根级 [NotificationCoordinator] 订阅事件（仅进程存活时），当前会话由
 *    `MainShell` 的 `openChatId` 回调给 [activeConversation]；API 33+ 首次进主界面请求一次通知权限。
 * 9. Pod系统（M4 §4.2）：根级创建 `PodSystemStore`（app 级、按账号隔离；持久化 + 订阅
 *    `sessionState`/`events` + 登录后 `pendingRequests()` 对账），下发给 `MainShell`（普通会话行
 *    合并 + `pod_system` 详情分支）与 [NotificationCoordinator]（设备请求通知/已读取消）。
 * 10. 设备名缓存（M4 设备名规则）：每次进入 `Authenticated`（密码登录 / 自动登录 / 注册 / 找回 /
 *    新设备完成）后**异步调用一次** `core.devices()`，把 `current == true` 设备的 `name` 写入
 *    `appPrefs.setDeviceName(name)`（失败忽略、不阻塞登录、同一会话不重复触发）；`logout` 不清缓存，
 *    `wipe` 清缓存（AuthController / 设置页两条路径）；认证页只读展示 `appPrefs.deviceName`。
 *
 * # 约束
 *
 * - 这里只读 `sessionState` 快照 + 收集 `AuthRequired` 事件用于根级提示，不直接读写业务数据；
 * - 所有 core 调用都在协程里（`LaunchedEffect` / `rememberCoroutineScope`），不在 composition 中执行；
 * - `Application` 不启动 core（见 `PodApplication`），启动时序只由本文件负责。
 * - 登录前流程的 [AuthViewModel] 在根容器创建并下发给 `AuthFlow`（种子门禁要看它的状态）；
 *   它绑定 Activity 的 `ViewModelStore`，配置变更后仍保留种子弹窗。
 */
@Composable
fun PodApp(
    appContainer: AppContainer,
    modifier: Modifier = Modifier,
    pendingConversationId: String? = null,
    onPendingConversationConsumed: () -> Unit = {},
) {
    val core = appContainer.podCore
    val sessionState by core.sessionState.collectAsStateWithLifecycle()
    val appContext = LocalContext.current.applicationContext
    // App 级偏好/通知平台对象（进程内单例语义；Compose 根 composition 内 remember 即可）。
    val appPrefs = remember(appContext) { AndroidAppPrefs(appContext) }
    val messageNotifier = remember(appContext) { AndroidMessageNotifier(appContext) }
    val notificationPermission = remember(appContext) { AndroidNotificationPermission(appContext) }

    // Pod系统 本地状态（app 级、按账号隔离）：登录后读持久化 + pendingRequests 对账；登出清内存。
    // 单独的记忆 scope 承载事件收集与批准/拒绝动作，PodApp 离开 composition 时 close()。
    val podSystemScope = rememberCoroutineScope()
    val podSystemStore = remember(core, appContext) {
        PodSystemStore(
            core = core,
            storage = AndroidPodSystemStorage(appContext),
            scope = podSystemScope,
        )
    }
    DisposableEffect(podSystemStore) {
        onDispose { podSystemStore.close() }
    }

    // 当前正在查看的会话（MainShell.openChatId 变化回调）；通知协调器在「应用可见且正在查看该会话」时抑制。
    val activeConversation = remember { mutableStateOf<String?>(null) }
    var rootNotice by remember { mutableStateOf<RootNotice?>(null) }

    // P0 恢复种子门禁：登录前流程的 ViewModel 由根容器持有（配置变更后仍保留种子弹窗），
    // 根路由直接观察它的状态来决定「保持 AuthFlow」还是「切 MainShell」。
    val authViewModel: AuthViewModel = viewModel(
        factory = remember(core, appPrefs) { AuthViewModel.Factory(core, appPrefs) },
    )
    val authState by authViewModel.state.collectAsStateWithLifecycle()
    val holdAuthFlow = shouldKeepAuthFlow(authState)

    var bootPhase by remember { mutableStateOf<BootPhase>(BootPhase.Booting) }
    var bootAttempt by remember { mutableIntStateOf(0) }
    var pendingDismissed by remember { mutableStateOf(false) }
    // 自动登录失败后的重试协调器：网络失败 flag 保持 true；仅用失败是否 retryable 决定重试。
    // 触发只来自前台可见/网络恢复/手动按钮，一次信号至多一次、in-flight 去重、无自旋循环。
    val autoLoginScope = rememberCoroutineScope()
    val autoLoginRecovery = remember(core, autoLoginScope) {
        AutoLoginRecoveryController(
            scope = autoLoginScope,
            autoLogin = { core.autoLogin() },
            canAttempt = {
                bootPhase is BootPhase.Ready &&
                    core.sessionState.value is SessionState.LoggedOut
            },
        )
    }
    val autoLoginRecoveryState by autoLoginRecovery.state.collectAsStateWithLifecycle()
    // M4 设备名同步去重：记录上次已同步的会话 key（跨配置变更保留，避免旋转/重组重复触发 devices()）。
    var syncedDeviceNameKey by rememberSaveable { mutableStateOf<String?>(null) }

    // 根级提示：AuthRequired(reason) → 已有 authMessage 映射 → shell_auth_notice（嵌套参数）。
    // 先于 core.start() 订阅：事件流无重放，早订阅避免漏掉启动阶段的事件。
    LaunchedEffect(core) {
        core.events.collect { event ->
            rootNotice = RootNoticePolicy.reduceAuthNotice(rootNotice, event) { reason ->
                CoreFailure.AuthRequired(reason).authMessage()
            }
        }
    }

    // FLOW-PERF-08：回到前台立即唤醒事件泵（空闲退避上限 500ms → 立刻恢复快轮询；
    // 后台仍按退避继续消费 SSE 事件/通知）。
    LaunchedEffect(core) {
        AppVisibility.visible.collect { visible ->
            if (visible) {
                core.wakeEventPump()
                autoLoginRecovery.onForegroundVisible()
            }
        }
    }

    // 网络恢复信号（default network onAvailable）：与前台/手动信号共用同一个 in-flight 去重。
    // 注册时若当前已有网络会立即回调一次；没有失败态时 controller 会忽略。
    LaunchedEffect(core, appContext) {
        AndroidNetworkAvailability(appContext).availableEvents().collect {
            autoLoginRecovery.onNetworkAvailable()
        }
    }

    // 根级通知协调器：仅进程存活时订阅 core 事件；退后台仍可收到 SSE/事件并通知。
    LaunchedEffect(core, appPrefs, messageNotifier) {
        NotificationCoordinator(
            core = core,
            prefs = appPrefs,
            notifier = messageNotifier,
            isAppVisible = { AppVisibility.isVisible() },
            activeConversationId = { activeConversation.value },
            isSystemNotificationEnabled = { notificationPermission.isSystemEnabled() },
            podSystem = podSystemStore,
            // H2：通知节流/去重使用 host 单调毫秒，不用消息 at_ms。
            nowMs = { android.os.SystemClock.elapsedRealtime() },
        ).run()
    }

    // 通知权限：Android 13+ 首次进入主界面（已登录、非种子门禁）且开关开启时请求一次；持久化 asked。
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        // 结果由系统状态反映：设置页在恢复/返回时通过 refreshNotificationState 刷新；这里无需状态。
    }

    // 会话变化：登录成功清旧提示与一次性标记；回到登录页时消费「服务器已切换」提示并清当前会话。
    LaunchedEffect(sessionState) {
        when (sessionState) {
            is SessionState.Authenticated -> {
                appPrefs.clearServerSwitchedNotice()
                rootNotice = null
                // 成功认证后清掉上一轮自动登录失败提示/重试资格，避免下次回到登录页时残留。
                autoLoginRecovery.clear()
            }

            is SessionState.LoggedOut -> {
                RootNoticePolicy.consumeServerSwitchedNotice(sessionState, appPrefs)?.let { notice ->
                    rootNotice = notice
                }
                activeConversation.value = null
            }

            is SessionState.PendingApproval -> {
                activeConversation.value = null
            }
        }
    }

    // M4 设备名同步（§0.3）：每次「进入 Authenticated」（密码登录 / 自动登录 / 注册 / 找回 / 新设备完成）
    // 调用一次 core.devices() → 当前设备（current=true）的 name → appPrefs.setDeviceName(name)。
    // - 异步（LaunchedEffect 协程）+ 失败忽略（syncDeviceNameCache 内处理，不阻塞登录/不提示）；
    // - 只在会话 key 变化时触发：种子确认 hold 解除、普通重组不重复；rememberSaveable 跨配置变更去重；
    // - 离开登录态（LoggedOut/Pending）复位，下次登录（即使同账号同设备）重新同步；
    // - 本地手改的空值/名称保留到下次登录同步时被服务端值覆盖（本 effect 不读也不清本地值）。
    val authenticatedSession = sessionState as? SessionState.Authenticated
    val deviceNameSyncKey = authenticatedSession?.let { "${it.account.accountId}|${it.deviceId}" }
    LaunchedEffect(deviceNameSyncKey, bootPhase) {
        if (deviceNameSyncKey == null) {
            syncedDeviceNameKey = null
            return@LaunchedEffect
        }
        // 等 core.start() 完成（Fake 开发配置 startAuthenticated=true 时首帧 sessionState 已是 Authenticated，
        // 早于启动协程；此时调 devices() 会因 core 未 running 失败 → 等 Ready 后补同步）。
        if (bootPhase !is BootPhase.Ready) return@LaunchedEffect
        if (syncedDeviceNameKey == deviceNameSyncKey) return@LaunchedEffect
        syncedDeviceNameKey = deviceNameSyncKey
        syncDeviceNameCache(core, appPrefs)
    }

    LaunchedEffect(bootPhase, sessionState, holdAuthFlow, appPrefs, notificationPermission) {
        if (bootPhase !is BootPhase.Ready) return@LaunchedEffect
        if (sessionState !is SessionState.Authenticated || holdAuthFlow) return@LaunchedEffect
        if (!appPrefs.notificationsEnabled.value) return@LaunchedEffect
        if (appPrefs.notificationPermissionAsked) return@LaunchedEffect
        if (!notificationPermission.needsRuntimePermission()) return@LaunchedEffect
        appPrefs.markNotificationPermissionAsked()
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    LaunchedEffect(core, bootAttempt) {
        bootPhase = BootPhase.Booting
        autoLoginRecovery.clear()
        try {
            core.start()
            // start() 之后 core 可能已经自动恢复会话（Fake 开发配置即如此），只有仍登出才尝试自动登录。
            if (core.sessionState.value is SessionState.LoggedOut) {
                try {
                    core.autoLogin()
                } catch (error: CoreException) {
                    // 自动登录失败不是致命错误：留在登录页让用户手动登录，只提示原因。
                    // 保留 failure.retryable 供前台/网络/手动重试；不写 auto_login_allowed。
                    autoLoginRecovery.recordFailure(error.failure)
                }
            }
            bootPhase = BootPhase.Ready
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: CoreException) {
            bootPhase = BootPhase.Failed(error.failure.authMessage())
        } catch (error: Exception) {
            // 兜底：Broken core 实现抛非 CoreException 时也不能白屏/崩溃（取消异常已在上方重新抛出）。
            bootPhase = BootPhase.Failed(
                uiText(R.string.shell_start_failed_detail, error.javaClass.simpleName),
            )
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        when (val phase = bootPhase) {
            BootPhase.Booting -> StartupSplash()
            is BootPhase.Failed -> StartupErrorScreen(
                message = phase.message,
                onRetry = {
                    bootPhase = BootPhase.Booting
                    bootAttempt += 1
                },
            )

            BootPhase.Ready -> when (val session = sessionState) {
                is SessionState.Authenticated -> {
                    if (holdAuthFlow) {
                        // P0：种子未确认（或一次性登录结果尚未被 AuthFlow 交接）时保持 AuthFlow，
                        // 不组合 MainShell，避免一次性种子弹窗被顶掉、MainShell 预热在背后触发查询。
                        AuthGate(
                            core = core,
                            authViewModel = authViewModel,
                            appPrefs = appPrefs,
                            autoLoginError = null,
                            onDismissAutoLoginError = {},
                            rootNotice = rootNotice,
                            onDismissRootNotice = { rootNotice = null },
                        )
                    } else {
                        MainShell(
                            core = core,
                            appPrefs = appPrefs,
                            notificationPermission = notificationPermission,
                            notificationTester = messageNotifier,
                            podSystem = podSystemStore,
                            pendingConversationId = pendingConversationId,
                            onPendingConversationConsumed = onPendingConversationConsumed,
                            onActiveConversationChanged = { conversationId ->
                                activeConversation.value = conversationId
                            },
                        )
                    }
                }

                SessionState.LoggedOut -> AuthGate(
                    core = core,
                    authViewModel = authViewModel,
                    appPrefs = appPrefs,
                    autoLoginError = autoLoginRecoveryState.visibleFailure?.authMessage(),
                    onDismissAutoLoginError = autoLoginRecovery::dismissNotice,
                    autoLoginRetrying = autoLoginRecoveryState.retrying,
                    autoLoginCanRetry = autoLoginRecoveryState.retryable,
                    onRetryAutoLogin = autoLoginRecovery::onManualRetry,
                    rootNotice = rootNotice,
                    onDismissRootNotice = { rootNotice = null },
                )

                is SessionState.PendingApproval -> {
                    if (pendingDismissed) {
                        // 用户选择「返回登录」：session 仍是 pending，但登录页可以重新认证/重新发起入网。
                        AuthGate(
                            core = core,
                            authViewModel = authViewModel,
                            appPrefs = appPrefs,
                            autoLoginError = null,
                            onDismissAutoLoginError = {},
                            rootNotice = rootNotice,
                            onDismissRootNotice = { rootNotice = null },
                        )
                    } else {
                        PendingApprovalGate(
                            core = core,
                            request = session.request,
                            onBackToLogin = { pendingDismissed = true },
                        )
                    }
                }
            }
        }
    }
}

/** 启动阶段状态机（仅在根容器内部使用）。 */
private sealed interface BootPhase {
    data object Booting : BootPhase

    data object Ready : BootPhase

    data class Failed(val message: UiMessage) : BootPhase
}

/**
 * 登录门禁：渲染 [AuthFlow]（登出态、种子确认 hold 态共用）；自动登录失败时在顶部给一条可关闭提示。
 *
 * 传入根容器持有的 [authViewModel]，保证 `AuthFlow` 与根门禁看到同一份状态（种子门禁依赖它）；
 * `onAuthenticated` 由 `AuthFlow` 在种子确认完成/登录成功、一次性结果交接后触发，根路由靠
 * `shouldKeepAuthFlow` 自动完成切换，所以这里只保留回调入口，不做额外导航。
 */
@Composable
private fun AuthGate(
    core: PodCoreClient,
    authViewModel: AuthViewModel,
    appPrefs: AppPrefs,
    autoLoginError: UiMessage?,
    onDismissAutoLoginError: () -> Unit,
    autoLoginRetrying: Boolean = false,
    autoLoginCanRetry: Boolean = false,
    onRetryAutoLogin: () -> Unit = {},
    rootNotice: RootNotice? = null,
    onDismissRootNotice: () -> Unit = {},
) {
    Box(modifier = Modifier.fillMaxSize()) {
        AuthFlow(
            core = core,
            // 不在这里导航：种子确认完成 + 一次性结果被消费后 hold 解除，根门禁自动切主 Shell。
            onAuthenticated = {},
            appPrefs = appPrefs,
            viewModel = authViewModel,
            modifier = Modifier.fillMaxSize(),
        )
        if (autoLoginError != null || rootNotice != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth(),
            ) {
                if (autoLoginError != null) {
                    AutoLoginNotice(
                        message = autoLoginError,
                        onDismiss = onDismissAutoLoginError,
                        onRetry = onRetryAutoLogin,
                        retrying = autoLoginRetrying,
                        canRetry = autoLoginCanRetry,
                    )
                }
                if (rootNotice != null) {
                    RootNoticeBanner(
                        notice = rootNotice,
                        onDismiss = onDismissRootNotice,
                    )
                }
            }
        }
    }
}

/**
 * 根门禁的「恢复种子 hold」判定（P0）。
 *
 * 满足任一条件就**必须继续渲染 `AuthFlow`、不组合 `MainShell`**：
 * - `recoverySeedPrompt != null`：注册/找回成功，一次性恢复种子弹窗还没被用户确认；
 * - `authenticated != null`：一次性登录结果已产生但还没被 `AuthFlow` 交接（`onAuthenticated`
 *   尚未触发），多留一帧保证回调一定被调用、且不会在回调前切走。
 *
 * 两个字段都清空（种子确认完成、`consumeAuthenticatedAndReset()` 已执行）后返回 `false`，
 * 根路由才切 `MainShell`。相关状态都在根容器持有的 [AuthViewModel] 里，配置变更后仍成立。
 */
internal fun shouldKeepAuthFlow(authState: AuthUiState): Boolean =
    authState.recoverySeedPrompt != null || authState.authenticated != null

/** 启动中占位：无 Scaffold、无底部栏，用 `safeDrawingPadding` 避让系统栏。 */
@Composable
private fun StartupSplash() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        Spacer(modifier = Modifier.height(PodSpacing.x16))
        Text(
            text = stringResource(R.string.shell_starting),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 启动失败页：`start()` 失败不白屏，给出原因和重试入口。 */
@Composable
private fun StartupErrorScreen(message: UiMessage, onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(horizontal = PodSpacing.x24),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.shell_start_failed_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        Text(
            text = message.asString(),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(PodSpacing.x24))
        Button(onClick = onRetry) {
            Text(stringResource(R.string.shell_retry))
        }
    }
}

/** 自动登录失败的非阻塞提示（不打断登录页操作）。 */
@Composable
private fun AutoLoginNotice(
    message: UiMessage,
    onDismiss: () -> Unit,
    onRetry: () -> Unit = {},
    retrying: Boolean = false,
    canRetry: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val messageText = message.asString()
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
        modifier = modifier
            .fillMaxWidth()
            .safeDrawingPadding()
            .padding(horizontal = PodSpacing.x16, vertical = PodSpacing.x8),
    ) {
        Column(
            modifier = Modifier.padding(
                start = PodSpacing.x16,
                end = PodSpacing.x8,
                top = PodSpacing.x8,
                bottom = PodSpacing.x4,
            ),
        ) {
            Text(
                text = stringResource(R.string.shell_auto_login_failed, messageText),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (canRetry) {
                    TextButton(
                        onClick = onRetry,
                        enabled = !retrying,
                        modifier = Modifier.testTag(SemanticIds.SHELL_AUTO_LOGIN_RETRY),
                    ) {
                        Text(
                            stringResource(
                                if (retrying) R.string.shell_auto_login_retrying
                                else R.string.shell_auto_login_retry,
                            ),
                        )
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.shell_got_it))
                }
            }
        }
    }
}

/**
 * 根级一次性提示（M3）：
 * - 错误类：`AuthRequired` →「登录状态已失效：…」；
 * - 信息类：切换服务器成功回到登录页 →「服务器已切换，请重新登录；…」。
 * 不使用 `shell_auto_login_failed` 前缀，避免与自动登录失败混淆。
 */
@Composable
private fun RootNoticeBanner(
    notice: RootNotice,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = if (notice.isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (notice.isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = modifier
            .fillMaxWidth()
            .safeDrawingPadding()
            .padding(horizontal = PodSpacing.x16, vertical = PodSpacing.x8),
    ) {
        Column(
            modifier = Modifier.padding(
                start = PodSpacing.x16,
                end = PodSpacing.x8,
                top = PodSpacing.x8,
                bottom = PodSpacing.x4,
            ),
        ) {
            Text(
                text = notice.message.asString(),
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor,
            )
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.End),
            ) {
                Text(stringResource(R.string.shell_got_it))
            }
        }
    }
}

/**
 * `sessionState = PendingApproval` 时的提示页。
 *
 * **Fake-only**：真实 core 不产生 `LoginResult.PendingApproval` / `SessionState.PendingApproval`
 * （FFI 契约 D5：`FfiLoginResult` 只有 `Authenticated` / `DeviceNotRegistered`）；真实新设备由登录
 * `DeviceNotRegistered` 自动转接 `AuthFlow` 的 `begin/poll/complete`（无独立新设备入口）。
 * 本页保留用于兼容 Fake 与现有测试。
 *
 * 该状态对应 `LoginResult.PendingApproval`（没有可轮询的 requestId），UI 只能重新检查登录态；
 * 用户也可以返回登录页重新认证。页面不自动轮询，避免在根容器里产生后台请求。
 */
@Composable
private fun PendingApprovalGate(
    core: PodCoreClient,
    request: PendingRequest,
    onBackToLogin: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<UiMessage?>(null) }
    var noticeText by remember { mutableStateOf<UiMessage?>(null) }

    fun recheck() {
        if (busy) return
        scope.launch {
            busy = true
            errorText = null
            noticeText = null
            try {
                when (core.autoLogin()) {
                    is LoginResult.Authenticated -> Unit // sessionState 变为 Authenticated，根门禁自动切主界面
                    is LoginResult.PendingApproval -> noticeText =
                        uiText(R.string.shell_pending_still_waiting)
                    LoginResult.DeviceNotRegistered -> {
                        noticeText = uiText(R.string.shell_pending_no_identity)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: CoreException) {
                errorText = error.failure.authMessage()
            } finally {
                busy = false
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(horizontal = PodSpacing.x24),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.shell_pending_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        Text(
            text = stringResource(R.string.shell_pending_hint, request.deviceName),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(PodSpacing.x16))
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(PodSpacing.x16)) {
                Text(
                    text = stringResource(R.string.shell_device_fingerprint),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = request.fingerprint,
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        errorText?.let { text ->
            Spacer(modifier = Modifier.height(PodSpacing.x12))
            Text(
                text = text.asString(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
        }
        noticeText?.let { text ->
            Spacer(modifier = Modifier.height(PodSpacing.x12))
            Text(
                text = text.asString(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(modifier = Modifier.height(PodSpacing.x24))
        Button(onClick = { recheck() }, enabled = !busy) {
            Text(
                if (busy) {
                    stringResource(R.string.shell_checking)
                } else {
                    stringResource(R.string.shell_recheck)
                },
            )
        }
        TextButton(onClick = onBackToLogin, enabled = !busy) {
            Text(stringResource(R.string.shell_back_to_login))
        }
    }
}
