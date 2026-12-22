package com.pod.app.bridge

import com.pod.core.FfiAccountInfo
import com.pod.core.FfiAgentSummary
import com.pod.core.FfiAttachmentInfo
import com.pod.core.FfiAttachmentProgress
import com.pod.core.FfiAuthSession
import com.pod.core.FfiConversationMember
import com.pod.core.FfiConversationSummary
import com.pod.core.FfiGroupSettings
import com.pod.core.FfiGroupSettingsPatch
import com.pod.core.FfiCoreConfig
import com.pod.core.FfiDeviceInfo
import com.pod.core.FfiDownloadClass
import com.pod.core.FfiDownloadOrigin
import com.pod.core.FfiEvent
import com.pod.core.FfiKeyStore
import com.pod.core.FfiLoginResult
import com.pod.core.FfiMemberRef
import com.pod.core.FfiContextMessage
import com.pod.core.FfiMessage
import com.pod.core.FfiMessageContextWindow
import com.pod.core.FfiMessagePage
import com.pod.core.FfiMessageSender
import com.pod.core.FfiMoment
import com.pod.core.FfiMomentAuthor
import com.pod.core.FfiMomentPage
import com.pod.core.FfiNewDeviceEnrollment
import com.pod.core.FfiOlderHistoryOutcome
import com.pod.core.FfiPendingRequest
import com.pod.core.FfiPendingWarm
import com.pod.core.FfiWarmStartOutcome
import com.pod.core.FfiSecretStore
import com.pod.core.FfiSessionState
import com.pod.core.FfiStoredIdentity
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 纯 JVM 测试用 [FfiGateway]/[FfiCoreHandle]（不加载 native）。
 *
 * 行为尽量贴近 ffi-contract 的关键副作用：
 * - `startWithStores`：记录 config/stores，入队 `SessionStarted`；若 `serverBaseUrl` 非空则模拟
 *   auto-configure 入队 `SessionStateChanged(LoggedOut)`；
 * - `configureServer`：入队 `LoggedOut`（`emitConfigureLoggedOut=true`）；
 * - 认证成功：入队 `SessionStateChanged(Authenticated)`（`emitSessionEventsOnAuth=true`）；
 * - `logout`：本地登出完成 → 入队 `LoggedOut`（即使设置了 `logoutFailure`）；
 * - `wipe`：清空旧事件队列 → 入队 `LoggedOut` + `ConversationsChanged(0)`；
 * - `shutdown`：入队 `Shutdown`（幂等）。
 *
 * 其余方法返回可脚本化结果，并记录调用序列（`gateway.calls` / 各 `*Calls`）。
 */
class FakeFfiGateway : FfiGateway {
    val calls = CopyOnWriteArrayList<String>()

    var config: FfiCoreConfig? = null
    var keyStore: FfiKeyStore? = null
    var secretStore: FfiSecretStore? = null
    var startFailure: Throwable? = null
    var startSnapshotFailure: Throwable? = null

    /** 是否模拟 `startWithStores` 对非空 URL 的 best-effort configure（入队 LoggedOut）。 */
    var autoConfigureOnStart: Boolean = true

    /** 测试用：`startWithStores` 时追加到事件队列（如 `BackfillNeeded`，测 start drain 忽略语义）。 */
    var extraStartEvents: List<FfiEvent> = emptyList()

    val handle = FakeFfiCoreHandle(this)

    // Backfill 注入/记录的便捷转发（实现落在 handle；与其它 bridge 方法一致）。
    val backfillCalls: CopyOnWriteArrayList<BackfillCall> get() = handle.backfillCalls

    var backfillHandler: ((BackfillCall) -> BackfillResult)?
        get() = handle.backfillHandler
        set(value) {
            handle.backfillHandler = value
        }

    var backfillFailure: Throwable?
        get() = handle.backfillFailure
        set(value) {
            handle.backfillFailure = value
        }

    var backfillResult: BackfillResult?
        get() = handle.backfillResult
        set(value) {
            handle.backfillResult = value
        }

    // EX-5 / ATT-1 注入/记录便捷转发（实现落在 handle）。
    val setDevicePlatformCalls: CopyOnWriteArrayList<String?> get() = handle.setDevicePlatformCalls

    var setDevicePlatformFailure: Throwable?
        get() = handle.setDevicePlatformFailure
        set(value) {
            handle.setDevicePlatformFailure = value
        }

    val attachmentDownloadCalls: CopyOnWriteArrayList<Pair<String, String>>
        get() = handle.attachmentDownloadCalls

    var attachmentDownloadHandler: ((String, String) -> Long)?
        get() = handle.attachmentDownloadHandler
        set(value) {
            handle.attachmentDownloadHandler = value
        }

    var attachmentDownloadFailure: Throwable?
        get() = handle.attachmentDownloadFailure
        set(value) {
            handle.attachmentDownloadFailure = value
        }

    var attachmentDownloadResult: Long?
        get() = handle.attachmentDownloadResult
        set(value) {
            handle.attachmentDownloadResult = value
        }

    override fun startWithStores(
        config: FfiCoreConfig,
        keyStore: FfiKeyStore,
        secretStore: FfiSecretStore,
    ): FfiCoreHandle {
        calls += "startWithStores"
        this.config = config
        this.keyStore = keyStore
        this.secretStore = secretStore
        startFailure?.let { throw it }
        handle.onStarted()
        handle.enqueue(FfiEvent.SessionStarted(accountId = PLACEHOLDER_ACCOUNT, deviceId = PLACEHOLDER_DEVICE))
        if (autoConfigureOnStart && config.serverBaseUrl.isNotBlank()) {
            handle.enqueue(loggedOutEvent())
        }
        if (extraStartEvents.isNotEmpty()) handle.enqueue(extraStartEvents)
        return handle
    }
}

