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
 * - 附件下载（task-71 / FFI16）：原 `downloadGate` 已删除，调度/排队/单飞由 core DownloadManager 负责；
 *   每个 subscription 句柄不占 `ffiGate`（waitResult 在 IO 线程），挂起期间事件泵/发送/刷新/backfill 照常；
 *   活跃句柄登记在 `activeDownloads`，epoch 切换（含 stop）逐一 cancel 本订阅；epoch 校验与 FFI start
 *   同持 `ffiGate`，旧结果按 `lifecycleEpoch` 作废；成功订阅等宿主 ackProcessed 后才释放 permit/销毁 handle；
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
 * 线程/回调：FFI 调用在 `dispatcher` 上同步执行；命令持 `ffiGate`；下载的 FFI start 只在短 `ffiGate` 内登记，
 * waitResult 在独立 IO 线程（无 Kotlin 下载调度 gate）。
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
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** H1/FFI17 sync scheduler 的单调毫秒时钟（仅同源比较；注入以便单测推进）。 */
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /** FFI19 readMessageContext 的无门 IO 调度器（生产 Dispatchers.IO；单测可注入）。 */
    private val contextDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : PodCoreClient {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val ffiGate = Mutex()

    // FFI19 A-2：read_message_context 是 sync FFI，但内部网络不得占 ffiGate / Core 锁。
    // 独立 messageContextGate 串行 context 查询；ffiGate 只做极短租约（捕获 handle + active++/finally--）。
    private val messageContextGate = Mutex()
    @Volatile private var contextEpoch: Long = 0L
    private var activeContextReads: Int = 0
    /** stop/restart/configure 时仍有 context 读取在飞 → 旧 core 延迟到 active==0 再 destroy（防 UAF）。 */
    private val retiredContextCores = mutableListOf<FfiCoreHandle>()

    // 注（task-71 / FFI16）：原 downloadGate 全局单并发已删除；下载由 core DownloadManager scheduler 调度，
    // 每类 1 in-flight + queue caps；同 key 多订阅在 core single-flight。
    private val refreshChannel = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** H1/FFI17：单一 sync-maintenance worker 的唤醒信号（合并）。 */
    private val syncSignal = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** hint 按调用顺序排队转发给 FFI17（避免多次快速 UI hint 的 launch 乱序；排序仍在 core）。 */
    private val syncHintChannel = Channel<Pair<String, Boolean>>(capacity = Channel.UNLIMITED)

    /** FLOW-PERF-08 回前台唤醒：打断空闲退避等待（drop-oldest，一次性信号）。 */
    private val wakeChannel = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** 仅 `ffiGate` 内读写；`null` = STOPPED。 */
    private var ffi: FfiCoreHandle? = null
    private var pumpJob: Job? = null
    private var refreshJob: Job? = null

    /** H1/FFI17：单一 sync-maintenance worker（action→execute→report→next/wake timer）。 */
    private var syncJob: Job? = null

    /**
     * 仅测试用确定性钩子：poll 拿到 action 后、execute 取 gate 前调用；用于构造
     * poll→reset→execute 竞态（正常为 null）。
     */
    @Volatile
    internal var syncActionPolledForTest: (suspend (SyncSchedulerAction) -> Unit)? = null

    /**
     * 仅测试用确定性钩子：report 已进入 NonCancellable、尚未取 ffiGate 时调用；用于构造
     * stop 持 gate 等 join 的旧死锁（正常为 null）。
     */
    @Volatile
    internal var syncReportBeforeGateForTest: (suspend () -> Unit)? = null

    /**
     * 会话生命周期代次（M4 §2.2）：登录/注册/找回/入网完成/登出/换服/wipe/stop/AuthRequired/
     * LoggedOut/Shutdown 等会切换当前会话的路径统一递增（这些路径都会调用
     * [clearBackfillStateLocked]）。它保留给附件下载/旧结果代次校验；
     * 同步维护的队列/epoch/重试/优先级全部在 core FFI17 scheduler（不再有 Kotlin backfillEpoch/warmStartEpoch）。
     *
     * 在途附件下载在开始时捕获该值；返回/失败收尾时若已变化 → 旧结果作废（抛 `Cancelled`，
     * 不修改新会话状态、不把旧结果交给调用方）。
     */
    @Volatile
    private var lifecycleEpoch: Long = 0L

    /**
     * 当前活跃的下载订阅句柄（含 FFI scheduler 排队/auto deferred/下载中/等待收尾）；
     * [UniffiAttachmentDownload] 的 init 登记、run finally 移除。并发集合：run finally 不持 `ffiGate`。
     * `clearBackfillStateLocked` 会逐个 `cancel()` 本订阅（配合 core dispose/epoch 使旧会话结果失效）；
     * 它只是 UI 代次清理，**不再是调度/并发闸门**（调度在 FFI DownloadManager）。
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

    // I-01：warm 成功且非 stale 时通知已打开的聊天页重读 messagesLatest（替换旧窗口）。
    // host-only、不重放；发送方用 tryEmit，监听者慢也不阻塞 warm 调度。
    private val _warmStartResults = MutableSharedFlow<WarmStartOutcome>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val warmStartResults: Flow<WarmStartOutcome> = _warmStartResults.asSharedFlow()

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
                ffi = core
                clearBackfillStateLocked()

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
                        destroyCoreLocked(core)
                        clearBackfillStateLocked()
                        throw CoreException(CoreFailure.Internal("ffi-shutdown"))
                    }
                    startPumpLocked()
                    startRefreshLocked()
                    startSyncMaintenanceLocked()
                } catch (e: CancellationException) {
                    // 启动过程被取消：回滚半初始化状态，避免留下「ffi 非空但无事件泵」的客户端。
                    syncJob?.cancel()
                    syncJob = null
                    clearBackfillStateLocked()
                    ffi = null
                    destroyCoreLocked(core)
                    throw e
                }
            }
        }
    }

    override suspend fun stop() {
        // 阶段 1（不持 ffiGate）：先 cancel + join 后台 loop。worker 被取消后可能正处
        // reportSyncActionResult 的 NonCancellable 段、需要重新取得 ffiGate；若 stop 持门等 join 会
        // 永久自锁（旧缺陷）。这里先让 gate 空出来，join 完成后再进入阶段 2 持门 teardown。
        withContext(NonCancellable + dispatcher) {
            pumpJob?.cancel()
            refreshJob?.cancel()
            syncJob?.cancel()
            pumpJob?.join()
            refreshJob?.join()
            syncJob?.join()
            pumpJob = null
            refreshJob = null
            syncJob = null
        }
        ffiGate.withLock {
            // 收尾一旦开始就必须做完：调用方协程在 cancelAndJoin / emit 处被取消时，不能只清一半
            // 状态（旧缺陷：ffi 非 null + pumpJob null，随后 start() 在 ffi != null 短路不重建）。
            withContext(NonCancellable + dispatcher) {
                val core = ffi ?: return@withContext
                try {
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
                    destroyCoreLocked(core)
                    ffi = null
                    currentServerBaseUrl = normalizeServerUrl(prefs.serverBaseUrl)
                } finally {
                    if (ffi != null) {
                        // 防御：teardown 中途被异常（非正常取消）打断时，仍把状态收口为“可重建”，
                        // 不允许留下 ffi 非 null 但泵已 null 的半状态让 start() 幂等短路。
                        // 后台 loop 已在阶段 1 join；这里不再持门 cancelAndJoin（避免同类死锁）。
                        ffi = null
                        accountCache = null
                        resetRefreshStateLocked()
                        clearBackfillStateLocked()
                        _sessionState.value = SessionState.LoggedOut
                        _connectionPhase.value = ConnectionPhase.OFFLINE
                        runCatching { core.shutdown() }
                        destroyCoreLocked(core)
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
        applyLoginResultLocked(core, core.loginPassword(accountId, password))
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
            applyLoginResultLocked(core, core.autoLogin())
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
        applyAuthenticatedLocked(core, session)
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
        applyAuthenticatedLocked(core, session)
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

    override suspend fun updateProfile(nickname: String?, avatar: String?): AccountInfo =
        withFfi { core ->
            val updated = core.updateProfile(nickname, avatar).toBridge()
            // 资料更新不是登录/登出：不发 SessionStateChanged 事件，但当前账号的 StateFlow
            // 和事件泵重建 Authenticated 所用的 accountCache 必须立即换成服务端回填值。
            val current = _sessionState.value
            if (current is SessionState.Authenticated && current.account.accountId == updated.accountId) {
                accountCache = updated
                _sessionState.value = current.copy(account = updated)
            }
            updated
        }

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
            applyAuthenticatedLocked(core, session)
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

    override suspend fun refreshConversations(limit: Int): List<ConversationSummary> =
        withFfi { core -> core.refreshConversations(limit.toLimitUInt()).map { it.toBridge() } }

    override suspend fun hideConversation(conversationId: String, atMs: Long) {
        withFfi { core -> core.hideConversation(conversationId, atMs) }
    }

    override suspend fun unhideConversation(conversationId: String) {
        withFfi { core -> core.unhideConversation(conversationId) }
    }

    override suspend fun setConversationPinned(conversationId: String, pinned: Boolean, atMs: Long) {
        withFfi { core -> core.setConversationPinned(conversationId, pinned, atMs) }
    }

    override suspend fun setConversationMuted(conversationId: String, muted: Boolean) {
        withFfi { core -> core.setConversationMuted(conversationId, muted) }
    }

    /**
     * FFI19 A-2 无门只读 context：
     * - messageContextGate 串行 context；ffiGate 仅两段极短租约（捕获 handle/epoch + active++；finally active--）；
     * - 真正阻塞的 sync FFI 在 [contextDispatcher] 上执行，不占 ffiGate / Core 锁，事件泵/通知/普通命令不被阻塞；
     * - stop/restart/configure 的 contextEpoch++ 让旧结果作废；旧 core 在 active>0 时进入 retiredContextCores，
     *   等最后一条在飞 context 结束后再 destroy（不 UAF、不 double destroy）；
     * - AuthRequired 原样抛 CoreException(AuthRequired)：core 已 note_net_error 并发 AuthRequired 事件，
     *   这里**不**调用 applyAuthRequiredLocked 合成第二份事件；其它错误映射原样。
     */
    override suspend fun readMessageContext(
        conversationId: String,
        targetMessageId: String,
        targetSeq: Long,
        limit: Int,
    ): MessageContextWindow = messageContextGate.withLock {
        val lease = ffiGate.withLock {
            val core = ffi ?: throw CoreException(CoreFailure.NotReady("core 未启动"))
            activeContextReads += 1
            core to contextEpoch
        }
        try {
            val ffiWindow = try {
                withContext(contextDispatcher) {
                    lease.first.readMessageContext(
                        conversationId,
                        targetMessageId,
                        targetSeq,
                        limit.toLimitUInt(),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: FfiException) {
                val failure = e.toCoreFailure()
                // AuthRequired 是 core 已做 auth-loss 收口的真实错误（可能同时让 epoch 变化），保留原错误；
                // 其余在 epoch 已变（logout/换服/stop/restart）时按 stale → Cancelled 丢弃。
                if (failure !is CoreFailure.AuthRequired && lease.second != contextEpoch) {
                    throw CoreException(CoreFailure.Cancelled)
                }
                throw CoreException(failure)
            } catch (e: Throwable) {
                if (lease.second != contextEpoch) throw CoreException(CoreFailure.Cancelled)
                BridgeLog.warn("context", "read failed: ${e.javaClass.simpleName}")
                throw CoreException(CoreFailure.Internal("message-context"))
            }
            if (lease.second != contextEpoch) throw CoreException(CoreFailure.Cancelled)
            ffiWindow.toBridge()
        } finally {
            // cancel-safe cleanup：调用方可能已 cancel（quoteJumpJob.cancel / 清空 / 回最新 / AuthRequired 等）。
            // 若这里的 ffiGate.withLock 是可取消挂起，就会在等门时抛 CancellationException 并跳过
            // activeContextReads-- / retiredContextCores destroy → active 永久泄漏、旧 core 永不销毁。
            // withContext(NonCancellable) 保证租约归还与 retired core 清理一定完成（即使正等 ffiGate）。
            withContext(NonCancellable) {
                val retired = ffiGate.withLock {
                    activeContextReads -= 1
                    if (activeContextReads <= 0) {
                        val list = retiredContextCores.toList()
                        retiredContextCores.clear()
                        list
                    } else {
                        emptyList()
                    }
                }
                for (core in retired) {
                    runCatching { core.destroy() }.onFailure {
                        BridgeLog.warn("context", "retired destroy failed: ${it.javaClass.simpleName}")
                    }
                }
            }
        }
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

    override suspend fun pendingWarmStarts(): List<PendingWarm> =
        withFfi { core -> core.pendingWarmStarts().map { it.toBridge() } }

    /**
     * 手动 warm 旁路（诊断/旧测试）：不会通知 scheduler（设计 §5.5）。UI 正常路径走 scheduler action。
     * 只用 lifecycleEpoch 防止旧会话迟到成功通知到新会话。
     */
    override suspend fun warmStartConversation(conversationId: String): WarmStartOutcome {
        val epoch = lifecycleEpoch
        val outcome = withFfi { core -> core.warmStartConversation(conversationId).toBridge() }
        if (!outcome.stale && epoch == lifecycleEpoch) _warmStartResults.tryEmit(outcome)
        return outcome
    }

    override suspend fun loadOlderMessages(
        conversationId: String,
        beforeSeq: Long,
        limit: Int,
    ): OlderHistoryOutcome = withFfi { core ->
        core.loadOlderMessages(conversationId, beforeSeq, limit.toLimitUInt()).toBridge()
    }

    // ---- 自动 warm-start / backfill 统一调度（FFI17 core SyncMaintenanceScheduler）----

    /**
     * UI 优先级 hint → FFI17 scheduler.hint_warm_start；不保存任何 host 侧 hint/排序状态。
     * 仅用 FIFO channel 把调用按原顺序交给 maintenance worker（排序/去重/上限全在 core）。
     */
    override fun hintWarmStartConversation(conversationId: String, foreground: Boolean) {
        val id = conversationId.trim()
        if (id.isEmpty() && !foreground) return
        syncHintChannel.trySend(id to foreground)
        signalSyncMaintenance()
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

    // ---- 附件上传（FFI interface 14） ---------------------------------

    override suspend fun startAttachmentUploads(
        requests: List<AttachmentUploadRequest>,
    ): List<AttachmentUploadView> = withFfi { core ->
        core.startAttachmentUploads(requests.map { it.toFfi() }).map { it.toBridge() }
    }

    override suspend fun cancelAttachmentUpload(uploadId: Long) {
        withFfi { core -> core.cancelAttachmentUpload(uploadId.toULong()) }
    }

    override suspend fun releaseAttachmentUploadDrafts(
        conversationId: String,
        uploadIds: List<Long>,
    ) {
        withFfi { core ->
            core.releaseAttachmentUploadDrafts(conversationId, uploadIds.map { it.toULong() })
        }
    }

    override suspend fun retryAttachmentUpload(uploadId: Long): AttachmentUploadView = withFfi { core ->
        core.retryAttachmentUpload(uploadId.toULong()).toBridge()
    }

    override suspend fun sendTextWithAttachments(
        conversationId: String,
        text: String,
        clientMsgId: String,
        replyToMessageId: String?,
        attachments: List<AttachmentInfo>,
    ): Message = withFfi { core ->
        core.sendTextWithAttachments(
            conversationId = conversationId,
            text = text,
            clientMsgId = clientMsgId,
            replyToMessageId = replyToMessageId,
            attachments = attachments.map { it.toFfi() },
        ).toBridge()
    }

    override suspend fun attachmentLimits(): AttachmentLimits =
        withFfi { core -> core.attachmentLimits().toBridge() }

    override suspend fun refreshAttachmentLimits(): AttachmentLimits =
        withFfi { core -> core.refreshAttachmentLimits().toBridge() }

    override suspend fun attachmentUsage(): AttachmentUsage =
        withFfi { core -> core.attachmentUsage().toBridge() }

    override suspend fun refreshAttachmentUsage(): AttachmentUsage =
        withFfi { core -> core.refreshAttachmentUsage().toBridge() }

    // ---- 服务器附件清理（FFI interface 15） ----

    override suspend fun attachmentCleanupPreview(): AttachmentCleanupPreview =
        withFfi { core -> core.attachmentCleanupPreview().toBridge() }

    override suspend fun cleanupAttachments(scope: String): AttachmentCleanupResult =
        withFfi { core -> core.cleanupAttachments(scope).toBridge() }

    // ---- H2 / FFI18 NotificationGate ----

    override suspend fun notificationDispatch(
        input: NotificationGateInput,
        host: NotificationGateHost,
        nowMs: Long,
    ): NotificationGateAction = withFfi { core ->
        core.notificationDispatch(input, host, nowMs)
    }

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
        val handle = startAttachmentDownload(
            fileId = fileId,
            destPath = destPath,
            downloadClass = AttachmentDownloadClass.CHAT_ATTACH,
            origin = AttachmentDownloadOrigin.EXPLICIT,
        )
        val written = try {
            handle.awaitResult()
        } catch (e: CancellationException) {
            handle.cancel()
            throw e
        }
        // 旧 blocking wrapper 没有额外 decode/preview 阶段：成功拿到字节后立即 ack 再返回（释放 permit）。
        handle.ackProcessed()
        return written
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
    // 附件进度 / 取消（FFI interface 16 = interface 9 additive class/origin）
    // -----------------------------------------------------------------

    /**
     * 可读进度、可取消的附件下载订阅（FFI interface 16）：**不再有 Kotlin `downloadGate`**；
     * 调度/排队/单飞由 core FFI DownloadManager（attachment_download_scheduler）负责。
     *
     * - 调用立即返回订阅句柄；后台任务依次：取消早到检查 → 代次核对 → `startAttachmentDownloadWithClass`
     *   → `Dispatchers.IO` 上阻塞 `waitResult()` → 代次核对/成功收尾；
     * - [downloadClass]/[origin] 原样交给 FFI：自动可见图片 = INTERACTIVE + AUTO_PREFETCH；
     *   点击 Preview/下载/保存/重试 = EXPLICIT。同 key 多个订阅各得一个句柄，共享一次 transfer；
     * - [AttachmentDownload.progress] 读 FFI 快照；成功收尾把 `received` 校准为 waitResult 字节数；
     * - 取消早到/代次变化 → 不触 FFI，`awaitResult` 抛 [CoreFailure.Cancelled]；
     *   已开始后 `cancel()` 只取消本订阅（FG scheduler 最后一个订阅者才中止 transfer），
     *   `waitResult()` 返回 Cancelled 后正常收口；
     * - 显式 QueueFull / auto-候选溢出的 Backpressure 由 FFI 抛出并经 [settleDownloadFailure] 映射给调用方；
     *   auto deferred 不抛错（FFI 返回挂起句柄）；
     * - 失败收尾复用 [settleDownloadFailure]（401 仅代次未变时走既有认证失效；陈旧 → Cancelled）；
     * - 无论成功/失败/取消都销毁 FFI 句柄，不遗留后台 task。
     */
    override suspend fun startAttachmentDownload(
        fileId: String,
        destPath: String,
        downloadClass: AttachmentDownloadClass,
        origin: AttachmentDownloadOrigin,
    ): AttachmentDownload {
        val start = ffiGate.withLock {
            DownloadStart(
                core = ffi ?: throw CoreException(CoreFailure.NotReady("core 未启动")),
                epoch = lifecycleEpoch,
            )
        }
        return UniffiAttachmentDownload(start, fileId, destPath, downloadClass, origin)
    }

    /**
     * [startAttachmentDownload] 的句柄实现：`task` 是唯一后台任务，最终值经 [result] 交给任意多个
     * [awaitResult] 调用方；[progress]/[cancel] 可在任意线程调用。
     */
    private inner class UniffiAttachmentDownload(
        private val start: DownloadStart,
        private val fileId: String,
        private val destPath: String,
        private val downloadClass: AttachmentDownloadClass,
        private val origin: AttachmentDownloadOrigin,
    ) : AttachmentDownload {
        private val lock = Any()
        private val result = CompletableDeferred<Long>()
        private val cancelSignal = CompletableDeferred<Unit>()

        // 以下状态只在 lock 内读写；latestProgress 的 data class 引用赋值是原子的。
        private var cancelRequested = false
        private var ffiHandle: FfiAttachmentDownloadHandle? = null
        private var finished = false
        private var succeeded = false
        private var acked = false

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
                if (!finished) ffiHandle?.cancel()
            }
        }

        override suspend fun awaitResult(): Long = result.await()

        /**
         * FFI16：成功订阅的宿主处理（decode/preview/fanout/保存）完成后再 ack；最后一个订阅者 ack 才释放 permit。
         * 成功时保留 FFI handle 到 ack（或 drop 兜底）；ack 后立刻 destroy。失败/取消不 ack。
         */
        override fun ackProcessed() {
            var toDestroy: FfiAttachmentDownloadHandle? = null
            synchronized(lock) {
                if (acked) return
                acked = true
                val handle = ffiHandle ?: return
                try {
                    handle.ackProcessed()
                } catch (e: RuntimeException) {
                    BridgeLog.warn("client", "download ackProcessed failed: ${e.javaClass.simpleName}")
                }
                if (finished) {
                    ffiHandle = null
                    toDestroy = handle
                }
            }
            destroyFfiDownloadHandle(toDestroy)
        }

        private fun destroyFfiDownloadHandle(handle: FfiAttachmentDownloadHandle?) {
            if (handle == null) return
            try {
                handle.destroy()
            } catch (e: RuntimeException) {
                BridgeLog.warn("client", "download handle destroy failed: ${e.javaClass.simpleName}")
            }
        }

        private suspend fun run() {
            var handle: FfiAttachmentDownloadHandle? = null
            try {
                // 取消先到 → 不触 FFI。调度队列由 core FFI DownloadManager 持有（不再有 Kotlin downloadGate）。
                if (cancelSignal.isCompleted) throw CoreException(CoreFailure.Cancelled)
                // 代次核对与 FFI start 必须同持 `ffiGate`：否则间隙内登出+重登会让旧任务用新
                // 会话 token 启动下载。start 只做 scheduler subscribe/auto deferred 入队并立即返回句柄。
                val started = try {
                    ffiGate.withLock {
                        if (ffi !== start.core || lifecycleEpoch != start.epoch) {
                            throw CoreException(CoreFailure.Cancelled)
                        }
                        start.core.startAttachmentDownloadWithClass(
                            fileId = fileId,
                            destPath = destPath,
                            downloadClass = downloadClass.toFfi(),
                            downloadOrigin = origin.toFfi(),
                        )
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
                    // 成功时保留 ffiHandle 等宿主 ackProcessed；失败/取消才在 finally 立即 destroy。
                    finished = true
                    succeeded = true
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
                val destroyNow = synchronized(lock) {
                    finished = true
                    // 成功且尚未 ack → 保留 handle 等 ackProcessed；失败/取消或已 ack → 现在 destroy。
                    if (succeeded && !acked) null else ffiHandle.also { ffiHandle = null }
                }
                destroyFfiDownloadHandle(destroyNow)
                activeDownloads.remove(this)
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
        avatar: String?,
        visibility: String?,
    ): AgentSummary = withFfi { core -> core.updateAgent(agentId, name, avatar, visibility).toBridge() }

    override suspend fun deleteAgent(agentId: String) {
        // M4 §3.2：仅软删 agent；不改本地会话/消息、不发事件；调用方刷新 agents()/会话显示。
        withFfi { core -> core.deleteAgent(agentId) }
    }

    override suspend fun ensureDmAgentConversation(agentId: String): String =
        withFfi { core -> core.ensureDmAgentConversation(agentId) }

    // ---- 群聊一期（FFI interface 13；权限/校验由 server/core）----

    override suspend fun createGroup(
        name: String,
        agentIds: List<String>,
        settings: GroupSettingsPatch?,
    ): ConversationSummary = withFfi { core ->
        core.createGroup(name, agentIds, settings?.toFfi()).toBridge()
    }

    override suspend fun renameGroup(groupId: String, name: String): ConversationSummary =
        withFfi { core -> core.renameGroup(groupId, name).toBridge() }

    override suspend fun updateGroupSettings(groupId: String, patch: GroupSettingsPatch): GroupSettings =
        withFfi { core -> core.updateGroupSettings(groupId, patch.toFfi()).toBridge() }

    override suspend fun addGroupAgent(groupId: String, agentId: String): ConversationSummary =
        withFfi { core -> core.addGroupAgent(groupId, agentId).toBridge() }

    override suspend fun removeGroupMember(
        groupId: String,
        memberKind: String,
        memberId: String,
    ): ConversationSummary = withFfi { core ->
        core.removeGroupMember(groupId, memberKind, memberId).toBridge()
    }

    override suspend fun dissolveGroup(groupId: String) {
        withFfi { core -> core.dissolveGroup(groupId) }
    }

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

    /**
     * H1/R6 登录成功唯一共享入口（loginPassword/autoLogin/register/recover/completeDeviceEnrollment）。
     * 顺序：clear(reset) → session/event → refresh → fresh pendingWarmStarts → update candidates →
     * on_trigger(AuthSucceeded) → （若当前已 Online 紧接 on_trigger(Online)）→ wake worker。
     * **AuthSucceeded 之后绝不 reset**（避免把刚设的 online/trigger 清掉）。
     */
    private suspend fun applyAuthenticatedLocked(core: FfiCoreHandle, session: AuthSession) {
        // 唯一 login reset：清旧 scheduler/信号/旧下载代次；之后 fresh 读 candidates。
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
        refreshWarmCandidatesLocked(core)
        try {
            core.syncSchedulerOnTrigger(SyncSchedulerTrigger.AUTH_SUCCEEDED)
            if (_connectionPhase.value.isOnline) {
                core.syncSchedulerOnTrigger(SyncSchedulerTrigger.ONLINE)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FfiException) {
            BridgeLog.warn("sync", "auth trigger failed: ${e.toCoreFailure().code}")
        } catch (e: Throwable) {
            BridgeLog.warn("sync", "auth trigger failed: ${e.javaClass.simpleName}")
        }
        wakeSyncMaintenanceLocked()
    }

    private suspend fun applyLoginResultLocked(core: FfiCoreHandle, result: FfiLoginResult): LoginResult = when (result) {
        is FfiLoginResult.Authenticated -> {
            val session = result.session.toBridge()
            applyAuthenticatedLocked(core, session)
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
                                syncJob?.cancel()
                                syncJob = null
                                clearBackfillStateLocked()
                                ffi = null
                                destroyCoreLocked(core)
                                // FFI-03：必须先于释放 ffiGate 清掉 pumpJob。本协程尚未 return（isActive 仍 true），
                                // 并发的 start() 若只看 isActive 会误以为旧泵仍可用，新 core 就永远没有 pollEvents。
                                pumpJob = null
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
                            syncJob?.cancel()
                            syncJob = null
                            clearBackfillStateLocked()
                            ffi = null
                            destroyCoreLocked(core)
                            // FFI-03：同 poll 错误分支；清引用须在释放 ffiGate 前，防止并发 start() 被
                            // 旧 pumpJob.isActive 挡住而新 core 没有 pollEvents。
                            pumpJob = null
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
                        // I-02：core 可在一次空 poll 内静默把会话标 warm_pending（30s reconcile /
                        // apply BackfillNeeded 转 pending）而不 emit Event；空批后补发一次 host scan，
                        // 否则 pending 可能永远无人执行。信号合并（channel cap=1），无 pending 时只是一次
                        // 本地 pendingWarmStarts 读；真正 FFI warm 仍在 dispatcher worker 上。
                        wakeSyncMaintenanceLocked()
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
                            // H1/FFI17：refresh 成功是统一 trigger（deferred promote 由 scheduler 处理）；
                            // candidates 由 worker 下一轮 next 前 fresh 刷新。
                            if (refreshed && _sessionState.value is SessionState.Authenticated) {
                                // 普通 trigger 顺序：fresh candidates → update → on_trigger → wake。
                                refreshWarmCandidatesLocked(core)
                                try {
                                    core.syncSchedulerOnTrigger(SyncSchedulerTrigger.REFRESH_SUCCEEDED)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: FfiException) {
                                    BridgeLog.warn("sync", "refresh trigger failed: ${e.toCoreFailure().code}")
                                } catch (e: Throwable) {
                                    BridgeLog.warn("sync", "refresh trigger failed: ${e.javaClass.simpleName}")
                                }
                                wakeSyncMaintenanceLocked()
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
    // H1 / FFI17: SyncMaintenanceScheduler host adapter
    // =====================================================================
    // 策略/队列/合并/轮次/重试/退避/defer/优先级/warm terminal/online gate 全部在 core FFI17。
    // 这里只有一个 worker：refresh pending candidates → next(now) → 执行 action → report → 循环或等 wake。

    private sealed interface SyncActionResult {
        data class Backfill(val result: BackfillResult) : SyncActionResult
        data class Warm(val outcome: WarmStartOutcome) : SyncActionResult
        data class Failure(val failure: CoreFailure) : SyncActionResult
        data object Cancelled : SyncActionResult

        /** poll 之后 lifecycleEpoch/reset 或 worker job 已失效：不得再调 core，也不 report（scheduler 已 reset）。 */
        data object Stale : SyncActionResult
    }

    private data class SyncMaintenanceRound(val executed: Boolean, val wakeAtMs: Long?)

    private data class SyncPollSnapshot(val poll: SyncSchedulerPoll, val lifecycleEpoch: Long)

    /**
     * 会话生命周期切换（start/stop/configure/wipe/logout/AuthRequired/登录成功共享入口）的统一点：
     * FFI17 `sync_scheduler_reset()` + 清 signal + lifecycleEpoch++/取消旧下载。
     * 仅在登录成功共享入口的开头调用一次，AuthSucceeded 之后不会再 reset。
     */
    private fun clearBackfillStateLocked() {
        ffi?.let { core ->
            try {
                core.syncSchedulerReset()
            } catch (e: FfiException) {
                BridgeLog.warn("sync", "scheduler reset failed: ${e.toCoreFailure().code}")
            } catch (e: Throwable) {
                BridgeLog.warn("sync", "scheduler reset failed: ${e.javaClass.simpleName}")
            }
        }
        while (syncSignal.tryReceive().isSuccess) {
            // 丢弃旧会话的唤醒；新的 trigger/login 会再 signal。
        }
        while (syncHintChannel.tryReceive().isSuccess) {
            // 旧会话的 hints 一并丢弃（scheduler reset 已清 hints）。
        }
        lifecycleEpoch += 1
        // FFI19 A-2：会话生命周期变化（start/login/logout/wipe/configure/stop/AuthRequired）令在飞 context 结果失效。
        contextEpoch += 1
        for (download in activeDownloads.toList()) download.cancel()
    }

    /**
     * 仅在 ffiGate 内调用：销毁当前 FfiCore，或当有 context 无门 IO 尚在飞时延迟到 [activeContextReads]==0
     * （由 readMessageContext 的 finally 统一 destroy）。避免 stop/restart 立即 destroy 导致旧 context 调用 UAF。
     */
    private fun destroyCoreLocked(core: FfiCoreHandle) {
        if (activeContextReads > 0) {
            retiredContextCores += core
            return
        }
        runCatching { core.destroy() }.onFailure {
            BridgeLog.warn("client", "destroy failed: ${it.javaClass.simpleName}")
        }
    }

    private fun signalSyncMaintenance() {
        syncSignal.trySend(Unit)
    }

    private fun wakeSyncMaintenanceLocked() {
        syncSignal.trySend(Unit)
    }

    /** 在 ffiGate 内按调用顺序转发全部待发 hints（离线/未认证也可送达 core，由 core 保存）。 */
    private fun drainSyncHintsLocked(core: FfiCoreHandle) {
        while (true) {
            val hint = syncHintChannel.tryReceive().getOrNull() ?: break
            try {
                core.syncSchedulerHintWarmStart(hint.first, hint.second)
            } catch (e: FfiException) {
                BridgeLog.warn("sync", "hint_warm_start failed: ${e.toCoreFailure().code}")
            } catch (e: Throwable) {
                BridgeLog.warn("sync", "hint_warm_start failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** worker 收到 wake 后先 drain hints（即使 offline/未认证）；有 ffi 才转发。 */
    private suspend fun drainSyncHints() {
        if (syncHintChannel.isEmpty) return
        try {
            ffiGate.withLock {
                withContext(dispatcher) {
                    val core = ffi
                    if (core != null) drainSyncHintsLocked(core)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            BridgeLog.warn("sync", "hint drain failed: ${e.javaClass.simpleName}")
        }
    }

    /** host 只在本机已认证且在线的窗口消费 next/wake/action；离线不调用 next。 */
    private fun canConsumeSyncScheduler(): Boolean =
        ffi != null && _sessionState.value is SessionState.Authenticated && _connectionPhase.value.isOnline

    /** 重新读取 core 的 pendingWarmStarts 并完整替换 scheduler candidates（失败保留旧状态，不用旧快照伪造）。 */
    private suspend fun refreshWarmCandidatesLocked(core: FfiCoreHandle): Boolean = try {
        val pending = core.pendingWarmStarts().map { it.toBridge() }
        core.syncSchedulerUpdateWarmCandidates(pending)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: FfiException) {
        BridgeLog.warn("sync", "pendingWarmStarts failed: ${e.toCoreFailure().code}")
        false
    } catch (e: Throwable) {
        BridgeLog.warn("sync", "pendingWarmStarts failed: ${e.javaClass.simpleName}")
        false
    }

    private fun syncSchedulerOnTriggerLocked(core: FfiCoreHandle, trigger: SyncSchedulerTrigger) {
        try {
            core.syncSchedulerOnTrigger(trigger)
        } catch (e: CancellationException) {
            throw e
        } catch (e: FfiException) {
            BridgeLog.warn("sync", "scheduler trigger failed: ${e.toCoreFailure().code}")
        } catch (e: Throwable) {
            BridgeLog.warn("sync", "scheduler trigger failed: ${e.javaClass.simpleName}")
        }
    }

    private fun startSyncMaintenanceLocked() {
        if (syncJob?.isActive == true) return
        syncJob = scope.launch(dispatcher) { syncMaintenanceLoop() }
    }

    /** 单 worker：阻塞等 signal；一次 wake 后连续消费可立即执行的 action，直到无 action 并设置 wake timer。 */
    private suspend fun syncMaintenanceLoop() {
        var waitForSignal = true
        while (currentCoroutineContext().isActive) {
            if (waitForSignal) {
                syncSignal.receiveCatching().getOrNull() ?: break
            }
            waitForSignal = true
            // hint 是独立于 next online gate 的输入：先按 FIFO 转发，再决定是否消费 next。
            drainSyncHints()
            var wakeAt: Long? = null
            while (currentCoroutineContext().isActive) {
                if (!canConsumeSyncScheduler()) {
                    wakeAt = null
                    break
                }
                val round = runSyncMaintenancePass()
                if (round.executed) continue
                wakeAt = round.wakeAtMs
                break
            }
            if (!currentCoroutineContext().isActive) break
            if (wakeAt == null || !canConsumeSyncScheduler()) continue
            // wake_at 是 host 单调毫秒绝对时刻；可被新 trigger 提前打断。离线/未认证不消费 timer。
            val waitMs = (wakeAt - monotonicMs()).coerceAtLeast(0L)
            val signaled = if (waitMs == 0L) {
                false
            } else {
                select<Boolean> {
                    syncSignal.onReceive { true }
                    onTimeout(waitMs) { false }
                }
            }
            // 无论 timeout（timer 到点）还是 select 消费了一个 signal，都已经获得立即处理机会：
            // 必须直接复用该机会重新 next，不能 signaled=true 时又回 receive 等下一个信号
            // （否则 report 的 pending self-wake 会吞掉 timer，timer-only 永不触发）。
            waitForSignal = false
        }
    }

    /**
     * 一轮：每次先 fresh 读 pendingWarmStarts → update candidates → next(now)。有 action 执行后 report，
     * 返回 executed=true 让外层继续（report 后再次 refresh candidates 再 next）；无 action 返回 wakeAt。
     */
    private suspend fun runSyncMaintenancePass(): SyncMaintenanceRound {
        if (!canConsumeSyncScheduler()) return SyncMaintenanceRound(false, null)
        val snapshot = try {
            ffiGate.withLock {
                withContext(dispatcher) {
                    val core = ffi ?: return@withContext SyncPollSnapshot(SyncSchedulerPoll(), lifecycleEpoch)
                    // action 执行期间到达的 hint 在下一轮 next 前按 FIFO 先转发（优先级仍由 core 决定）。
                    drainSyncHintsLocked(core)
                    if (!canConsumeSyncScheduler()) {
                        return@withContext SyncPollSnapshot(SyncSchedulerPoll(), lifecycleEpoch)
                    }
                    refreshWarmCandidatesLocked(core)
                    val poll = core.syncSchedulerNext(monotonicMs())
                    // 与 next 同一 ffiGate 临界区捕获生命周期代次，供 execute/report 复核。
                    SyncPollSnapshot(poll, lifecycleEpoch)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FfiException) {
            BridgeLog.warn("sync", "scheduler next failed: ${e.toCoreFailure().code}")
            return SyncMaintenanceRound(false, null)
        } catch (e: Throwable) {
            BridgeLog.warn("sync", "scheduler next failed: ${e.javaClass.simpleName}")
            return SyncMaintenanceRound(false, null)
        }
        val poll = snapshot.poll
        val action = poll.action ?: return SyncMaintenanceRound(false, poll.wakeAtMs)
        val workerJob = currentCoroutineContext()[Job]
        // test seam：确定性构造 poll→reset→execute 窗口（正常 null）。
        syncActionPolledForTest?.invoke(action)
        val result = executeSyncAction(action, snapshot.lifecycleEpoch, workerJob)
        if (result is SyncActionResult.Stale) {
            // reset/job 换代的旧 action：不调 core、不 report；由新代次/下一 wake 继续。
            return SyncMaintenanceRound(false, null)
        }
        reportSyncActionResult(action, result, snapshot.lifecycleEpoch, workerJob)
        return SyncMaintenanceRound(true, null)
    }

    /**
     * action executor：唯一自动调用旧 backfillConversation/warmStartConversation 的地方。
     * 不经过 withFfi 的 AuthRequired 自动状态收尾（要在 report 得到 AuthRequired effect 后统一走 auth 路径）。
     * 取消/失败一律包装成 result，由 report 的 NonCancellable 段收尾，保证活动 job 不被丢下。
     */
    private suspend fun executeSyncAction(
        action: SyncSchedulerAction,
        pollEpoch: Long,
        workerJob: Job?,
    ): SyncActionResult {
        return try {
            ffiGate.withLock {
                withContext(dispatcher) {
                    val core = ffi ?: return@withContext SyncActionResult.Stale
                    // gate 内、调用 core 前复核：poll 之后可能已有 login/logout/wipe/configure/AuthRequired/stop
                    // reset 了 scheduler（lifecycleEpoch++）或换掉 worker job。旧 action 绝不发 core 调用。
                    // 注意：withContext 的 currentCoroutineContext()[Job] 可能是其内部 Job，不能用来比 workerJob；
                    // 这里用 host 的 syncJob 字段身份 + lifecycleEpoch 复核。
                    if (workerJob == null || lifecycleEpoch != pollEpoch || syncJob !== workerJob) {
                        return@withContext SyncActionResult.Stale
                    }
                    if (!currentCoroutineContext().isActive) {
                        return@withContext SyncActionResult.Cancelled
                    }
                    if (!canConsumeSyncScheduler()) {
                        // 同代但 online/auth gate 在窗口内关闭：不执行旧 action；用 NotReady 事实释放 active
                        // （backfill 静默 deferred / warm NotReady timer；Online 后 trigger 恢复）。
                        return@withContext SyncActionResult.Failure(
                            CoreFailure.NotReady("scheduler gate closed before action"),
                        )
                    }
                    val outcome = try {
                        when (action.kind) {
                            SyncSchedulerKind.BACKFILL -> SyncActionResult.Backfill(
                                core.backfillConversation(
                                    action.conversationId,
                                    action.afterSeq,
                                    action.untilSeq,
                                    action.limit.coerceAtLeast(0).toUInt(),
                                ),
                            )
                            SyncSchedulerKind.WARM_START -> SyncActionResult.Warm(
                                core.warmStartConversation(action.conversationId).toBridge(),
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: FfiException) {
                        val failure = e.toCoreFailure()
                        // EX-2：Local(CRYPTO) 仍只禁用 auto-login（不登出/不 wipe/AuthRequired）；
                        // scheduler 只拿到 OTHER facts，不负责此 host 持久化副作用。
                        disableAutoLoginOnLocalCrypto(failure)
                        SyncActionResult.Failure(failure)
                    } catch (e: CoreException) {
                        disableAutoLoginOnLocalCrypto(e.failure)
                        SyncActionResult.Failure(e.failure)
                    } catch (e: Throwable) {
                        BridgeLog.warn("sync", "action execution failed: ${e.javaClass.simpleName}")
                        SyncActionResult.Failure(CoreFailure.Internal("sync-action"))
                    }
                    // core 返回后再次复核（防御 call 返回边界的 reset/job 换代）：失效则与成功一样丢弃，不 report。
                    if (lifecycleEpoch != pollEpoch || syncJob !== workerJob) {
                        SyncActionResult.Stale
                    } else {
                        outcome
                    }
                }
            }
        } catch (e: CancellationException) {
            SyncActionResult.Cancelled
        }
    }

    /** report（nowMs = action 返回后当前单调时间；取消也用 NonCancellable 完成）；effects→UI/auth，随后 refresh candidates。 */
    private suspend fun reportSyncActionResult(
        action: SyncSchedulerAction,
        result: SyncActionResult,
        pollEpoch: Long,
        workerJob: Job?,
    ) {
        // 必须在进入 NonCancellable 之前取「调用 report 的 worker job」；NonCancellable 内 Job 元素是 NonCancellable，
        // 不能拿它和 workerJob 比较（否则所有 report 都会被误判 stale）。
        val reportingJob = currentCoroutineContext()[Job]
        withContext(NonCancellable) {
            // test seam：在 NonCancellable 段、取 ffiGate 之前（确定性复现旧 stop 持门等 join 死锁）。
            syncReportBeforeGateForTest?.invoke()
            try {
                ffiGate.withLock {
                    withContext(dispatcher) {
                        val core = ffi ?: return@withContext
                        // 若 action 返回后、report 取 gate 前发生 reset/login/logout 换代：旧 report 不得生效。
                        if (workerJob == null || lifecycleEpoch != pollEpoch ||
                            syncJob !== workerJob || reportingJob !== workerJob
                        ) {
                            return@withContext
                        }
                        val now = monotonicMs()
                        val effects = when (result) {
                            is SyncActionResult.Backfill -> core.syncSchedulerReportBackfill(
                                action.jobId,
                                now,
                                result.result,
                            )
                            is SyncActionResult.Warm -> core.syncSchedulerReportWarm(
                                action.jobId,
                                now,
                                result.outcome,
                            )
                            is SyncActionResult.Failure -> when (action.kind) {
                                SyncSchedulerKind.BACKFILL -> core.syncSchedulerReportBackfillError(
                                    action.jobId,
                                    now,
                                    result.failure.toSyncFailureFacts(),
                                )
                                SyncSchedulerKind.WARM_START -> core.syncSchedulerReportWarmError(
                                    action.jobId,
                                    now,
                                    result.failure.toSyncFailureFacts(),
                                )
                            }
                            SyncActionResult.Cancelled -> when (action.kind) {
                                SyncSchedulerKind.BACKFILL -> core.syncSchedulerReportBackfillError(
                                    action.jobId,
                                    now,
                                    CoreFailure.Cancelled.toSyncFailureFacts(),
                                )
                                SyncSchedulerKind.WARM_START -> core.syncSchedulerReportWarmError(
                                    action.jobId,
                                    now,
                                    CoreFailure.Cancelled.toSyncFailureFacts(),
                                )
                            }
                            SyncActionResult.Stale -> return@withContext
                        }
                        emitSyncEffects(
                            effects = effects,
                            warmOutcome = (result as? SyncActionResult.Warm)?.outcome,
                            authFailure = (result as? SyncActionResult.Failure)?.failure,
                        )
                        // report 后立即刷新 candidates（即使后面 next 会再刷新一次）；不把 report 前旧快照回填。
                        if (_sessionState.value is SessionState.Authenticated) {
                            refreshWarmCandidatesLocked(core)
                        }
                        wakeSyncMaintenanceLocked()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: FfiException) {
                BridgeLog.warn("sync", "scheduler report failed: ${e.toCoreFailure().code}")
            } catch (e: Throwable) {
                BridgeLog.warn("sync", "scheduler report failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private suspend fun emitSyncEffects(
        effects: List<SyncSchedulerEffect>,
        warmOutcome: WarmStartOutcome?,
        authFailure: CoreFailure?,
    ) {
        for (effect in effects) {
            when (effect) {
                is SyncSchedulerEffect.BackfillCompleted -> Unit
                is SyncSchedulerEffect.BackfillDeferred -> when (effect.reason) {
                    SyncBackfillDeferReason.RETRY_EXHAUSTED ->
                        emitBackfillError("retry_exhausted:${effect.code ?: "unknown"}")
                    SyncBackfillDeferReason.INCOMPLETE,
                    SyncBackfillDeferReason.NO_PROGRESS -> emitBackfillError("incomplete")
                    SyncBackfillDeferReason.NOT_READY,
                    SyncBackfillDeferReason.CANCELLED -> Unit
                }
                is SyncSchedulerEffect.BackfillFailed -> {
                    val fallback = if (effect.reason == SyncBackfillFailReason.NOT_FOUND) "not_found" else "fatal"
                    emitBackfillError("failed:${effect.code ?: fallback}")
                }
                is SyncSchedulerEffect.WarmCompleted -> {
                    val outcome = warmOutcome?.takeIf {
                        !it.stale && it.conversationId == effect.conversationId
                    } ?: WarmStartOutcome(
                        conversationId = effect.conversationId,
                        fetched = effect.fetched,
                        applied = effect.applied,
                        headSeq = null,
                        lastSeq = effect.lastSeq,
                        recvSeq = 0L,
                        syncedSeq = 0L,
                        localFloorSeq = 0L,
                        stale = false,
                    )
                    _warmStartResults.tryEmit(outcome)
                }
                is SyncSchedulerEffect.WarmStale -> BridgeLog.warn(
                    "warm",
                    "stale conversation=${effect.conversationId} generation=${effect.generation}",
                )
                is SyncSchedulerEffect.WarmFailed -> BridgeLog.warn(
                    "warm",
                    "transient failed conversation=${effect.conversationId} " +
                        "gen=${effect.generation} attempt=${effect.attempt} retry=${effect.retryAfterMs}ms code=${effect.code}",
                )
                is SyncSchedulerEffect.WarmTerminal -> BridgeLog.warn(
                    "warm",
                    "terminal conversation=${effect.conversationId} gen=${effect.generation} code=${effect.code}",
                )
                is SyncSchedulerEffect.AuthRequired -> {
                    val reason = when (authFailure) {
                        is CoreFailure.AuthRequired -> authFailure.reason
                        null -> "auth_required"
                        else -> authFailure.code
                    }
                    applyAuthRequiredLocked(reason)
                }
            }
        }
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
                                    if (collectBackfill) {
                                        // 事件路径只刷新 candidates + wake；reset/AuthSucceeded 由登录成功共享入口负责。
                                        refreshWarmCandidatesLocked(core)
                                        wakeSyncMaintenanceLocked()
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

                    // FFI19：pref 事件只做即时增量；顺序由 core 保证在本批 ConversationsChanged 之前。
                    // 不 Reset、不清 H2 gate 去重/节流；不刷新 touched（下一条 ConversationsChanged 才重查快照）。
                    is FfiEvent.ConversationPreferenceChanged -> {
                        _events.emit(
                            CoreEvent.ConversationPreferenceChanged(
                                conversationId = event.conversationId,
                                pinnedAt = event.pinnedAt,
                                muted = event.muted,
                            ),
                        )
                    }

                    is FfiEvent.ConversationsChanged -> {
                        val count = event.count.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                        _events.emit(CoreEvent.ConversationsChanged(count))
                        // 结构变更/warm 成功后的 ConversationsChanged 都是重新读 pending 的触发点。
                        if (collectBackfill) {
                            refreshWarmCandidatesLocked(core)
                            wakeSyncMaintenanceLocked()
                        }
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
                            if (collectBackfill) {
                                // 普通 trigger 顺序：fresh candidates → update → on_trigger → signal。
                                refreshWarmCandidatesLocked(core)
                                syncSchedulerOnTriggerLocked(core, SyncSchedulerTrigger.ONLINE)
                                wakeSyncMaintenanceLocked()
                            }
                        } else if (collectBackfill && !phase.isOnline) {
                            // 离线/终端：只关 scheduler online gate；不清 queue/deferred，不 promote。
                            syncSchedulerOnTriggerLocked(core, SyncSchedulerTrigger.OFFLINE)
                        }
                    }

                    is FfiEvent.SyncStateChanged -> {
                        if (_sessionState.value is SessionState.Authenticated) {
                            refreshRequested = true
                            if (collectBackfill) {
                                refreshWarmCandidatesLocked(core)
                                syncSchedulerOnTriggerLocked(core, SyncSchedulerTrigger.SYNC_STATE_CHANGED)
                                wakeSyncMaintenanceLocked()
                            }
                        }
                    }

                    is FfiEvent.BackfillNeeded -> {
                        if (collectBackfill) {
                            // 不再有 host queue/merge：仅把 gap 交给 FFI17 scheduler；
                            // worker 会在下一次 next 前 refresh candidates 并取 action。
                            core.syncSchedulerEnqueueBackfill(
                                event.conversationId,
                                event.afterSeq,
                                event.untilSeq,
                            )
                            wakeSyncMaintenanceLocked()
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

                    is FfiEvent.AttachmentUploadUpdated -> {
                        _events.emit(CoreEvent.AttachmentUploadUpdated(event.upload.toBridge()))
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
        // H4：同批末尾再发一次 ConversationsChanged，强制 ConversationsViewModel 重新取 core 完整
        // canonical 有序快照（pinned_at/lastMessageAt/hidden 变化的顺序只能由 core 给）；host 不重排。
        if (touched.isNotEmpty() && _sessionState.value is SessionState.Authenticated) {
            try {
                val byId = core.conversations(200u).associateBy { it.conversationId }
                var emittedConversationChanges = 0
                for (conversationId in touched) {
                    val summary = byId[conversationId] ?: continue
                    _events.emit(CoreEvent.ConversationChanged(summary.toBridge()))
                    emittedConversationChanges += 1
                }
                if (emittedConversationChanges > 0) {
                    _events.emit(CoreEvent.ConversationsChanged(byId.size))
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
