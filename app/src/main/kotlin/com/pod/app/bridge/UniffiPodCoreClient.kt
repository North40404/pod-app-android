package com.pod.app.bridge

import com.pod.core.FfiAttachmentProgress
import com.pod.core.FfiEvent
import com.pod.core.FfiException
import com.pod.core.FfiKeyStore
import com.pod.core.FfiLoginResult
import com.pod.core.FfiSecretStore
import com.pod.core.FfiSessionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * 真实 `PodCoreClient` 实现：经 [FfiGateway] 调 UniFFI 生成的 `com.pod.core.FfiCore`
 * （FFI 契约见 `tmp/pod-app-android/m2/ffi-contract.md`，客户端契约见 `client-contract.md` §0.1）。
 *
 * 职责边界（不做业务规则，规则全在 core）：
 * - 参数/结果映射（[FfiMappers]）、`FfiException → CoreFailure`、`FfiEvent → CoreEvent`；
 * - `ffiGate: Mutex` + `Dispatchers.Default` 串行除附件下载外的 FFI 调用、状态/缓存更新与事件映射；
 * - 附件下载走独立 `downloadGate`（不占 `ffiGate`；M4 §2.2）：挂起期间事件泵/发送/刷新/backfill 照常；
 *   活跃/排队句柄登记在 `activeDownloads`，epoch 切换（含 stop）会 cancel 它们；epoch 校验与 FFI start
 *   同持 `ffiGate`，旧结果按 `lifecycleEpoch` 作废；
 * - 生命周期（start/stop/configureServer/wipe）、监听 prefs（`server_base_url` / `auto_login_allowed`）；
 * - 事件泵：`pollEvents(256)`（空批 16ms→33ms）、批末 `ConversationChanged` 合成、认证后/在线刷新；
 * - 状态：`sessionState`/`connectionPhase` 与 [events] 的不变量（见类内注释与契约 §1.6/§2）。
 *
 * 关键语义（与 `ffi-contract.md` 附录 D / `DECISIONS.md` 一致）：
 * - auth 方法成功返回时**直接置 `sessionState` + emit**；事件泵对 `SessionStateChanged` 去重；
 * - `start()` / `configureServer()` / `logout()` 在释放 `ffiGate` 前**先排空并映射本命令入队的 core 事件**
 *   （吸收 `SessionStateChanged(LoggedOut)`），避免陈旧 `LoggedOut` 覆盖随后登录的 `Authenticated`；
 * - `AuthRequired`（事件或命令异常）→ `LoggedOut` + `OFFLINE` + `auto_login_allowed=false`；
 * - `logout()` 异常抛出（本地登出已完成；`auto_login_allowed=false` 无条件写）；
 * - `wipe()`：`ffi.wipe()` → [LocalIdentityCleaner] → `auto_login_allowed=false` → 排空并映射事件；
 *   不销毁/重建 core，保留 `server_base_url`；
 * - `stop()` 先 clear（取消活跃/排队下载）再收尾：排队事件 → `LoggedOut` → `OFFLINE` → `Shutdown`（`connectionPhase` 最终 `OFFLINE`，N6）；
 * - 认证 API 不再接收/上送设备名（服务端按 platform 分配默认名；改名走 `renameDevice`）；恢复种子 `.uppercase()`；
 * - `login()`/`autoLogin()` 用 `storedIdentity.serverOrigin` 做换服短路（D15/N4）；`autoLogin()` 还受
 *   `auto_login_allowed` 与 `serverBaseUrl` 非空门禁。
 *
 * 线程/回调：FFI 调用在 `dispatcher` 上同步执行；除附件下载外都持 `ffiGate`（下载只持 `downloadGate`）。
 * Keystore foreign-trait 回调发生在该调用线程（`Dispatchers.Default`），回调实现**不得**再进入本客户端
 * （见 `platform/AndroidKeyStore`）。
 *
 * @param dispatcher FFI/事件泵使用的调度器；生产 `Dispatchers.Default`，单测可注入。
 * @param clock 刷新节流/错误节流时钟（毫秒）；单测可注入。
 */