class FakeFfiCoreHandle(private val gateway: FakeFfiGateway) : FfiCoreHandle {
    val calls get() = gateway.calls
    val pollCalls = CopyOnWriteArrayList<UInt>()
    val pollTimesNanos = CopyOnWriteArrayList<Long>()
    /** H2 pressure test：每次 pollEvents 返回的 batch size（验证单批 >128）。 */
    val pollBatchSizes = CopyOnWriteArrayList<Int>()
    val refreshSyncCalls = CopyOnWriteArrayList<Unit>()
    val refreshConversationLimits = CopyOnWriteArrayList<UInt>()
    val conversationQueries = CopyOnWriteArrayList<UInt>()
    val conversationsIncludingHiddenQueries = CopyOnWriteArrayList<UInt>()
    val hideConversationCalls = CopyOnWriteArrayList<Pair<String, Long>>()
    val unhideConversationCalls = CopyOnWriteArrayList<String>()
    val clearConversationMessagesCalls = CopyOnWriteArrayList<String>()
    val clearAllConversationMessagesCalls = CopyOnWriteArrayList<Unit>()
    val deviceRequestsCalls = CopyOnWriteArrayList<Unit>()
    val deviceListsCalls = CopyOnWriteArrayList<Unit>()
    val approveCalls = CopyOnWriteArrayList<String>()
    val rejectCalls = CopyOnWriteArrayList<String>()
    val revokeCalls = CopyOnWriteArrayList<String>()
    val purgeCalls = CopyOnWriteArrayList<String>()
    val renameCalls = CopyOnWriteArrayList<Pair<String, String>>()
    val beginCalls = CopyOnWriteArrayList<Pair<String, String>>()
    val pollEnrollmentCalls = CopyOnWriteArrayList<String>()
    val completeCalls = CopyOnWriteArrayList<String>()
    val cancelCalls = CopyOnWriteArrayList<String>()
    val sendTextCalls = CopyOnWriteArrayList<Quad<String, String, String, String?>>()
    val retrySendCalls = CopyOnWriteArrayList<String>()
    val markReadCalls = CopyOnWriteArrayList<Pair<String, Long>>()
    val typingCalls = CopyOnWriteArrayList<Pair<String, Boolean>>()
    val backfillCalls = CopyOnWriteArrayList<BackfillCall>()
    val setDevicePlatformCalls = CopyOnWriteArrayList<String?>()
    val attachmentDownloadCalls = CopyOnWriteArrayList<Pair<String, String>>()
    val messagesLatestCalls = CopyOnWriteArrayList<Pair<String, UInt>>()
    val messagesBeforeCalls = CopyOnWriteArrayList<Triple<String, Long, UInt>>()
    val listAgentsCalls = CopyOnWriteArrayList<Unit>()
    val createAgentCalls = CopyOnWriteArrayList<Pair<String, String>>()
    val updateAgentCalls = CopyOnWriteArrayList<Quad<String, String?, String?, String?>>()
    val deleteAgentCalls = CopyOnWriteArrayList<String>()
    val ensureDmCalls = CopyOnWriteArrayList<String>()
    val listMomentsCalls = CopyOnWriteArrayList<Pair<UInt, String?>>()
    val createMomentCalls = CopyOnWriteArrayList<Pair<String, String?>>()
    val updateMomentCalls = CopyOnWriteArrayList<Pair<String, String>>()
    val deleteMomentCalls = CopyOnWriteArrayList<String>()
    val storedIdentityCalls = CopyOnWriteArrayList<Unit>()
    val loginCalls = CopyOnWriteArrayList<Pair<String, String>>()
    val autoLoginCalls = CopyOnWriteArrayList<Unit>()
    val registerCalls = CopyOnWriteArrayList<RegisterArgs>()
    val recoverCalls = CopyOnWriteArrayList<RecoverArgs>()
    val configureCalls = CopyOnWriteArrayList<String>()

    @Volatile
    var running: Boolean = false

    @Volatile
    var destroyed: Boolean = false

    @Volatile
    var shutdownCalls: Int = 0

    /** 非 null 时 `pollEvents` 抛出（测试泵错误恢复/终止路径）。 */
    var pollEventsFailure: Throwable? = null

    @Volatile
    var logoutCalls: Int = 0

    @Volatile
    var wipeCalls: Int = 0

    @Volatile
    var configureServerCalls: Int = 0

    /** 事件队列（`pollEvents` 按序弹出；`enqueue` 线程安全）。 */
    private val events = ArrayDeque<FfiEvent>()
    private var shutdownEnqueued = false

    // ---- 可脚本化结果 / 失败 ----
    var emitConfigureLoggedOut: Boolean = true
    var emitSessionEventsOnAuth: Boolean = true
    var storedIdentityValue: FfiStoredIdentity? = null
    var storedIdentityFailure: Throwable? = null
    var configureFailure: Throwable? = null
    var loginPasswordResult: FfiLoginResult = FfiLoginResult.DeviceNotRegistered
    var loginPasswordFailure: Throwable? = null
    var autoLoginResult: FfiLoginResult = FfiLoginResult.DeviceNotRegistered
    var autoLoginFailure: Throwable? = null
    var registerResult: FfiAuthSession = authSession(seed = "abcdefghijklmnopqrstuvwxyz")
    var registerFailure: Throwable? = null
    var recoverResult: FfiAuthSession = authSession(seed = "zyxwvutsrqponmlkjihgfedcba")
    var recoverFailure: Throwable? = null
    var logoutFailure: Throwable? = null
    var wipeFailure: Throwable? = null
    var deviceRequestsResult: List<FfiPendingRequest> = emptyList()
    var deviceRequestsFailure: Throwable? = null
    var approveFailure: Throwable? = null
    var rejectFailure: Throwable? = null
    var devicesResult: List<FfiDeviceInfo> = emptyList()
    var devicesFailure: Throwable? = null
    var revokeFailure: Throwable? = null
    var purgeFailure: Throwable? = null
    var renameFailure: Throwable? = null
    /** 非 null 时 `renameDevice` 原样返回它（否则按入参回显一个 current=true 的 FfiDeviceInfo）。 */
    var renameResult: FfiDeviceInfo? = null
    /** FFI interface 10：updateProfile 调用记录（nickname, avatar）。 */
    val updateProfileCalls = CopyOnWriteArrayList<Pair<String?, String?>>()
    var updateProfileResult: FfiAccountInfo = ffiAccount()
    var updateProfileFailure: Throwable? = null
    var beginResult: FfiNewDeviceEnrollment = enrollment(requestId = "req-1")
    var beginFailure: Throwable? = null
    var pollResult: FfiNewDeviceEnrollment = enrollment(requestId = "req-1")
    var pollFailure: Throwable? = null
    var completeResult: FfiAuthSession = authSession(seed = null)
    var completeFailure: Throwable? = null
    var cancelFailure: Throwable? = null
    var refreshSyncFailure: Throwable? = null
    var refreshConversationsFailure: Throwable? = null
    var refreshConversationsResult: List<FfiConversationSummary> = emptyList()
    /** Backfill 脚本化：handler 优先；否则 failure；否则 result/默认 `{0,0,afterSeq,true}`。 */
    var backfillHandler: ((BackfillCall) -> BackfillResult)? = null
    var backfillFailure: Throwable? = null
    var backfillResult: BackfillResult? = null
    var setDevicePlatformFailure: Throwable? = null
    /** ATT-1：handler 优先；否则 failure；否则 result/默认 `0L`（不触碰文件系统）。 */
    var attachmentDownloadHandler: ((String, String) -> Long)? = null
    var attachmentDownloadFailure: Throwable? = null
    var attachmentDownloadResult: Long? = null
    /** FFI interface 9/16：下载 start 调用记录（fileId, destPath；两类入口共用）。 */
    val attachmentStartCalls = CopyOnWriteArrayList<Pair<String, String>>()
    /** FFI interface 16：带 class/origin 的 start 调用记录（按创建顺序）。 */
    val attachmentStartClassCalls = CopyOnWriteArrayList<FfiDownloadStartCall>()
    /** FFI interface 9/16：默认创建的下载句柄（按创建顺序）。 */
    val attachmentDownloadHandles = CopyOnWriteArrayList<FakeFfiAttachmentDownloadHandle>()
    /** FFI interface 9/16：自定义句柄工厂（优先于默认句柄）；null 时创建 [FakeFfiAttachmentDownloadHandle]。 */
    var attachmentStartHandler: ((String, String) -> FfiAttachmentDownloadHandle)? = null
    /** FFI interface 16：带 class/origin 的自定义句柄工厂（优先于 attachmentStartHandler）。 */
    var attachmentStartWithClassHandler: ((String, String, FfiDownloadClass, FfiDownloadOrigin) -> FfiAttachmentDownloadHandle)? = null
    /** FFI interface 9/16：start 抛错（先于 handler）。 */
    var attachmentStartFailure: Throwable? = null

