package com.pod.app.bridge

/**
 * 账号资料快照（字段对齐 pod-core `net::dto::AccountProfile`）。
 *
 * 只做展示：`accountId` 是 13 字符 Crockford base32 小写；`nickname` 非唯一。
 */
data class AccountInfo(
    val accountId: String,
    val nickname: String,
    val avatar: String? = null,
)

/**
 * 认证成功后的会话快照（字段对齐 pod-core `net::client::SessionInfo`；**不含 token**）。
 *
 * [recoverySeed] 只在 `register` / `recover` 的一次性结果里非空：UI 必须马上显示、
 * 让用户抄走，然后立即丢弃（不落盘、不进日志、不进 Compose 状态快照）。其余命令返回 `null`。
 */
data class AuthSession(
    val account: AccountInfo,
    val deviceId: String,
    val recoverySeed: String? = null,
)

/**
 * 登录结果（语义对齐 pod-core `runtime::net::LoginOutcome`）。
 *
 * - [Authenticated]：token 已在 core 内存会话中，UI 可进主界面；
 * - [DeviceNotRegistered]：本机没有可用设备身份（新安装/换服/密钥丢失），UI 引导注册或找回；
 * - [PendingApproval]：新设备请求等待老设备批准，UI 进 pending 页展示 [PendingRequest.fingerprint]。
 */
sealed interface LoginResult {
    data class Authenticated(val session: AuthSession) : LoginResult

    data object DeviceNotRegistered : LoginResult

    data class PendingApproval(val request: PendingRequest) : LoginResult
}

/**
 * 网络会话状态（对齐 pod-core `runtime::event::SessionState` 的扩展投影）。
 *
 * 根路由只依赖本类型：`LoggedOut` → 登录；`PendingApproval` → pending 页；
 * `Authenticated` → 主界面。不要用 `accountId` 是否为空反推登录态。
 */
sealed interface SessionState {
    data object LoggedOut : SessionState

    data class Authenticated(val account: AccountInfo, val deviceId: String) : SessionState

    data class PendingApproval(val request: PendingRequest) : SessionState
}

/**
 * 账号设备（字段对齐 pod-core `net::dto::DeviceInfo`）。
 *
 * [current] 为当前设备（不可吊销）；[revokedAt] 非空表示已吊销（服务端历史视图）。
 */
data class DeviceInfo(
    val deviceId: String,
    val name: String,
    val platform: String? = null,
    val roles: List<String> = emptyList(),
    val fingerprint: String = "",
    val createdAt: Long = 0L,
    val lastSeenAt: Long? = null,
    val revokedAt: Long? = null,
    val current: Boolean = false,
)

/**
 * 待批准的新设备请求（字段对齐 pod-core `net::dto::DeviceRequestStatus`）。
 *
 * [fingerprint] 是给用户肉眼核对的安全码，UI 原样展示，不要截断重排。
 */
data class PendingRequest(
    val requestId: String,
    val state: String,
    val deviceId: String,
    val deviceName: String,
    val platform: String? = null,
    val fingerprint: String,
    val roles: List<String> = emptyList(),
    val createdAt: Long = 0L,
    val expiresAt: Long = 0L,
)

/**
 * 新设备入网请求的稳定状态取值（协议线上串，`NewDeviceEnrollment.state` 用 `String`：
 * 未知取值原样保留，UI 走默认文案，不因服务端新增状态而崩溃）。
 *
 * - `pending`：等待老设备批准；
 * - `approved`：老设备已批准，可 `completeNewDeviceEnrollment`；
 * - `rejected` / `expired` / `invalidated`：终态，UI 展示对应文案并回到登录/重试入口。
 */
object NewDeviceEnrollmentState {
    val PENDING = DeviceRequestState.PENDING.wire
    val APPROVED = DeviceRequestState.APPROVED.wire
    val REJECTED = DeviceRequestState.REJECTED.wire
    val EXPIRED = DeviceRequestState.EXPIRED.wire
    val INVALIDATED = DeviceRequestState.INVALIDATED.wire

    /** 是否等待老设备批准（统一走 DeviceRequestState 的 trim + 忽略大小写口径）。 */
    fun isPending(state: String): Boolean = DeviceRequestState.isPending(state)

    /** 老设备是否已批准（同一归一化口径）。 */
    fun isApproved(state: String): Boolean = DeviceRequestState.fromWire(state) == DeviceRequestState.APPROVED

    /** 是否终态（不可再 complete）：既非 pending 也非 approved（未知取值沿用 AuthController 的终态处理）。 */
    fun isTerminal(state: String): Boolean = !isPending(state) && !isApproved(state)
}

/**
 * Android 作为**新设备**入网时的请求快照（与本机批准别的设备用的 [PendingRequest] 不同域）。
 *
 * 流程见 docs/pod-app-android/02-UI与页面.md 与 06-范围与路线.md §Phase B：
 * `begin` → 展示 [fingerprint] 并等待老设备批准 → `poll` → `complete`。
 *
 * 约束：
 * - requestToken / 设备密钥材料由 core 内部持有，**不**出现在本模型或 UI 状态里；
 * - [fingerprint] 是给用户肉眼核对的安全码（Fake 为本地假值；真实值由 core/服务端生成）；
 * - [state] 取值见 [NewDeviceEnrollmentState]；终态后应停止 poll。
 */
data class NewDeviceEnrollment(
    val requestId: String,
    val deviceId: String,
    val deviceName: String,
    val fingerprint: String,
    val state: String,
    val createdAt: Long = 0L,
    val expiresAt: Long = 0L,
) {
    /** 是否仍在等待老设备批准（可继续 poll；状态串 trim + 忽略大小写）。 */
    val isPending: Boolean get() = NewDeviceEnrollmentState.isPending(state)

    /** 老设备是否已批准（可 `complete`；同一归一化口径）。 */
    val isApproved: Boolean get() = NewDeviceEnrollmentState.isApproved(state)

    /**
     * 是否终态（不可再 complete；UI 应停止 poll 并给出对应文案/重试入口）。
     *
     * `approved` 仍需 `complete`，**不是**终态；未知 state 与 `AuthController` 的轮询一致按终态处理。
     */
    val isTerminal: Boolean get() = NewDeviceEnrollmentState.isTerminal(state)
}