class UniffiPodCoreClient(
    private val gateway: FfiGateway,
    private val keyStore: FfiKeyStore,
    private val secretStore: FfiSecretStore,
    private val prefs: CorePrefs,
    private val dataDir: String,
    private val identityCleaner: LocalIdentityCleaner,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val pollIdleDelayMs: Long = 16L,
    private val pollMaxIdleDelayMs: Long = 33L,
    /** FLOW-PERF-08：空闲指数退避的上限（须 >= pollMaxIdleDelayMs 才生效；默认 500ms）。 */
    private val pollIdleBackoffMaxMs: Long = 500L,
    private val pollErrorDelayMs: Long = 250L,
    private val refreshThrottleMs: Long = 1_000L,
    private val refreshErrorThrottleMs: Long = 1_000L,
    // ---- Backfill（10-Backfill 契约 §5）----
    private val backfillLimit: UInt = 100u,
    private val backfillMaxRounds: Int = 10,
    private val backfillMaxAttempts: Int = 3,
    /** 第 1/2 次失败后的退避；默认 `0.5s` / `1s`（3 次尝试 = 初始 + 2 次重试）。 */
    private val backfillRetryDelaysMs: List<Long> = listOf(500L, 1_000L),
    private val clock: () -> Long = { System.currentTimeMillis() },
) : PodCoreClient {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val ffiGate = Mutex()

    /**
     * 附件下载独立通道（M4 §2.2）：只串行化下载，不参与 `ffiGate` 的全局命令串行。
     * 一个下载挂起时，`pollEvents`/发送文本/刷新/backfill 等仍可正常拿 `ffiGate` 执行。
     *
     * 用初始 token=1 的 Channel 代替 Mutex：旧 [downloadAttachment] 与新的可取消下载句柄共用这一串行队列，
     * 新句柄排队时用 select 同时等 token 与取消信号（Mutex.lock 不可 select）。一次仍只跑一个下载。
     */
    private val downloadGate = Channel<Unit>(capacity = 1).apply { trySend(Unit) }
    private val refreshChannel = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val backfillSignal = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** FLOW-PERF-08 回前台唤醒：打断空闲退避等待（drop-oldest，一次性信号）。 */
    private val wakeChannel = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** 仅 `ffiGate` 内读写；`null` = STOPPED。 */
    private var ffi: FfiCoreHandle? = null
    private var pumpJob: Job? = null
    private var refreshJob: Job? = null
    private var backfillJob: Job? = null

    /**
     * Backfill 队列（均只在 `ffiGate` 内读写；工作协程在 gate 外做网络/退避）。
     *
     * - [backfillQueue]：待处理（同会话合并：min(afterSeq) .. max(untilSeq)）；
     * - [backfillDeferred]：可重试耗尽/续调未完成/NotReady 后保留的缺口，等
     *   online/SyncStateChanged/refresh/新缺口触发重试；404 与 Fatal 不保留；
     * - [activeBackfill]：当前正在处理的原始缺口（用于同会话去重/扩展合并）；
     * - [backfillEpoch]：stop/wipe/start/logout/换服/AuthRequired 时递增，使在途补拉结果失效。
     */
    private val backfillQueue = LinkedHashMap<String, PendingBackfill>()
    private val backfillDeferred = LinkedHashMap<String, PendingBackfill>()
    private var activeBackfill: PendingBackfill? = null

    @Volatile
    private var backfillEpoch: Long = 0L

    /**
     * 会话生命周期代次（M4 §2.2）：登录/注册/找回/入网完成/登出/换服/wipe/stop/AuthRequired/
     * LoggedOut/Shutdown 等会切换当前会话的路径统一递增（这些路径都会调用
     * [clearBackfillStateLocked]，故与 `backfillEpoch` 同步递增）。
     *
     * 在途附件下载在开始时捕获该值；返回/失败收尾时若已变化 → 旧结果作废（抛 `Cancelled`，
     * 不修改新会话状态、不把旧结果交给调用方）。
     */
    @Volatile
    private var lifecycleEpoch: Long = 0L

    /**
     * 当前活跃的 interface-9 下载（含排队、下载中、等待收尾）；[UniffiAttachmentDownload] 的
     * init 登记、run finally 移除。并发集合：run finally 不持 `ffiGate`。
     * `clearBackfillStateLocked` 会逐个 `cancel()`：旧会话不让它继续占 `downloadGate`，
     * `stop()` 的 clear 也走此路径（再配合 Rust task 的 Drop 守卫，避免 waitResult 永等）。
     */
    private val activeDownloads: MutableSet<UniffiAttachmentDownload> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** 最后一次 auth 结果里的账号（事件 `SessionStateChanged` 不带 account，映射时用它重建）。 */
    private var accountCache: AccountInfo? = null

    @Volatile
    private var currentServerBaseUrl: String = normalizeServerUrl(prefs.serverBaseUrl)

    /** `0` 表示「从未刷新/需立即刷新」；否则为上次刷新尝试时刻（[clock] 毫秒）。 */
    @Volatile
    private var lastRefreshAt: Long = 0L

    private var lastRefreshErrorAt: Long = 0L

    // 离散事件不可静默丢（MessageAppended/ConversationChanged 丢一条就会留下缺口的 UI 状态）：
    // 不使用 DROP_OLDEST。缓冲满时 emit 按 SharedFlow 默认 SUSPEND 背压，等慢消费者消费后再继续。
    private val _events = MutableSharedFlow<CoreEvent>(
        replay = 0,
        extraBufferCapacity = 128,
    )
    override val events: Flow<CoreEvent> = _events.asSharedFlow()

    private val _sessionState = MutableStateFlow<SessionState>(SessionState.LoggedOut)
    override val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

    private val _connectionPhase = MutableStateFlow(ConnectionPhase.OFFLINE)
    override val connectionPhase: StateFlow<ConnectionPhase> = _connectionPhase.asStateFlow()

    override val serverBaseUrl: String get() = currentServerBaseUrl

    // =====================================================================
    // 生命周期
    // =====================================================================

    override suspend fun start() {
        ffiGate.withLock {
            withContext(dispatcher) {
                if (ffi != null) return@withContext
                val initialServer = normalizeServerUrl(prefs.serverBaseUrl)
                val config = com.pod.core.FfiCoreConfig(
                    dataDir = dataDir,
                    serverBaseUrl = initialServer,
                    logFilter = null,
                    workerThreads = 2u,
                    accountId = null,
                    deviceId = null,
                )
                val core = try {
                    gateway.startWithStores(config, keyStore, secretStore)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: FfiException) {
                    throw CoreException(e.toCoreFailure())
                } catch (e: Throwable) {
                    BridgeLog.warn("client", "ffi start failed: ${e.javaClass.simpleName}")
                    throw CoreException(CoreFailure.Internal("ffi-load"))
                }

                currentServerBaseUrl = initialServer
                _sessionState.value = SessionState.LoggedOut
                _connectionPhase.value = ConnectionPhase.OFFLINE
                accountCache = null
                lastRefreshAt = 0L
                lastRefreshErrorAt = 0L
                drainRefreshSignals()
                drainWakeSignals()
                clearBackfillStateLocked()
                ffi = core

                // N1：startWithStores 非空 URL 时会 best-effort configure_server → 入队 LoggedOut。
                // 在释放 ffiGate 前排空并映射（已 LoggedOut → 被抑制），避免陈旧事件覆盖后续登录。
                try {
                    // EX-5：启动成功后 best-effort 上送 Android 平台；失败只记录，不阻断启动。
                    try {
                        core.setDevicePlatform("android")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: FfiException) {
                        BridgeLog.warn("client", "setDevicePlatform failed: ${e.toCoreFailure().code}")
                    } catch (e: Throwable) {
                        BridgeLog.warn("client", "setDevicePlatform failed: ${e.javaClass.simpleName}")
                    }
                    val sawShutdown = drainEventsLocked(core, maxRounds = 16)
                    if (sawShutdown) {
                        ffi = null
                        runCatching { core.destroy() }
                        clearBackfillStateLocked()
                        throw CoreException(CoreFailure.Internal("ffi-shutdown"))
                    }
                    startPumpLocked()
                    startRefreshLocked()
                    startBackfillLocked()
                } catch (e: CancellationException) {
                    // 启动过程被取消：回滚半初始化状态，避免留下「ffi 非空但无事件泵」的客户端。
                    backfillJob?.cancel()
                    backfillJob = null
                    clearBackfillStateLocked()
                    ffi = null
                    runCatching { core.destroy() }
                    throw e
                }
            }
        }
    }

    override suspend fun stop() {
        ffiGate.withLock {
            // 收尾一旦开始就必须做完：调用方协程在 cancelAndJoin / emit 处被取消时，不能只清一半
            // 状态（旧缺陷：ffi 非 null + pumpJob null，随后 start() 在 ffi != null 短路不重建）。
            withContext(NonCancellable + dispatcher) {
                val core = ffi ?: return@withContext
                try {
                    pumpJob?.cancelAndJoin()
                    pumpJob = null
                    refreshJob?.cancelAndJoin()
                    refreshJob = null
                    backfillJob?.cancelAndJoin()
                    backfillJob = null
                    drainRefreshSignals()
                    drainWakeSignals()
                    clearBackfillStateLocked()

                    runCatching { core.shutdown() }.onFailure {
                        BridgeLog.warn("client", "shutdown failed: ${it.javaClass.simpleName}")
                    }

                    // 先把 core 队列里的事件按序映射/投递（`Shutdown` 单独摘出，最后由 stop 统一发）。
                    var rounds = 0
                    while (rounds < 64) {
                        rounds += 1
                        val batch = try {
                            core.pollEvents(256u)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            BridgeLog.warn("client", "stop drain failed: ${e.javaClass.simpleName}")
                            break
                        }
                        if (batch.isEmpty()) break
                        val nonShutdown = batch.filterNot { it is FfiEvent.Shutdown }
                        if (nonShutdown.isNotEmpty()) {
                            try {
                                mapEventsLocked(
                                    core,
                                    nonShutdown,
                                    handleShutdown = false,
                                    collectBackfill = false,
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                BridgeLog.warn("client", "stop map failed: ${e.javaClass.simpleName}")
                            }
                        }
                        if (batch.any { it is FfiEvent.Shutdown }) break
                    }

                    // N6/Fake 对齐：无论之前状态如何，stop 最终发 LoggedOut → OFFLINE → Shutdown。
                    _sessionState.value = SessionState.LoggedOut
                    _events.emit(CoreEvent.SessionStateChanged(SessionState.LoggedOut))
                    _connectionPhase.value = ConnectionPhase.OFFLINE
                    _events.emit(CoreEvent.ConnectionChanged(ConnectionPhase.OFFLINE))
                    _events.emit(CoreEvent.Shutdown)

                    accountCache = null
                    runCatching { core.destroy() }.onFailure {
                        BridgeLog.warn("client", "destroy failed: ${it.javaClass.simpleName}")
                    }
                    ffi = null
                    currentServerBaseUrl = normalizeServerUrl(prefs.serverBaseUrl)
                } finally {
                    if (ffi != null) {
                        // 防御：teardown 中途被异常（非正常取消）打断时，仍把状态收口为“可重建”，
                        // 不允许留下 ffi 非 null 但泵已 null 的半状态让 start() 幂等短路。
                        pumpJob?.cancelAndJoin()
                        pumpJob = null
                        refreshJob?.cancelAndJoin()
                        refreshJob = null
                        backfillJob?.cancelAndJoin()
                        backfillJob = null
                        ffi = null
                        accountCache = null
                        resetRefreshStateLocked()
                        clearBackfillStateLocked()
                        _sessionState.value = SessionState.LoggedOut
                        _connectionPhase.value = ConnectionPhase.OFFLINE
                        runCatching { core.shutdown() }
                        runCatching { core.destroy() }
                        currentServerBaseUrl = normalizeServerUrl(prefs.serverBaseUrl)
                    }
                }
            }
        }
    }

    override suspend fun configureServer(baseUrl: String) {
        withFfi { core ->
            val desired = normalizeServerUrl(baseUrl)
            val same = desired.isNotEmpty() && sameServerOrigin(desired, currentServerBaseUrl)
            // N3 Kotlin 增强：已登录且同址 → 短路（不调 core.configure_server，避免把会话踢掉）。
            // 未登录时同址仍调 FFI：幂等且确保网络层已配置（start 的 best-effort configure 可能失败）。
            if (same && _sessionState.value is SessionState.Authenticated) {
                setServerBaseUrl(desired)
                return@withFfi
            }
            core.configureServer(baseUrl)
            setServerBaseUrl(desired)
            if (!same) setAutoLoginAllowed(false)
            // 换服/重新配置会清会话：旧会话的补拉缺口不再适用。
            clearBackfillStateLocked()
            resetRefreshStateLocked()
            // N1：configure_server 无条件入队 LoggedOut；在释放 ffiGate 前吸收/映射。
            drainEventsLocked(core, maxRounds = 16)
            if (_sessionState.value is SessionState.LoggedOut) accountCache = null
        }
    }

    // =====================================================================
    // 认证与账号
    // =====================================================================

    /**
     * 密码 + 设备签名登录。
     *
     * 不接收/不上送设备名（设备名权威在服务端；改名走 [renameDevice]）。
     * 换服短路：本机 stored identity 的 `serverOrigin` 与当前 server 不一致 → `DeviceNotRegistered`
     * （不把旧设备密钥发到新服务器；core 也有同样的 origin 校验兜底）。
     */
    override suspend fun login(
        accountId: String,
        password: String,
    ): LoginResult = withFfi { core ->
        val identity = storedIdentityOrNull(core)
        if (identity?.serverOrigin != null &&
            currentServerBaseUrl.isNotBlank() &&
            !sameServerOrigin(identity.serverOrigin, currentServerBaseUrl)
        ) {
            setAutoLoginAllowed(false)
            accountCache = null
            return@withFfi LoginResult.DeviceNotRegistered
        }
        applyLoginResultLocked(core.loginPassword(accountId, password))
    }

    override suspend fun autoLogin(): LoginResult {
        // 门禁（FFI 契约 §2.6）：auto_login_allowed 且 server 非空才调 FFI。
        if (!prefs.autoLoginAllowed) return LoginResult.DeviceNotRegistered
        return withFfi { core ->
            if (currentServerBaseUrl.isBlank()) {
                setAutoLoginAllowed(false)
                accountCache = null
                return@withFfi LoginResult.DeviceNotRegistered
            }
            val identity = storedIdentityOrNull(core)
            if (identity?.serverOrigin != null &&
                !sameServerOrigin(identity.serverOrigin, currentServerBaseUrl)
            ) {
                setAutoLoginAllowed(false)
                accountCache = null
                return@withFfi LoginResult.DeviceNotRegistered
            }
            applyLoginResultLocked(core.autoLogin())
        }
    }

    override suspend fun register(
        password: String,
        nickname: String?,
        inviteCode: String?,
    ): AuthSession = withFfi { core ->
        val session = core.register(
            password = password,
            nickname = nickname,
            inviteCode = inviteCode,
        ).toBridge()
        applyAuthenticatedLocked(session)
        session
    }

    override suspend fun recover(
        recoverySeed: String,
        newPassword: String,
    ): AuthSession = withFfi { core ->
        val session = core.recover(
            recoverySeed = recoverySeed,
            newPassword = newPassword,
        ).toBridge()
        applyAuthenticatedLocked(session)
        session
    }

    override suspend fun logout() {
        withFfi { core ->
            try {
                core.logout()
            } finally {
                // N2：即使 logout 因网络/协议错误抛异常，本地登出已完成 → 无条件禁用自动登录。
                setAutoLoginAllowed(false)
                accountCache = null
                clearBackfillStateLocked()
                // 与 configureServer 同口径：在仍持 ffiGate 时排空并映射本次 logout 入队的
                // LoggedOut 等事件，不能留给随后立即 login 的新会话去处理（否则旧 LoggedOut
                // 会把新状态翻回 LoggedOut、再 clear 新 epoch 并吞掉首次 refresh 信号）。
                drainEventsLocked(core, maxRounds = 16)
            }
        }
    }

    override suspend fun wipe() {
        withFfi { core ->
            core.wipe()
            try {
                identityCleaner.clearAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // core 已清已知 key/token；identity/ 残留可重试 wipe/重装（不阻断本地重置）。
                BridgeLog.warn("wipe", "clearAll failed: ${e.javaClass.simpleName}")
            }
            setAutoLoginAllowed(false)
            accountCache = null
            lastRefreshAt = 0L
            lastRefreshErrorAt = 0L
            drainRefreshSignals()
            clearBackfillStateLocked()
            // R6：core 已入队 LoggedOut + ConversationsChanged(0)；排空映射后返回。
            drainEventsLocked(core, maxRounds = 16)
        }
    }

    // =====================================================================
    // 设备 / pending（老设备视角）
    // =====================================================================

    override suspend fun pendingRequests(): List<PendingRequest> =
        withFfi { core -> core.listDeviceRequests().map { it.toBridge() } }

    override suspend fun approvePendingRequest(requestId: String) {
        withFfi { core -> core.approveDeviceRequest(requestId) }
    }

    override suspend fun rejectPendingRequest(requestId: String) {
        withFfi { core -> core.rejectDeviceRequest(requestId) }
    }

    override suspend fun devices(): List<DeviceInfo> =
        withFfi { core -> core.listDevices().map { it.toBridge() } }

    override suspend fun revokeDevice(deviceId: String) {
        withFfi { core -> core.revokeDevice(deviceId) }
    }

    override suspend fun renameDevice(deviceId: String, name: String): DeviceInfo =
        // 改名不换 token/会话：不动状态缓存/账号/补拉队列；只把服务端回填的 DeviceInfo 交给调用方。
        withFfi { core -> core.renameDevice(deviceId, name).toBridge() }

    override suspend fun purgeDevice(deviceId: String) {
        // 成功不发事件；调用方刷新 devices()。404/400/409 按协议错误透传，401 走 withFfi 统一收尾。
        withFfi { core -> core.purgeDevice(deviceId) }
    }

    // =====================================================================
    // 新设备入网（Android 作为新设备）
    // =====================================================================

    override suspend fun beginNewDeviceEnrollment(
        accountId: String,
        password: String,
    ): NewDeviceEnrollment = withFfi { core ->
        core.beginDeviceEnrollment(accountId, password).toBridge()
    }

    override suspend fun pollNewDeviceEnrollment(requestId: String): NewDeviceEnrollment =
        withFfi { core -> core.pollDeviceEnrollment(requestId).toBridge() }

    override suspend fun completeNewDeviceEnrollment(requestId: String): AuthSession =
        withFfi { core ->
            val session = core.completeDeviceEnrollment(requestId).toBridge()
            // 同 login 收尾；重复 complete 幂等返回同一会话（状态相同 → 不重复 emit）。
            applyAuthenticatedLocked(session)
            session
        }

    override suspend fun cancelNewDeviceEnrollment(requestId: String) {
        withFfi { core -> core.cancelDeviceEnrollment(requestId) }
    }

    // =====================================================================
    // 会话 / 消息（B）
    // =====================================================================

    override suspend fun conversations(limit: Int): List<ConversationSummary> =
        withFfi { core -> core.conversations(limit.toLimitUInt()).map { it.toBridge() } }

    override suspend fun conversationsIncludingHidden(limit: Int): List<ConversationSummary> =
        withFfi { core ->
            core.conversationsIncludingHidden(limit.toLimitUInt()).map { it.toBridge() }
        }

    override suspend fun hideConversation(conversationId: String, atMs: Long) {
        withFfi { core -> core.hideConversation(conversationId, atMs) }
    }

    override suspend fun unhideConversation(conversationId: String) {
        withFfi { core -> core.unhideConversation(conversationId) }
    }

    override suspend fun clearConversationMessages(conversationId: String): Int =
        withFfi { core -> core.clearConversationMessages(conversationId).toInt() }

    override suspend fun clearAllConversationMessages(): Int =
        withFfi { core -> core.clearAllConversationMessages().toInt() }

    override suspend fun messagesLatest(conversationId: String, limit: Int): MessagePage =
        withFfi { core -> core.messagesLatest(conversationId, limit.toLimitUInt()).toBridge() }

    override suspend fun messagesBefore(
        conversationId: String,
        beforeSeq: Long,
        limit: Int,
    ): MessagePage = withFfi { core ->
        core.messagesBefore(conversationId, beforeSeq, limit.toLimitUInt()).toBridge()
    }

    override suspend fun sendText(
        conversationId: String,
        text: String,
        clientMsgId: String,
        replyToMessageId: String?,
    ): Message = withFfi { core ->
        core.sendText(conversationId, text, clientMsgId, replyToMessageId).toBridge()
    }

    override suspend fun retrySend(clientMsgId: String): Message =
        withFfi { core -> core.retrySend(clientMsgId).toBridge() }

    override suspend fun markRead(conversationId: String, readSeq: Long) {
        withFfi { core -> core.markRead(conversationId, readSeq) }
    }

    override suspend fun setTyping(conversationId: String, typing: Boolean) {
        withFfi { core -> core.setTyping(conversationId, typing) }
    }

    /**
     * M4 §2.2 异步下载旧入口：结果/错误语义不变（无进度、无公开取消句柄），内部委派
     * [startAttachmentDownload] 的 interface-9 句柄，不再直接调旧 FFI `downloadAttachmentToPath`。
     * 这样同一套 epoch→start 同锁、活跃登记、取消/收尾都适用，避免旧入口在 epoch 检查后
     * 重新登录时用新会话启动并落盘。调用方取消时取消内部句柄，不遗留后台 task。
     *
     * 401/404/Transport/Local(STORAGE) 的错误形态与旧 `withFfi` 路径一致；`CancellationException`
     * 原样重抛。需要进度/取消请用 [startAttachmentDownload]。
     */
    override suspend fun downloadAttachment(fileId: String, destPath: String): Long {
        // 旧 API 保留无进度/不可外部取消的界面语义，但内部复用 interface-9 句柄：
        // 这样 epoch 与 FFI start 同锁、失败/401 同一收尾，并且可被登出/stop 的活跃下载登记表取消。
        val handle = startAttachmentDownload(fileId, destPath)
        return try {
            handle.awaitResult()
        } catch (e: CancellationException) {
            handle.cancel()
            throw e
        }
    }

    /** 下载起始快照：在 `ffiGate` 内捕获；不可变。 */
    private class DownloadStart(val core: FfiCoreHandle, val epoch: Long)

    /** 下载排队/成功后核对：必须在 `ffiGate` 内比较句柄与代次；不一致抛 [CoreFailure.Cancelled]。 */
    private suspend fun ensureDownloadEpochCurrent(start: DownloadStart) {
        ffiGate.withLock {
            if (ffi !== start.core || lifecycleEpoch != start.epoch) {
                throw CoreException(CoreFailure.Cancelled)
            }
        }
    }

    /**
     * 下载失败收尾（M4 §2.2）：
     * - 重新拿回 `ffiGate`；代次已变 → 抛 [CoreFailure.Cancelled]，**不**改新会话状态/不触发事件；
     * - 代次未变：401 → [applyAuthRequiredLocked]；`Local(CRYPTO)` → 禁用自动登录；其它原样映射；
     * - 非 `FfiException`/`CoreException`（未知异常）→ [CoreFailure.Internal]（不泄露堆栈）。
     */
    private suspend fun settleDownloadFailure(start: DownloadStart, error: Throwable): Nothing {
        val failure: CoreFailure = when (error) {
            is FfiException -> error.toCoreFailure()
            is CoreException -> error.failure
            else -> {
                BridgeLog.warn("client", "ffi download failed: ${error.javaClass.simpleName}")
                CoreFailure.Internal("ffi-download")
            }
        }
        val effective = ffiGate.withLock {
            withContext(dispatcher) {
                if (ffi !== start.core || lifecycleEpoch != start.epoch) {
                    CoreFailure.Cancelled
                } else {
                    if (failure is CoreFailure.AuthRequired) applyAuthRequiredLocked(failure.reason)
                    disableAutoLoginOnLocalCrypto(failure)
                    failure
                }
            }
        }
        throw CoreException(effective)
    }

    // -----------------------------------------------------------------
    // 附件进度 / 取消（FFI interface 9）
    // -----------------------------------------------------------------

    /**
     * 可读进度、可取消的附件下载（FFI interface 9）：后台任务与旧 [downloadAttachment] 共用
     * `downloadGate` 串行队列，不占 `ffiGate`。
     *
     * - 调用立即返回句柄；后台任务依次：排队（取消可打断）→ 代次核对 → `startAttachmentDownloadToPath`
     *   → `Dispatchers.IO` 上阻塞 `waitResult()` → 代次核对/成功收尾；
     * - [AttachmentDownload.progress] 读 FFI 快照；成功收尾把 `received` 校准为 waitResult 字节数；
     * - 排队期间取消/代次变化 → 不触 FFI，`awaitResult` 抛 `CoreFailure.Cancelled`；
     *   已开始时 `cancel()` 调用 FFI `cancel()`，`waitResult()` 返回 `Cancelled` 后正常收口；
     * - 失败收尾复用 [settleDownloadFailure]（401 仅代次未变时走既有认证失效；陈旧 → Cancelled）；
     * - 无论成功/失败/取消都释放 `downloadGate` 并销毁 FFI 句柄，不遗留后台 task。
     */
    override suspend fun startAttachmentDownload(fileId: String, destPath: String): AttachmentDownload {
        val start = ffiGate.withLock {
            DownloadStart(
                core = ffi ?: throw CoreException(CoreFailure.NotReady("core 未启动")),
                epoch = lifecycleEpoch,
            )
        }
        return UniffiAttachmentDownload(start, fileId, destPath)
    }

    /**
     * [startAttachmentDownload] 的句柄实现：`task` 是唯一后台任务，最终值经 [result] 交给任意多个
     * [awaitResult] 调用方；[progress]/[cancel] 可在任意线程调用。
     */
    private inner class UniffiAttachmentDownload(
        private val start: DownloadStart,
        private val fileId: String,
        private val destPath: String,
    ) : AttachmentDownload {
        private val lock = Any()
        private val result = CompletableDeferred<Long>()
        private val cancelSignal = CompletableDeferred<Unit>()

        // 以下状态只在 lock 内读写；latestProgress 的 data class 引用赋值是原子的。
        private var cancelRequested = false
        private var ffiHandle: FfiAttachmentDownloadHandle? = null
        private var finished = false

        @Volatile
        private var latestProgress = AttachmentDownloadProgress(received = 0L, total = null)

        init {
            // 必须在 task 启动前登记：否则极短下载可能先 finally 移除、再被加入集合造成泄漏。
            activeDownloads.add(this)
        }

        private val task: Job = scope.launch(dispatcher) { run() }

        override fun progress(): AttachmentDownloadProgress = synchronized(lock) {
            if (finished) return latestProgress
            val handle = ffiHandle ?: return latestProgress
            try {
                handle.progress().toAttachmentDownloadProgress().also { latestProgress = it }
            } catch (e: RuntimeException) {
                BridgeLog.warn("client", "download progress failed: ${e.javaClass.simpleName}")
                latestProgress
            }
        }

        override fun cancel() {
            cancelSignal.complete(Unit)
            // 在 lock 内调用 FFI cancel：与 finally 里的 destroy 互斥，避免对已销毁句柄调 cancel。
            // FFI cancel 非阻塞、幂等、任意线程可调。
            synchronized(lock) {
                cancelRequested = true
                ffiHandle?.cancel()
            }
        }

        override suspend fun awaitResult(): Long = result.await()

        private suspend fun run() {
            var gateHeld = false
            var handle: FfiAttachmentDownloadHandle? = null
            try {
                // 排队可取消：取消信号先到 → 不取 token、不触 FFI。
                val acquired = select {
                    downloadGate.onReceive { true }
                    cancelSignal.onAwait { false }
                }
                gateHeld = acquired
                if (!acquired || cancelSignal.isCompleted) throw CoreException(CoreFailure.Cancelled)
                // 代次核对与 FFI start 必须同持 `ffiGate`：否则间隙内登出+重登会让旧任务用新
                // 会话 token 启动下载。start 只做前置校验并立即返回句柄（不等待网络）。
                val started = try {
                    ffiGate.withLock {
                        if (ffi !== start.core || lifecycleEpoch != start.epoch) {
                            throw CoreException(CoreFailure.Cancelled)
                        }
                        start.core.startAttachmentDownloadToPath(fileId, destPath)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    settleDownloadFailure(start, e)
                }
                handle = started
                val cancelNow = synchronized(lock) {
                    ffiHandle = started
                    cancelRequested
                }
                if (cancelNow) started.cancel()

                val written = try {
                    // waitResult 阻塞调用线程：必须放独立 IO 线程，且整个等待期间不持 ffiGate。
                    withContext(Dispatchers.IO) { started.waitResult().toLong() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    settleDownloadFailure(start, e)
                }
                // 成功后核对代次：下载期间登出/换服/重登 → 旧结果作废，不交给调用方。
                ensureDownloadEpochCurrent(start)
                synchronized(lock) {
                    // 先冻结进度快照（received == waitResult 字节数）再交付结果：完成后 progress() 不再触 FFI。
                    finished = true
                    ffiHandle = null
                    latestProgress = latestProgress.copy(received = written)
                }
                result.complete(written)
            } catch (e: CoreException) {
                result.completeExceptionally(e)
            } catch (e: CancellationException) {
                // 宿主 scope 取消：确保 FFI task 也收到取消（若已开始），并完成结果收口。
                handle?.cancel()
                result.completeExceptionally(CoreException(CoreFailure.Cancelled))
                throw e
            } catch (e: Throwable) {
                BridgeLog.warn("client", "ffi download failed: ${e.javaClass.simpleName}")
                result.completeExceptionally(CoreException(CoreFailure.Internal("ffi-download")))
            } finally {
                synchronized(lock) {
                    finished = true
                    ffiHandle = null
                }
                try {
                    // waitResult 已返回/取消已发出后才销毁；destroy 不隐式取消后台 task。
                    handle?.destroy()
                } catch (e: RuntimeException) {
                    BridgeLog.warn("client", "download handle destroy failed: ${e.javaClass.simpleName}")
                } finally {
                    if (gateHeld) downloadGate.trySend(Unit)
                    activeDownloads.remove(this)
                }
            }
        }
    }

    // =====================================================================
    // 联系人 / 动态（C）
    // =====================================================================

    override suspend fun agents(): List<AgentSummary> =
        withFfi { core -> core.listAgents().map { it.toBridge() } }

    override suspend fun createAgent(name: String, visibility: String): AgentSummary =
        withFfi { core -> core.createAgent(name, visibility).toBridge() }

    override suspend fun updateAgent(
        agentId: String,
        name: String?,
        visibility: String?,
    ): AgentSummary = withFfi { core -> core.updateAgent(agentId, name, visibility).toBridge() }

    override suspend fun deleteAgent(agentId: String) {
        // M4 §3.2：仅软删 agent；不改本地会话/消息、不发事件；调用方刷新 agents()/会话显示。
        withFfi { core -> core.deleteAgent(agentId) }
    }

    override suspend fun ensureDmAgentConversation(agentId: String): String =
        withFfi { core -> core.ensureDmAgentConversation(agentId) }

    override suspend fun moments(limit: Int, cursor: String?): MomentPage =
        withFfi { core -> core.listMoments(limit.toLimitUInt(), cursor).toBridge() }

    override suspend fun createMoment(text: String, agentId: String?): Moment =
        withFfi { core -> core.createMoment(text, agentId).toBridge() }

    override suspend fun updateMoment(momentId: String, text: String): Moment =
        withFfi { core -> core.updateMoment(momentId, text).toBridge() }

    override suspend fun deleteMoment(momentId: String) {
        withFfi { core -> core.deleteMoment(momentId) }
    }

    // =====================================================================
    // 内部：串行调用与状态迁移
    // =====================================================================

    /**
     * 串行执行命令：`ffiGate` → `dispatcher` → FFI；映射 `FfiException`；`AuthRequired` 命令路径
     * 先合成 `LoggedOut` + `OFFLINE` + `auto_login_allowed=false` 再抛出（R11）。
     */
    private suspend fun <T> withFfi(block: suspend (FfiCoreHandle) -> T): T =
        ffiGate.withLock {
            withContext(dispatcher) {
                val core = ffi ?: throw CoreException(CoreFailure.NotReady("core 未启动"))
                try {
                    // FLOW-PERF-08：命令完成后立即把事件泵从空闲退避唤醒，及时消费命令产生的结果
                    // 事件（如发送结算），不让用户操作等到退避窗口结束。
                    block(core).also { wakeChannel.trySend(Unit) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CoreException) {
                    disableAutoLoginOnLocalCrypto(e.failure)
                    throw e
                } catch (e: FfiException) {
                    val failure = e.toCoreFailure()
                    if (failure is CoreFailure.AuthRequired) applyAuthRequiredLocked(failure.reason)
                    disableAutoLoginOnLocalCrypto(failure)
                    throw CoreException(failure)
                } catch (e: Throwable) {
                    BridgeLog.warn("client", "ffi call failed: ${e.javaClass.simpleName}")
                    throw CoreException(CoreFailure.Internal("ffi-call"))
                }
            }
        }

    private suspend fun applyAuthenticatedLocked(session: AuthSession) {
        // 新认证会话：丢弃上一会话遗留的补拉队列/在途请求（epoch 递增使旧结果失效）。
        clearBackfillStateLocked()
        accountCache = session.account
        setAutoLoginAllowed(true)
        val next = SessionState.Authenticated(session.account, session.deviceId)
        if (_sessionState.value != next) {
            _sessionState.value = next
            _events.emit(CoreEvent.SessionStateChanged(next))
        }
        // 认证后首次刷新：置 0 表示立即（不等待 1s 节流），由 refreshJob 异步执行（不阻塞返回）。
        lastRefreshAt = 0L
        signalRefresh()
    }

    private suspend fun applyLoginResultLocked(result: FfiLoginResult): LoginResult = when (result) {
        is FfiLoginResult.Authenticated -> {
            val session = result.session.toBridge()
            applyAuthenticatedLocked(session)
            LoginResult.Authenticated(session)
        }
        FfiLoginResult.DeviceNotRegistered -> {
            setAutoLoginAllowed(false)
            accountCache = null
            LoginResult.DeviceNotRegistered
        }
    }

    /** 命令路径的 `AuthRequired`：置 `LoggedOut` + `OFFLINE` + `auto_login_allowed=false`，合成状态事件后再抛。 */
    private suspend fun applyAuthRequiredLocked(reason: String) {
        val wasAuthenticated = _sessionState.value is SessionState.Authenticated
        setAutoLoginAllowed(false)
        accountCache = null
        clearBackfillStateLocked()
        resetRefreshStateLocked()
        if (!wasAuthenticated) return
        _sessionState.value = SessionState.LoggedOut
        _connectionPhase.value = ConnectionPhase.OFFLINE
        _events.emit(CoreEvent.SessionStateChanged(SessionState.LoggedOut))
        _events.emit(CoreEvent.ConnectionChanged(ConnectionPhase.OFFLINE))
        BridgeLog.warn("client", "auth required reason=${reason.take(32)}")
    }

    private fun setAutoLoginAllowed(value: Boolean) {
        if (prefs.autoLoginAllowed != value) prefs.autoLoginAllowed = value
    }

    /**
     * EX-2：`Local(CRYPTO)`（Keystore Invalidated/Corrupt/Timeout/Unavailable…）→ 禁用自动登录，
     * 避免每次冷启动重复失败；**不**自动 wipe、不清库、不改设备密钥、不产生 AuthRequired。
     * Transport 等暂时错误保持原行为（flag 不变，下次仍可重试）。
     */
    private fun disableAutoLoginOnLocalCrypto(failure: CoreFailure) {
        if (failure is CoreFailure.Local && failure.kind == LocalFailureKind.CRYPTO) {
            setAutoLoginAllowed(false)
            BridgeLog.warn("client", "local crypto failure; auto_login_allowed disabled")
        }
    }

    private fun setServerBaseUrl(value: String) {
        val normalized = normalizeServerUrl(value)
        currentServerBaseUrl = normalized
        if (prefs.serverBaseUrl != normalized) prefs.serverBaseUrl = normalized
    }

    private fun Int.toLimitUInt(): UInt = coerceAtLeast(0).toUInt()

    private fun storedIdentityOrNull(core: FfiCoreHandle): StoredIdentity? =
        try {
            core.storedIdentity()?.toBridge()
        } catch (e: CancellationException) {
            throw e
        } catch (e: FfiException) {
            // 身份读取只用于短路；失败时交给 core 自身校验，避免把诊断错误放大成登录失败。
            val failure = e.toCoreFailure()
            disableAutoLoginOnLocalCrypto(failure)
            BridgeLog.warn("client", "storedIdentity failed: ${failure.code}")
            null
        } catch (e: Throwable) {
            BridgeLog.warn("client", "storedIdentity failed: ${e.javaClass.simpleName}")
            null
        }

    // =====================================================================
    // 事件泵 / 刷新 / 排空
    // =====================================================================

    private suspend fun drainEventsLocked(
        core: FfiCoreHandle,
        maxRounds: Int = 16,
        handleShutdown: Boolean = true,
        collectBackfill: Boolean = false,
    ): Boolean {
        var sawShutdown = false
        var rounds = 0
        while (rounds < maxRounds) {
            rounds += 1
            val batch = try {
                core.pollEvents(256u)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                BridgeLog.warn("drain", "pollEvents failed: ${e.javaClass.simpleName}")
                break
            }
            if (batch.isEmpty()) break
            val mapped = mapEventsLocked(core, batch, handleShutdown, collectBackfill)
            if (mapped.refreshRequested) signalRefresh()
            if (mapped.sawShutdown) {
                sawShutdown = true
                break
            }
        }
        return sawShutdown
    }

    private fun startPumpLocked() {
        if (pumpJob?.isActive == true) return
        pumpJob = scope.launch(dispatcher) {
            var idleRounds = 0
            while (isActive) {
                val outcome = ffiGate.withLock {
                    withContext(dispatcher) {
                        val core = ffi ?: return@withContext PollOutcome(count = 0, exit = true)
                        val events = try {
                            core.pollEvents(256u)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            BridgeLog.warn("pump", "pollEvents failed: ${e.javaClass.simpleName}")
                            _events.emit(CoreEvent.Error("bridge.poll", e.javaClass.simpleName))
                            val stillRunning = runCatching { core.isRunning() }.getOrDefault(false)
                            if (!stillRunning) {
                                emitTerminalLocked()
                                backfillJob?.cancel()
                                backfillJob = null
                                clearBackfillStateLocked()
                                ffi = null
                                runCatching { core.destroy() }
                                return@withContext PollOutcome(count = 0, exit = true)
                            }
                            return@withContext PollOutcome(count = 0, failed = true)
                        }
                        if (events.isEmpty()) return@withContext PollOutcome(count = 0)
                        val mapped = mapEventsLocked(
                            core,
                            events,
                            handleShutdown = true,
                            collectBackfill = true,
                        )
                        if (mapped.sawShutdown) {
                            backfillJob?.cancel()
                            backfillJob = null
                            clearBackfillStateLocked()
                            ffi = null
                            runCatching { core.destroy() }
                        }
                        PollOutcome(
                            count = events.size,
                            exit = mapped.sawShutdown,
                            refresh = mapped.refreshRequested,
                        )
                    }
                }
                if (outcome.exit) return@launch
                if (outcome.refresh) signalRefresh()
                when {
                    outcome.failed -> {
                        idleRounds = 0
                        if (pumpWait(pollErrorDelayMs)) idleRounds = 0
                    }
                    outcome.count == 0 -> {
                        idleRounds += 1
                        // FLOW-PERF-08：空批指数退避（前 5 轮仍 quick，之后逐步到上限）；
                        // 被 wakeEventPump（回前台）打断时 idleRounds 归零 → 下一轮即快轮询。
                        if (pumpWait(idleDelayMs(idleRounds))) idleRounds = 0
                    }
                    outcome.count >= 256 -> idleRounds = 0
                    else -> {
                        idleRounds = 0
                        yield()
                    }
                }
            }
        }
    }

    private fun startRefreshLocked() {
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch(dispatcher) {
            while (isActive) {
                refreshChannel.receiveCatching().getOrNull() ?: break
                val last = lastRefreshAt
                if (last != 0L) {
                    val elapsed = clock() - last
                    if (elapsed in 0 until refreshThrottleMs) {
                        delay(refreshThrottleMs - elapsed)
                    }
                }
                ffiGate.withLock {
                    withContext(dispatcher) {
                        val core = ffi
                        if (core != null && _sessionState.value is SessionState.Authenticated) {
                            var refreshed = false
                            var authRequired = false
                            try {
                                core.refreshSync()
                                core.refreshConversations(200u)
                                refreshed = true
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: FfiException) {
                                val failure = e.toCoreFailure()
                                if (failure is CoreFailure.AuthRequired) {
                                    // EX-1：refresh 401 走既有认证失效路径，不额外报 sync.refresh。
                                    authRequired = true
                                    applyAuthRequiredLocked(failure.reason)
                                } else {
                                    disableAutoLoginOnLocalCrypto(failure)
                                    emitRefreshErrorLocked(failure.code)
                                }
                            } catch (e: Throwable) {
                                emitRefreshErrorLocked(e.javaClass.simpleName)
                            }
                            // 「refresh」也是保留缺口的重试时机（与 online/SyncStateChanged 同源）。
                            if (refreshed && _sessionState.value is SessionState.Authenticated) {
                                promoteDeferredBackfillLocked()
                            }
                            // AuthRequired 已把 refresh 状态归零；不要在本轮末尾又写回 lastRefreshAt。
                            if (authRequired) {
                                lastRefreshAt = 0L
                            } else {
                                lastRefreshAt = clock()
                            }
                        } else {
                            lastRefreshAt = clock()
                        }
                    }
                }
            }
        }
    }

    private suspend fun emitRefreshErrorLocked(detail: String) {
        BridgeLog.warn("refresh", "failed: ${detail.take(64)}")
        val now = clock()
        if (lastRefreshErrorAt != 0L && now - lastRefreshErrorAt < refreshErrorThrottleMs) return
        lastRefreshErrorAt = now
        _events.emit(CoreEvent.Error("sync.refresh", detail))
    }

    private suspend fun emitTerminalLocked() {
        if (_sessionState.value !is SessionState.LoggedOut) {
            _sessionState.value = SessionState.LoggedOut
            _events.emit(CoreEvent.SessionStateChanged(SessionState.LoggedOut))
        }
        _connectionPhase.value = ConnectionPhase.OFFLINE
        _events.emit(CoreEvent.ConnectionChanged(ConnectionPhase.OFFLINE))
        _events.emit(CoreEvent.Shutdown)
    }

    private fun signalRefresh() {
        refreshChannel.trySend(Unit)
    }

    /**
     * FLOW-PERF-08：空批轮询的指数退避。前 5 个空批用 pollIdleDelayMs，之后从
     * pollMaxIdleDelayMs 起每次翻倍，直到 max(pollIdleBackoffMaxMs, pollMaxIdleDelayMs)。
     * 有事件或 [wakeEventPump] 会归零 idleRounds → 回到快轮询。
     */
    private fun idleDelayMs(idleRounds: Int): Long {
        if (idleRounds <= 5) return pollIdleDelayMs
        val cap = maxOf(pollIdleBackoffMaxMs, pollMaxIdleDelayMs)
        var delay = pollMaxIdleDelayMs.coerceAtMost(cap)
        repeat((idleRounds - 6).coerceIn(0, 20)) {
            if (delay >= cap) return cap
            delay = if (delay > cap / 2) cap else delay * 2
        }
        return delay.coerceAtMost(cap)
    }

    /** 等一个轮询间隔；被 [wakeEventPump] 打断返回 true（调用方把 idleRounds 归零）。 */
    private suspend fun pumpWait(delayMs: Long): Boolean {
        var woken = false
        select<Unit> {
            wakeChannel.onReceive { woken = true }
            onTimeout(delayMs) {}
        }
        return woken
    }

    /** FLOW-PERF-08：回前台/需要立即事件时把事件泵从退避等待中唤醒。 */
    override fun wakeEventPump() {
        wakeChannel.trySend(Unit)
    }

    private fun drainWakeSignals() {
        while (wakeChannel.tryReceive().isSuccess) {
            // 丢弃陈旧唤醒信号（start/stop 重置时使用）。
        }
    }

    private fun drainRefreshSignals() {
        while (refreshChannel.tryReceive().isSuccess) {
            // 丢弃陈旧刷新触发（stop/wipe/start 重置时使用）。
        }
    }

/** FFI 进度快照 → bridge 域（ULong→Long；total 保留 nullable 表示未知）。 */
private fun FfiAttachmentProgress.toAttachmentDownloadProgress(): AttachmentDownloadProgress =
    AttachmentDownloadProgress(
        received = received.toLong(),
        total = total?.toLong(),
    )

    /** EX-1/EX-3：会话失效/换服时把 refresh 节流状态与待处理触发一并清零（调用方持 `ffiGate`）。 */
    private fun resetRefreshStateLocked() {
        drainRefreshSignals()
        lastRefreshAt = 0L
        lastRefreshErrorAt = 0L
    }

    // =====================================================================
    // Backfill（10-Backfill 契约 §5）：BackfillNeeded → 队列 → 工作协程 → 续调/重试
    // =====================================================================
    //
    // 设计要点：
    // - 事件泵在 `ffiGate` 内把 `BackfillNeeded` 入队并 `trySend` 唤醒工作协程；**绝不在泵内调
    //   backfillConversation**（避免与 poll/命令互锁）。
    // - 工作协程在 `ffiGate` 外等待唤醒/退避；每次 FFI 调用经 `backfillCall` 短暂持锁
    //   （与其它 FFI 调用同锁语义；调用期间事件泵延迟，契约接受），返回后立即释放锁，
    //   因此补回的消息能由下一次 pollEvents 映射、事件泵不会死锁/永久阻塞。
    // - 队列/延迟重试/active 状态均只在 `ffiGate` 内读写；`backfillEpoch` 在
    //   stop/wipe/start/logout/换服/AuthRequired 时递增，使在途结果/续调失效。
    // - 同一会话合并（min afterSeq .. max untilSeq）；同会话 active 覆盖则去重，扩展则入队
    //   合并范围（重复由 core 幂等处理）；不同会话按入队顺序串行（同一时间只一个补拉）。
    // - 重试：每轮最多 3 次尝试（默认 0.5s/1s 退避；Transport/429/5xx/Backpressure）；
    //   401/AuthRequired 交既有状态路径并清队列；404 丢弃并日志；400/其它非重试 Fatal
    //   发一次 `CoreEvent.Error("sync.backfill", "failed:<code>")` 后丢弃（不自愈、不风暴）；
    //   NotReady 静默保留；可重试耗尽发 `retry_exhausted:<code>` 并把剩余缺口放入 deferred，
    //   等 online/SyncStateChanged/refresh/新 BackfillNeeded 再重试（不自动忙等/死循环）。
    // - `complete=false` → 以 `(lastSeq, untilSeq)` 续调，最多 10 轮；无进展或 10 轮仍未覆盖
    //   按失败处理（Error + 保留剩余缺口）。

    private data class PendingBackfill(
        val conversationId: String,
        val afterSeq: Long,
        val untilSeq: Long,
    )

    private sealed interface BackfillCallOutcome {
        data class Success(val result: BackfillResult) : BackfillCallOutcome

        data class Failure(val failure: CoreFailure) : BackfillCallOutcome

        data object Aborted : BackfillCallOutcome
    }

    private sealed interface BackfillWork {
        data class Run(val request: PendingBackfill, val epoch: Long) : BackfillWork

        data object None : BackfillWork

        data object Exit : BackfillWork
    }

    private sealed interface BackfillRoundOutcome {
        data class Success(val result: BackfillResult) : BackfillRoundOutcome

        data class Failure(val failure: CoreFailure, val retryable: Boolean) : BackfillRoundOutcome

        data class Discard(val failure: CoreFailure) : BackfillRoundOutcome

        data object NotReady : BackfillRoundOutcome

        data object Cancelled : BackfillRoundOutcome

        data object AuthRequired : BackfillRoundOutcome

        data object Aborted : BackfillRoundOutcome
    }

    private fun clearBackfillStateLocked() {
        backfillEpoch += 1
        // 所有会切换当前会话的路径都会走到这里：同步使在途附件下载的旧结果失效（M4 §2.2）。
        lifecycleEpoch += 1
        // 旧会话的在途下载不能继续占着 downloadGate 拖住新会话；cancel() 非阻塞，其收尾
        // （settle/return token）在释放 ffiGate 后自行完成。排队中的 handle 也会因 cancelSignal 退出。
        for (download in activeDownloads.toList()) {
            download.cancel()
        }
        backfillQueue.clear()
        backfillDeferred.clear()
        activeBackfill = null
        while (backfillSignal.tryReceive().isSuccess) {
            // 丢弃陈旧唤醒（新请求/触发会重新 trySend）。
        }
    }

    private fun mergeBackfill(a: PendingBackfill, b: PendingBackfill): PendingBackfill =
        PendingBackfill(
            conversationId = a.conversationId,
            afterSeq = minOf(a.afterSeq, b.afterSeq),
            untilSeq = maxOf(a.untilSeq, b.untilSeq),
        )

    private fun mergeIntoBackfillQueueLocked(request: PendingBackfill) {
        val existing = backfillQueue[request.conversationId]
        backfillQueue[request.conversationId] =
            if (existing != null) mergeBackfill(existing, request) else request
    }

    /**
     * `BackfillNeeded` 入队（仅在事件泵路径、`ffiGate` 内调用）。
     *
     * 同会话：
     * - 已有 active 且新范围被其覆盖 → 去重忽略；否则把 `active ∪ new` 入队（active 结束后重取；
     *   core 对已存在消息幂等）；
     * - 有 deferred（此前最终失败）→ 合并并提升回队列（新缺口即重试触发）；
     * - 有 queued → 合并范围。
     */
    private fun enqueueBackfillLocked(request: PendingBackfill) {
        if (_sessionState.value !is SessionState.Authenticated) {
            BridgeLog.warn("backfill", "BackfillNeeded ignored (not authenticated)")
            return
        }
        if (request.untilSeq <= request.afterSeq) {
            BridgeLog.warn("backfill", "empty gap ignored")
            return
        }
        val active = activeBackfill
        if (active != null && active.conversationId == request.conversationId) {
            if (request.afterSeq >= active.afterSeq && request.untilSeq <= active.untilSeq) {
                BridgeLog.warn("backfill", "gap covered by active request (deduped)")
                return
            }
            mergeIntoBackfillQueueLocked(mergeBackfill(active, request))
            backfillSignal.trySend(Unit)
            return
        }
        val deferred = backfillDeferred.remove(request.conversationId)
        if (deferred != null) {
            mergeIntoBackfillQueueLocked(mergeBackfill(deferred, request))
            backfillSignal.trySend(Unit)
            return
        }
        mergeIntoBackfillQueueLocked(request)
        backfillSignal.trySend(Unit)
    }

    /** online/SyncStateChanged/refresh 成功时把 deferred 缺口重新排入队列（不自动忙等）。 */
    private fun promoteDeferredBackfillLocked() {
        if (backfillDeferred.isEmpty()) return
        if (_sessionState.value !is SessionState.Authenticated) return
        for (request in backfillDeferred.values) {
            mergeIntoBackfillQueueLocked(request)
        }
        backfillDeferred.clear()
        backfillSignal.trySend(Unit)
    }

    private fun startBackfillLocked() {
        if (backfillJob?.isActive == true) return
        backfillJob = scope.launch(dispatcher) { backfillLoop() }
    }

    private suspend fun backfillLoop() {
        while (currentCoroutineContext().isActive) {
            // 无信号时挂起（不轮询、不耗 CPU）；stop/wipe/start 的清理会 cancel 或清空队列。
            backfillSignal.receiveCatching().getOrNull() ?: break
            while (currentCoroutineContext().isActive) {
                val work = ffiGate.withLock {
                    val core = ffi
                    if (core == null) {
                        BackfillWork.Exit
                    } else {
                        val entry = backfillQueue.entries.firstOrNull()
                        if (entry == null) {
                            BackfillWork.None
                        } else {
                            backfillQueue.remove(entry.key)
                            activeBackfill = entry.value
                            BackfillWork.Run(entry.value, backfillEpoch)
                        }
                    }
                }
                when (work) {
                    BackfillWork.Exit -> return
                    BackfillWork.None -> break
                    is BackfillWork.Run -> {
                        processBackfill(work)
                        // 让出调度：给事件泵机会 poll 补回的消息/其它事件，再处理下一个缺口。
                        yield()
                    }
                }
            }
        }
    }

    private suspend fun processBackfill(work: BackfillWork.Run) {
        val epoch = work.epoch
        var request = work.request
        val maxRounds = backfillMaxRounds.coerceAtLeast(1)
        var rounds = 0
        while (rounds < maxRounds && currentCoroutineContext().isActive) {
            rounds += 1
            when (val outcome = runBackfillRound(epoch, request)) {
                BackfillRoundOutcome.Aborted -> return

                BackfillRoundOutcome.AuthRequired -> {
                    finishBackfillAuthFailure(epoch)
                    BridgeLog.warn("backfill", "auth required; queued backfills cleared")
                    return
                }

                BackfillRoundOutcome.Cancelled -> {
                    finishBackfillAbort(epoch)
                    return
                }

                BackfillRoundOutcome.NotReady -> {
                    finishBackfillFailure(epoch, request, defer = true)
                    BridgeLog.warn("backfill", "core not ready; gap deferred")
                    return
                }

                is BackfillRoundOutcome.Discard -> {
                    finishBackfillDiscard(epoch)
                    BridgeLog.warn(
                        "backfill",
                        "discarded status=${outcome.failure.status} code=${outcome.failure.code}",
                    )
                    return
                }

                is BackfillRoundOutcome.Failure -> {
                    // 可重试错误耗尽（退避后仍失败）保留缺口等后续触发；其它非重试 Fatal
                    // （400/403/Local/Internal…）只提示一次并丢弃（重试也不会自愈，避免风暴）。
                    val applied = finishBackfillFailure(epoch, request, defer = outcome.retryable)
                    if (!applied) return
                    val detail = if (outcome.retryable) {
                        "retry_exhausted:${outcome.failure.code}"
                    } else {
                        "failed:${outcome.failure.code}"
                    }
                    BridgeLog.warn("backfill", "failed (${outcome.failure.code}); gap deferred")
                    emitBackfillError(detail)
                    return
                }

                is BackfillRoundOutcome.Success -> {
                    val result = outcome.result
                    if (!isBackfillEpochCurrent(epoch)) return
                    if (result.complete) {
                        finishBackfillSuccess(epoch)
                        return
                    }
                    if (result.lastSeq <= request.afterSeq) {
                        // 防御：complete=false 但无进展 → 不能死循环。
                        if (finishBackfillFailure(epoch, request, defer = true)) {
                            emitBackfillError("incomplete")
                        }
                        return
                    }
                    request = request.copy(afterSeq = result.lastSeq)
                    if (rounds >= maxRounds) {
                        if (finishBackfillFailure(epoch, request, defer = true)) {
                            emitBackfillError("incomplete")
                        }
                        return
                    }
                    // 继续下一轮；每轮之间已释放 ffiGate，事件泵可 poll 上一轮消息。
                }
            }
        }
    }

    /** 一轮（最多 [backfillMaxAttempts] 次尝试，可重试错误按 [backfillRetryDelaysMs] 退避）。 */
    private suspend fun runBackfillRound(
        epoch: Long,
        request: PendingBackfill,
    ): BackfillRoundOutcome {
        val maxAttempts = backfillMaxAttempts.coerceAtLeast(1)
        var attempt = 0
        while (attempt < maxAttempts && currentCoroutineContext().isActive) {
            attempt += 1
            when (val call = backfillCall(epoch, request)) {
                BackfillCallOutcome.Aborted -> return BackfillRoundOutcome.Aborted

                is BackfillCallOutcome.Success -> return BackfillRoundOutcome.Success(call.result)

                is BackfillCallOutcome.Failure -> {
                    val failure = call.failure
                    if (authReasonOf(failure) != null) return BackfillRoundOutcome.AuthRequired
                    if (failure is CoreFailure.Cancelled) return BackfillRoundOutcome.Cancelled
                    if (failure is CoreFailure.NotReady) return BackfillRoundOutcome.NotReady
                    if (failure is CoreFailure.Protocol && failure.httpStatus == 404) {
                        return BackfillRoundOutcome.Discard(failure)
                    }
                    val retryable = isRetryableBackfillFailure(failure)
                    if (retryable && attempt < maxAttempts) {
                        val delayMs = backfillRetryDelaysMs.getOrElse(attempt - 1) {
                            backfillRetryDelaysMs.lastOrNull() ?: 0L
                        }
                        BridgeLog.warn(
                            "backfill",
                            "retryable failure attempt=$attempt/$maxAttempts code=${failure.code}; backoff=${delayMs}ms",
                        )
                        if (delayMs > 0) delay(delayMs)
                        continue
                    }
                    return BackfillRoundOutcome.Failure(failure, retryable)
                }
            }
        }
        currentCoroutineContext().ensureActive()
        return BackfillRoundOutcome.Failure(CoreFailure.Internal("backfill"), retryable = false)
    }

    /**
     * 单次 `backfillConversation` 调用：短暂持 `ffiGate`；epoch/ffi 失效 → Aborted。
     *
     * `AuthRequired`（含防御性 Protocol 401）在锁内走既有状态/事件路径（置 LoggedOut/OFFLINE/
     * auto_login_allowed=false、清补拉队列）；其余错误映射为 [CoreFailure] 返回给重试分类。
     */
    private suspend fun backfillCall(
        epoch: Long,
        request: PendingBackfill,
    ): BackfillCallOutcome = ffiGate.withLock {
        withContext(dispatcher) {
            if (epoch != backfillEpoch) return@withContext BackfillCallOutcome.Aborted
            val core = ffi ?: return@withContext BackfillCallOutcome.Aborted
            try {
                val result = core.backfillConversation(
                    conversationId = request.conversationId,
                    afterSeq = request.afterSeq,
                    untilSeq = request.untilSeq,
                    limit = backfillLimit,
                )
                BackfillCallOutcome.Success(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: FfiException) {
                val failure = e.toCoreFailure()
                val authReason = authReasonOf(failure)
                if (authReason != null) applyAuthRequiredLocked(authReason)
                disableAutoLoginOnLocalCrypto(failure)
                BackfillCallOutcome.Failure(failure)
            } catch (e: CoreException) {
                disableAutoLoginOnLocalCrypto(e.failure)
                BackfillCallOutcome.Failure(e.failure)
            } catch (e: Throwable) {
                BridgeLog.warn("backfill", "ffi call failed: ${e.javaClass.simpleName}")
                BackfillCallOutcome.Failure(CoreFailure.Internal("ffi-call"))
            }
        }
    }

    /**
     * 可重试分类（D-BF7/§5.4）：Transport（retryable）、Backpressure、Protocol 429/5xx
     * （或 core 标记 retryable）。401/AuthRequired、404/400、其它非重试错误不在此列。
     */
    private fun isRetryableBackfillFailure(failure: CoreFailure): Boolean = when (failure) {
        // 契约/桌面同口径：Transport 一律可重试（不受 retryable 标志影响）。
        is CoreFailure.Transport -> true
        is CoreFailure.Backpressure -> true
        is CoreFailure.Protocol ->
            failure.retryable || failure.httpStatus == 429 || failure.httpStatus in 500..599
        else -> false
    }

    /** 401/AuthRequired 的稳定 reason（含防御性 Protocol 401）；非认证错误返回 null。 */
    private fun authReasonOf(failure: CoreFailure): String? = when (failure) {
        is CoreFailure.AuthRequired -> failure.reason
        is CoreFailure.Protocol ->
            if (failure.httpStatus == 401) failure.code.ifBlank { "token_rejected" } else null
        else -> null
    }

    private fun isBackfillEpochCurrent(epoch: Long): Boolean = epoch == backfillEpoch

    // 这些 finish* 会读改 backfillQueue/backfillDeferred/activeBackfill。它们可能被事件泵、
    // 下一次打开会话/wipe 的 clearBackfillStateLocked 并发调用，所以必须在 ffiGate 内整段完成。
    // 返回 true 表示结果仍属于当前 epoch 且已应用；false 表示 epoch 已切换（不 emit 任何旧错误）。
    private suspend fun finishBackfillSuccess(epoch: Long): Boolean = ffiGate.withLock {
        if (epoch != backfillEpoch) return@withLock false
        activeBackfill = null
        true
    }

    private suspend fun finishBackfillFailure(
        epoch: Long,
        request: PendingBackfill,
        defer: Boolean,
    ): Boolean = ffiGate.withLock {
        if (epoch != backfillEpoch) return@withLock false
        activeBackfill = null
        if (!defer) return@withLock true
        // 若同会话已有新请求排队（active 期间合并入队），把剩余缺口并入队列继续处理；
        // 否则进 deferred，等后续触发（online/SyncStateChanged/refresh/新缺口）。
        val queued = backfillQueue[request.conversationId]
        if (queued != null) {
            backfillQueue[request.conversationId] = mergeBackfill(queued, request)
        } else {
            val existing = backfillDeferred[request.conversationId]
            backfillDeferred[request.conversationId] =
                if (existing != null) mergeBackfill(existing, request) else request
        }
        true
    }

    private suspend fun finishBackfillDiscard(epoch: Long): Boolean = ffiGate.withLock {
        if (epoch != backfillEpoch) return@withLock false
        activeBackfill = null
        true
    }

    private suspend fun finishBackfillAbort(epoch: Long): Boolean = ffiGate.withLock {
        if (epoch != backfillEpoch) return@withLock false
        activeBackfill = null
        true
    }

    private suspend fun finishBackfillAuthFailure(epoch: Long): Boolean = ffiGate.withLock {
        // 正常已由 applyAuthRequiredLocked → clearBackfillStateLocked 清空并递增 epoch；
        // 这里只兜底处理「认证失败但 epoch 未变」的异常路径。
        if (epoch != backfillEpoch) return@withLock false
        clearBackfillStateLocked()
        true
    }

    private suspend fun emitBackfillError(detail: String) {
        // 不展示原始错误 message；detail 只含稳定 code / "incomplete"。
        BridgeLog.warn("backfill", "final failure: ${detail.take(64)}")
        _events.emit(CoreEvent.Error("sync.backfill", detail))
    }

    // =====================================================================
    // 事件映射（FfiEvent → CoreEvent；对齐 ffi-contract §4.4.2）
    // =====================================================================

    private data class MappedBatch(
        val sawShutdown: Boolean,
        val refreshRequested: Boolean,
    )

    private data class PollOutcome(
        val count: Int,
        val exit: Boolean = false,
        val refresh: Boolean = false,
        val failed: Boolean = false,
    )

    /**
     * 处理一批 `FfiEvent`；必须在 `ffiGate` 内、`dispatcher` 上调用。
     *
     * - `SessionStateChanged(Authenticated)` 用 `accountCache` 重组并按当前状态去重；
     * - `SessionStateChanged(LoggedOut)` 仅在非 LoggedOut 时 emit + 合成 OFFLINE；
     * - `AuthRequired` → emit AuthRequired，再（若原已认证）置 LoggedOut/OFFLINE + emit 两事件；
     * - 批末按 `touched` 顺序调 `conversations(200u)` 合成 `ConversationChanged`；
     * - 单条映射失败不拖垮泵：写日志并 emit `Error("bridge.map")`。
     */
    private suspend fun mapEventsLocked(
        core: FfiCoreHandle,
        events: List<FfiEvent>,
        handleShutdown: Boolean,
        collectBackfill: Boolean = false,
    ): MappedBatch {
        val touched = LinkedHashSet<String>()
        var refreshRequested = false
        var sawShutdown = false

        for (event in events) {
            try {
                when (event) {
                    is FfiEvent.SessionStarted -> {
                        _events.emit(CoreEvent.SessionStarted(event.accountId, event.deviceId))
                    }

                    is FfiEvent.SessionStateChanged -> {
                        when (event.state) {
                            FfiSessionState.AUTHENTICATED -> {
                                val account = accountCache
                                if (account == null) {
                                    BridgeLog.warn(
                                        "events",
                                        "SessionStateChanged(Authenticated) without cached account (ignored)",
                                    )
                                } else if (event.accountId != null && event.accountId != account.accountId) {
                                    // 防御陈旧/错配事件：缓存账号是命令返回的权威值（同一 ffiGate 内写入）。
                                    BridgeLog.warn("events", "SessionStateChanged(Authenticated) account mismatch (ignored)")
                                } else {
                                    val current = _sessionState.value
                                    val same = current is SessionState.Authenticated &&
                                        current.account.accountId == account.accountId &&
                                        (event.deviceId == null || event.deviceId == current.deviceId)
                                    if (!same) {
                                        val next = SessionState.Authenticated(
                                            account,
                                            event.deviceId ?: (current as? SessionState.Authenticated)?.deviceId ?: "",
                                        )
                                        _sessionState.value = next
                                        _events.emit(CoreEvent.SessionStateChanged(next))
                                    }
                                }
                            }

                            FfiSessionState.LOGGED_OUT -> {
                                // 任何来源的 LoggedOut 都使补拉缺口失效（避免登出后旧缺口/在途续调继续）。
                                clearBackfillStateLocked()
                                resetRefreshStateLocked()
                                if (_sessionState.value !is SessionState.LoggedOut) {
                                    _sessionState.value = SessionState.LoggedOut
                                    _connectionPhase.value = ConnectionPhase.OFFLINE
                                    _events.emit(CoreEvent.SessionStateChanged(SessionState.LoggedOut))
                                    _events.emit(CoreEvent.ConnectionChanged(ConnectionPhase.OFFLINE))
                                }
                            }
                        }
                    }

                    is FfiEvent.ConversationsChanged -> {
                        val count = event.count.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                        _events.emit(CoreEvent.ConversationsChanged(count))
                    }

                    is FfiEvent.MessageAppended -> {
                        touched += event.message.conversationId
                        _events.emit(CoreEvent.MessageAppended(event.message.toBridge(), event.replay))
                    }

                    is FfiEvent.MessageUpdated -> {
                        touched += event.message.conversationId
                        _events.emit(CoreEvent.MessageUpdated(event.message.toBridge(), event.replay))
                    }

                    is FfiEvent.ReadUpdated -> {
                        val unread = event.unread.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                        _events.emit(
                            CoreEvent.ReadUpdated(event.conversationId, event.readSeq, unread, event.peer),
                        )
                        if (!event.peer) touched += event.conversationId
                    }

                    is FfiEvent.TypingChanged -> {
                        _events.emit(
                            CoreEvent.TypingChanged(
                                conversationId = event.conversationId,
                                member = event.member.toBridge(),
                                typing = event.typing,
                                expiresAt = event.expiresAt,
                            ),
                        )
                    }

                    // M4 §4.1：新设备请求通知（created/resolved）纯透传；不触发会话刷新/合成。
                    is FfiEvent.DeviceRequest -> {
                        _events.emit(event.toBridge())
                    }

                    is FfiEvent.ConnectionChanged -> {
                        val mapped = event.phase.toBridge()
                        val notAuthenticated = _sessionState.value !is SessionState.Authenticated
                        // 防御：非已登录态不应被 core 的陈旧 TERMINAL 事件覆盖（应保持/降级 OFFLINE）。
                        val phase = if (mapped == ConnectionPhase.TERMINAL && notAuthenticated) {
                            BridgeLog.warn("events", "ConnectionChanged(TERMINAL) while not authenticated -> OFFLINE")
                            ConnectionPhase.OFFLINE
                        } else {
                            mapped
                        }
                        val alreadyOffline = _connectionPhase.value == ConnectionPhase.OFFLINE
                        if (phase == ConnectionPhase.OFFLINE && alreadyOffline) {
                            // 去重：命令路径已合成 OFFLINE；core 随后的重复 OFFLINE 事件不再二次 emit
                            // （典型：命令 401 合成 OFFLINE + stop_sync 取消监督器发布的 OFFLINE）。
                            BridgeLog.warn("events", "ConnectionChanged(OFFLINE) duplicate ignored")
                        } else {
                            _connectionPhase.value = phase
                            _events.emit(CoreEvent.ConnectionChanged(phase, event.reconnectAttempt.toInt()))
                        }
                        if (phase.isOnline && _sessionState.value is SessionState.Authenticated) {
                            refreshRequested = true
                            if (collectBackfill) promoteDeferredBackfillLocked()
                        }
                    }

                    is FfiEvent.SyncStateChanged -> {
                        if (_sessionState.value is SessionState.Authenticated) {
                            refreshRequested = true
                            if (collectBackfill) promoteDeferredBackfillLocked()
                        }
                    }

                    is FfiEvent.BackfillNeeded -> {
                        if (collectBackfill) {
                            enqueueBackfillLocked(
                                PendingBackfill(
                                    conversationId = event.conversationId,
                                    afterSeq = event.afterSeq,
                                    untilSeq = event.untilSeq,
                                ),
                            )
                        } else {
                            // start/stop/configure/wipe 的排空路径不启动补拉（避免会话切换/停止中途发包）。
                            BridgeLog.warn("events", "BackfillNeeded ignored during drain")
                        }
                    }

                    is FfiEvent.AuthRequired -> {
                        val wasAuthenticated = _sessionState.value is SessionState.Authenticated
                        setAutoLoginAllowed(false)
                        accountCache = null
                        clearBackfillStateLocked()
                        resetRefreshStateLocked()
                        _events.emit(CoreEvent.AuthRequired(event.reason))
                        if (wasAuthenticated) {
                            _sessionState.value = SessionState.LoggedOut
                            _connectionPhase.value = ConnectionPhase.OFFLINE
                            _events.emit(CoreEvent.SessionStateChanged(SessionState.LoggedOut))
                            _events.emit(CoreEvent.ConnectionChanged(ConnectionPhase.OFFLINE))
                        }
                    }

                    is FfiEvent.Closed -> {
                        BridgeLog.warn("events", "Closed reason=${event.reason.take(32)}")
                    }

                    is FfiEvent.QueryResult -> Unit

                    is FfiEvent.MomentCreated -> {
                        _events.emit(CoreEvent.MomentCreated(event.moment.toBridge()))
                    }

                    is FfiEvent.MomentUpdated -> {
                        _events.emit(CoreEvent.MomentUpdated(event.moment.toBridge()))
                    }

                    is FfiEvent.MomentDeleted -> {
                        _events.emit(CoreEvent.MomentDeleted(event.momentId))
                    }

                    is FfiEvent.Error -> {
                        _events.emit(CoreEvent.Error(event.scope, event.message))
                    }

                    FfiEvent.Shutdown -> {
                        if (handleShutdown) {
                            if (_sessionState.value !is SessionState.LoggedOut) {
                                _sessionState.value = SessionState.LoggedOut
                                _events.emit(CoreEvent.SessionStateChanged(SessionState.LoggedOut))
                            }
                            _connectionPhase.value = ConnectionPhase.OFFLINE
                            _events.emit(CoreEvent.ConnectionChanged(ConnectionPhase.OFFLINE))
                            _events.emit(CoreEvent.Shutdown)
                            sawShutdown = true
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                BridgeLog.warn(
                    "events",
                    "map failed event=${event.javaClass.simpleName}: ${e.javaClass.simpleName}",
                )
                _events.emit(CoreEvent.Error("bridge.map", e.javaClass.simpleName))
            }
        }

        // 批末合成：touched 中每个会话一条 ConversationChanged（首次出现顺序；一次 conversations 查询）。
        if (touched.isNotEmpty() && _sessionState.value is SessionState.Authenticated) {
            try {
                val byId = core.conversations(200u).associateBy { it.conversationId }
                for (conversationId in touched) {
                    val summary = byId[conversationId] ?: continue
                    _events.emit(CoreEvent.ConversationChanged(summary.toBridge()))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: FfiException) {
                BridgeLog.warn("events", "conversation synth failed: ${e.toCoreFailure().code}")
            } catch (e: Throwable) {
                BridgeLog.warn("events", "conversation synth failed: ${e.javaClass.simpleName}")
            }
        }

        return MappedBatch(sawShutdown = sawShutdown, refreshRequested = refreshRequested)
    }
}