    // ---- H1 / FFI17 sync maintenance scheduler（脚本化 fake；策略语义由 core 单测覆盖）----
    val syncSchedulerEnqueueCalls = CopyOnWriteArrayList<Triple<String, Long, Long>>()
    val syncSchedulerWarmCandidateCalls = CopyOnWriteArrayList<List<PendingWarm>>()
    val syncSchedulerHintCalls = CopyOnWriteArrayList<Pair<String, Boolean>>()
    val syncSchedulerTriggerCalls = CopyOnWriteArrayList<SyncSchedulerTrigger>()
    val syncSchedulerNextCalls = CopyOnWriteArrayList<Long>()
    val syncSchedulerReportBackfillCalls = CopyOnWriteArrayList<SyncReportBackfillCall>()
    val syncSchedulerReportBackfillErrorCalls = CopyOnWriteArrayList<SyncReportBackfillErrorCall>()
    val syncSchedulerReportWarmCalls = CopyOnWriteArrayList<SyncReportWarmCall>()
    val syncSchedulerReportWarmErrorCalls = CopyOnWriteArrayList<SyncReportWarmErrorCall>()
    val syncSchedulerResetCalls = AtomicInteger()

    var syncSchedulerEnqueueHandler: ((String, Long, Long) -> Unit)? = null
    var syncSchedulerWarmCandidatesHandler: ((List<PendingWarm>) -> Unit)? = null
    var syncSchedulerHintHandler: ((String, Boolean) -> Unit)? = null
    var syncSchedulerTriggerHandler: ((SyncSchedulerTrigger) -> Unit)? = null
    var syncSchedulerResetHandler: (() -> Unit)? = null
    var syncSchedulerNextHandler: ((Long) -> SyncSchedulerPoll)? = null
    var syncSchedulerReportBackfillHandler: ((Long, Long, BackfillResult) -> List<SyncSchedulerEffect>)? = null
    var syncSchedulerReportBackfillErrorHandler: ((Long, Long, SyncFailureFacts) -> List<SyncSchedulerEffect>)? = null
    var syncSchedulerReportWarmHandler: ((Long, Long, WarmStartOutcome) -> List<SyncSchedulerEffect>)? = null
    var syncSchedulerReportWarmErrorHandler: ((Long, Long, SyncFailureFacts) -> List<SyncSchedulerEffect>)? = null

    // ---- H2 / FFI18 NotificationGate（脚本化 fake；策略语义由 core Rust gate 单测覆盖）----
    val notificationDispatchCalls = CopyOnWriteArrayList<NotificationDispatchCall>()
    var notificationDispatchHandler: ((NotificationGateInput, NotificationGateHost, Long) -> NotificationGateAction)? = null
    var conversationsResult: List<FfiConversationSummary> = emptyList()
    var conversationsFailure: Throwable? = null
    var conversationsIncludingHiddenResult: List<FfiConversationSummary> = emptyList()
    var conversationsIncludingHiddenFailure: Throwable? = null
    var hideConversationFailure: Throwable? = null
    var unhideConversationFailure: Throwable? = null
    // FFI19：pin/mute setters + read_message_context（A-2 延迟/无门测试可脚本化 handler 阻塞）
    val setConversationPinnedCalls = CopyOnWriteArrayList<Triple<String, Boolean, Long>>()
    val setConversationMutedCalls = CopyOnWriteArrayList<Pair<String, Boolean>>()
    var setConversationPinnedFailure: Throwable? = null
    var setConversationMutedFailure: Throwable? = null
    val readMessageContextCalls = CopyOnWriteArrayList<MessageContextCall>()
    var readMessageContextHandler: ((MessageContextCall) -> FfiMessageContextWindow)? = null
    var readMessageContextFailure: Throwable? = null
    var readMessageContextResult: FfiMessageContextWindow = ffiMessageContextWindow()
    var clearConversationMessagesResult: UInt = 0u
    var clearConversationMessagesFailure: Throwable? = null
    var clearAllConversationMessagesResult: UInt = 0u
    var clearAllConversationMessagesFailure: Throwable? = null
    var messagesLatestResult: FfiMessagePage = messagePage()
    var messagesBeforeResult: FfiMessagePage = messagePage()
    var messagesFailure: Throwable? = null
    var pendingWarmStartsResult: List<FfiPendingWarm> = emptyList()
    var pendingWarmStartsFailure: Throwable? = null
    val pendingWarmStartsCalls = CopyOnWriteArrayList<Unit>()
    var warmStartResult: FfiWarmStartOutcome = ffiWarmStartOutcome()
    var warmStartFailure: Throwable? = null
    var warmStartHandler: ((String) -> FfiWarmStartOutcome)? = null
    val warmStartCalls = CopyOnWriteArrayList<String>()
    var loadOlderResult: FfiOlderHistoryOutcome = ffiOlderHistoryOutcome()
    var loadOlderFailure: Throwable? = null
    var loadOlderHandler: ((String, Long, UInt) -> FfiOlderHistoryOutcome)? = null
    val loadOlderCalls = CopyOnWriteArrayList<Triple<String, Long, UInt>>()
    var sendTextResult: FfiMessage = ffiMessage()
    var sendTextFailure: Throwable? = null
    var retrySendResult: FfiMessage = ffiMessage()
    var retrySendFailure: Throwable? = null
    var markReadFailure: Throwable? = null
    var typingFailure: Throwable? = null
    var agentsResult: List<FfiAgentSummary> = emptyList()
    var agentsFailure: Throwable? = null
    var createAgentResult: FfiAgentSummary = agentSummary()
    var createAgentFailure: Throwable? = null
    var updateAgentResult: FfiAgentSummary = agentSummary()
    var updateAgentFailure: Throwable? = null
    var deleteAgentFailure: Throwable? = null
    var ensureDmResult: String = "c-agent"
    var ensureDmFailure: Throwable? = null
    var createGroupResult: FfiConversationSummary = ffiGroupSummary("g1", "新群聊")
    var createGroupFailure: Throwable? = null
    val createGroupCalls = CopyOnWriteArrayList<Triple<String, List<String>, FfiGroupSettingsPatch?>>()
    var renameGroupResult: FfiConversationSummary = ffiGroupSummary("g1", "新群名")
    var renameGroupFailure: Throwable? = null
    val renameGroupCalls = CopyOnWriteArrayList<Pair<String, String>>()
    var updateGroupSettingsResult: FfiGroupSettings = FfiGroupSettings(
        userInvitePolicy = "owner_only",
        agentInviteEnabled = false,
        maxMembers = 50L,
    )
    var updateGroupSettingsFailure: Throwable? = null
    val updateGroupSettingsCalls = CopyOnWriteArrayList<Pair<String, FfiGroupSettingsPatch>>()
    var addGroupAgentResult: FfiConversationSummary = ffiGroupSummary("g1", "新群聊")
    var addGroupAgentFailure: Throwable? = null
    val addGroupAgentCalls = CopyOnWriteArrayList<Pair<String, String>>()
    var removeGroupMemberResult: FfiConversationSummary = ffiGroupSummary("g1", "新群聊")
    var removeGroupMemberFailure: Throwable? = null
    val removeGroupMemberCalls = CopyOnWriteArrayList<Triple<String, String, String>>()
    var dissolveGroupFailure: Throwable? = null
    val dissolveGroupCalls = CopyOnWriteArrayList<String>()
    var momentsResult: FfiMomentPage = FfiMomentPage(items = emptyList(), hasMore = false, cursor = null)
    var momentsFailure: Throwable? = null
    var createMomentResult: FfiMoment = ffiMoment()
    var createMomentFailure: Throwable? = null
    var updateMomentResult: FfiMoment = ffiMoment()
    var updateMomentFailure: Throwable? = null
    var deleteMomentFailure: Throwable? = null

