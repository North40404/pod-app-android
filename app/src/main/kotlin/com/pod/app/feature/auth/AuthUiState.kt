package com.pod.app.feature.auth

import com.pod.app.R
import com.pod.app.bridge.AuthSession
import com.pod.app.bridge.NewDeviceEnrollmentState
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText
import java.util.Locale

/**
 * 登录前的二级页面。对齐 `docs/pod-app-android/02-UI与页面.md` 的 Auth 分支：
 * Login / Register / Recover / Pending。
 *
 * 本类型**不接 Navigation**：由 [AuthFlow] 内部按 [AuthUiState.screen] 切换，
 * 后续根路由整体接入时再决定编译期 `NavHost` 还是继续内部状态机。
 */
enum class AuthScreen {
    /** 服务器地址 + 账号密码登录。 */
    LOGIN,

    /** 注册新账号（成功后弹一次性恢复种子）。 */
    REGISTER,

    /** 用恢复种子找回账号（成功后弹新的恢复种子）。 */
    RECOVER,

    /**
     * 新设备等待老设备批准（指纹等待 / 终态）。
     *
     * M4 登录入口对齐桌面后**没有独立填表入口**：登录提交遇 `DeviceNotRegistered` 时自动
     * `beginNewDeviceEnrollment` → 进入本页（见 `AuthController.login`）。等待/终态页保留
     * （指纹、轮询、取消、终态文案、重新发起入网）。
     */
    NEW_DEVICE_PENDING,
}

/** 待批准请求的来源（两个来源的协议域不同，UI 后续可做的事也不同）。 */
enum class ApprovalSource {
    /**
     * `login` 直接返回 `LoginResult.PendingApproval`：本机已发起过入网请求，等待老设备批准。
     *
     * **Fake-only**：真实 core 不产生 `LoginResult.PendingApproval`（FFI 契约 D5；
     * `FfiLoginResult` 只有 `Authenticated` / `DeviceNotRegistered`），该分支只为兼容 Fake 与
     * 现有测试保留；真实新设备一律走「新设备入网」的 `begin/poll/complete`（[ENROLLMENT]）。
     *
     * 该结果**没有**可轮询的 `requestId`（`PendingRequest` 不含），UI 只能重新登录检查。
     */
    LOGIN,

    /**
     * 本机自动发起的新设备入网（登录 `DeviceNotRegistered` → `beginNewDeviceEnrollment`）：
     * 持有 `requestId`，由 ViewModel 协程按 2 秒节流 `pollNewDeviceEnrollment`，批准后 `complete`。
     */
    ENROLLMENT,
}

/**
 * 登录表单（服务器地址只在本进程内记住，不落盘）。
 *
 * 设备名**不在表单里**：认证页的三页设备名只读展示本地缓存（`AppPrefs.deviceName`，见
 * [resolveAuthDeviceName]），用户不可编辑、不上传。
 */
data class LoginForm(
    val serverUrl: String = "",
    val accountId: String = "",
    val password: String = "",
)

/** 注册表单。 */
data class RegisterForm(
    val password: String = "",
    val nickname: String = "",
    /**
     * 可选邀请码（服务器注册门禁为 `code` 时使用）。
     *
     * 提交前 trim：空串/全空白 → 不传（`null`）；非空 → trim 后的值原样传 core。
     * 注册成功与密码一起清空；失败保留。
     */
    val inviteCode: String = "",
)

/** 找回表单。 */
data class RecoverForm(
    val recoverySeed: String = "",
    val newPassword: String = "",
)

/**
 * 注册/找回成功后的一次性恢复种子确认弹窗状态。
 *
 * 约束（`tmp/pod-app-android/ui-contracts/bridge-usage.md` §4.12）：
 * - [seed] 只在内存里存活到用户完成本地确认，**不落盘、不写日志、不进预览参数**；
 * - [confirmCode] 由本机随机生成（6 位数字），只用于防误触，不是安全边界；
 * - 用户输入 [input] 与 [confirmCode] 一致后才可以关闭弹窗。
 */
data class RecoverySeedPrompt(
    val seed: String,
    val confirmCode: String,
    val input: String = "",
    val inputError: UiMessage? = null,
)

/**
 * 「等待老设备批准」页面的展示状态。
 *
 * `state` 直接透传 core 的 `NewDeviceEnrollment.state`（`String`）：未知取值不崩溃，
 * 由 [terminalStateText] 走默认文案。
 *
 * 终态来源有两类（M2 EX-4）：
 * - 轮询拿到终态快照：`rejected` / `expired` / `invalidated` / **未知 state**；
 * - 轮询/完成拿到「请求已结束」错误：`404 device_request_not_found`（[terminalTextOverride] 用
 *   失效文案）、`409 device_request_already_resolved`（能从 `details.reason` 还原
 *   `rejected/expired/invalidated` 就映射为对应 state，否则 [terminalTextOverride] 用通用结束文案）。
 *
 * 两类终态都满足 [isTerminal] == true、[errorText] == null、[canRetry] == false（不显示「重试」）。
 */
