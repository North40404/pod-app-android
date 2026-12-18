package com.pod.app.bridge

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [FakePodCoreClient] 的行为配置（**仅开发/预览/单测**）。
 *
 * @property commandDelayMs 每条命令的模拟耗时（毫秒）；单测传 0 保持确定性。
 * @property sendSettleDelayMs 发送/重试的乐观→结算延迟（毫秒）；用于观察 pending 态。
 * @property startAuthenticated `start()` 后是否直接进入已登录（开发容器默认 true，方便看主界面）。
 * @property autoLoginSucceeds `autoLogin()` 是否成功（false 时返回 DeviceNotRegistered，测登录引导）。
 * @property autoResolveEnrollmentPolls 新设备入网第几次 poll 自动结算（>=1；0/1 = 首次 poll 即结算；
 *   <0 = 永不自动结算，留给测试钩子推进）。
 * @property enrollmentOutcome `autoResolveEnrollmentPolls` 到点后的状态；**原样保留任意 wire 字符串**
 *   （`approved` / `rejected` / `expired` / `invalidated` / 未知 state），不再未知回退 approved。
 * @property now 时钟注入（毫秒）；单测可固定时间，默认系统时钟。
 */
data class FakePodCoreConfig(
    val commandDelayMs: Long = 0L,
    val sendSettleDelayMs: Long = 0L,
    val startAuthenticated: Boolean = true,
    val autoLoginSucceeds: Boolean = true,
    val autoResolveEnrollmentPolls: Int = 2,
    val enrollmentOutcome: String = NewDeviceEnrollmentState.APPROVED,
    val now: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        /** 开发/Compose 预览用：带轻微网络延迟、启动即已登录、有种子会话。 */
        fun preview(): FakePodCoreConfig = FakePodCoreConfig(
            commandDelayMs = 80L,
            sendSettleDelayMs = 600L,
            startAuthenticated = true,
            autoLoginSucceeds = true,
        )
    }
}

/**
 * 内存版 [PodCoreClient]（**仅开发/预览/ViewModel 单测**，不要用于生产）。
 *
 * # 能力
 *
 * - 固定种子：账号/设备、2 个会话（45 + 9 条消息，含未读与失败消息）、1 个 agent、
 *   1 个 pending 设备请求、2 条本地动态；
 * - 发送乐观追加（`PENDING, seq=0`）+ 延迟结算（`SYNCED`），失败可注入并支持 `retrySend`；
 * - `messagesBefore` 前插分页、未读/已读游标、事件流、会话增删改、动态 CRUD/分页；
 * - [failNextSend] / [failNextLogin] 注入一次性失败；[simulateIncomingMessage] 等钩子模拟
 *   服务端推送（生产实现没有这些方法，UI 代码不要依赖它们）。
 * - M4：`revokeDevice` 保留行并写 `revokedAt`；`purgeDevice` 删除已吊销设备；`deleteAgent` 仅删 agent；
 *   [simulateDeviceRequest] 模拟 `device_request`（approve/reject 成功时自动补一条 resolved 事件）、
 *   [seedRevokedDevice] 追加可 purge 的已吊销设备；[failNextPurgeDevice]/[failNextDeleteAgent] 一次性失败钩子。
 *
 * # 单测确定性
 *
 * 默认 `commandDelayMs = 0`、`sendSettleDelayMs = 0`；配合
 * `CoroutineScope(Dispatchers.Unconfined)` 收集 [events]，命令返回时事件已按序到达。
 *
 * # 非目标
 *
 * 不实现真实网络/UniFFI/Keystore/SQLite；不校验真实密码与设备签名；[AuthSession.recoverySeed]
 * 是**假种子常量**，禁止在真实流程使用。
 */