    @Synchronized
    fun enqueue(vararg newEvents: FfiEvent) {
        events.addAll(newEvents)
    }

    @Synchronized
    fun enqueue(newEvents: List<FfiEvent>) {
        events.addAll(newEvents)
    }

    /** `startWithStores` 成功后重置（模拟新 core 实例）。 */
    @Synchronized
    fun onStarted() {
        running = true
        destroyed = false
        shutdownEnqueued = false
    }

    /** 清空事件队列（测试重置用；同时重置 shutdown 标记）。 */
    @Synchronized
    fun clearEvents() {
        events.clear()
        shutdownEnqueued = false
    }

    @Synchronized
    fun pendingEventCount(): Int = events.size

    override fun configureServer(baseUrl: String) {
        calls += "configureServer"
        configureCalls += baseUrl
        configureServerCalls += 1
        configureFailure?.let { throw it }
        if (emitConfigureLoggedOut) enqueue(loggedOutEvent())
    }

    override fun setDevicePlatform(platform: String?) {
        calls += "setDevicePlatform"
        setDevicePlatformCalls += platform
        setDevicePlatformFailure?.let { throw it }
    }

    override fun storedIdentity(): FfiStoredIdentity? {
        calls += "storedIdentity"
        storedIdentityCalls += Unit
        storedIdentityFailure?.let { throw it }
        return storedIdentityValue
    }

    override fun pollEvents(max: UInt): List<FfiEvent> {
        pollCalls += max
        pollTimesNanos += System.nanoTime()
        pollEventsFailure?.let { throw it }
        val out = synchronized(this) {
            val take = minOf(max.toInt().coerceAtLeast(0), events.size)
            val list = ArrayList<FfiEvent>(take)
            repeat(take) { list += events.removeFirst() }
            list
        }
        pollBatchSizes += out.size
        return out
    }

    override fun shutdown() {
        calls += "shutdown"
        shutdownCalls += 1
        running = false
        synchronized(this) {
            if (!shutdownEnqueued) {
                events.addLast(FfiEvent.Shutdown)
                shutdownEnqueued = true
            }
        }
    }

    override fun isRunning(): Boolean = running

    override fun loginPassword(accountId: String, password: String): FfiLoginResult {
        calls += "loginPassword"
        loginCalls += accountId to password
        loginPasswordFailure?.let { throw it }
        val result = loginPasswordResult
        if (result is FfiLoginResult.Authenticated && emitSessionEventsOnAuth) {
            enqueue(authenticatedEvent(result.session))
        }
        return result
    }

    override fun autoLogin(): FfiLoginResult {
        calls += "autoLogin"
        autoLoginCalls += Unit
        autoLoginFailure?.let { throw it }
        val result = autoLoginResult
        if (result is FfiLoginResult.Authenticated && emitSessionEventsOnAuth) {
            enqueue(authenticatedEvent(result.session))
        }
        return result
    }

    override fun register(
        password: String,
        nickname: String?,
        inviteCode: String?,
    ): FfiAuthSession {
        calls += "register"
        registerCalls += RegisterArgs(password, nickname, inviteCode)
        registerFailure?.let { throw it }
        if (emitSessionEventsOnAuth) enqueue(authenticatedEvent(registerResult))
        return registerResult
    }

    override fun recover(recoverySeed: String, newPassword: String): FfiAuthSession {
        calls += "recover"
        recoverCalls += RecoverArgs(recoverySeed, newPassword)
        recoverFailure?.let { throw it }
        if (emitSessionEventsOnAuth) enqueue(authenticatedEvent(recoverResult))
        return recoverResult
    }

    override fun logout() {
        calls += "logout"
        logoutCalls += 1
        // 本地登出已完成：无论是否网络失败，都发 LoggedOut（core 语义）。
        enqueue(loggedOutEvent())
        logoutFailure?.let { throw it }
    }

    override fun wipe() {
        calls += "wipe"
        wipeCalls += 1
        wipeFailure?.let { throw it }
        synchronized(this) {
            events.clear()
            shutdownEnqueued = false
            events.addLast(loggedOutEvent())
            events.addLast(FfiEvent.ConversationsChanged(count = 0L))
        }
    }

    override fun listDeviceRequests(): List<FfiPendingRequest> {
        calls += "listDeviceRequests"
        deviceRequestsCalls += Unit
        deviceRequestsFailure?.let { throw it }
        return deviceRequestsResult
    }

    override fun approveDeviceRequest(requestId: String) {
        calls += "approveDeviceRequest"
        approveCalls += requestId
        approveFailure?.let { throw it }
    }

    override fun rejectDeviceRequest(requestId: String) {
        calls += "rejectDeviceRequest"
        rejectCalls += requestId
        rejectFailure?.let { throw it }
    }

    override fun listDevices(): List<FfiDeviceInfo> {
        calls += "listDevices"
        deviceListsCalls += Unit
        devicesFailure?.let { throw it }
        return devicesResult
    }

    override fun revokeDevice(deviceId: String) {
        calls += "revokeDevice"
        revokeCalls += deviceId
        revokeFailure?.let { throw it }
    }

    override fun purgeDevice(deviceId: String) {
        calls += "purgeDevice"
        purgeCalls += deviceId
        purgeFailure?.let { throw it }
    }

    override fun renameDevice(deviceId: String, name: String): FfiDeviceInfo {
        calls += "renameDevice"
        renameCalls += deviceId to name
        renameFailure?.let { throw it }
        return renameResult ?: ffiDeviceInfo(deviceId = deviceId, name = name, current = true)
    }

    override fun updateProfile(nickname: String?, avatar: String?): FfiAccountInfo {
        calls += "updateProfile"
        updateProfileCalls += nickname to avatar
        updateProfileFailure?.let { throw it }
        return updateProfileResult
    }

    override fun beginDeviceEnrollment(
        accountId: String,
        password: String,
    ): FfiNewDeviceEnrollment {
        calls += "beginDeviceEnrollment"
        beginCalls += accountId to password
        beginFailure?.let { throw it }
        return beginResult
    }

    override fun pollDeviceEnrollment(requestId: String): FfiNewDeviceEnrollment {
        calls += "pollDeviceEnrollment"
        pollEnrollmentCalls += requestId
        pollFailure?.let { throw it }
        return pollResult
    }

    override fun completeDeviceEnrollment(requestId: String): FfiAuthSession {
        calls += "completeDeviceEnrollment"
        completeCalls += requestId
        completeFailure?.let { throw it }
        if (emitSessionEventsOnAuth) enqueue(authenticatedEvent(completeResult))
        return completeResult
    }

    override fun cancelDeviceEnrollment(requestId: String) {
        calls += "cancelDeviceEnrollment"
        cancelCalls += requestId
        cancelFailure?.let { throw it }
    }

    override fun refreshSync(): Long {
        refreshSyncCalls += Unit
        refreshSyncFailure?.let { throw it }
        return 1L
    }

    override fun refreshConversations(limit: UInt): List<FfiConversationSummary> {
        refreshConversationLimits += limit
        refreshConversationsFailure?.let { throw it }
        return refreshConversationsResult
    }

    override fun conversations(limit: UInt): List<FfiConversationSummary> {
        conversationQueries += limit
        conversationsFailure?.let { throw it }
        return conversationsResult
    }