data class PendingApprovalUi(
    /** 16 位设备指纹（`NewDeviceEnrollment.fingerprint` 原样展示，不截断重排）。 */
    val fingerprint: String,
    val deviceName: String,
    val state: String = NewDeviceEnrollmentState.PENDING,
    val source: ApprovalSource = ApprovalSource.ENROLLMENT,
    /** 仅 [ApprovalSource.ENROLLMENT] 有：poll/complete/cancel 用。 */
    val requestId: String? = null,
    /** 服务端过期时间（毫秒）；`0` 表示未知。 */
    val expiresAt: Long = 0L,
    /** 是否仍在自动轮询（`pending` 且轮询协程存活）。 */
    val polling: Boolean = false,
    /** 正在 `completeNewDeviceEnrollment`（老设备已批准）。 */
    val checking: Boolean = false,
    /** 非阻塞提示：轮询暂时失败但仍在重试。 */
    val message: UiMessage? = null,
    /** 阻塞错误：需要用户处理（[canRetry] 为 true 时可点「重试」；终态时一律为 null）。 */
    val errorText: UiMessage? = null,
    /**
     * 终态文案覆盖（优先于按 [state] 的默认终态文案）：用于 404「请求已失效」或 409
     * 「请求已结束但 reason 无法还原」等没有终态快照的场景。
     */
    val terminalTextOverride: UiMessage? = null,
) {
    /** 仍在等待批准，且没有需要用户处理的错误 / 终态覆盖。 */
    val isWaiting: Boolean
        get() = NewDeviceEnrollmentState.isPending(state) &&
            errorText == null &&
            terminalTextOverride == null

    /** 老设备已批准，正在完成入网。 */
    val isApproved: Boolean
        get() = NewDeviceEnrollmentState.isApproved(state)

    /**
     * 终态文案：`rejected` / `expired` / `invalidated` / 未知取值都返回非空
     * （[terminalTextOverride] 优先），`pending` / `approved` 且无覆盖时返回 `null`。
     * 终态后应停止轮询并给出「返回登录 / 重新发起入网」入口（不给可循环的「重试」）。
     */
    val terminalStateText: UiMessage?
        get() = terminalTextOverride ?: when (state.trim().lowercase(Locale.ROOT)) {
            NewDeviceEnrollmentState.REJECTED -> uiText(R.string.auth_pending_terminal_rejected)
            NewDeviceEnrollmentState.EXPIRED -> uiText(R.string.auth_pending_terminal_expired)
            NewDeviceEnrollmentState.INVALIDATED -> uiText(R.string.auth_pending_terminal_invalidated)
            NewDeviceEnrollmentState.PENDING, NewDeviceEnrollmentState.APPROVED -> null
            else -> uiText(R.string.auth_pending_terminal_unknown, state)
        }

    /** 是否处于终态（不可再 complete / 重试，轮询已停止）。 */
    val isTerminal: Boolean
        get() = terminalStateText != null

    /**
     * 是否显示「重试」按钮：仅非终态、非等待、且存在阻塞错误时（网络失败、`request_not_pending`
     * 达到自动恢复上限等）。
     *
     * 404 / 409 已结束的终态、以及轮询到的 rejected/expired/invalidated/未知 state 一律不显示，
     * 避免「已结束仍无限 Retry」。
     */
    val canRetry: Boolean
        get() = !isTerminal && !isWaiting && errorText != null
}

/**
 * 登录前流程的唯一状态快照（`StateFlow<AuthUiState>`）。
 *
 * 约定：
 * - **所有 core 调用都在 ViewModel/协程里**，Compose 只读本状态 + 调 [AuthController] 的事件方法；
 * - [errorText] 是已经映射好的资源化文案（[UiMessage]），core 的 `code/status/details` 不直接展示；
 * - [authenticated] 是一次性结果：`AuthFlow` 消费后回调 `onAuthenticated` 并清空；
 * - [recoverySeedPrompt] 也是一次性：确认后清空，种子立即丢弃。
 * - **P0 恢复种子门禁**：`register`/`recover` 成功时 core 已把 `sessionState` 置为
 *   `Authenticated`，而种子确认弹窗还挂在 [recoverySeedPrompt] 上；根路由
 *   （`navigation.PodApp`）在 `recoverySeedPrompt != null || authenticated != null` 期间必须
 *   继续渲染 `AuthFlow`、**不**组合 `MainShell`，直到种子确认完成且一次性结果被
 *   `AuthController.consumeAuthenticatedAndReset()` 交接出去（见 `shouldKeepAuthFlow`）。
 */
data class AuthUiState(
    val screen: AuthScreen = AuthScreen.LOGIN,
    val login: LoginForm = LoginForm(),
    val register: RegisterForm = RegisterForm(),
    val recover: RecoverForm = RecoverForm(),
    /** 正在执行一次认证命令（登录/注册/找回/begin）；按钮据此禁用。 */
    val submitting: Boolean = false,
    /** 当前页面错误文案（已映射中文）；`null` 表示无错误。 */
    val errorText: UiMessage? = null,
    /** 一次性非错误提示（如「已取消等待」「恢复种子已复制」）。 */
    val noticeText: UiMessage? = null,
    /** 「清空本机数据」二次确认弹窗是否打开（登录/注册页底部的低干扰入口，D7）。 */
    val wipeConfirmVisible: Boolean = false,
    /**
     * 新设备等待批准页面的状态（指纹 / 轮询 / 终态）；仅 [AuthScreen.NEW_DEVICE_PENDING] 时非空
     * （自动入网成功或 Fake-only 的 `PendingApproval` 都会先写入本字段再切页）。
     */
    val pendingApproval: PendingApprovalUi? = null,
    /** 注册/找回后的恢复种子确认弹窗；确认后清空。 */
    val recoverySeedPrompt: RecoverySeedPrompt? = null,
    /** 登录成功后的会话（**不含恢复种子**）；由 `AuthFlow` 通过 `consumeAuthenticatedAndReset()` 一次性消费。 */
    val authenticated: AuthSession? = null,
)