class FakePodCoreClient(
    initialConfig: FakePodCoreConfig = FakePodCoreConfig(),
) : PodCoreClient {

    /** 运行期可替换的配置（如单测里调整延迟）。 */
    @Volatile
    var config: FakePodCoreConfig = initialConfig

    /** 测试钩子：下一次发送/重试在结算阶段失败（一次性，消费后自动清空）。 */
    @Volatile
    var failNextSend: CoreFailure? = null

    /** 测试钩子：下一次登录/自动登录直接失败（一次性，消费后自动清空）。 */
    @Volatile
    var failNextLogin: CoreFailure? = null

    /** 测试钩子：下一次新设备入网命令（begin/poll/complete/cancel）失败（一次性）。 */
    @Volatile
    var failNextEnrollment: CoreFailure? = null

    /** 测试钩子（EX-4，auth-ui 用）：下一次 `pollNewDeviceEnrollment` 失败（一次性，优先于通用钩子）。 */
    @Volatile
    var failNextEnrollmentPoll: CoreFailure? = null

    /** 测试钩子（EX-4，auth-ui 用）：下一次 `completeNewDeviceEnrollment` 失败（一次性，优先于通用钩子）。 */
    @Volatile
    var failNextEnrollmentComplete: CoreFailure? = null

    /** 测试钩子（ATT-1）：下一次 `downloadAttachment` 失败（一次性）。 */
    @Volatile
    var failNextAttachmentDownload: CoreFailure? = null

    /** 测试钩子（M4）：下一次 `purgeDevice` 失败（一次性；启动/登录校验通过后消费）。 */
    @Volatile
    var failNextPurgeDevice: CoreFailure? = null

    /** 测试钩子（设备名规则）：下一次 `renameDevice` 失败（一次性；启动/登录校验通过后消费）。 */
    @Volatile
    var failNextRenameDevice: CoreFailure? = null

    /** 测试钩子（M4）：下一次 `deleteAgent` 失败（一次性；启动/登录校验通过后消费）。 */
    @Volatile
    var failNextDeleteAgent: CoreFailure? = null

    /** 测试钩子（ATT-1）：`downloadAttachment` 调用记录 `(fileId, destPath)`（含失败/挂起中的调用）。 */
    val attachmentDownloadCalls = CopyOnWriteArrayList<Pair<String, String>>()

    /**
     * 测试钩子（ATT-1）：非 null 时所有 `downloadAttachment` 在写文件前挂起等待它完成
     * （便于宿主并发去重测试）；默认 `null` 不挂起。
     */
    @Volatile
    var attachmentDownloadGate: CompletableDeferred<Unit>? = null

    /** 测试钩子（附件进度/取消）：新 API 返回的句柄（按开始顺序；最后一个 = 最近一次）。 */
    val attachmentDownloadHandles = CopyOnWriteArrayList<FakeAttachmentDownloadHandle>()

    /** 测试钩子（附件取消）：生效的 cancel 调用记录（fileId；幂等重复调用只记一次）。 */
    val attachmentDownloadCancelCalls = CopyOnWriteArrayList<String>()

    /** EX-5：Fake 记录的设备平台（`start()` 模拟宿主上送 `"android"`；`setDevicePlatform` 可覆写/测试）。 */
    @Volatile
    var devicePlatform: String? = null

    /** EX-5：`setDevicePlatform` 调用记录（`start()` 时也会记录一次 `"android"`）。 */
    val devicePlatformCalls = CopyOnWriteArrayList<String?>()

    private val mutex = Mutex()

    // 与真实 bridge 对齐：事件不可静默丢，消费慢时走 SharedFlow 默认 SUSPEND 背压。
    private val _events = MutableSharedFlow<CoreEvent>(
        replay = 0,
        extraBufferCapacity = 128,
    )
    override val events: Flow<CoreEvent> = _events.asSharedFlow()

    private val _sessionState = MutableStateFlow<SessionState>(SessionState.LoggedOut)
    override val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

    private val _connectionPhase = MutableStateFlow(ConnectionPhase.OFFLINE)
    override val connectionPhase: StateFlow<ConnectionPhase> = _connectionPhase.asStateFlow()

    override var serverBaseUrl: String = DEFAULT_SERVER

    private var running = false
    private var authenticated = false

    private val seedAccount = AccountInfo(SEED_ACCOUNT_ID, SEED_NICKNAME, avatar = null)
    private var account: AccountInfo = seedAccount

    private val conversationStore = LinkedHashMap<String, ConversationSummary>()
    /** 软隐藏会话 id（仅本机列表状态；历史/未读/游标仍保留，对应 core `hidden_at IS NOT NULL`）。 */
    private val hiddenConversationIds = mutableSetOf<String>()
    private val messageStore = LinkedHashMap<String, MutableList<Message>>()
    private val lastSeqByConversation = mutableMapOf<String, Long>()
    private val agentStore = LinkedHashMap<String, AgentSummary>()
    private val momentStore = mutableListOf<Moment>()
    private val pendingStore = mutableListOf<PendingRequest>()
    private val deviceStore = mutableListOf<DeviceInfo>()
    private val enrollmentStore = LinkedHashMap<String, EnrollmentRecord>()

    /** Fake 侧记录每个设备请求的拟真新设备公钥（`PendingRequest` 无此字段；approve/reject 的 resolved 事件用）。 */
    private val pendingRequestPubkeys = mutableMapOf<String, String>()

    private var nextRowId = 1L
    private var nextMessageId = 1L
    private var nextMomentId = 1L
    private var nextAgentId = 1L
    private var nextConversationId = 1L
    private var nextEnrollmentId = 1L
    private var nextNewDeviceId = 100L

    init {
        seed()
    }

    // -----------------------------------------------------------------
    // 生命周期
    // -----------------------------------------------------------------

    override suspend fun start() {
        pause()
        val emitted: List<CoreEvent> = mutex.withLock {
            if (running) return
            running = true
            // EX-5：模拟 UniffiPodCoreClient.start() 在 startWithStores 成功后上送 Android 平台。
            devicePlatform = "android"
            devicePlatformCalls += "android"
            val events = mutableListOf<CoreEvent>()
            events += CoreEvent.SessionStarted(account.accountId, SEED_DEVICE_ID)
            if (config.startAuthenticated) {
                events += authenticateLocked()
            } else {
                _connectionPhase.value = ConnectionPhase.OFFLINE
                events += CoreEvent.ConnectionChanged(ConnectionPhase.OFFLINE)
            }
            events
        }
        emitAll(emitted)
    }

    override suspend fun stop() {
        pause()
        val emitted: List<CoreEvent> = mutex.withLock {
            if (!running) return
            running = false
            authenticated = false
            _sessionState.value = SessionState.LoggedOut
            _connectionPhase.value = ConnectionPhase.OFFLINE
            listOf(
                CoreEvent.SessionStateChanged(SessionState.LoggedOut),
                CoreEvent.ConnectionChanged(ConnectionPhase.OFFLINE),
                CoreEvent.Shutdown,
            )
        }
        emitAll(emitted)
    }

    override suspend fun configureServer(baseUrl: String) {
        pause()
        val normalized = baseUrl.trim().trimEnd('/')
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
            throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "服务器地址必须是 http(s) URL")
        }
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            serverBaseUrl = normalized
            if (!authenticated) return@withLock emptyList()
            authenticated = false
            _sessionState.value = SessionState.LoggedOut
            _connectionPhase.value = ConnectionPhase.OFFLINE
            listOf(
                CoreEvent.SessionStateChanged(SessionState.LoggedOut),
                CoreEvent.ConnectionChanged(ConnectionPhase.OFFLINE),
            )
        }
        emitAll(emitted)
    }

    // -----------------------------------------------------------------
    // 认证与账号
    // -----------------------------------------------------------------

    override suspend fun login(
        accountId: String,
        password: String,
    ): LoginResult {
        pause()
        takeLoginFailure()?.let { throw CoreException(it) }
        val normalized = accountId.trim().lowercase()
        if (normalized.isEmpty()) {
            throw protocol(400, CoreErrorCodes.INVALID_ACCOUNT_ID, "accountId 不能为空")
        }
        if (password.isEmpty()) {
            throw protocol(400, CoreErrorCodes.INVALID_PASSWORD, "密码不能为空")
        }
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            authenticateLocked()
        }
        emitAll(emitted)
        return LoginResult.Authenticated(AuthSession(account, SEED_DEVICE_ID))
    }

    override suspend fun autoLogin(): LoginResult {
        pause()
        takeLoginFailure()?.let { throw CoreException(it) }
        val canAutoLogin = mutex.withLock {
            requireRunningLocked()
            config.autoLoginSucceeds
        }
        if (!canAutoLogin) return LoginResult.DeviceNotRegistered
        val emitted: List<CoreEvent> = mutex.withLock { authenticateLocked() }
        emitAll(emitted)
        return LoginResult.Authenticated(AuthSession(account, SEED_DEVICE_ID))
    }

    override suspend fun register(
        password: String,
        nickname: String?,
        inviteCode: String?,
    ): AuthSession {
        pause()
        if (password.isEmpty()) throw protocol(400, CoreErrorCodes.INVALID_PASSWORD, "密码不能为空")
        if (nickname != null && nickname.trim().length > PodCoreLimits.MAX_AGENT_NAME_CHARS) {
            throw protocol(400, CoreErrorCodes.INVALID_NICKNAME, "昵称过长")
        }
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            val trimmed = nickname?.trim()?.takeIf { it.isNotEmpty() }
            if (trimmed != null) account = account.copy(nickname = trimmed)
            authenticateLocked()
        }
        emitAll(emitted)
        return AuthSession(account, SEED_DEVICE_ID, recoverySeed = FAKE_RECOVERY_SEED)
    }

    override suspend fun recover(
        recoverySeed: String,
        newPassword: String,
    ): AuthSession {
        pause()
        if (recoverySeed.trim().length != RECOVERY_SEED_LENGTH) {
            throw protocol(
                400,
                CoreErrorCodes.INVALID_PROOF,
                "恢复种子格式不正确（26 位 Crockford 字符）",
            )
        }
        if (newPassword.isEmpty()) {
            throw protocol(400, CoreErrorCodes.INVALID_PASSWORD, "新密码不能为空")
        }
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            authenticateLocked()
        }
        emitAll(emitted)
        return AuthSession(account, SEED_DEVICE_ID, recoverySeed = FAKE_RECOVERY_SEED)
    }

    override suspend fun logout() {
        pause()
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            authenticated = false
            _sessionState.value = SessionState.LoggedOut
            _connectionPhase.value = ConnectionPhase.OFFLINE
            listOf(
                CoreEvent.SessionStateChanged(SessionState.LoggedOut),
                CoreEvent.ConnectionChanged(ConnectionPhase.OFFLINE),
            )
        }
        emitAll(emitted)
    }

    override suspend fun wipe() {
        pause()
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            conversationStore.clear()
            hiddenConversationIds.clear()
            messageStore.clear()
            lastSeqByConversation.clear()
            agentStore.clear()
            momentStore.clear()
            pendingStore.clear()
            deviceStore.clear()
            enrollmentStore.clear()
            authenticated = false
            _sessionState.value = SessionState.LoggedOut
            _connectionPhase.value = ConnectionPhase.OFFLINE
            listOf(
                CoreEvent.SessionStateChanged(SessionState.LoggedOut),
                CoreEvent.ConnectionChanged(ConnectionPhase.OFFLINE),
                CoreEvent.ConversationsChanged(0),
            )
        }
        emitAll(emitted)
    }

    // -----------------------------------------------------------------
    // 新设备 pending 与设备管理
    // -----------------------------------------------------------------

    override suspend fun pendingRequests(): List<PendingRequest> {
        pause()
        return mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            pendingStore.filter { it.state == PENDING_STATE }
        }
    }

    override suspend fun approvePendingRequest(requestId: String) {
        pause()
        val resolved: CoreEvent.DeviceRequest = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            // M4 §4.1：真实 core 的 resolved 事件来自同步帧；Fake 在批准成功时直接模拟一条。
            resolvedDeviceRequestEventLocked(resolvePendingLocked(requestId, APPROVED_STATE))
        }
        emitAll(listOf(resolved))
    }

    override suspend fun rejectPendingRequest(requestId: String) {
        pause()
        val resolved: CoreEvent.DeviceRequest = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            resolvedDeviceRequestEventLocked(resolvePendingLocked(requestId, REJECTED_STATE))
        }
        emitAll(listOf(resolved))
    }

    override suspend fun devices(): List<DeviceInfo> {
        pause()
        return mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            deviceStore.sortedWith(
                compareByDescending<DeviceInfo> { it.current }.thenBy { it.createdAt },
            )
        }
    }

    override suspend fun revokeDevice(deviceId: String) {
        pause()
        mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            val index = deviceStore.indexOfFirst { it.deviceId == deviceId }
            val device = deviceStore.getOrNull(index)
                ?: throw protocol(404, CoreErrorCodes.DEVICE_NOT_FOUND, "设备不存在")
            if (device.current) {
                throw protocol(403, CoreErrorCodes.FORBIDDEN_DEVICE, "不能吊销当前设备")
            }
            // M4 §3.1：吊销只是标记 revokedAt，保留设备行（之后由 purgeDevice 删除）。
            if (device.revokedAt == null) {
                deviceStore[index] = device.copy(revokedAt = config.now())
            }
        }
    }

    /**
     * M4 §3.1 删除已吊销设备：与真实 core/服务端同口径的错误码与状态。
     *
     * - 不存在 → 404 `device_not_found`；
     * - 当前设备 → 400 `cannot_purge_current_device`；
     * - 存在但未吊销 → 409 `device_not_revoked`；
     * - 已吊销 → 移除该行；成功不发事件（调用方刷新 `devices()`）。
     */
    override suspend fun purgeDevice(deviceId: String) {
        pause()
        val id = deviceId.trim()
        mutex.withLock {
            requireRunningLocked()
            failNextPurgeDevice?.let {
                failNextPurgeDevice = null
                throw CoreException(it)
            }
            requireAuthenticatedLocked()
            if (id.isEmpty()) throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "deviceId 不能为空")
            val index = deviceStore.indexOfFirst { it.deviceId == id }
            val device = deviceStore.getOrNull(index)
                ?: throw protocol(404, CoreErrorCodes.DEVICE_NOT_FOUND, "设备不存在")
            if (device.current) {
                throw protocol(400, CoreErrorCodes.CANNOT_PURGE_CURRENT_DEVICE, "不能删除当前设备")
            }
            if (device.revokedAt == null) {
                throw protocol(409, CoreErrorCodes.DEVICE_NOT_REVOKED, "只能删除已吊销的设备")
            }
            deviceStore.removeAt(index)
        }
    }

    /**
     * 重命名当前设备（设备名规则 2026-12-15 18:22；与真实 core/服务端同口径）。
     *
     * - 不存在 / 已吊销 → 404 `device_not_found`（不暴露存在性）；
     * - 存在但非当前设备 → 403 `forbidden_device`（只能改当前设备自己）；
     * - 当前设备：名字 trim 后须 1–32 字符且不含控制字符，否则 400 `invalid_device_name`；
     * - 成功：更新 `deviceStore` 中当前设备的 `name`（trim 后）并返回 [DeviceInfo]（`current=true`）；
     *   不发事件、不改会话/token/账号/其它设备。
     */
    override suspend fun renameDevice(deviceId: String, name: String): DeviceInfo {
        pause()
        return mutex.withLock {
            requireRunningLocked()
            failNextRenameDevice?.let {
                failNextRenameDevice = null
                throw CoreException(it)
            }
            requireAuthenticatedLocked()
            val index = deviceStore.indexOfFirst { it.deviceId == deviceId }
            val device = deviceStore.getOrNull(index)
            if (device == null || device.revokedAt != null) {
                throw protocol(404, CoreErrorCodes.DEVICE_NOT_FOUND, "设备不存在")
            }
            if (!device.current) {
                throw protocol(403, CoreErrorCodes.FORBIDDEN_DEVICE, "只能重命名当前设备")
            }
            val normalized = validateDeviceName(name)
            val updated = device.copy(name = normalized)
            deviceStore[index] = updated
            updated
        }
    }

    // -----------------------------------------------------------------
    // 新设备入网（Android 作为新设备）
    // -----------------------------------------------------------------

    override suspend fun beginNewDeviceEnrollment(
        accountId: String,
        password: String,
    ): NewDeviceEnrollment {
        pause()
        takeEnrollmentFailure()
        val normalizedAccountId = accountId.trim().lowercase()
        if (normalizedAccountId.isEmpty()) {
            throw protocol(400, CoreErrorCodes.INVALID_ACCOUNT_ID, "accountId 不能为空")
        }
        if (password.isEmpty()) {
            throw protocol(400, CoreErrorCodes.INVALID_PASSWORD, "密码不能为空")
        }
        return mutex.withLock {
            requireRunningLocked()
            if (authenticated) {
                throw CoreException(
                    CoreFailure.NotReady("已登录：新设备入网只能在未登录时开始"),
                )
            }
            val atMs = config.now()
            val requestId = "dr-enroll-${nextEnrollmentId++}"
            val deviceId = "d${nextNewDeviceId++}"
            val enrollment = NewDeviceEnrollment(
                requestId = requestId,
                deviceId = deviceId,
                // 认证/入网请求不再上送设备名；服务端按 platform 分配默认名（android → Pod移动端）。
                deviceName = DEFAULT_ANDROID_DEVICE_NAME,
                fingerprint = fakeFingerprint("$normalizedAccountId|$deviceId"),
                state = NewDeviceEnrollmentState.PENDING,
                createdAt = atMs,
                expiresAt = atMs + ENROLLMENT_TTL_MS,
            )
            enrollmentStore[requestId] = EnrollmentRecord(
                accountId = normalizedAccountId,
                enrollment = enrollment,
            )
            enrollment
        }
    }

    override suspend fun pollNewDeviceEnrollment(requestId: String): NewDeviceEnrollment {
        pause()
        takeEnrollmentPollFailure()
        return mutex.withLock {
            requireRunningLocked()
            val record = enrollmentStore[requestId]
                ?: throw protocol(
                    404,
                    CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND,
                    "入网请求不存在或已过期",
                )
            advanceEnrollmentLocked(record)
            record.enrollment
        }
    }

    override suspend fun completeNewDeviceEnrollment(requestId: String): AuthSession {
        pause()
        takeEnrollmentCompleteFailure()
        val step: Mutation<AuthSession> = mutex.withLock {
            requireRunningLocked()
            val record = enrollmentStore[requestId]
                ?: throw protocol(
                    404,
                    CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND,
                    "入网请求不存在或已过期",
                )
            val enrollment = record.enrollment
            if (record.completed) {
                if (authenticated) return AuthSession(account, enrollment.deviceId)
                return@withLock Mutation(
                    AuthSession(account, enrollment.deviceId),
                    authenticateLocked(enrollment.deviceId),
                )
            }
            if (authenticated) {
                throw CoreException(
                    CoreFailure.NotReady("已登录：请先 logout 再完成新设备入网"),
                )
            }
            when (enrollment.state) {
                NewDeviceEnrollmentState.PENDING -> throw protocol(
                    409,
                    CoreErrorCodes.REQUEST_NOT_PENDING,
                    "老设备尚未批准，不能完成入网",
                )
                NewDeviceEnrollmentState.REJECTED,
                NewDeviceEnrollmentState.EXPIRED,
                NewDeviceEnrollmentState.INVALIDATED,
                -> throw protocol(
                    409,
                    CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED,
                    "入网请求已结束：${enrollment.state}",
                )
                NewDeviceEnrollmentState.APPROVED -> Unit
                else -> throw protocol(
                    409,
                    // 与真实 core 一致：未知 state 按「未批准」处理（409 request_not_pending），
                    // 不伪装为 already_resolved（only rejected/expired/invalidated 是终态）。
                    CoreErrorCodes.REQUEST_NOT_PENDING,
                    "入网请求状态不可完成：${enrollment.state}",
                )
            }
            record.completed = true
            account = if (record.accountId == account.accountId) {
                account
            } else {
                AccountInfo(record.accountId, "新设备用户", avatar = null)
            }
            for (index in deviceStore.indices) {
                deviceStore[index] = deviceStore[index].copy(current = false)
            }
            deviceStore += DeviceInfo(
                deviceId = enrollment.deviceId,
                name = enrollment.deviceName,
                platform = "android",
                roles = listOf("app"),
                fingerprint = enrollment.fingerprint,
                createdAt = enrollment.createdAt,
                lastSeenAt = config.now(),
                current = true,
            )
            Mutation(
                AuthSession(account, enrollment.deviceId),
                authenticateLocked(enrollment.deviceId),
            )
        }
        emitAll(step.events)
        return step.result
    }

    override suspend fun cancelNewDeviceEnrollment(requestId: String) {
        pause()
        takeEnrollmentFailure()
        mutex.withLock {
            requireRunningLocked()
            val record = enrollmentStore[requestId]
                ?: throw protocol(
                    404,
                    CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND,
                    "入网请求不存在或已过期",
                )
            if (!record.completed &&
                (record.enrollment.isPending || record.enrollment.isApproved)
            ) {
                record.enrollment = record.enrollment.copy(
                    state = NewDeviceEnrollmentState.INVALIDATED,
                )
            }
        }
    }

    // -----------------------------------------------------------------
    // 会话与消息
    // -----------------------------------------------------------------

    override suspend fun conversations(limit: Int): List<ConversationSummary> {
        pause()
        validateLimit(limit)
        return mutex.withLock {
            requireRunningLocked()
            sortedConversationsLocked(limit, includeHidden = false)
        }
    }

    override suspend fun conversationsIncludingHidden(limit: Int): List<ConversationSummary> {
        pause()
        validateLimit(limit)
        return mutex.withLock {
            requireRunningLocked()
            sortedConversationsLocked(limit, includeHidden = true)
        }
    }

    override suspend fun hideConversation(conversationId: String, atMs: Long) {
        pause()
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            requireConversationLocked(conversationId)
            hiddenConversationIds += conversationId
            listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked()))
        }
        emitAll(emitted)
    }

    override suspend fun unhideConversation(conversationId: String) {
        pause()
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            requireConversationLocked(conversationId)
            hiddenConversationIds -= conversationId
            listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked()))
        }
        emitAll(emitted)
    }

    override suspend fun clearConversationMessages(conversationId: String): Int {
        pause()
        val step: Mutation<Int> = mutex.withLock {
            requireRunningLocked()
            val conversation = requireConversationLocked(conversationId)
            val deleted = messageStore[conversationId]?.size ?: 0
            messageStore.remove(conversationId)
            conversationStore[conversationId] = conversation.copy(
                unreadCount = 0,
                lastPreview = null,
            )
            Mutation(deleted, listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked())))
        }
        emitAll(step.events)
        return step.result
    }

    override suspend fun clearAllConversationMessages(): Int {
        pause()
        val step: Mutation<Int> = mutex.withLock {
            requireRunningLocked()
            val deleted = messageStore.values.sumOf { it.size }
            messageStore.clear()
            for ((id, conversation) in conversationStore) {
                conversationStore[id] = conversation.copy(unreadCount = 0, lastPreview = null)
            }
            Mutation(deleted, listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked())))
        }
        emitAll(step.events)
        return step.result
    }

    override suspend fun messagesLatest(conversationId: String, limit: Int): MessagePage {
        pause()
        validateLimit(limit)
        return mutex.withLock {
            requireRunningLocked()
            buildLatestPageLocked(conversationId, limit)
        }
    }

    override suspend fun messagesBefore(
        conversationId: String,
        beforeSeq: Long,
        limit: Int,
    ): MessagePage {
        pause()
        validateLimit(limit)
        if (beforeSeq <= 0L) {
            throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "beforeSeq 必须 >= 1")
        }
        return mutex.withLock {
            requireRunningLocked()
            buildBeforePageLocked(conversationId, beforeSeq, limit)
        }
    }

    override suspend fun sendText(
        conversationId: String,
        text: String,
        clientMsgId: String,
        replyToMessageId: String?,
    ): Message {
        pause()
        if (text.isBlank()) throw protocol(400, CoreErrorCodes.EMPTY_MESSAGE, "消息不能为空")
        if (!CLIENT_MSG_ID_PATTERN.matches(clientMsgId)) {
            throw protocol(
                400,
                CoreErrorCodes.INVALID_CLIENT_MSG_ID,
                "clientMsgId 非法（1–64 个 [A-Za-z0-9_-]）",
            )
        }
        val prepared: Mutation<Message> = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            requireConversationLocked(conversationId)
            val existing = findMessageLocked(clientMsgId)
            if (existing != null) {
                when (existing.state) {
                    MessageState.SYNCED, MessageState.PENDING -> return existing
                    MessageState.ABANDONED -> throw CoreException(
                        CoreFailure.NotReady("放弃态消息需新的 clientMsgId"),
                    )
                    MessageState.FAILED -> Unit
                }
            }
            val atMs = config.now()
            val pending = existing?.copy(state = MessageState.PENDING, atMs = atMs)
                ?: Message(
                    rowId = nextRowId++,
                    conversationId = conversationId,
                    messageId = null,
                    clientMsgId = clientMsgId,
                    seq = 0L,
                    atMs = atMs,
                    sender = meSender(),
                    text = text,
                    state = MessageState.PENDING,
                    isMine = true,
                    replyToId = replyToMessageId,
                )
            replaceMessageLocked(pending)
            val summary = updatePreviewLocked(conversationId, pending.text, atMs)
            val appended: CoreEvent =
                if (existing == null) CoreEvent.MessageAppended(pending)
                else CoreEvent.MessageUpdated(pending)
            Mutation(pending, listOf(appended, CoreEvent.ConversationChanged(summary)))
        }
        emitAll(prepared.events)
        delay(config.sendSettleDelayMs)
        val settlement: Mutation<SettlementOutcome> = mutex.withLock {
            requireRunningLocked()
            val current = messageStore[conversationId]
                ?.firstOrNull { it.rowId == prepared.result.rowId }
                ?: throw CoreException(CoreFailure.NotReady("待结算消息已不存在"))
            settleLocked(current)
        }
        emitAll(settlement.events)
        settlement.result.failure?.let { throw CoreException(it) }
        return settlement.result.message
    }

    override suspend fun retrySend(clientMsgId: String): Message {
        pause()
        if (!CLIENT_MSG_ID_PATTERN.matches(clientMsgId)) {
            throw protocol(400, CoreErrorCodes.INVALID_CLIENT_MSG_ID, "clientMsgId 非法")
        }
        val requeued: Mutation<Message> = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            val existing = findMessageLocked(clientMsgId)
                ?: throw protocol(
                    400,
                    CoreErrorCodes.INVALID_CLIENT_MSG_ID,
                    "找不到该 clientMsgId 对应的消息",
                )
            when (existing.state) {
                MessageState.SYNCED, MessageState.PENDING -> return existing
                MessageState.ABANDONED -> throw CoreException(
                    CoreFailure.NotReady("放弃态消息不可重试"),
                )
                MessageState.FAILED -> Unit
            }
            val pending = existing.copy(state = MessageState.PENDING, atMs = config.now())
            replaceMessageLocked(pending)
            Mutation(pending, listOf(CoreEvent.MessageUpdated(pending)))
        }
        emitAll(requeued.events)
        delay(config.sendSettleDelayMs)
        val settlement: Mutation<SettlementOutcome> = mutex.withLock {
            requireRunningLocked()
            settleLocked(requeued.result)
        }
        emitAll(settlement.events)
        settlement.result.failure?.let { throw CoreException(it) }
        return settlement.result.message
    }

    override suspend fun markRead(conversationId: String, readSeq: Long) {
        pause()
        if (readSeq < 0L) throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "readSeq 不能为负")
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            val conversation = requireConversationLocked(conversationId)
            val applied = maxOf(
                conversation.readSeq,
                minOf(readSeq, lastSeqByConversation[conversationId] ?: 0L),
            )
            val unread = unreadForLocked(conversationId, applied)
            val updated = conversation.copy(
                readSeq = applied,
                unreadCount = unread,
                updatedAt = config.now(),
            )
            conversationStore[conversationId] = updated
            listOf(
                CoreEvent.ReadUpdated(conversationId, applied, unread, peer = false),
                CoreEvent.ConversationChanged(updated),
            )
        }
        emitAll(emitted)
    }

    override suspend fun setTyping(conversationId: String, typing: Boolean) {
        pause()
        mutex.withLock {
            requireRunningLocked()
            requireConversationLocked(conversationId)
            // 真实实现会把 typing 上报服务端；Fake 不产生对端事件。
        }
    }

    /**
     * ATT-1 Fake：把 `"fake-attachment:$fileId"` 的 UTF-8 字节写入 `destPath`，返回字节数。
     *
     * - 与真实契约一致：父目录必须已存在；写失败（IO/权限/目标是目录）→ `Local(STORAGE)`；
     *   不创建目录、失败不留半成品（Fake 用 `writeBytes` 直接写，失败由调用方清理）。
     * - 未启动 → `NotReady`；未登录 → `AuthRequired("login_required")`（同其它 Fake 网络命令）。
     * - 测试钩子：[attachmentDownloadCalls]、[attachmentDownloadGate]（挂起）、
     *   [failNextAttachmentDownload]（一次性失败，仍先记录调用）。
     */
    override suspend fun downloadAttachment(fileId: String, destPath: String): Long {
        pause()
        mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
        }
        attachmentDownloadCalls += fileId to destPath
        attachmentDownloadGate?.await()
        failNextAttachmentDownload?.let {
            failNextAttachmentDownload = null
            throw CoreException(it)
        }
        val bytes = "fake-attachment:$fileId".toByteArray(Charsets.UTF_8)
        val target = File(destPath)
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory) {
            throw CoreException(
                CoreFailure.Local(LocalFailureKind.STORAGE, "attachment parent directory missing"),
            )
        }
        try {
            target.writeBytes(bytes)
        } catch (e: IOException) {
            throw CoreException(CoreFailure.Local(LocalFailureKind.STORAGE, "attachment write failed"))
        } catch (e: SecurityException) {
            throw CoreException(CoreFailure.Local(LocalFailureKind.STORAGE, "attachment write denied"))
        }
        return bytes.size.toLong()
    }

    /**
     * 可读进度/可取消 Fake：前置校验（运行/登录）后立即返回句柄，**不写文件**；
     * 写入发生在 `handle.awaitResult()` 内，遵守 [attachmentDownloadGate] / [failNextAttachmentDownload]
     * / [attachmentDownloadHandles] 等既有及新增测试钩子（取消在写盘前生效 → 抛 `Cancelled` 且不落盘）。
     */
    override suspend fun startAttachmentDownload(fileId: String, destPath: String): AttachmentDownload {
        pause()
        mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
        }
        attachmentDownloadCalls += fileId to destPath
        val handle = FakeAttachmentDownloadHandle(this, fileId, destPath)
        attachmentDownloadHandles += handle
        return handle
    }

    // -----------------------------------------------------------------
    // 联系人 / agent
    // -----------------------------------------------------------------

    override suspend fun agents(): List<AgentSummary> {
        pause()
        return mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            agentStore.values.toList()
        }
    }

    override suspend fun createAgent(name: String, visibility: String): AgentSummary {
        pause()
        val normalizedName = validateAgentName(name)
        validateAgentVisibility(visibility)
        return mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            val agent = AgentSummary(
                agentId = "a${nextAgentId++}",
                name = normalizedName,
                visibility = visibility,
            )
            agentStore[agent.agentId] = agent
            agent
        }
    }

    override suspend fun updateAgent(
        agentId: String,
        name: String?,
        visibility: String?,
    ): AgentSummary {
        pause()
        if (name == null && visibility == null) {
            throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "至少提供一个要修改的字段")
        }
        val normalizedName = name?.let { validateAgentName(it) }
        visibility?.let { validateAgentVisibility(it) }
        return mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            val agent = agentStore[agentId]
                ?: throw protocol(404, CoreErrorCodes.AGENT_NOT_FOUND, "agent 不存在")
            val updated = agent.copy(
                name = normalizedName ?: agent.name,
                visibility = visibility ?: agent.visibility,
            )
            agentStore[agentId] = updated
            updated
        }
    }

    /**
     * M4 §3.2 删除联系人：仅从 `agentStore` 移除该 agent；**不**删会话/消息、**不**改设备/桥接。
     *
     * 未知 agent → 404 `agent_not_found`。成功不发事件（调用方刷新 `agents()`/会话显示）。
     */
    override suspend fun deleteAgent(agentId: String) {
        pause()
        val id = agentId.trim()
        mutex.withLock {
            requireRunningLocked()
            failNextDeleteAgent?.let {
                failNextDeleteAgent = null
                throw CoreException(it)
            }
            requireAuthenticatedLocked()
            if (id.isEmpty()) throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "agentId 不能为空")
            if (!agentStore.containsKey(id)) {
                throw protocol(404, CoreErrorCodes.AGENT_NOT_FOUND, "agent 不存在")
            }
            agentStore.remove(id)
        }
    }

    override suspend fun ensureDmAgentConversation(agentId: String): String {
        pause()
        val step: Mutation<String> = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            val agent = agentStore[agentId]
                ?: throw protocol(404, CoreErrorCodes.AGENT_NOT_FOUND, "agent 不存在")
            agent.conversationId?.let { return it }
            val conversationId = "c${nextConversationId++}"
            val atMs = config.now()
            val summary = ConversationSummary(
                conversationId = conversationId,
                type = ConversationType.DM_AGENT,
                title = agent.name,
                avatar = agent.avatar,
                lastSeq = 0L,
                readSeq = 0L,
                unreadCount = 0,
                lastMessageAt = atMs,
                updatedAt = atMs,
                members = listOf(meConversationMember(), agentConversationMember(agent)),
            )
            conversationStore[conversationId] = summary
            messageStore[conversationId] = mutableListOf()
            lastSeqByConversation[conversationId] = 0L
            agentStore[agentId] = agent.copy(conversationId = conversationId)
            Mutation(conversationId, listOf(CoreEvent.ConversationsChanged(1)))
        }
        emitAll(step.events)
        return step.result
    }

    // -----------------------------------------------------------------
    // 动态（1.0 本地）
    // -----------------------------------------------------------------

    override suspend fun moments(limit: Int, cursor: String?): MomentPage {
        pause()
        validateLimit(limit)
        return mutex.withLock {
            requireRunningLocked()
            val start = cursor?.let { decodeMomentCursor(it) } ?: 0
            if (start > momentStore.size) {
                throw protocol(400, CoreErrorCodes.INVALID_CURSOR, "动态分页游标非法")
            }
            val items = momentStore.drop(start).take(limit)
            val next = start + items.size
            val hasMore = next < momentStore.size
            MomentPage(
                items = items,
                hasMore = hasMore,
                cursor = if (hasMore) encodeMomentCursor(next) else null,
            )
        }
    }

    override suspend fun createMoment(text: String, agentId: String?): Moment {
        pause()
        validateMomentText(text)
        val step: Mutation<Moment> = mutex.withLock {
            requireRunningLocked()
            val author = if (agentId != null) {
                val agent = agentStore[agentId]
                    ?: throw protocol(404, CoreErrorCodes.AGENT_NOT_FOUND, "agent 不存在")
                MomentAuthor(
                    kind = MomentAuthorKind.AGENT,
                    id = agent.agentId,
                    name = agent.name,
                    avatar = agent.avatar,
                )
            } else {
                MomentAuthor(
                    kind = MomentAuthorKind.ACCOUNT,
                    id = account.accountId,
                    name = account.nickname,
                    avatar = account.avatar,
                )
            }
            val moment = Moment(
                momentId = "mo${nextMomentId++}",
                author = author,
                text = text,
                createdAt = config.now(),
            )
            momentStore.add(0, moment)
            Mutation(moment, listOf(CoreEvent.MomentCreated(moment)))
        }
        emitAll(step.events)
        return step.result
    }

    override suspend fun updateMoment(momentId: String, text: String): Moment {
        pause()
        validateMomentText(text)
        val step: Mutation<Moment> = mutex.withLock {
            requireRunningLocked()
            val index = momentStore.indexOfFirst { it.momentId == momentId }
            if (index < 0) throw protocol(404, CoreErrorCodes.NOT_FOUND, "动态不存在")
            val updated = momentStore[index].copy(text = text)
            momentStore[index] = updated
            Mutation(updated, listOf(CoreEvent.MomentUpdated(updated)))
        }
        emitAll(step.events)
        return step.result
    }

    override suspend fun deleteMoment(momentId: String) {
        pause()
        val removed: Moment? = mutex.withLock {
            requireRunningLocked()
            val index = momentStore.indexOfFirst { it.momentId == momentId }
            if (index < 0) null else momentStore.removeAt(index)
        }
        if (removed != null) {
            emitAll(listOf(CoreEvent.MomentDeleted(removed.momentId)))
        }
    }

    // -----------------------------------------------------------------
    // Fake 专用：测试/预览钩子（不在 PodCoreClient 接口内）
    // -----------------------------------------------------------------

    /**
     * 模拟服务端推送一条消息（**仅 Fake**）。
     *
     * 追加已确认消息、推进会话 `lastSeq`、未读 +1，并依次发
     * [CoreEvent.MessageAppended] + [CoreEvent.ConversationChanged]。
     *
     * @param attachments 消息附件元数据（默认空；用于附件卡片/下载测试）。
     * @param replay 是否补发/重放帧（写入 [CoreEvent.MessageAppended.replay]；通知测试可据此不提醒）。
     */
    suspend fun simulateIncomingMessage(
        conversationId: String,
        text: String,
        sender: MessageSender? = null,
        attachments: List<AttachmentInfo> = emptyList(),
        replay: Boolean = false,
    ): Message {
        pause()
        val step: Mutation<Message> = mutex.withLock {
            requireRunningLocked()
            val conversation = requireConversationLocked(conversationId)
            val seq = (lastSeqByConversation[conversationId] ?: 0L) + 1L
            lastSeqByConversation[conversationId] = seq
            val message = Message(
                rowId = nextRowId++,
                conversationId = conversationId,
                messageId = "m${nextMessageId++}",
                clientMsgId = null,
                seq = seq,
                atMs = config.now(),
                sender = sender ?: peerSenderLocked(conversation),
                text = text,
                state = MessageState.SYNCED,
                isMine = false,
                attachments = attachments,
            )
            messageStore.getOrPut(conversationId) { mutableListOf() }.add(message)
            val updated = conversation.copy(
                lastSeq = seq,
                unreadCount = unreadForLocked(conversationId, conversation.readSeq),
                lastPreview = previewOf(text),
                lastMessageAt = message.atMs,
                updatedAt = message.atMs,
            )
            conversationStore[conversationId] = updated
            // 新尾消息（seq > 旧 lastSeq）：与 core 一致，隐藏会话自动恢复显示。
            hiddenConversationIds -= conversationId
            Mutation(
                message,
                listOf(
                    CoreEvent.MessageAppended(message, replay = replay),
                    CoreEvent.ConversationChanged(updated),
                ),
            )
        }
        emitAll(step.events)
        return step.result
    }

    /**
     * 模拟对端 typing 事件（**仅 Fake**）。
     *
     * @param durationMs 指示器自动过期的毫秒数（写入 [CoreEvent.TypingChanged.expiresAt]）。
     */
    suspend fun simulatePeerTyping(
        conversationId: String,
        typing: Boolean = true,
        member: MemberRef? = null,
        durationMs: Long = 5_000L,
    ) {
        pause()
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            val conversation = requireConversationLocked(conversationId)
            val actualMember = member ?: peerMemberRefLocked(conversation)
            listOf(
                CoreEvent.TypingChanged(
                    conversationId = conversationId,
                    member = actualMember,
                    typing = typing,
                    expiresAt = config.now() + durationMs,
                ),
            )
        }
        emitAll(emitted)
    }

    /** 模拟连接阶段变化（**仅 Fake**；用于离线横幅/重连态 UI 测试）。 */
    suspend fun setConnectionPhaseForTest(phase: ConnectionPhase) {
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            _connectionPhase.value = phase
            listOf(CoreEvent.ConnectionChanged(phase))
        }
        emitAll(emitted)
    }

    /** 模拟一条非致命错误事件（**仅 Fake**；用于错误事件消费路径测试）。 */
    suspend fun simulateError(scope: String, debugMessage: String) {
        emitAll(listOf(CoreEvent.Error(scope, debugMessage)))
    }

    /**
     * 追加一台**已吊销**设备种子（**仅 Fake**；设置页删除已吊销设备流程/预览用）。
     *
     * 不改变默认种子（默认仍为 d1 当前 + d2 未吊销）；同 `deviceId` 已存在时替换该行。
     */
    suspend fun seedRevokedDevice(
        deviceId: String = "d4",
        name: String = "旧手机",
        platform: String? = "android",
        roles: List<String> = listOf("app"),
        fingerprint: String = fakeFingerprint("revoked:$deviceId"),
        revokedAt: Long = config.now() - DAY_MS,
    ): DeviceInfo {
        pause()
        val device = DeviceInfo(
            deviceId = deviceId,
            name = name,
            platform = platform,
            roles = roles,
            fingerprint = fingerprint,
            createdAt = revokedAt - 7L * DAY_MS,
            lastSeenAt = revokedAt,
            revokedAt = revokedAt,
            current = false,
        )
        return mutex.withLock {
            requireRunningLocked()
            val index = deviceStore.indexOfFirst { it.deviceId == deviceId }
            if (index >= 0) deviceStore[index] = device else deviceStore += device
            device
        }
    }

    /**
     * 模拟一条新设备请求事件（**仅 Fake**；M4 §4.1 `device_request` 帧 → [CoreEvent.DeviceRequest]）。
     *
     * - [event]：`created` / `resolved`（其它串原样保留）；
     * - 未显式给出的字段：若 [requestId] 命中 `pendingStore` 则沿用该请求的
     *   deviceId/fingerprint/roles/expiresAt，否则用默认值；[newDevicePubkey] 沿用上次模拟的假公钥；
     * - [state] 缺省：`resolved` → `approved`，其它 → `pending`；
     * - 若 `event == "resolved"` 且该 requestId 在 `pendingStore` 中，则同步本地请求状态为 [state]
     *   （之后 `pendingRequests()` 不再返回它）；
     * - 仅发事件，不改会话/消息。`approvePendingRequest`/`rejectPendingRequest` 成功时也会自动发
     *   一条 resolved 事件。
     */
    suspend fun simulateDeviceRequest(
        event: String,
        requestId: String = "dr1",
        state: String? = null,
        deviceId: String? = null,
        newDevicePubkey: String? = null,
        fingerprint: String? = null,
        roles: List<String>? = null,
        expiresAt: Long? = null,
        serverTime: Long? = null,
    ): CoreEvent.DeviceRequest {
        pause()
        val emitted: CoreEvent.DeviceRequest = mutex.withLock {
            requireRunningLocked()
            val existing = pendingStore.firstOrNull { it.requestId == requestId }
            val actualState = state ?: if (event == DEVICE_REQUEST_RESOLVED_EVENT) {
                APPROVED_STATE
            } else {
                PENDING_STATE
            }
            val actualDeviceId = deviceId ?: existing?.deviceId ?: "d3"
            val actualPubkey = newDevicePubkey
                ?: pendingRequestPubkeys[requestId]
                ?: FAKE_NEW_DEVICE_PUBKEY
            pendingRequestPubkeys[requestId] = actualPubkey
            val now = config.now()
            // 指纹与公钥保持一致（真实口径：SHA-256(raw 32B)[0:8] 小写 16 hex），
            // 便于 Pod系统卡片在 Fake/预览里做本地重算核对。
            val actualFingerprint = fingerprint ?: when {
                newDevicePubkey != null -> fakeFingerprintFromPubkey(actualPubkey)
                existing != null -> existing.fingerprint
                else -> fakeFingerprintFromPubkey(actualPubkey)
            }
            val request = CoreEvent.DeviceRequest(
                event = event,
                requestId = requestId,
                state = actualState,
                deviceId = actualDeviceId,
                newDevicePubkey = actualPubkey,
                fingerprint = actualFingerprint,
                roles = roles ?: existing?.roles ?: listOf("app"),
                expiresAt = expiresAt ?: existing?.expiresAt ?: (now + 600_000L),
                serverTime = serverTime ?: now,
            )
            if (event == DEVICE_REQUEST_RESOLVED_EVENT && existing != null) {
                val index = pendingStore.indexOfFirst { it.requestId == requestId }
                pendingStore[index] = existing.copy(state = actualState)
            }
            request
        }
        emitAll(listOf(emitted))
        return emitted
    }

    // -----------------------------------------------------------------
    // 内部：状态机与查询
    // -----------------------------------------------------------------

    private fun authenticateLocked(deviceId: String = SEED_DEVICE_ID): List<CoreEvent> {
        authenticated = true
        val state = SessionState.Authenticated(account, deviceId)
        _sessionState.value = state
        _connectionPhase.value = ConnectionPhase.ONLINE
        return listOf(
            CoreEvent.SessionStateChanged(state),
            CoreEvent.ConnectionChanged(ConnectionPhase.CONNECTING),
            CoreEvent.ConnectionChanged(ConnectionPhase.ONLINE),
        )
    }

    private fun settleLocked(pending: Message): Mutation<SettlementOutcome> {
        val failure = failNextSend
        failNextSend = null
        val conversation = requireConversationLocked(pending.conversationId)
        if (failure != null) {
            val failed = pending.copy(state = MessageState.FAILED)
            replaceMessageLocked(failed)
            val updated = conversation.copy(updatedAt = config.now())
            conversationStore[conversation.conversationId] = updated
            return Mutation(
                SettlementOutcome(failed, failure),
                listOf(CoreEvent.MessageUpdated(failed), CoreEvent.ConversationChanged(updated)),
            )
        }
        val seq = (lastSeqByConversation[pending.conversationId] ?: 0L) + 1L
        lastSeqByConversation[pending.conversationId] = seq
        val settled = pending.copy(
            messageId = "m${nextMessageId++}",
            seq = seq,
            atMs = config.now(),
            state = MessageState.SYNCED,
        )
        replaceMessageLocked(settled)
        val updated = conversation.copy(
            lastSeq = seq,
            lastPreview = previewOf(settled.text),
            lastMessageAt = settled.atMs,
            updatedAt = settled.atMs,
        )
        conversationStore[conversation.conversationId] = updated
        // 自己新发的已结算消息同样推进 lastSeq → 隐藏会话自动恢复显示（core settle 语义）。
        hiddenConversationIds -= conversation.conversationId
        return Mutation(
            SettlementOutcome(settled, failure = null),
            listOf(CoreEvent.MessageUpdated(settled), CoreEvent.ConversationChanged(updated)),
        )
    }

    private fun buildLatestPageLocked(conversationId: String, limit: Int): MessagePage {
        val conversation = requireConversationLocked(conversationId)
        val ordered = displayOrderLocked(conversationId)
        val page = ordered.takeLast(limit)
        val confirmed = page.filter { it.seq > 0L }
        return MessagePage(
            messages = page,
            hasMore = ordered.size > page.size,
            headSeq = confirmed.minOfOrNull { it.seq },
            tailSeq = confirmed.maxOfOrNull { it.seq },
            lastSeq = conversation.lastSeq,
            localFloorSeq = LOCAL_FLOOR_SEQ,
        )
    }

    private fun buildBeforePageLocked(
        conversationId: String,
        beforeSeq: Long,
        limit: Int,
    ): MessagePage {
        val conversation = requireConversationLocked(conversationId)
        val earlier = messageStore[conversationId].orEmpty()
            .filter { it.seq in 1L until beforeSeq }
            .sortedBy { it.seq }
        val page = earlier.takeLast(limit)
        return MessagePage(
            messages = page,
            hasMore = earlier.size > page.size,
            headSeq = page.firstOrNull()?.seq,
            tailSeq = page.lastOrNull()?.seq,
            lastSeq = conversation.lastSeq,
            localFloorSeq = LOCAL_FLOOR_SEQ,
        )
    }

    private fun displayOrderLocked(conversationId: String): List<Message> {
        val confirmed = mutableListOf<Message>()
        val optimistic = mutableListOf<Message>()
        for (message in messageStore[conversationId].orEmpty()) {
            if (message.seq > 0L) confirmed += message else optimistic += message
        }
        confirmed.sortBy { it.seq }
        optimistic.sortBy { it.rowId }
        return confirmed + optimistic
    }

    private fun unreadForLocked(conversationId: String, readSeq: Long): Int =
        messageStore[conversationId].orEmpty().count {
            it.state == MessageState.SYNCED && it.seq > readSeq && !it.isMine
        }

    private fun updatePreviewLocked(
        conversationId: String,
        text: String,
        atMs: Long,
    ): ConversationSummary {
        val conversation = requireConversationLocked(conversationId)
        val updated = conversation.copy(
            lastPreview = previewOf(text),
            lastMessageAt = atMs,
            updatedAt = atMs,
        )
        conversationStore[conversationId] = updated
        return updated
    }

    private fun findMessageLocked(clientMsgId: String): Message? {
        for (messages in messageStore.values) {
            val hit = messages.firstOrNull { it.clientMsgId == clientMsgId }
            if (hit != null) return hit
        }
        return null
    }

    private fun replaceMessageLocked(message: Message) {
        val messages = messageStore.getOrPut(message.conversationId) { mutableListOf() }
        val index = messages.indexOfFirst { it.rowId == message.rowId }
        if (index >= 0) {
            messages[index] = message
        } else {
            messages.add(message)
        }
    }

    private fun resolvePendingLocked(requestId: String, targetState: String): PendingRequest {
        val index = pendingStore.indexOfFirst { it.requestId == requestId }
        if (index < 0) {
            throw protocol(404, CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND, "设备请求不存在或已过期")
        }
        val request = pendingStore[index]
        if (request.state != PENDING_STATE) {
            throw protocol(
                409,
                CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED,
                "设备请求已处理",
            )
        }
        val resolved = request.copy(state = targetState)
        pendingStore[index] = resolved
        return resolved
    }

    /** Fake：approve/reject 成功时模拟一条 `device_request` resolved 事件（M4 §4.1）。 */
    private fun resolvedDeviceRequestEventLocked(request: PendingRequest): CoreEvent.DeviceRequest =
        CoreEvent.DeviceRequest(
            event = DEVICE_REQUEST_RESOLVED_EVENT,
            requestId = request.requestId,
            state = request.state,
            deviceId = request.deviceId,
            newDevicePubkey = pendingRequestPubkeys[request.requestId]
                ?: FAKE_NEW_DEVICE_PUBKEY,
            fingerprint = request.fingerprint,
            roles = request.roles,
            expiresAt = request.expiresAt,
            serverTime = config.now(),
        )

    private fun requireConversationLocked(conversationId: String): ConversationSummary =
        conversationStore[conversationId]
            ?: throw protocol(
                404,
                CoreErrorCodes.CONVERSATION_NOT_FOUND,
                "会话不存在：$conversationId",
            )

    /** Fake 的本地会话列表排序（与 core 一致：置顶优先、最近消息时间倒序）；可按可见性过滤。 */
    private fun sortedConversationsLocked(
        limit: Int,
        includeHidden: Boolean,
    ): List<ConversationSummary> = conversationStore.values
        .asSequence()
        .filter { includeHidden || it.conversationId !in hiddenConversationIds }
        .sortedWith(
            compareByDescending<ConversationSummary> { it.pinnedAt ?: Long.MIN_VALUE }
                .thenByDescending { it.lastMessageAt },
        )
        .take(limit)
        .toList()

    private fun visibleConversationCountLocked(): Int =
        conversationStore.keys.count { it !in hiddenConversationIds }

    private fun requireRunningLocked() {
        if (!running) throw CoreException(CoreFailure.NotReady("core 未启动：先调用 start()"))
    }

    private fun requireAuthenticatedLocked() {
        if (!authenticated) {
            throw CoreException(CoreFailure.AuthRequired("login_required"))
        }
    }

    private fun takeLoginFailure(): CoreFailure? {
        val failure = failNextLogin ?: return null
        failNextLogin = null
        return failure
    }

    private fun takeEnrollmentFailure() {
        val failure = failNextEnrollment ?: return
        failNextEnrollment = null
        throw CoreException(failure)
    }

    private fun takeEnrollmentPollFailure() {
        failNextEnrollmentPoll?.let {
            failNextEnrollmentPoll = null
            throw CoreException(it)
        }
        takeEnrollmentFailure()
    }

    private fun takeEnrollmentCompleteFailure() {
        failNextEnrollmentComplete?.let {
            failNextEnrollmentComplete = null
            throw CoreException(it)
        }
        takeEnrollmentFailure()
    }

    private fun advanceEnrollmentLocked(record: EnrollmentRecord) {
        val current = record.enrollment
        if (!current.isPending) return
        if (config.now() >= current.expiresAt) {
            record.enrollment = current.copy(state = NewDeviceEnrollmentState.EXPIRED)
            return
        }
        record.polls += 1
        val threshold = config.autoResolveEnrollmentPolls
        if (threshold < 0 || record.polls < maxOf(threshold, 1)) return
        // EX-4：任意 state 原样保留（invalidated / 未知字符串不再回退 approved）。
        record.enrollment = current.copy(state = config.enrollmentOutcome)
    }

    /** Fake 本地指纹：FNV-1a 64 位 → 16 位小写 hex。**假值**，不是真实设备公钥指纹。 */
    private fun fakeFingerprint(input: String): String {
        var hash = FNV_OFFSET_BASIS
        for (byte in input.encodeToByteArray()) {
            hash = hash xor (byte.toLong() and 0xFFL)
            hash *= FNV_PRIME
        }
        return hash.toULong().toString(16).padStart(16, '0')
    }

    /**
     * Fake：按真实口径由 newDevicePubkey（base64url 无 padding 的 32 字节公钥）派生指纹：
     * `SHA-256(raw)[0:8]` 小写 16 hex（与 pod-core `recovery_fingerprint` 一致）。
     *
     * 便于 Pod系统待批准卡片在 Fake/预览里做本地指纹重算核对；非法公钥回退 [fakeFingerprint]。
     */
    private fun fakeFingerprintFromPubkey(pubkeyBase64Url: String): String {
        val raw = try {
            Base64.getUrlDecoder().decode(pubkeyBase64Url)
        } catch (e: IllegalArgumentException) {
            return fakeFingerprint("invalid-pubkey:$pubkeyBase64Url")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw)
        return digest.take(8).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    private fun meSender(): MessageSender =
        MessageSender(SenderKind.ACCOUNT, account.accountId, account.nickname)

    private fun meConversationMember(): ConversationMember =
        ConversationMember(
            kind = MemberKind.ACCOUNT,
            id = account.accountId,
            role = MemberRole.OWNER,
            displayName = account.nickname,
            avatar = account.avatar,
        )

    private fun agentConversationMember(agent: AgentSummary): ConversationMember =
        ConversationMember(
            kind = MemberKind.AGENT,
            id = agent.agentId,
            role = MemberRole.MEMBER,
            displayName = agent.name,
            avatar = agent.avatar,
        )

    private fun peerSenderLocked(conversation: ConversationSummary): MessageSender {
        conversation.members
            .firstOrNull { it.kind == MemberKind.AGENT }
            ?.let {
                return MessageSender(SenderKind.AGENT, it.id, it.displayName.ifEmpty { null })
            }
        conversation.members
            .firstOrNull { it.kind == MemberKind.ACCOUNT && it.id != account.accountId }
            ?.let {
                return MessageSender(SenderKind.ACCOUNT, it.id, it.displayName.ifEmpty { null })
            }
        return MessageSender(SenderKind.SYSTEM, id = null, displayName = null)
    }

    private fun peerMemberRefLocked(conversation: ConversationSummary): MemberRef {
        conversation.members
            .firstOrNull { it.kind == MemberKind.AGENT }
            ?.let {
                return MemberRef(MemberKind.AGENT, it.id, it.displayName.ifEmpty { null })
            }
        conversation.members
            .firstOrNull { it.kind == MemberKind.ACCOUNT && it.id != account.accountId }
            ?.let {
                return MemberRef(MemberKind.ACCOUNT, it.id, it.displayName.ifEmpty { null })
            }
        return MemberRef(MemberKind.ACCOUNT, id = account.accountId, displayName = account.nickname)
    }

    private fun validateLimit(limit: Int) {
        if (limit !in 1..PodCoreLimits.MAX_PAGE_LIMIT) {
            throw protocol(
                400,
                CoreErrorCodes.INVALID_LIMIT,
                "limit 必须在 1..${PodCoreLimits.MAX_PAGE_LIMIT}",
            )
        }
    }

    private fun validateAgentName(raw: String): String {
        val name = raw.trim()
        if (name.isEmpty() ||
            name.length > PodCoreLimits.MAX_AGENT_NAME_CHARS ||
            name.any { it.isISOControl() }
        ) {
            throw protocol(
                400,
                CoreErrorCodes.INVALID_AGENT_NAME,
                "agent 名字应为 1–${PodCoreLimits.MAX_AGENT_NAME_CHARS} 个字符且不含控制字符",
            )
        }
        return name
    }

    /**
     * 设备名校验（与真实 core/服务端 `NormalizeDeviceName` 同口径）：
     * trim 后按 Unicode 码点计 1–[MAX_DEVICE_NAME_CHARS] 个字符且不含控制字符；返回 trim 后的名字。
     */
    private fun validateDeviceName(raw: String): String {
        val name = raw.trim()
        val chars = name.codePointCount(0, name.length)
        if (chars < 1 || chars > MAX_DEVICE_NAME_CHARS || name.any { it.isISOControl() }) {
            throw protocol(
                400,
                CoreErrorCodes.INVALID_DEVICE_NAME,
                "设备名应为 1–$MAX_DEVICE_NAME_CHARS 个字符且不含控制字符",
            )
        }
        return name
    }

    private fun validateAgentVisibility(visibility: String) {
        if (visibility != PodCoreLimits.DEFAULT_AGENT_VISIBILITY) {
            throw protocol(
                400,
                CoreErrorCodes.INVALID_VISIBILITY,
                "1.0 仅支持 visibility=private",
            )
        }
    }

    private fun validateMomentText(text: String) {
        if (text.trim().isEmpty()) {
            throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "动态正文不能为空")
        }
        if (text.length > PodCoreLimits.MAX_MOMENT_TEXT_CHARS) {
            throw protocol(
                400,
                CoreErrorCodes.TEXT_TOO_LONG,
                "动态正文超过 ${PodCoreLimits.MAX_MOMENT_TEXT_CHARS} 个字符",
            )
        }
    }

    private fun protocol(
        status: Int,
        code: String,
        serverMessage: String,
        retryable: Boolean = false,
    ): CoreException = CoreException(
        CoreFailure.Protocol(
            code = code,
            httpStatus = status,
            serverMessage = serverMessage,
            retryable = retryable,
        ),
    )

    private fun decodeMomentCursor(cursor: String): Int {
        val raw = cursor.removePrefix(MOMENT_CURSOR_PREFIX)
        val value = raw.toIntOrNull()
        if (value == null || value < 0) {
            throw protocol(400, CoreErrorCodes.INVALID_CURSOR, "动态分页游标非法")
        }
        return value
    }

    private fun encodeMomentCursor(index: Int): String = "$MOMENT_CURSOR_PREFIX$index"

    private fun previewOf(text: String): String =
        text.replace('\n', ' ').replace('\r', ' ').take(PREVIEW_MAX_CHARS)

    private suspend fun pause() {
        val delayMs = config.commandDelayMs
        if (delayMs > 0L) delay(delayMs)
    }

    private suspend fun emitAll(events: List<CoreEvent>) {
        for (event in events) {
            _events.emit(event)
        }
    }

    // -----------------------------------------------------------------
    // 内部：种子数据
    // -----------------------------------------------------------------

    private fun seed() {
        account = seedAccount

        deviceStore += DeviceInfo(
            deviceId = SEED_DEVICE_ID,
            name = "Pixel 8",
            platform = "android",
            roles = listOf("app"),
            fingerprint = "A1B2-C3D4-E5F6-7890",
            createdAt = SEED_BASE_MS - 30L * DAY_MS,
            lastSeenAt = SEED_BASE_MS,
            current = true,
        )
        deviceStore += DeviceInfo(
            deviceId = "d2",
            name = "Windows 桌面",
            platform = "windows",
            roles = listOf("app"),
            fingerprint = "B7E1-4C2D-8F3A-5610",
            createdAt = SEED_BASE_MS - 90L * DAY_MS,
            lastSeenAt = SEED_BASE_MS - 3_600_000L,
            current = false,
        )

        conversationStore["c1"] = ConversationSummary(
            conversationId = "c1",
            type = ConversationType.DM_AGENT,
            title = SEED_AGENT_NAME,
            avatar = "🤖",
            lastSeq = 45L,
            readSeq = 43L,
            unreadCount = 2,
            lastPreview = "历史消息 45：这两条未读，用来验证未读角标",
            lastMessageAt = SEED_BASE_MS + 45L * MINUTE_MS,
            updatedAt = SEED_BASE_MS + 45L * MINUTE_MS,
            members = listOf(
                meConversationMember(),
                agentConversationMember(
                    AgentSummary(
                        agentId = SEED_AGENT_ID,
                        name = SEED_AGENT_NAME,
                        avatar = "🤖",
                    ),
                ),
            ),
        )
        conversationStore["c2"] = ConversationSummary(
            conversationId = "c2",
            type = ConversationType.DM_USER,
            title = "林小满",
            avatar = "🌿",
            lastSeq = 8L,
            readSeq = 8L,
            unreadCount = 0,
            lastPreview = "这条消息发送失败，可在气泡上重试",
            lastMessageAt = SEED_BASE_MS + 9L * MINUTE_MS,
            updatedAt = SEED_BASE_MS + 9L * MINUTE_MS,
            members = listOf(
                meConversationMember(),
                ConversationMember(
                    kind = MemberKind.ACCOUNT,
                    id = SEED_PEER_ACCOUNT_ID,
                    role = MemberRole.MEMBER,
                    displayName = "林小满",
                    avatar = "🌿",
                ),
            ),
        )

        val c1Messages = mutableListOf<Message>()
        for (seq in 1L..45L) {
            val mine = seq % 2L == 1L
            val text = when (seq) {
                44L -> "历史消息 44：上滑加载应该从这里继续"
                45L -> "历史消息 45：这两条未读，用来验证未读角标"
                else -> "历史消息 #$seq"
            }
            c1Messages += Message(
                rowId = nextRowId++,
                conversationId = "c1",
                messageId = "m${nextMessageId++}",
                clientMsgId = null,
                seq = seq,
                atMs = SEED_BASE_MS + seq * MINUTE_MS,
                sender = if (mine) {
                    meSender()
                } else {
                    MessageSender(SenderKind.AGENT, SEED_AGENT_ID, SEED_AGENT_NAME)
                },
                text = text,
                state = MessageState.SYNCED,
                isMine = mine,
            )
        }
        messageStore["c1"] = c1Messages
        lastSeqByConversation["c1"] = 45L

        val c2Messages = mutableListOf<Message>()
        for (seq in 1L..8L) {
            val mine = seq % 2L == 0L
            c2Messages += Message(
                rowId = nextRowId++,
                conversationId = "c2",
                messageId = "m${nextMessageId++}",
                clientMsgId = null,
                seq = seq,
                atMs = SEED_BASE_MS + seq * MINUTE_MS,
                sender = if (mine) {
                    meSender()
                } else {
                    MessageSender(SenderKind.ACCOUNT, SEED_PEER_ACCOUNT_ID, "林小满")
                },
                text = "和朋友的聊天 #$seq",
                state = MessageState.SYNCED,
                isMine = mine,
            )
        }
        c2Messages += Message(
            rowId = nextRowId++,
            conversationId = "c2",
            messageId = null,
            clientMsgId = SEED_FAILED_CLIENT_MSG_ID,
            seq = 0L,
            atMs = SEED_BASE_MS + 9L * MINUTE_MS,
            sender = meSender(),
            text = "这条消息发送失败，可在气泡上重试",
            state = MessageState.FAILED,
            isMine = true,
        )
        messageStore["c2"] = c2Messages
        lastSeqByConversation["c2"] = 8L

        nextAgentId = 2L
        agentStore[SEED_AGENT_ID] = AgentSummary(
            agentId = SEED_AGENT_ID,
            name = SEED_AGENT_NAME,
            avatar = "🤖",
            visibility = "private",
            attachState = AgentAttachState.ATTACHED_ONLINE,
            harnessId = "h1",
            conversationId = "c1",
        )

        pendingStore += PendingRequest(
            requestId = "dr1",
            state = PENDING_STATE,
            deviceId = "d3",
            deviceName = "iPad Air",
            platform = "ios",
            fingerprint = FAKE_NEW_DEVICE_FINGERPRINT,
            roles = listOf("app"),
            createdAt = SEED_BASE_MS - 120_000L,
            expiresAt = SEED_BASE_MS + 600_000L,
        )
        pendingRequestPubkeys["dr1"] = FAKE_NEW_DEVICE_PUBKEY

        nextMomentId = 3L
        momentStore += Moment(
            momentId = "mo1",
            author = MomentAuthor(
                kind = MomentAuthorKind.ACCOUNT,
                id = SEED_ACCOUNT_ID,
                name = SEED_NICKNAME,
            ),
            text = "桥接契约已经定稿，登录 / 聊天 / 联系人 / 设置可以并行接入。",
            createdAt = SEED_BASE_MS - 3_600_000L,
        )
        momentStore += Moment(
            momentId = "mo2",
            author = MomentAuthor(
                kind = MomentAuthorKind.AGENT,
                id = SEED_AGENT_ID,
                name = SEED_AGENT_NAME,
                avatar = "🤖",
            ),
            text = "已接入，随时待命。",
            createdAt = SEED_BASE_MS - 7_200_000L,
        )

        nextConversationId = 3L
    }

    // -----------------------------------------------------------------
    // 内部：小值类型
    // -----------------------------------------------------------------

    private data class Mutation<T>(
        val result: T,
        val events: List<CoreEvent>,
    )

    private data class SettlementOutcome(
        val message: Message,
        val failure: CoreFailure?,
    )

    private class EnrollmentRecord(
        val accountId: String,
        var enrollment: NewDeviceEnrollment,
        var polls: Int = 0,
        var completed: Boolean = false,
    )

    companion object {
        private const val DEFAULT_SERVER = "https://pod.example.com"

        private const val SEED_BASE_MS = 1_760_000_000_000L
        private const val MINUTE_MS = 60_000L
        private const val DAY_MS = 24L * 60L * 60L * 1_000L
        private const val LOCAL_FLOOR_SEQ = 1L
        private const val PREVIEW_MAX_CHARS = 120
        private const val RECOVERY_SEED_LENGTH = 26

        private const val SEED_ACCOUNT_ID = "acc0000000001"
        private const val SEED_PEER_ACCOUNT_ID = "acc0000000002"
        private const val SEED_NICKNAME = "本机用户"
        private const val SEED_DEVICE_ID = "d1"
        private const val SEED_AGENT_ID = "a1"
        private const val SEED_AGENT_NAME = "小助手"
        private const val SEED_FAILED_CLIENT_MSG_ID = "cmid-seeded-failed"

        /** 仅 Fake：显式假种子（26 位 Crockford 字符），禁止用于真实流程。 */
        private const val FAKE_RECOVERY_SEED = "ABCDEFGHJKMNPQRSTVWXYZ0123"

        private val PENDING_STATE = DeviceRequestState.PENDING.wire
        private const val APPROVED_STATE = "approved"
        private const val REJECTED_STATE = "rejected"
        private const val DEVICE_REQUEST_RESOLVED_EVENT = "resolved"

        /** 服务端按 platform 分配的 Android 新设备默认名（认证/入网不再上送设备名）。 */
        private const val DEFAULT_ANDROID_DEVICE_NAME = "Pod移动端"

        /**
         * Fake 新设备请求的合法公钥（base64url 无 padding，32 字节 = 0x01..0x20）与其真实指纹
         * `SHA-256(raw)[0:8]` = `ae216c2ef5247a37`（种子 dr1 使用同一对，approve/reject resolved 事件同）。
         */
        private const val FAKE_NEW_DEVICE_PUBKEY = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"
        private const val FAKE_NEW_DEVICE_FINGERPRINT = "ae216c2ef5247a37"
        private const val MOMENT_CURSOR_PREFIX = "fake-moment:"

        private const val MAX_DEVICE_NAME_CHARS = 32
        private const val ENROLLMENT_TTL_MS = 10L * 60L * 1_000L

        private const val FNV_OFFSET_BASIS = -3750763034362895579L
        private const val FNV_PRIME = 1099511628211L

        private val CLIENT_MSG_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")
    }
}