    override fun conversationsIncludingHidden(limit: UInt): List<FfiConversationSummary> {
        conversationsIncludingHiddenQueries += limit
        conversationsIncludingHiddenFailure?.let { throw it }
        return conversationsIncludingHiddenResult
    }

    override fun hideConversation(conversationId: String, atMs: Long) {
        hideConversationCalls += conversationId to atMs
        hideConversationFailure?.let { throw it }
    }

    override fun unhideConversation(conversationId: String) {
        unhideConversationCalls += conversationId
        unhideConversationFailure?.let { throw it }
    }

    override fun setConversationPinned(conversationId: String, pinned: Boolean, atMs: Long) {
        calls += "setConversationPinned"
        setConversationPinnedCalls += Triple(conversationId, pinned, atMs)
        setConversationPinnedFailure?.let { throw it }
    }

    override fun setConversationMuted(conversationId: String, muted: Boolean) {
        calls += "setConversationMuted"
        setConversationMutedCalls += conversationId to muted
        setConversationMutedFailure?.let { throw it }
    }

    override fun readMessageContext(
        conversationId: String,
        targetMessageId: String,
        targetSeq: Long,
        limit: UInt,
    ): FfiMessageContextWindow {
        val call = MessageContextCall(conversationId, targetMessageId, targetSeq, limit)
        calls += "readMessageContext"
        readMessageContextCalls += call
        readMessageContextHandler?.let { return it(call) }
        readMessageContextFailure?.let { throw it }
        return readMessageContextResult
    }

    override fun clearConversationMessages(conversationId: String): UInt {
        clearConversationMessagesCalls += conversationId
        clearConversationMessagesFailure?.let { throw it }
        return clearConversationMessagesResult
    }

    override fun clearAllConversationMessages(): UInt {
        clearAllConversationMessagesCalls += Unit
        clearAllConversationMessagesFailure?.let { throw it }
        return clearAllConversationMessagesResult
    }

    override fun messagesLatest(conversationId: String, limit: UInt): FfiMessagePage {
        calls += "messagesLatest"
        messagesLatestCalls += conversationId to limit
        messagesFailure?.let { throw it }
        return messagesLatestResult
    }

    override fun messagesBefore(conversationId: String, beforeSeq: Long, limit: UInt): FfiMessagePage {
        calls += "messagesBefore"
        messagesBeforeCalls += Triple(conversationId, beforeSeq, limit)
        messagesFailure?.let { throw it }
        return messagesBeforeResult
    }

    override fun pendingWarmStarts(): List<FfiPendingWarm> {
        calls += "pendingWarmStarts"
        pendingWarmStartsCalls += Unit
        pendingWarmStartsFailure?.let { throw it }
        return pendingWarmStartsResult
    }

    override fun warmStartConversation(conversationId: String): FfiWarmStartOutcome {
        calls += "warmStartConversation"
        warmStartCalls += conversationId
        warmStartHandler?.let { return it(conversationId) }
        warmStartFailure?.let { throw it }
        return warmStartResult
    }

    override fun loadOlderMessages(
        conversationId: String,
        beforeSeq: Long,
        limit: UInt,
    ): FfiOlderHistoryOutcome {
        calls += "loadOlderMessages"
        loadOlderCalls += Triple(conversationId, beforeSeq, limit)
        loadOlderHandler?.let { return it(conversationId, beforeSeq, limit) }
        loadOlderFailure?.let { throw it }
        return loadOlderResult
    }

    override fun sendText(
        conversationId: String,
        text: String,
        clientMsgId: String,
        replyToMessageId: String?,
    ): FfiMessage {
        calls += "sendText"
        sendTextCalls += Quad(conversationId, text, clientMsgId, replyToMessageId)
        sendTextFailure?.let { throw it }
        return sendTextResult
    }

    override fun retrySend(clientMsgId: String): FfiMessage {
        calls += "retrySend"
        retrySendCalls += clientMsgId
        retrySendFailure?.let { throw it }
        return retrySendResult
    }

    override fun markRead(conversationId: String, readSeq: Long) {
        calls += "markRead"
        markReadCalls += conversationId to readSeq
        markReadFailure?.let { throw it }
    }

    override fun setTyping(conversationId: String, typing: Boolean) {
        calls += "setTyping"
        typingCalls += conversationId to typing
        typingFailure?.let { throw it }
    }

    override fun downloadAttachmentToPath(fileId: String, destPath: String): Long {
        calls += "downloadAttachmentToPath"
        attachmentDownloadCalls += fileId to destPath
        attachmentDownloadHandler?.let { return it(fileId, destPath) }
        attachmentDownloadFailure?.let { throw it }
        return attachmentDownloadResult ?: 0L
    }

    override fun startAttachmentDownloadToPath(
        fileId: String,
        destPath: String,
    ): FfiAttachmentDownloadHandle = startAttachmentDownloadWithClass(
        fileId,
        destPath,
        FfiDownloadClass.CHAT_ATTACH,
        FfiDownloadOrigin.EXPLICIT,
    )

    override fun startAttachmentDownloadWithClass(
        fileId: String,
        destPath: String,
        downloadClass: FfiDownloadClass,
        downloadOrigin: FfiDownloadOrigin,
    ): FfiAttachmentDownloadHandle {
        calls += "startAttachmentDownloadWithClass"
        attachmentStartCalls += fileId to destPath
        attachmentStartClassCalls += FfiDownloadStartCall(fileId, destPath, downloadClass, downloadOrigin)
        attachmentStartFailure?.let { throw it }
        attachmentStartWithClassHandler?.let { return it(fileId, destPath, downloadClass, downloadOrigin) }
        attachmentStartHandler?.let { return it(fileId, destPath) }
        return FakeFfiAttachmentDownloadHandle(fileId, destPath).also { handle ->
            handle.defaultResult = attachmentDownloadResult?.toULong() ?: 0u
            handle.waitResultFailure = attachmentDownloadFailure
            attachmentDownloadHandles += handle
        }
    }


    override fun syncSchedulerEnqueueBackfill(conversationId: String, afterSeq: Long, untilSeq: Long) {
        calls += "syncSchedulerEnqueueBackfill"
        syncSchedulerEnqueueCalls += Triple(conversationId, afterSeq, untilSeq)
        syncSchedulerEnqueueHandler?.invoke(conversationId, afterSeq, untilSeq)
    }

    override fun syncSchedulerUpdateWarmCandidates(candidates: List<PendingWarm>) {
        calls += "syncSchedulerUpdateWarmCandidates"
        syncSchedulerWarmCandidateCalls += candidates
        syncSchedulerWarmCandidatesHandler?.invoke(candidates)
    }

    override fun syncSchedulerHintWarmStart(conversationId: String, foreground: Boolean) {
        calls += "syncSchedulerHintWarmStart"
        syncSchedulerHintCalls += conversationId to foreground
        syncSchedulerHintHandler?.invoke(conversationId, foreground)
    }

    override fun syncSchedulerOnTrigger(trigger: SyncSchedulerTrigger) {
        calls += "syncSchedulerOnTrigger"
        syncSchedulerTriggerCalls += trigger
        syncSchedulerTriggerHandler?.invoke(trigger)
    }

    override fun syncSchedulerNext(nowMs: Long): SyncSchedulerPoll {
        calls += "syncSchedulerNext"
        syncSchedulerNextCalls += nowMs
        return syncSchedulerNextHandler?.invoke(nowMs) ?: SyncSchedulerPoll()
    }

