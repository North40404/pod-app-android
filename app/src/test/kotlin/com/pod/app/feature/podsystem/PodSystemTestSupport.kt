package com.pod.app.feature.podsystem

import com.pod.app.bridge.AccountInfo
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.PendingRequest
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.bridge.TransportKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 测试用合法公钥/指纹对（base64url 无填充 32 字节 = 0x01..0x20 与其 SHA-256[0:8]）。 */
internal const val TEST_PUBKEY_A: String = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"
internal const val TEST_FP_A: String = "ae216c2ef5247a37"

/** 第二组合法公钥/指纹对（0x00..0x1F）。 */
internal const val TEST_PUBKEY_B: String = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
internal const val TEST_FP_B: String = "630dcd2966c43366"

/** Pod系统 store 单测的 Unconfined 作用域（与既有 ViewModel 测试同一约定，零延迟同步驱动）。 */
internal fun podSystemTestScope(): CoroutineScope =
    CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

/**
 * Pod系统 store 单测用的 [PodCoreClient] 替身：只实现 store 依赖的 5 个成员
 * （`sessionState` / `events` / `pendingRequests` / `approvePendingRequest` / `rejectPendingRequest`），
 * 其余全部委托给未启动的 Fake（store 不会调用）。
 *
 * 会话状态由测试显式驱动（`authenticate(accountId)` / `logout()`），因此可以做账号隔离/
 * 登出清理测试；`pending` 是 `pendingRequests()` 的服务端快照；`approveError`/`rejectError`
 * 注入一次性失败（stale 对账/普通错误）。
 */
internal class PodSystemTestClient(
    initialSession: SessionState = SessionState.LoggedOut,
) : PodCoreClient by FakePodCoreClient() {

    private val _sessionState = MutableStateFlow(initialSession)
    override val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

    private val _events = MutableSharedFlow<CoreEvent>(extraBufferCapacity = 128)
    override val events: Flow<CoreEvent> = _events

    /** `pendingRequests()` 的返回值（待批准快照）。 */
    var pending: List<PendingRequest> = emptyList()

    /** 非 null 时 `pendingRequests()` 在计数后挂起，直到测试释放，用来制造在途对账。 */
    var pendingGate: CompletableDeferred<Unit>? = null

    /** 非 null 时下一次 `pendingRequests()` 抛该错误（一次性）。 */
    var pendingError: CoreFailure? = null

    var pendingCalls: Int = 0
        private set

    var approveError: CoreFailure? = null
    var rejectError: CoreFailure? = null
    val approveCalls: MutableList<String> = mutableListOf()
    val rejectCalls: MutableList<String> = mutableListOf()

    /** 切到已认证（默认与 Fake 种子同账号；可传任意账号 id 做隔离测试）。 */
    fun authenticate(accountId: String = "acc0000000001", deviceId: String = "d1") {
        _sessionState.value = SessionState.Authenticated(AccountInfo(accountId, "测试用户"), deviceId)
    }

    /** 切到未认证（模拟登出/认证失效）。命名避开 [PodCoreClient.logout]（suspend，委托给 Fake）。 */
    fun signOut() {
        _sessionState.value = SessionState.LoggedOut
    }

    override suspend fun pendingRequests(): List<PendingRequest> {
        pendingCalls += 1
        pendingGate?.await()
        pendingError?.let { error ->
            pendingError = null
            throw CoreException(error)
        }
        return pending
    }

    override suspend fun approvePendingRequest(requestId: String) {
        approveCalls += requestId
        approveError?.let { error ->
            approveError = null
            throw CoreException(error)
        }
        pending = pending.filterNot { it.requestId == requestId }
    }

    override suspend fun rejectPendingRequest(requestId: String) {
        rejectCalls += requestId
        rejectError?.let { error ->
            rejectError = null
            throw CoreException(error)
        }
        pending = pending.filterNot { it.requestId == requestId }
    }

    /** 向 store 的 `events` 流投递一条事件（Unconfined 下同步处理完）。 */
    suspend fun emit(event: CoreEvent) {
        _events.emit(event)
    }
}

internal fun protocolFailure(
    errorCode: String,
    httpStatus: Int = 409,
): CoreFailure.Protocol = CoreFailure.Protocol(
    code = errorCode,
    httpStatus = httpStatus,
    serverMessage = "server says $errorCode",
    retryable = false,
)

internal fun timeoutFailure(): CoreFailure.Transport = CoreFailure.Transport(
    kind = TransportKind.TIMEOUT,
    detail = "timeout",
    retryable = true,
)

/** 构造一条 `DeviceRequest` 事件（默认：created/pending + 合法公钥指纹对）。 */
internal fun deviceRequestEvent(
    requestId: String = "dr1",
    event: String = PodSystemContract.EVENT_CREATED,
    state: String = PodSystemContract.STATE_PENDING,
    deviceId: String = "d3",
    newDevicePubkey: String = TEST_PUBKEY_A,
    fingerprint: String = TEST_FP_A,
    roles: List<String> = listOf("app"),
    expiresAt: Long = 0L,
    serverTime: Long = 0L,
): CoreEvent.DeviceRequest = CoreEvent.DeviceRequest(
    event = event,
    requestId = requestId,
    state = state,
    deviceId = deviceId,
    newDevicePubkey = newDevicePubkey,
    fingerprint = fingerprint,
    roles = roles,
    expiresAt = expiresAt,
    serverTime = serverTime,
)

/** 构造一条 `pendingRequests()` 返回的待批准请求（无公钥字段）。 */
internal fun pendingRequest(
    requestId: String = "dr1",
    deviceId: String = "d3",
    deviceName: String = "iPad Air",
    platform: String? = "ios",
    fingerprint: String = TEST_FP_A,
    roles: List<String> = listOf("app"),
    createdAt: Long = 1_000L,
    expiresAt: Long = 0L,
    state: String = PodSystemContract.STATE_PENDING,
): PendingRequest = PendingRequest(
    requestId = requestId,
    state = state,
    deviceId = deviceId,
    deviceName = deviceName,
    platform = platform,
    fingerprint = fingerprint,
    roles = roles,
    createdAt = createdAt,
    expiresAt = expiresAt,
)