/**
 * [FakePodCoreClient] 的可读进度/可取消下载句柄（仅开发/单测）。
 *
 * - [progress] 可随时改写（[setProgress]）以模拟 FFI 快照从 0 → n；unknown total 用 null；
 * - [awaitResult] 等 [FakePodCoreClient.attachmentDownloadGate]（可被取消打断）后写 fake 字节并返回长度；
 * - cancel() 幂等；写盘前生效 → 抛 `CoreException(CoreFailure.Cancelled)` 且不写文件；
 * - [ignoreCancelForTest] 模拟「取消晚到、已进入写盘提交」→ waitResult 最终成功（以结果为准）。
 */
class FakeAttachmentDownloadHandle(
    private val client: FakePodCoreClient,
    val fileId: String,
    val destPath: String,
) : AttachmentDownload {
    private val cancelSignal = CompletableDeferred<Unit>()
    private val stateLock = Any()

    @Volatile
    private var cancelled = false

    @Volatile
    var progress: AttachmentDownloadProgress = AttachmentDownloadProgress(received = 0L, total = null)
        private set

    /** 测试钩子：忽略取消并在 gate 后仍完成写盘（模拟取消晚到/已进入写盘提交）。 */
    @Volatile
    var ignoreCancelForTest: Boolean = false

    /** cancel() 被调用次数（含幂等重复）；生效记录见 [FakePodCoreClient.attachmentDownloadCancelCalls]。 */
    @Volatile
    var cancelCalls: Int = 0
        private set

    @Volatile
    var awaitResultCalls: Int = 0
        private set

    /** 测试钩子：改写进度快照（received/total；total 默认沿用当前值）。 */
    fun setProgress(received: Long, total: Long? = progress.total) {
        progress = AttachmentDownloadProgress(received = received, total = total)
    }

    override fun progress(): AttachmentDownloadProgress = progress

    override fun cancel() {
        val firstCall: Boolean
        synchronized(stateLock) {
            firstCall = !cancelled
            cancelled = true
            cancelCalls += 1
        }
        if (firstCall) {
            client.attachmentDownloadCancelCalls += fileId
            // 模拟取消晚到（写盘提交已发生）时不让等待方立即醒；以 gate 后的成功结果为准。
            if (!ignoreCancelForTest) cancelSignal.complete(Unit)
        }
    }

    override suspend fun awaitResult(): Long {
        awaitResultCalls += 1
        if (cancelled && !ignoreCancelForTest) throw CoreException(CoreFailure.Cancelled)
        val gate = client.attachmentDownloadGate
        if (gate != null) {
            if (ignoreCancelForTest) {
                gate.await()
            } else {
                val cancelledWhileWaiting = select<Boolean> {
                    gate.onAwait { false }
                    cancelSignal.onAwait { true }
                }
                if (cancelledWhileWaiting) throw CoreException(CoreFailure.Cancelled)
            }
        }
        if (cancelled && !ignoreCancelForTest) throw CoreException(CoreFailure.Cancelled)
        client.failNextAttachmentDownload?.let {
            client.failNextAttachmentDownload = null
            throw CoreException(it)
        }
        val bytes = "fake-attachment:$fileId".toByteArray(Charsets.UTF_8)
        val target = File(destPath)
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory) {
            throw CoreException(
                CoreFailure.Local(LocalFailureKind.STORAGE, "attachment parent directory missing"),
            )
        }
        try {
            target.writeBytes(bytes)
        } catch (e: IOException) {
            throw CoreException(CoreFailure.Local(LocalFailureKind.STORAGE, "attachment write failed"))
        } catch (e: SecurityException) {
            throw CoreException(CoreFailure.Local(LocalFailureKind.STORAGE, "attachment write denied"))
        }
        progress = progress.copy(received = bytes.size.toLong())
        return bytes.size.toLong()
    }
}