    override fun syncSchedulerReportBackfill(jobId: Long, nowMs: Long, result: BackfillResult): List<SyncSchedulerEffect> {
        calls += "syncSchedulerReportBackfill"
        syncSchedulerReportBackfillCalls += SyncReportBackfillCall(jobId, nowMs, result)
        return syncSchedulerReportBackfillHandler?.invoke(jobId, nowMs, result) ?: emptyList()
    }

    override fun syncSchedulerReportBackfillError(jobId: Long, nowMs: Long, failure: SyncFailureFacts): List<SyncSchedulerEffect> {
        calls += "syncSchedulerReportBackfillError"
        syncSchedulerReportBackfillErrorCalls += SyncReportBackfillErrorCall(jobId, nowMs, failure)
        return syncSchedulerReportBackfillErrorHandler?.invoke(jobId, nowMs, failure) ?: emptyList()
    }

    override fun syncSchedulerReportWarm(jobId: Long, nowMs: Long, result: WarmStartOutcome): List<SyncSchedulerEffect> {
        calls += "syncSchedulerReportWarm"
        syncSchedulerReportWarmCalls += SyncReportWarmCall(jobId, nowMs, result)
        return syncSchedulerReportWarmHandler?.invoke(jobId, nowMs, result) ?: emptyList()
    }

    override fun syncSchedulerReportWarmError(jobId: Long, nowMs: Long, failure: SyncFailureFacts): List<SyncSchedulerEffect> {
        calls += "syncSchedulerReportWarmError"
        syncSchedulerReportWarmErrorCalls += SyncReportWarmErrorCall(jobId, nowMs, failure)
        return syncSchedulerReportWarmErrorHandler?.invoke(jobId, nowMs, failure) ?: emptyList()
    }

    override fun syncSchedulerReset() {
        calls += "syncSchedulerReset"
        syncSchedulerResetCalls.incrementAndGet()
        syncSchedulerResetHandler?.invoke()
    }

    override fun notificationDispatch(
        input: NotificationGateInput,
        host: NotificationGateHost,
        nowMs: Long,
    ): NotificationGateAction {
        calls += "notificationDispatch"
        notificationDispatchCalls += NotificationDispatchCall(input, host, nowMs)
        return notificationDispatchHandler?.invoke(input, host, nowMs) ?: NotificationGateAction.None
    }

    override fun backfillConversation(
        conversationId: String,
        afterSeq: Long,
        untilSeq: Long,
        limit: UInt,
    ): BackfillResult {
        val call = BackfillCall(conversationId, afterSeq, untilSeq, limit)
        calls += "backfillConversation"
        backfillCalls += call
        backfillHandler?.let { return it(call) }
        backfillFailure?.let { throw it }
        return backfillResult ?: BackfillResult(
            fetched = 0,
            applied = 0,
            lastSeq = afterSeq,
            complete = true,
        )
    }

    override fun listAgents(): List<FfiAgentSummary> {
        calls += "listAgents"
        listAgentsCalls += Unit
        agentsFailure?.let { throw it }
        return agentsResult
    }

    override fun createAgent(name: String, visibility: String): FfiAgentSummary {
        calls += "createAgent"
        createAgentCalls += name to visibility
        createAgentFailure?.let { throw it }
        return createAgentResult
    }

    override fun updateAgent(
        agentId: String,
        name: String?,
        avatar: String?,
        visibility: String?,
    ): FfiAgentSummary {
        calls += "updateAgent"
        updateAgentCalls += Quad(agentId, name, avatar, visibility)
        updateAgentFailure?.let { throw it }
        return updateAgentResult
    }

    override fun deleteAgent(agentId: String) {
        calls += "deleteAgent"
        deleteAgentCalls += agentId
        deleteAgentFailure?.let { throw it }
    }

    override fun ensureDmAgentConversation(agentId: String): String {
        calls += "ensureDmAgentConversation"
        ensureDmCalls += agentId
        ensureDmFailure?.let { throw it }
        return ensureDmResult
    }

    override fun createGroup(
        name: String,
        agentIds: List<String>,
        settings: FfiGroupSettingsPatch?,
    ): FfiConversationSummary {
        calls += "createGroup"
        createGroupCalls += Triple(name, agentIds, settings)
        createGroupFailure?.let { throw it }
        return createGroupResult
    }

    override fun renameGroup(groupId: String, name: String): FfiConversationSummary {
        calls += "renameGroup"
        renameGroupCalls += groupId to name
        renameGroupFailure?.let { throw it }
        return renameGroupResult
    }

    override fun updateGroupSettings(groupId: String, patch: FfiGroupSettingsPatch): FfiGroupSettings {
        calls += "updateGroupSettings"
        updateGroupSettingsCalls += groupId to patch
        updateGroupSettingsFailure?.let { throw it }
        return updateGroupSettingsResult
    }

    override fun addGroupAgent(groupId: String, agentId: String): FfiConversationSummary {
        calls += "addGroupAgent"
        addGroupAgentCalls += groupId to agentId
        addGroupAgentFailure?.let { throw it }
        return addGroupAgentResult
    }

    override fun removeGroupMember(
        groupId: String,
        memberKind: String,
        memberId: String,
    ): FfiConversationSummary {
        calls += "removeGroupMember"
        removeGroupMemberCalls += Triple(groupId, memberKind, memberId)
        removeGroupMemberFailure?.let { throw it }
        return removeGroupMemberResult
    }

    override fun dissolveGroup(groupId: String) {
        calls += "dissolveGroup"
        dissolveGroupCalls += groupId
        dissolveGroupFailure?.let { throw it }
    }

    override fun listMoments(limit: UInt, cursor: String?): FfiMomentPage {
        calls += "listMoments"
        listMomentsCalls += limit to cursor
        momentsFailure?.let { throw it }
        return momentsResult
    }

    override fun createMoment(text: String, agentId: String?): FfiMoment {
        calls += "createMoment"
        createMomentCalls += text to agentId
        createMomentFailure?.let { throw it }
        return createMomentResult
    }

    override fun updateMoment(momentId: String, text: String): FfiMoment {
        calls += "updateMoment"
        updateMomentCalls += momentId to text
        updateMomentFailure?.let { throw it }
        return updateMomentResult
    }

    override fun deleteMoment(momentId: String) {
        calls += "deleteMoment"
        deleteMomentCalls += momentId
        deleteMomentFailure?.let { throw it }
    }

    override fun destroy() {
        calls += "destroy"
        destroyed = true
    }
}

data class RegisterArgs(
    val password: String,
    val nickname: String?,
    val inviteCode: String?,
)

data class RecoverArgs(
    val recoverySeed: String,
    val newPassword: String,
)

/** `backfillConversation` 的调用参数记录（含续调：同一缺口可能多次出现，afterSeq 递增）。 */
data class BackfillCall(
    val conversationId: String,
    val afterSeq: Long,
    val untilSeq: Long,
    val limit: UInt,
)

data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

const val PLACEHOLDER_ACCOUNT: String = "acc0000000000"
const val PLACEHOLDER_DEVICE: String = "d1"


fun ffiPendingWarm(
    conversationId: String = "c1",
    targetSeq: Long = 45L,
    generation: Long = 1L,
    serverRetainedFromSeq: Long? = null,
    remoteHasMore: Boolean? = null,
    updatedAt: Long = 0L,
): FfiPendingWarm = FfiPendingWarm(
    conversationId = conversationId,
    targetSeq = targetSeq,
    generation = generation,
    serverRetainedFromSeq = serverRetainedFromSeq,
    remoteHasMore = remoteHasMore,
    updatedAt = updatedAt,
)

fun ffiWarmStartOutcome(
    conversationId: String = "c1",
    fetched: UInt = 0u,
    applied: UInt = 0u,
    headSeq: Long? = null,
    lastSeq: Long = 45L,
    recvSeq: Long = 45L,
    syncedSeq: Long = 45L,
    localFloorSeq: Long = 45L,
    stale: Boolean = false,
): FfiWarmStartOutcome = FfiWarmStartOutcome(
    conversationId = conversationId,
    fetched = fetched,
    applied = applied,
    headSeq = headSeq,
    lastSeq = lastSeq,
    recvSeq = recvSeq,
    syncedSeq = syncedSeq,
    localFloorSeq = localFloorSeq,
    stale = stale,
)

fun ffiOlderHistoryOutcome(
    conversationId: String = "c1",
    fetched: UInt = 0u,
    applied: UInt = 0u,
    headSeq: Long? = null,
    tailSeq: Long? = null,
    localFloorSeq: Long = 1L,
    serverHasMore: Boolean = false,
    retainedFromSeq: Long? = null,
): FfiOlderHistoryOutcome = FfiOlderHistoryOutcome(
    conversationId = conversationId,
    fetched = fetched,
    applied = applied,
    headSeq = headSeq,
    tailSeq = tailSeq,
    localFloorSeq = localFloorSeq,
    serverHasMore = serverHasMore,
    retainedFromSeq = retainedFromSeq,
)

fun ffiAccount(
    accountId: String = "acc0000000000",
    nickname: String = "测试用户",
    avatar: String? = null,
): FfiAccountInfo = FfiAccountInfo(accountId = accountId, nickname = nickname, avatar = avatar)

fun authSession(
    account: FfiAccountInfo = ffiAccount(),
    deviceId: String = "d1",
    seed: String? = null,
): FfiAuthSession = FfiAuthSession(account = account, deviceId = deviceId, recoverySeed = seed)

fun authenticatedEvent(session: FfiAuthSession): FfiEvent.SessionStateChanged =
    FfiEvent.SessionStateChanged(
        state = FfiSessionState.AUTHENTICATED,
        accountId = session.account.accountId,
        deviceId = session.deviceId,
    )

fun loggedOutEvent(): FfiEvent.SessionStateChanged =
    FfiEvent.SessionStateChanged(
        state = FfiSessionState.LOGGED_OUT,
        accountId = null,
        deviceId = null,
    )

fun enrollment(
    requestId: String = "req-1",
    deviceId: String = "d2",
    deviceName: String = "Android 新设备",
    fingerprint: String = "0123456789abcdef",
    state: String = "pending",
    createdAt: Long = 1_000L,
    expiresAt: Long = 601_000L,
): FfiNewDeviceEnrollment = FfiNewDeviceEnrollment(
    requestId = requestId,
    deviceId = deviceId,
    deviceName = deviceName,
    fingerprint = fingerprint,
    state = state,
    createdAt = createdAt,
    expiresAt = expiresAt,
)

fun ffiAttachment(
    fileId: String = "0123456789abcdef0123456789abcdef",
    kind: String = "chat",
    name: String = "photo.png",
    mime: String = "image/png",
    size: Long = 1234L,
    durationMs: Long? = null,
): FfiAttachmentInfo = FfiAttachmentInfo(
    fileId = fileId,
    kind = kind,
    name = name,
    mime = mime,
    size = size,
    durationMs = durationMs,
)

fun ffiMemberRef(
    kind: String = "account",
    id: String = "acc1111111111",
    name: String? = "成员甲",
): FfiMemberRef = FfiMemberRef(kind = kind, id = id, name = name)

fun ffiMessage(
    rowId: Long = 1L,
    conversationId: String = "c1",
    messageId: String? = "m1",
    clientMsgId: String? = null,
    seq: Long = 1L,
    atMs: Long = 10_000L,
    sender: FfiMessageSender = FfiMessageSender(kind = "account", id = "acc0000000000", name = "我"),
    text: String = "你好",
    state: String = "synced",
    isMine: Boolean = true,
    attachments: List<FfiAttachmentInfo> = emptyList(),
    mentions: List<FfiMemberRef> = emptyList(),
    replyToId: String? = null,
    replyToSeq: Long? = null,
): FfiMessage = FfiMessage(
    rowId = rowId,
    conversationId = conversationId,
    messageId = messageId,
    clientMsgId = clientMsgId,
    seq = seq,
    atMs = atMs,
    sender = sender,
    text = text,
    state = state,
    isMine = isMine,
    attachments = attachments,
    mentions = mentions,
    replyToId = replyToId,
    replyToSeq = replyToSeq,
)

fun messagePage(
    messages: List<FfiMessage> = emptyList(),
    hasMore: Boolean = false,
    headSeq: Long? = null,
    tailSeq: Long? = null,
    lastSeq: Long = 0L,
    localFloorSeq: Long = 0L,
): FfiMessagePage = FfiMessagePage(
    messages = messages,
    hasMore = hasMore,
    headSeq = headSeq,
    tailSeq = tailSeq,
    lastSeq = lastSeq,
    localFloorSeq = localFloorSeq,
)

fun ffiGroupSummary(
    conversationId: String = "g1",
    title: String = "新群聊",
    members: List<FfiConversationMember> = emptyList(),
    settings: FfiGroupSettings = FfiGroupSettings(
        userInvitePolicy = "owner_only",
        agentInviteEnabled = true,
        maxMembers = 50L,
    ),
): FfiConversationSummary = conversationSummary(
    conversationId = conversationId,
    conversationType = "group",
    title = title,
    lastSeq = 0L,
    readSeq = 0L,
    unreadCount = 0L,
    lastPreview = null,
    lastMessageAt = 0L,
    updatedAt = 0L,
    members = members,
    settings = settings,
)

fun conversationSummary(
    conversationId: String = "c1",
    conversationType: String = "dm_user",
    title: String = "会话一",
    avatar: String? = null,
    lastSeq: Long = 3L,
    readSeq: Long = 2L,
    unreadCount: Long = 1L,
    lastPreview: String? = "你好",
    lastMessageAt: Long = 10_000L,
    draftText: String = "",
    muted: Boolean = false,
    pinnedAt: Long? = null,
    updatedAt: Long = 10_000L,
    members: List<FfiConversationMember> = emptyList(),
    settings: FfiGroupSettings? = null,
): FfiConversationSummary = FfiConversationSummary(
    conversationId = conversationId,
    conversationType = conversationType,
    title = title,
    avatar = avatar,
    lastSeq = lastSeq,
    readSeq = readSeq,
    unreadCount = unreadCount,
    lastPreview = lastPreview,
    lastMessageAt = lastMessageAt,
    draftText = draftText,
    muted = muted,
    pinnedAt = pinnedAt,
    updatedAt = updatedAt,
    members = members,
    settings = settings,
)

fun conversationMember(
    kind: String = "account",
    id: String = "acc0000000000",
    role: String = "owner",
    displayName: String = "我",
    avatar: String? = null,
    joinedAt: Long = 0L,
): FfiConversationMember = FfiConversationMember(
    kind = kind,
    id = id,
    role = role,
    displayName = displayName,
    avatar = avatar,
    joinedAt = joinedAt,
)

fun agentSummary(
    agentId: String = "a1",
    name: String = "小助手",
    avatar: String? = null,
    visibility: String = "private",
    attachState: String = "attached_online",
    harnessId: String? = "h1",
    conversationId: String? = "c-agent",
): FfiAgentSummary = FfiAgentSummary(
    agentId = agentId,
    name = name,
    avatar = avatar,
    visibility = visibility,
    attachState = attachState,
    harnessId = harnessId,
    conversationId = conversationId,
)

fun ffiMoment(
    momentId: String = "mo1",
    author: FfiMomentAuthor = FfiMomentAuthor(kind = "account", id = "acc0000000000", name = "我", avatar = null),
    text: String = "第一条动态",
    createdAt: Long = 20_000L,
    visibility: String = "private",
    attachments: List<FfiAttachmentInfo> = emptyList(),
): FfiMoment = FfiMoment(
    momentId = momentId,
    author = author,
    text = text,
    createdAt = createdAt,
    visibility = visibility,
    attachments = attachments,
)

fun ffiDeviceInfo(
    deviceId: String = "d1",
    name: String = "Android 设备",
    platform: String? = null,
    roles: List<String> = listOf("app"),
    fingerprint: String = "0123456789abcdef",
    createdAt: Long = 1_000L,
    lastSeenAt: Long? = null,
    revokedAt: Long? = null,
    current: Boolean = true,
): FfiDeviceInfo = FfiDeviceInfo(
    deviceId = deviceId,
    name = name,
    platform = platform,
    roles = roles,
    fingerprint = fingerprint,
    createdAt = createdAt,
    lastSeenAt = lastSeenAt,
    revokedAt = revokedAt,
    current = current,
)

fun ffiPendingRequest(
    requestId: String = "req-1",
    state: String = "pending",
    deviceId: String = "d2",
    deviceName: String = "新手机",
    platform: String? = null,
    fingerprint: String = "0123456789abcdef",
    roles: List<String> = listOf("app"),
    createdAt: Long = 1_000L,
    expiresAt: Long = 601_000L,
): FfiPendingRequest = FfiPendingRequest(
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

fun ffiDeviceRequest(
    event: String = "created",
    requestId: String = "dr1",
    state: String = "pending",
    deviceId: String = "d9",
    newDevicePubkey: String = "xA9MdIDOWRFlFNUJcLPvr63O5tE928p2a8XX5_qkx78",
    fingerprint: String = "6cf8a643171b990c",
    roles: List<String> = listOf("app"),
    expiresAt: Long = 1_766_580_600_000L,
    serverTime: Long = 1_766_580_000_000L,
): FfiEvent.DeviceRequest = FfiEvent.DeviceRequest(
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

fun ffiStoredIdentity(
    accountId: String = "acc0000000000",
    deviceId: String = "d1",
    keyId: String = "AAAAAAAAAAAAAAAAAAAAAA",
    serverOrigin: String? = "https://pod.example.com",
): FfiStoredIdentity = FfiStoredIdentity(
    accountId = accountId,
    deviceId = deviceId,
    keyId = keyId,
    serverOrigin = serverOrigin,
)

/**
 * FFI interface 9 的可控下载句柄（测试用）：`waitResult` 按 FFI 语义同步阻塞，由 bridge 放到 IO 线程。
 *
 * - [progressValue] 可在下载中任意改写（模拟 FFI 快照从 0 涨到 n）；
 * - [waitResultHandler] 优先于 [waitResultFailure]/[defaultResult]（可阻塞在 CountDownLatch 上）；
 * - [cancelHandler] 可在 cancel 被调用时唤醒阻塞的 waitResult；
 * - [waitResultEntered] 在进入 `waitResult` 时倒计数，供测试等阻塞开始。
 */
class FakeFfiAttachmentDownloadHandle(
    val fileId: String,
    val destPath: String,
) : FfiAttachmentDownloadHandle {
    @Volatile
    var progressValue: FfiAttachmentProgress = FfiAttachmentProgress(received = 0u, total = null)

    @Volatile
    var progressHandler: (() -> FfiAttachmentProgress)? = null

    @Volatile
    var waitResultHandler: (() -> ULong)? = null

    @Volatile
    var waitResultFailure: Throwable? = null

    @Volatile
    var cancelHandler: (() -> Unit)? = null

    @Volatile
    var defaultResult: ULong = 0u

    val waitResultCalls = AtomicInteger()
    val cancelCalls = AtomicInteger()
    val destroyCalls = AtomicInteger()
    val ackCalls = AtomicInteger()
    val waitResultEntered = CountDownLatch(1)

    override fun progress(): FfiAttachmentProgress = progressHandler?.invoke() ?: progressValue

    override fun cancel() {
        cancelCalls.incrementAndGet()
        cancelHandler?.invoke()
    }

    override fun waitResult(): ULong {
        waitResultCalls.incrementAndGet()
        waitResultEntered.countDown()
        waitResultHandler?.let { return it() }
        waitResultFailure?.let { throw it }
        return defaultResult
    }

    override fun ackProcessed() {
        ackCalls.incrementAndGet()
    }

    override fun destroy() {
        destroyCalls.incrementAndGet()
    }
}

/** FFI16 test record: startAttachmentDownloadWithClass(fileId,destPath,class,origin). */
data class FfiDownloadStartCall(
    val fileId: String,
    val destPath: String,
    val downloadClass: FfiDownloadClass,
    val downloadOrigin: FfiDownloadOrigin,
)

data class SyncReportBackfillCall(val jobId: Long, val nowMs: Long, val result: BackfillResult)
data class SyncReportBackfillErrorCall(val jobId: Long, val nowMs: Long, val failure: SyncFailureFacts)
data class SyncReportWarmCall(val jobId: Long, val nowMs: Long, val result: WarmStartOutcome)
data class SyncReportWarmErrorCall(val jobId: Long, val nowMs: Long, val failure: SyncFailureFacts)

/** FFI19 readMessageContext 调用记录（测试断言）。 */
data class MessageContextCall(
    val conversationId: String,
    val targetMessageId: String,
    val targetSeq: Long,
    val limit: UInt,
)

fun ffiContextMessage(
    messageId: String = "ctx-m1",
    conversationId: String = "c1",
    seq: Long = 1L,
    atMs: Long = 10_000L,
    sender: FfiMessageSender = FfiMessageSender(kind = "agent", id = "a1", name = "小助手"),
    text: String = "上下文消息",
    attachments: List<FfiAttachmentInfo> = emptyList(),
    mentions: List<FfiMemberRef> = emptyList(),
    isMine: Boolean = false,
    replyToId: String? = null,
    replyToSeq: Long? = null,
): FfiContextMessage = FfiContextMessage(
    messageId = messageId,
    conversationId = conversationId,
    seq = seq,
    atMs = atMs,
    sender = sender,
    text = text,
    attachments = attachments,
    mentions = mentions,
    isMine = isMine,
    replyToId = replyToId,
    replyToSeq = replyToSeq,
)

fun ffiMessageContextWindow(
    messages: List<FfiContextMessage> = emptyList(),
    targetFound: Boolean = false,
    afterLoaded: Boolean = false,
    afterErrorCode: String? = null,
): FfiMessageContextWindow = FfiMessageContextWindow(
    messages = messages,
    targetFound = targetFound,
    afterLoaded = afterLoaded,
    afterErrorCode = afterErrorCode,
)
