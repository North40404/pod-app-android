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

    /** 测试钩子（用户资料）：下一次 `updateProfile` 失败（一次性；参数校验通过后消费）。 */
    @Volatile
    var failNextProfileUpdate: CoreFailure? = null

    /** 测试钩子（warm-start）：下一次 `warmStartConversation` 失败（一次性）。 */
    @Volatile
    var failNextWarmStart: CoreFailure? = null

    // ---- 会话增强（FFI19）：pin/mute setter 与只读 context jump ----
    @Volatile var failNextSetConversationPinned: CoreFailure? = null
    @Volatile var failNextSetConversationMuted: CoreFailure? = null
    @Volatile var failNextReadMessageContext: CoreFailure? = null
    /** 只让 after 阶段失败（before 仍成功 → host 应得到 targetFound=true/afterLoaded=false 的 partial）。 */
    @Volatile var failReadMessageContextAfter: CoreFailure? = null
    val setConversationPinnedCalls = CopyOnWriteArrayList<Triple<String, Boolean, Long>>()
    val setConversationMutedCalls = CopyOnWriteArrayList<Pair<String, Boolean>>()
    val readMessageContextCalls = CopyOnWriteArrayList<ContextReadCall>()
    /** 可选脚本覆盖（测试 401/自定义窗口）；默认走 Fake 内存消息的 before/after 模拟。 */
    var readMessageContextHandler: ((String, String, Long, Int) -> MessageContextWindow)? = null

    /** 测试钩子（显式远端更早历史）：下一次 `loadOlderMessages` 失败（一次性）。 */
    @Volatile
    var failNextLoadOlder: CoreFailure? = null

    // 群聊一期：一次性错误注入（UI 失败提示测试；正常路径校验/code 由 Fake 模拟 server 返回）。
    @Volatile var failNextCreateGroup: CoreFailure? = null
    @Volatile var failNextRenameGroup: CoreFailure? = null
    @Volatile var failNextUpdateGroupSettings: CoreFailure? = null
    @Volatile var failNextAddGroupAgent: CoreFailure? = null
    @Volatile var failNextRemoveGroupMember: CoreFailure? = null
    @Volatile var failNextDissolveGroup: CoreFailure? = null
    /** 联系人页 active-group 服务端快照刷新失败注入（一次性；仅测降级）。 */
    @Volatile var failNextRefreshConversations: CoreFailure? = null

    /** 测试记录：refreshConversations 的 limit 请求参数。 */
    val refreshConversationsCalls = CopyOnWriteArrayList<Int>()

    /** Fake 的 warm_pending 窗口状态（测试用 seedWarmPendingForTest 注入；不模拟真实窗口策略）。 */
    private val pendingWarmStore = LinkedHashMap<String, PendingWarm>()

    /** Fake 群聊：g{n} 分配与已解散集合（dissolve 后群管理 API 一律 404 group_not_found）。 */
    private var nextGroupId: Long = 1L
    private val dissolvedGroupIds = mutableSetOf<String>()

    /** 测试记录：warmStart / loadOlderMessages 的调用参数。 */
    val warmStartCalls = CopyOnWriteArrayList<String>()
    val loadOlderCalls = CopyOnWriteArrayList<Triple<String, Long, Int>>()

    /** 测试记录：成功通过校验的 updateProfile 入参（nickname, avatar）；便于断言只提交改动字段。 */
    val updateProfileCalls = CopyOnWriteArrayList<Pair<String?, String?>>()

    /** 测试钩子（M4）：下一次 `deleteAgent` 失败（一次性；启动/登录校验通过后消费）。 */
    @Volatile
    var failNextDeleteAgent: CoreFailure? = null

    /** 测试钩子（ATT-1）：`downloadAttachment` / `startAttachmentDownload` 调用记录 `(fileId, destPath)`。 */
    val attachmentDownloadCalls = CopyOnWriteArrayList<Pair<String, String>>()

    /** 测试记录（FFI16 / task-71）：每次 `startAttachmentDownload` 的 class + origin（按调用顺序）。 */
    val attachmentDownloadStartCalls = CopyOnWriteArrayList<AttachmentDownloadStartCall>()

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

    /** 测试记录（FFI16 ackProcessed）：各成功订阅确认处理完成的 fileId（按调用顺序；重复 ack 也记录）。 */
    val attachmentDownloadAckCalls = CopyOnWriteArrayList<String>()

    // ---- 附件上传（FFI14 / T6）：内存状态机 + 测试钩子 ----
    private data class FakeUploadRecord(
        val request: AttachmentUploadRequest,
        val view: AttachmentUploadView,
        /** 已由本地消费（mark_bound / 新 release_draft API）释放 per-conv 草稿名额，但保留 view 供审计。 */
        val draftReleased: Boolean = false,
    ) {
        /**
         * 与 FFI 修复后的 per-conv 草稿计数对齐：expired/cancelled/released 不计；failed 计。
         * READY 按 expiresAt<=now 视为已过期（模拟 start_batch 入口 expire_due），不依赖 poll 事件。
         */
        fun countsTowardDraft(nowMs: Long): Boolean {
            if (draftReleased) return false
            return when (view.state) {
                AttachmentUploadState.QUEUED,
                AttachmentUploadState.UPLOADING,
                AttachmentUploadState.FAILED,
                -> true
                AttachmentUploadState.READY -> view.expiresAtMs == null || view.expiresAtMs > nowMs
                else -> false
            }
        }
    }

    private val fakeUploads = LinkedHashMap<Long, FakeUploadRecord>()
    private var nextUploadId: Long = 1L

    /** 测试记录：start/cancel/retry/send-with-attachments 的调用参数。 */
    val attachmentUploadStartCalls = CopyOnWriteArrayList<List<AttachmentUploadRequest>>()
    val attachmentUploadCancelCalls = CopyOnWriteArrayList<Long>()
    val attachmentUploadRetryCalls = CopyOnWriteArrayList<Long>()
    val attachmentUploadReleaseDraftCalls = CopyOnWriteArrayList<Pair<String, List<Long>>>()
    val attachmentSendWithAttachmentsCalls = CopyOnWriteArrayList<List<AttachmentInfo>>()

    /** 上传 limits/usage：默认协议兜底；测试可替换（例如压低 max/配额验证本地门）。 */
    @Volatile
    var attachmentLimitsForTest: AttachmentLimits = AttachmentLimits.Defaults

    @Volatile
    var attachmentUsageForTest: AttachmentUsage = AttachmentUsage(
        usedBytes = 0L,
        quotaBytes = AttachmentLimits.Defaults.attachmentQuotaBytes,
        fileCount = 0L,
    )

    @Volatile
    var failNextAttachmentUploadStart: CoreFailure? = null

    @Volatile
    var failNextAttachmentLimitsRefresh: CoreFailure? = null

    @Volatile
    var failNextAttachmentUsageRefresh: CoreFailure? = null

    @Volatile
    var failNextRetryAttachmentUpload: CoreFailure? = null

    @Volatile
    var failNextAttachmentSend: CoreFailure? = null

    /** 上传队列容量（默认 20=ChatSend；测试可压低以模拟 Backpressure）。 */
    @Volatile
    var attachmentUploadQueueCapacity: Int = 20

    var attachmentLimitsRefreshCalls: Int = 0
        private set
    var attachmentUsageRefreshCalls: Int = 0
        private set

    // ---- 服务器附件清理（FFI15 / task-64）：可配置 preview/result + 调用记录 ----
    @Volatile
    var attachmentCleanupPreviewForTest: AttachmentCleanupPreview? = null

    @Volatile
    var attachmentCleanupResultForTest: AttachmentCleanupResult? = null

    @Volatile
    var failNextAttachmentCleanupPreview: CoreFailure? = null

    @Volatile
    var failNextCleanupAttachments: CoreFailure? = null

    var attachmentCleanupPreviewCalls: Int = 0
        private set

    val attachmentCleanupCalls = CopyOnWriteArrayList<String>()

    /** EX-5：Fake 记录的设备平台（`start()` 模拟宿主上送 `"android"`；`setDevicePlatform` 可覆写/测试）。 */
    @Volatile
    var devicePlatform: String? = null

    /** EX-5：`setDevicePlatform` 调用记录（`start()` 时也会记录一次 `"android"`）。 */
    val devicePlatformCalls = CopyOnWriteArrayList<String?>()

    // ---- H2 / FFI18 NotificationGate：测试记录 + 可脚本化 handler（默认 None；规则归真实 core gate）----
    val notificationDispatchCalls = CopyOnWriteArrayList<NotificationDispatchCall>()

    @Volatile
    var notificationDispatchHandler: ((NotificationGateInput, NotificationGateHost, Long) -> NotificationGateAction)? = null

    private val mutex = Mutex()

    // 与真实 bridge 对齐：事件不可静默丢，消费慢时走 SharedFlow 默认 SUSPEND 背压。
    private val _events = MutableSharedFlow<CoreEvent>(
        replay = 0,
        extraBufferCapacity = 128,
    )
    override val events: Flow<CoreEvent> = _events.asSharedFlow()

    // I-01：与真实 Uniffi 客户端一致，非 stale 的 warm 成功会通知已打开 ChatViewModel 重读窗口。
    private val _warmStartResults = MutableSharedFlow<WarmStartOutcome>(extraBufferCapacity = 16)
    override val warmStartResults: Flow<WarmStartOutcome> = _warmStartResults.asSharedFlow()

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
    /** H4 fake 的 hidden_at 镜像（仅排序测试用；真实 hidden_at 由 core SQL 管）。 */
    private val hiddenAtByConversation = mutableMapOf<String, Long>()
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

    /** H2：记录 input/host/nowMs 并交测试 handler（默认 None；此 fake 不复制 NotificationGate 规则）。 */
    override suspend fun notificationDispatch(
        input: NotificationGateInput,
        host: NotificationGateHost,
        nowMs: Long,
    ): NotificationGateAction {
        notificationDispatchCalls += NotificationDispatchCall(input, host, nowMs)
        return notificationDispatchHandler?.invoke(input, host, nowMs) ?: NotificationGateAction.None
    }

    /** 测试：把合成 CoreEvent 投进 Fake 本来的单一有序事件流（用于 A1 SessionStateChanged↔消息交错）。 */
    suspend fun emitCoreEventForTest(event: CoreEvent) {
        _events.emit(event)
    }

    override suspend fun stop() {
        pause()
        val emitted: List<CoreEvent> = mutex.withLock {
            if (!running) return
            running = false
            authenticated = false
            fakeUploads.clear()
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
            fakeUploads.clear()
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
            fakeUploads.clear()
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
            hiddenAtByConversation.clear()
            messageStore.clear()
            lastSeqByConversation.clear()
            agentStore.clear()
            momentStore.clear()
            pendingStore.clear()
            deviceStore.clear()
            enrollmentStore.clear()
            fakeUploads.clear()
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

    override suspend fun updateProfile(nickname: String?, avatar: String?): AccountInfo {
        pause()
        if (nickname == null && avatar == null) {
            throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "至少提供昵称或头像")
        }
        val normalizedNickname = nickname?.let { raw ->
            val trimmed = raw.trim()
            val text = trimmed.ifEmpty { "Pod 用户" }
            val chars = text.codePointCount(0, text.length)
            if (chars > PodCoreLimits.MAX_AGENT_NAME_CHARS || text.any { it.isISOControl() }) {
                throw protocol(400, CoreErrorCodes.INVALID_NICKNAME, "昵称应为 1–32 个字符且不含控制字符")
            }
            text
        }
        if (avatar != null && avatar.toByteArray(Charsets.UTF_8).size > PodCoreLimits.MAX_AVATAR_DATA_URL_BYTES) {
            throw protocol(400, CoreErrorCodes.INVALID_AVATAR, "头像数据不能超过 65535 字节")
        }
        return mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            updateProfileCalls += nickname to avatar
            failNextProfileUpdate?.let {
                failNextProfileUpdate = null
                throw CoreException(it)
            }
            val updated = account.copy(
                nickname = normalizedNickname ?: account.nickname,
                avatar = if (avatar != null) avatar.ifEmpty { null } else account.avatar,
            )
            account = updated
            _sessionState.value = SessionState.Authenticated(updated, SEED_DEVICE_ID)
            updated
        }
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

    /**
     * 服务端活跃会话快照的 Fake：包含本地手动隐藏的活跃群，但排除已解散群（dissolved）；
     * 与真实 core `refreshConversations` 一样成功后 emit ConversationsChanged。
     */
    override suspend fun refreshConversations(limit: Int): List<ConversationSummary> {
        pause()
        validateLimit(limit)
        val step: Mutation<List<ConversationSummary>> = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            failNextRefreshConversations?.let { failNextRefreshConversations = null; throw CoreException(it) }
            refreshConversationsCalls += limit
            val active = conversationStore.values
                .asSequence()
                .filterNot { it.conversationId in dissolvedGroupIds }
                .sortedWith(canonicalConversationOrder())
                .take(limit)
                .toList()
            Mutation(active, listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked())))
        }
        emitAll(step.events)
        return step.result
    }

    override suspend fun hideConversation(conversationId: String, atMs: Long) {
        pause()
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            requireConversationLocked(conversationId)
            hiddenConversationIds += conversationId
            hiddenAtByConversation[conversationId] = atMs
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
            hiddenAtByConversation.remove(conversationId)
            listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked()))
        }
        emitAll(emitted)
    }

    /** H4b/FFI19：本地 pin setter 镜像（单调 token、已 pin true 幂等；事件 pref→ConversationsChanged）。 */
    override suspend fun setConversationPinned(conversationId: String, pinned: Boolean, atMs: Long) {
        pause()
        setConversationPinnedCalls += Triple(conversationId, pinned, atMs)
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            failNextSetConversationPinned?.let { failNextSetConversationPinned = null; throw CoreException(it) }
            val current = requireConversationLocked(conversationId)
            val currentPinned = current.pinnedAt
            val nextPinned = if (!pinned) {
                null
            } else if (currentPinned != null) {
                currentPinned
            } else {
                val max = conversationStore.values.mapNotNull { it.pinnedAt }.maxOrNull()
                val floor = atMs.coerceAtLeast(0L)
                when {
                    max == null -> floor
                    max == Long.MAX_VALUE -> Long.MAX_VALUE
                    else -> maxOf(floor, max + 1L)
                }
            }
            val updated = if (nextPinned != currentPinned) {
                current.copy(pinnedAt = nextPinned).also { conversationStore[conversationId] = it }
            } else current
            listOf(
                CoreEvent.ConversationPreferenceChanged(
                    conversationId = conversationId,
                    pinnedAt = updated.pinnedAt,
                    muted = updated.muted,
                ),
                CoreEvent.ConversationsChanged(visibleConversationCountLocked()),
            )
        }
        emitAll(emitted)
    }

    /** FFI19：本地 mute setter 镜像（幂等；事件 pref→ConversationsChanged；不改 unread）。 */
    override suspend fun setConversationMuted(conversationId: String, muted: Boolean) {
        pause()
        setConversationMutedCalls += conversationId to muted
        val emitted: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            failNextSetConversationMuted?.let { failNextSetConversationMuted = null; throw CoreException(it) }
            val current = requireConversationLocked(conversationId)
            val updated = if (current.muted != muted) {
                current.copy(muted = muted).also { conversationStore[conversationId] = it }
            } else current
            listOf(
                CoreEvent.ConversationPreferenceChanged(
                    conversationId = conversationId,
                    pinnedAt = updated.pinnedAt,
                    muted = updated.muted,
                ),
                CoreEvent.ConversationsChanged(visibleConversationCountLocked()),
            )
        }
        emitAll(emitted)
    }

    /**
     * FFI19 Fake 只读 target-anchored context 镜像：beforeSeq=T+1（前页含 target）+ afterSeq=T（后页），
     * 不写 DB/不产生事件；支持 handler/failure 钩子测 401/after partial。
     */
    override suspend fun readMessageContext(
        conversationId: String,
        targetMessageId: String,
        targetSeq: Long,
        limit: Int,
    ): MessageContextWindow {
        pause()
        readMessageContextCalls += ContextReadCall(conversationId, targetMessageId, targetSeq, limit)
        validateLimit(limit)
        if (targetSeq <= 0L) throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "targetSeq 必须 >= 1")
        if (targetSeq == Long.MAX_VALUE) throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "targetSeq 溢出")
        readMessageContextHandler?.let { return it(conversationId, targetMessageId, targetSeq, limit) }
        return mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            failNextReadMessageContext?.let { failNextReadMessageContext = null; throw CoreException(it) }
            val all = messageStore[conversationId].orEmpty()
                .filter { it.seq > 0L }
                .sortedBy { it.seq }
            val before = all.filter { it.seq in 1L..targetSeq }.takeLast(limit)
            val target = before.firstOrNull { it.messageId == targetMessageId && it.seq == targetSeq }
                ?: return@withLock MessageContextWindow(emptyList(), targetFound = false, afterLoaded = false)
            val afterFailure = failReadMessageContextAfter
            if (afterFailure != null) {
                failReadMessageContextAfter = null
                if (afterFailure is CoreFailure.AuthRequired) throw CoreException(afterFailure)
                return@withLock MessageContextWindow(
                    messages = before.map { it.toContextMessage() },
                    targetFound = true,
                    afterLoaded = false,
                    afterErrorCode = afterFailure.code,
                )
            }
            val after = all.filter { it.seq > targetSeq }.take(limit)
            val merged = (before + after).distinctBy { it.seq }.sortedBy { it.seq }
            MessageContextWindow(
                messages = merged.map { it.toContextMessage() },
                targetFound = merged.any { it.messageId == targetMessageId && it.seq == targetSeq },
                afterLoaded = true,
            )
        }
    }

    private fun Message.toContextMessage(): ContextMessage = ContextMessage(
        messageId = messageId ?: "",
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

    override suspend fun pendingWarmStarts(): List<PendingWarm> {
        pause()
        return mutex.withLock {
            requireRunningLocked()
            pendingWarmStore.values.toList()
        }
    }

    override suspend fun warmStartConversation(conversationId: String): WarmStartOutcome {
        pause()
        warmStartCalls += conversationId
        val outcome = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            failNextWarmStart?.let {
                failNextWarmStart = null
                throw CoreException(it)
            }
            val pending = pendingWarmStore.remove(conversationId)
                ?: throw CoreException(CoreFailure.NotReady("not warm_pending: $conversationId"))
            val page = buildLatestPageLocked(conversationId, PodCoreLimits.MAX_PAGE_LIMIT)
            WarmStartOutcome(
                conversationId = conversationId,
                fetched = page.messages.size,
                applied = 0,
                headSeq = page.headSeq,
                lastSeq = page.lastSeq,
                recvSeq = pending.targetSeq,
                syncedSeq = pending.targetSeq,
                localFloorSeq = page.localFloorSeq,
                stale = false,
            )
        }
        if (!outcome.stale) _warmStartResults.tryEmit(outcome)
        return outcome
    }

    override suspend fun loadOlderMessages(
        conversationId: String,
        beforeSeq: Long,
        limit: Int,
    ): OlderHistoryOutcome {
        pause()
        loadOlderCalls += Triple(conversationId, beforeSeq, limit)
        validateLimit(limit)
        if (beforeSeq <= 0L) throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "beforeSeq 必须 >= 1")
        return mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            failNextLoadOlder?.let {
                failNextLoadOlder = null
                throw CoreException(it)
            }
            val page = buildBeforePageLocked(conversationId, beforeSeq, limit)
            OlderHistoryOutcome(
                conversationId = conversationId,
                fetched = 0,
                applied = 0,
                headSeq = null,
                tailSeq = null,
                localFloorSeq = page.localFloorSeq,
                serverHasMore = false,
                retainedFromSeq = null,
            )
        }
    }

    /** Fake-only：标记一个会话为 warm_pending（供 host 调度/空态测试）。 */
    suspend fun seedWarmPendingForTest(
        conversationId: String,
        targetSeq: Long = conversationStore[conversationId]?.lastSeq ?: 0L,
        generation: Long = 1L,
        serverRetainedFromSeq: Long? = null,
        remoteHasMore: Boolean? = null,
    ) {
        mutex.withLock {
            requireConversationLocked(conversationId)
            pendingWarmStore[conversationId] = PendingWarm(
                conversationId = conversationId,
                targetSeq = targetSeq,
                generation = generation,
                serverRetainedFromSeq = serverRetainedFromSeq,
                remoteHasMore = remoteHasMore,
                updatedAt = config.now(),
            )
        }
    }

    /**
     * Fake-only H4：用给定 canonical 列表替换会话表（等价测试 DB seeding；不写 SQL/消息）。
     * 发出 ConversationsChanged 以驱动 ConversationsViewModel 的完整快照重查；隐藏状态重置。
     */
    suspend fun seedConversationsForOrderForTest(summaries: List<ConversationSummary>) {
        pause()
        val emitted = mutex.withLock {
            requireRunningLocked()
            conversationStore.clear()
            for (summary in summaries) conversationStore[summary.conversationId] = summary
            hiddenConversationIds.clear()
            hiddenAtByConversation.clear()
            listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked()))
        }
        emitAll(emitted)
    }

    /** Fake-only H4b 前置：设置 pinnedAt 并像 core setter 一样发 ConversationsChanged（host 只重查排序）。 */
    suspend fun setPinnedAtForTest(conversationId: String, pinnedAt: Long?) {
        pause()
        val emitted = mutex.withLock {
            requireRunningLocked()
            val conversation = requireConversationLocked(conversationId)
            conversationStore[conversationId] = conversation.copy(pinnedAt = pinnedAt)
            listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked()))
        }
        emitAll(emitted)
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
            // H-4：新引用与失败重试都走同一 core 权威校验（SYSTEM/未结算/异会话/seq0/缺失 → invalid_reply）。
            val replyTargetId = existing?.replyToId ?: replyToMessageId
            val replyTarget = replyTargetId?.let { resolveReplyTargetLocked(conversationId, it) }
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
                    replyToId = replyTarget?.messageId,
                    replyToSeq = replyTarget?.seq,
                )
            replaceMessageLocked(pending)
            val summary = updatePreviewLocked(conversationId, pending.text, atMs)
            val appended: CoreEvent =
                if (existing == null) CoreEvent.MessageAppended(pending)
                else CoreEvent.MessageUpdated(pending)
            Mutation(
                pending,
                listOf(
                    appended,
                    CoreEvent.ConversationChanged(summary),
                    CoreEvent.ConversationsChanged(visibleConversationCountLocked()),
                ),
            )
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

    // -----------------------------------------------------------------
    // 附件上传（FFI interface 14 / T6 Fake 状态机）
    // -----------------------------------------------------------------

    override suspend fun startAttachmentUploads(
        requests: List<AttachmentUploadRequest>,
    ): List<AttachmentUploadView> {
        pause()
        val views = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            failNextAttachmentUploadStart?.let {
                failNextAttachmentUploadStart = null
                throw CoreException(it)
            }
            attachmentUploadStartCalls += requests
            val active = fakeUploads.values.count {
                it.view.state == AttachmentUploadState.QUEUED ||
                    it.view.state == AttachmentUploadState.UPLOADING
            }
            if (active + requests.size > attachmentUploadQueueCapacity) {
                throw CoreException(CoreFailure.Backpressure("Fake upload queue full"))
            }
            // per-conversation 草稿 ≤ maxAttachmentsPerMessage（与 FFI start_batch 同点）：
            // ready/failed/queued/uploading 计；expired/cancelled/已 release 不计。
            val perConversation = requests.groupingBy { it.conversationId }.eachCount()
            for ((conversationId, requested) in perConversation) {
                val now = config.now()
                val draftActive = fakeUploads.values.count {
                    it.request.conversationId == conversationId && it.countsTowardDraft(now)
                }
                if (draftActive + requested > attachmentLimitsForTest.maxAttachmentsPerMessage) {
                    throw protocol(
                        400,
                        "invalid_attachments",
                        "单条消息附件最多 ${attachmentLimitsForTest.maxAttachmentsPerMessage} 个（当前待发 $draftActive + 本次 $requested）",
                    )
                }
            }
            // 原子预检：先全部校验，再一次性入队。
            val prepared = requests.map { request ->
                requireConversationLocked(request.conversationId)
                val file = File(request.sourcePath)
                if (!file.isFile) {
                    throw CoreException(CoreFailure.Local(LocalFailureKind.STORAGE, "upload source missing"))
                }
                val size = file.length()
                if (size > attachmentLimitsForTest.fileMaxBytes) {
                    throw protocol(413, "too_large", "文件超过上限")
                }
                request to size
            }
            val out = prepared.map { (request, size) ->
                val id = nextUploadId++
                val view = AttachmentUploadView(
                    uploadId = id,
                    conversationId = request.conversationId,
                    state = AttachmentUploadState.QUEUED,
                    bytesSent = 0L,
                    totalBytes = size,
                    attachment = null,
                    expiresAtMs = null,
                    error = null,
                    attempt = 1,
                )
                fakeUploads[id] = FakeUploadRecord(request, view)
                view
            }
            out
        }
        return views
    }

    override suspend fun cancelAttachmentUpload(uploadId: Long) {
        pause()
        val updated: AttachmentUploadView? = mutex.withLock {
            requireRunningLocked()
            attachmentUploadCancelCalls += uploadId
            val record = fakeUploads[uploadId] ?: return@withLock null
            if (record.view.state == AttachmentUploadState.CANCELLED ||
                record.view.state == AttachmentUploadState.EXPIRED
            ) {
                return@withLock null
            }
            val cancelled = record.view.copy(state = AttachmentUploadState.CANCELLED)
            fakeUploads[uploadId] = record.copy(view = cancelled)
            cancelled
        }
        if (updated != null) emitAll(listOf(CoreEvent.AttachmentUploadUpdated(updated)))
    }

    override suspend fun retryAttachmentUpload(uploadId: Long): AttachmentUploadView {
        pause()
        val updated: AttachmentUploadView = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            failNextRetryAttachmentUpload?.let {
                failNextRetryAttachmentUpload = null
                throw CoreException(it)
            }
            attachmentUploadRetryCalls += uploadId
            val record = fakeUploads[uploadId]
                ?: throw protocol(404, "attachment_not_found", "上传项不存在")
            if (record.view.state != AttachmentUploadState.FAILED) {
                throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "只有失败上传可以重试")
            }
            val queued = record.view.copy(
                state = AttachmentUploadState.QUEUED,
                bytesSent = 0L,
                error = null,
                attempt = record.view.attempt + 1,
            )
            fakeUploads[uploadId] = record.copy(view = queued)
            queued
        }
        emitAll(listOf(CoreEvent.AttachmentUploadUpdated(updated)))
        return updated
    }

    override suspend fun releaseAttachmentUploadDrafts(
        conversationId: String,
        uploadIds: List<Long>,
    ) {
        pause()
        mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            attachmentUploadReleaseDraftCalls += conversationId to uploadIds
            val wanted = uploadIds.toSet()
            val removable = setOf(
                AttachmentUploadState.READY,
                AttachmentUploadState.FAILED,
                AttachmentUploadState.EXPIRED,
                AttachmentUploadState.CANCELLED,
            )
            for (id in wanted) {
                val record = fakeUploads[id] ?: continue
                if (record.request.conversationId != conversationId) continue
                // 与 FFI 新 API 同义：queued/uploading 忽略（由调用方先 cancel）；其余移除释放 draft 名额。
                if (record.view.state in removable) {
                    fakeUploads.remove(id)
                }
            }
        }
    }

    override suspend fun sendTextWithAttachments(
        conversationId: String,
        text: String,
        clientMsgId: String,
        replyToMessageId: String?,
        attachments: List<AttachmentInfo>,
    ): Message {
        pause()
        if (text.isBlank() && attachments.isEmpty()) {
            throw protocol(400, CoreErrorCodes.EMPTY_MESSAGE, "消息不能为空")
        }
        if (attachments.size > attachmentLimitsForTest.maxAttachmentsPerMessage) {
            throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "附件超过单条上限")
        }
        if (attachments.any { it.kind != "chat" || it.durationMs != null || !FILE_ID_PATTERN.matches(it.fileId) } ||
            attachments.map { it.fileId }.toSet().size != attachments.size
        ) {
            throw protocol(400, "invalid_attachments", "附件引用非法")
        }
        if (!CLIENT_MSG_ID_PATTERN.matches(clientMsgId)) {
            throw protocol(400, CoreErrorCodes.INVALID_CLIENT_MSG_ID, "clientMsgId 非法")
        }
        val prepared: Mutation<Message> = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            requireConversationLocked(conversationId)
            failNextAttachmentSend?.let {
                failNextAttachmentSend = null
                throw CoreException(it)
            }
            attachmentSendWithAttachmentsCalls += attachments
            val existing = findMessageLocked(clientMsgId)
            if (existing != null) {
                when (existing.state) {
                    // 幂等 duplicate 也属于成功：与 FFI send_text_with_attachments 一样 mark_bound。
                    MessageState.SYNCED -> {
                        markDraftBoundLocked(attachments)
                        return existing
                    }
                    MessageState.PENDING -> {
                        markDraftBoundLocked(attachments)
                        return existing
                    }
                    MessageState.ABANDONED -> throw CoreException(
                        CoreFailure.NotReady("放弃态消息需新的 clientMsgId"),
                    )
                    MessageState.FAILED -> Unit
                }
            }
            // H-4：附件发送路径同校验；已有失败行的持久 pointer 优先于本次参数（重试不丢引用）。
            val replyTargetId = existing?.replyToId ?: replyToMessageId
            val replyTarget = replyTargetId?.let { resolveReplyTargetLocked(conversationId, it) }
            val atMs = config.now()
            val pending = existing?.copy(
                state = MessageState.PENDING,
                atMs = atMs,
                text = text,
                attachments = attachments,
            ) ?: Message(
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
                attachments = attachments,
                replyToId = replyTarget?.messageId,
                replyToSeq = replyTarget?.seq,
            )
            replaceMessageLocked(pending)
            // 新 FFI 语义：prepare_send_with_attachments 成功（本地乐观 row 已建）即 mark_bound，
            // 网络/5xx/超时失败也释放 draft 名额；静态校验失败不走这里，不误 mark。
            markDraftBoundLocked(attachments)
            val summary = updatePreviewLocked(
                conversationId,
                text.ifBlank { "[附件]" },
                atMs,
            )
            val appended: CoreEvent =
                if (existing == null) CoreEvent.MessageAppended(pending)
                else CoreEvent.MessageUpdated(pending)
            Mutation(
                pending,
                listOf(
                    appended,
                    CoreEvent.ConversationChanged(summary),
                    CoreEvent.ConversationsChanged(visibleConversationCountLocked()),
                ),
            )
        }
        emitAll(prepared.events)
        delay(config.sendSettleDelayMs)
        val settlement: Mutation<SettlementOutcome> = mutex.withLock {
            requireRunningLocked()
            val current = messageStore[conversationId]
                ?.firstOrNull { it.rowId == prepared.result.rowId }
                ?: throw CoreException(CoreFailure.NotReady("待结算消息已不存在"))
            val outcome = settleLocked(current)
            // 只有服务端成功（含 Fake 结算成功）才与 FFI mark_bound 同口径释放该 fileId 的草稿名额；
            // 失败保持 count（Android 本地由新的 release_draft API 在 consume 时先清）。
            if (outcome.result.failure == null) markDraftBoundLocked(attachments)
            outcome
        }
        emitAll(settlement.events)
        settlement.result.failure?.let { throw CoreException(it) }
        return settlement.result.message
    }

    /** 与 FFI mark_bound 同口径：把 ready 项的草稿名额释放（同 conversation 的 fileId 匹配）。 */
    private fun markDraftBoundLocked(attachments: List<AttachmentInfo>) {
        val fileIds = attachments.map { it.fileId }.toSet()
        if (fileIds.isEmpty()) return
        for ((id, record) in fakeUploads.entries.toList()) {
            if (record.draftReleased) continue
            val fileId = record.view.attachment?.fileId ?: continue
            if (fileId in fileIds) {
                fakeUploads[id] = record.copy(draftReleased = true)
            }
        }
    }

    /** 测试：该会话当前占用 per-conv draft 名额的 upload 数（expired/cancelled/released 不计）。 */
    fun attachmentDraftActiveCountForTest(conversationId: String): Int {
        val now = config.now()
        return fakeUploads.values.count {
            it.request.conversationId == conversationId && it.countsTowardDraft(now)
        }
    }

    override suspend fun attachmentLimits(): AttachmentLimits =
        mutex.withLock { attachmentLimitsForTest }

    override suspend fun refreshAttachmentLimits(): AttachmentLimits {
        pause()
        return mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            attachmentLimitsRefreshCalls += 1
            failNextAttachmentLimitsRefresh?.let {
                failNextAttachmentLimitsRefresh = null
                throw CoreException(it)
            }
            attachmentLimitsForTest
        }
    }

    override suspend fun attachmentUsage(): AttachmentUsage =
        mutex.withLock { attachmentUsageForTest }

    override suspend fun refreshAttachmentUsage(): AttachmentUsage {
        pause()
        return mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            attachmentUsageRefreshCalls += 1
            failNextAttachmentUsageRefresh?.let {
                failNextAttachmentUsageRefresh = null
                throw CoreException(it)
            }
            attachmentUsageForTest
        }
    }


    private fun cleanupPreviewOrDefaultLocked(): AttachmentCleanupPreview {
        attachmentCleanupPreviewForTest?.let { return it }
        return AttachmentCleanupPreview(
            cutoffAt = config.now() - 7L * 24L * 3600L * 1000L,
            buckets = AttachmentCleanupScope.entries.map {
                AttachmentCleanupBucket(scope = it.wire, fileCount = 0L, bytes = 0L)
            },
            usage = attachmentUsageForTest,
        )
    }

    override suspend fun attachmentCleanupPreview(): AttachmentCleanupPreview {
        pause()
        return mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            attachmentCleanupPreviewCalls += 1
            failNextAttachmentCleanupPreview?.let {
                failNextAttachmentCleanupPreview = null
                throw CoreException(it)
            }
            val preview = cleanupPreviewOrDefaultLocked()
            // 与 core 一致：preview 成功也回写 attachment usage cache。
            attachmentUsageForTest = preview.usage
            preview
        }
    }

    override suspend fun cleanupAttachments(scope: String): AttachmentCleanupResult {
        pause()
        if (AttachmentCleanupScope.fromWire(scope) == null) {
            throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "unknown attachment cleanup scope")
        }
        return mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            attachmentCleanupCalls += scope
            failNextCleanupAttachments?.let {
                failNextCleanupAttachments = null
                throw CoreException(it)
            }
            val preview = cleanupPreviewOrDefaultLocked()
            val bucket = preview.bucketFor(AttachmentCleanupScope.fromWire(scope)!!)
            val result = attachmentCleanupResultForTest ?: AttachmentCleanupResult(
                scope = scope,
                removedFiles = bucket.fileCount,
                removedBytes = bucket.bytes,
                usage = AttachmentUsage(
                    usedBytes = (preview.usage.usedBytes - bucket.bytes).coerceAtLeast(0L),
                    quotaBytes = preview.usage.quotaBytes,
                    fileCount = (preview.usage.fileCount - bucket.fileCount).coerceAtLeast(0L),
                ),
            )
            attachmentUsageForTest = result.usage
            // 模拟 server 幂等/状态变化：被清理 bucket 归零；all 归零；跨 bucket 同步。
            if (attachmentCleanupPreviewForTest != null) {
                val updatedBuckets = preview.buckets.map { b ->
                    when {
                        scope == AttachmentCleanupScope.ALL.wire -> b.copy(fileCount = 0L, bytes = 0L)
                        b.scope == scope -> b.copy(fileCount = 0L, bytes = 0L)
                        b.scope == AttachmentCleanupScope.ALL.wire -> b.copy(
                            fileCount = (b.fileCount - result.removedFiles).coerceAtLeast(0L),
                            bytes = (b.bytes - result.removedBytes).coerceAtLeast(0L),
                        )
                        else -> b
                    }
                }
                attachmentCleanupPreviewForTest = preview.copy(buckets = updatedBuckets, usage = result.usage)
            }
            result
        }
    }
    /** 测试：注入任意上传状态并发出与真实 FFI 同形的 AttachmentUploadUpdated 事件。 */
    suspend fun updateAttachmentUploadForTest(
        uploadId: Long,
        transform: (AttachmentUploadView) -> AttachmentUploadView,
    ): AttachmentUploadView {
        val updated = mutex.withLock {
            val record = fakeUploads[uploadId]
                ?: error("unknown fake upload id: $uploadId")
            val next = transform(record.view)
            fakeUploads[uploadId] = record.copy(view = next)
            next
        }
        _events.emit(CoreEvent.AttachmentUploadUpdated(updated))
        return updated
    }

    /** 测试：上传成功（Ready，带 server 200 快照与可选 TTL）。 */
    suspend fun completeAttachmentUploadForTest(
        uploadId: Long,
        expiresAtMs: Long? = config.now() + AttachmentLimits.Defaults.attachmentPendingTtlMs,
        mime: String = "application/octet-stream",
        fileId: String = uploadId.toString(16).padStart(32, '0'),
    ): AttachmentUploadView = updateAttachmentUploadForTest(uploadId) { view ->
        val name = fakeUploads[uploadId]?.request?.displayName ?: "attachment-$uploadId"
        view.copy(
            state = AttachmentUploadState.READY,
            bytesSent = view.totalBytes,
            attachment = AttachmentInfo(
                fileId = fileId,
                kind = "chat",
                name = name,
                mime = mime,
                size = view.totalBytes,
                durationMs = null,
            ),
            expiresAtMs = expiresAtMs,
            error = null,
        )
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
    override suspend fun startAttachmentDownload(
        fileId: String,
        destPath: String,
        downloadClass: AttachmentDownloadClass,
        origin: AttachmentDownloadOrigin,
    ): AttachmentDownload {
        pause()
        mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
        }
        attachmentDownloadCalls += fileId to destPath
        attachmentDownloadStartCalls += AttachmentDownloadStartCall(fileId, destPath, downloadClass, origin)
        val handle = FakeAttachmentDownloadHandle(this, fileId, destPath, downloadClass, origin)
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
        avatar: String?,
        visibility: String?,
    ): AgentSummary {
        pause()
        if (name == null && avatar == null && visibility == null) {
            throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "至少提供一个要修改的字段")
        }
        val normalizedName = name?.let { validateAgentName(it) }
        visibility?.let { validateAgentVisibility(it) }
        // 与真实 core 一致：avatar 原样上送，服务端负责字节上限/格式校验（Some("") 清空）。
        return mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            val agent = agentStore[agentId]
                ?: throw protocol(404, CoreErrorCodes.AGENT_NOT_FOUND, "agent 不存在")
            val updated = agent.copy(
                name = normalizedName ?: agent.name,
                avatar = if (avatar != null) avatar.ifEmpty { null } else agent.avatar,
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
    // 群聊一期（Fake 内存模拟；权限/校验的权威仍在 server，这里只模拟核心结果/错误）
    // -----------------------------------------------------------------

    override suspend fun createGroup(
        name: String,
        agentIds: List<String>,
        settings: GroupSettingsPatch?,
    ): ConversationSummary {
        pause()
        val step: Mutation<ConversationSummary> = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            failNextCreateGroup?.let { failNextCreateGroup = null; throw CoreException(it) }
            val normalizedName = validateGroupName(name)
            val agents = agentIds.distinct().map { agentId ->
                agentStore[agentId]
                    ?: throw protocol(400, CoreErrorCodes.INVALID_MEMBER, "agent 不存在或不属于当前账号：$agentId")
            }
            val base = defaultGroupSettings()
            val requestedPolicy = settings?.userInvitePolicy
            if (requestedPolicy != null && requestedPolicy !in GROUP_USER_INVITE_POLICIES) {
                throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "userInvitePolicy 非法")
            }
            val effective = GroupSettings(
                userInvitePolicy = requestedPolicy ?: base.userInvitePolicy,
                agentInviteEnabled = settings?.agentInviteEnabled ?: base.agentInviteEnabled,
                maxMembers = base.maxMembers,
            )
            if (agents.isNotEmpty() && !effective.agentInviteEnabled) {
                throw protocol(403, CoreErrorCodes.AGENT_INVITE_DISABLED, "已关闭 agent 邀请")
            }
            if (1 + agents.size > effective.maxMembers) {
                throw protocol(409, CoreErrorCodes.MEMBER_LIMIT_EXCEEDED, "群成员数量已达上限")
            }
            val now = config.now()
            val groupId = "g${nextGroupId++}"
            val members = buildList {
                add(meConversationMember().copy(joinedAt = now))
                agents.forEach { agent -> add(agentConversationMember(agent).copy(joinedAt = now)) }
            }
            val summary = ConversationSummary(
                conversationId = groupId,
                type = ConversationType.GROUP,
                title = normalizedName,
                lastSeq = 0L,
                readSeq = 0L,
                unreadCount = 0,
                lastPreview = null,
                lastMessageAt = now,
                updatedAt = now,
                members = members,
                settings = effective,
            )
            conversationStore[groupId] = summary
            messageStore[groupId] = mutableListOf()
            lastSeqByConversation[groupId] = 0L
            hiddenConversationIds.remove(groupId)
            hiddenAtByConversation.remove(groupId)
            Mutation(summary, listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked())))
        }
        emitAll(step.events)
        return step.result
    }

    override suspend fun renameGroup(groupId: String, name: String): ConversationSummary {
        pause()
        val step: Mutation<ConversationSummary> = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            failNextRenameGroup?.let { failNextRenameGroup = null; throw CoreException(it) }
            val group = requireGroupLocked(groupId)
            requireGroupOwnerLocked(group)
            val normalizedName = validateGroupName(name)
            val updated = group.copy(title = normalizedName, updatedAt = config.now())
            conversationStore[groupId] = updated
            Mutation(updated, listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked())))
        }
        emitAll(step.events)
        return step.result
    }

    override suspend fun updateGroupSettings(
        groupId: String,
        patch: GroupSettingsPatch,
    ): GroupSettings {
        pause()
        val step: Mutation<GroupSettings> = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            failNextUpdateGroupSettings?.let { failNextUpdateGroupSettings = null; throw CoreException(it) }
            val group = requireGroupLocked(groupId)
            requireGroupOwnerLocked(group)
            if (patch.userInvitePolicy == null && patch.agentInviteEnabled == null) {
                throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "至少提供一个要修改的设置字段")
            }
            if (patch.userInvitePolicy != null && patch.userInvitePolicy !in GROUP_USER_INVITE_POLICIES) {
                throw protocol(400, CoreErrorCodes.INVALID_REQUEST, "userInvitePolicy 非法")
            }
            val current = group.settings ?: defaultGroupSettings()
            val updated = current.copy(
                userInvitePolicy = patch.userInvitePolicy ?: current.userInvitePolicy,
                agentInviteEnabled = patch.agentInviteEnabled ?: current.agentInviteEnabled,
            )
            conversationStore[groupId] = group.copy(settings = updated, updatedAt = config.now())
            Mutation(updated, listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked())))
        }
        emitAll(step.events)
        return step.result
    }

    override suspend fun addGroupAgent(groupId: String, agentId: String): ConversationSummary {
        pause()
        val step: Mutation<ConversationSummary> = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            failNextAddGroupAgent?.let { failNextAddGroupAgent = null; throw CoreException(it) }
            val group = requireGroupLocked(groupId)
            requireGroupOwnerLocked(group)
            val settings = group.settings ?: defaultGroupSettings()
            if (!settings.agentInviteEnabled) {
                throw protocol(403, CoreErrorCodes.AGENT_INVITE_DISABLED, "已关闭 agent 邀请")
            }
            val agent = agentStore[agentId]
                ?: throw protocol(400, CoreErrorCodes.INVALID_MEMBER, "agent 不存在或不属于当前账号：$agentId")
            if (group.members.any { it.kind == MemberKind.AGENT && it.id == agentId }) {
                throw protocol(409, CoreErrorCodes.ALREADY_MEMBER, "agent 已在群聊中")
            }
            if (group.members.size + 1 > settings.maxMembers) {
                throw protocol(409, CoreErrorCodes.MEMBER_LIMIT_EXCEEDED, "群成员数量已达上限")
            }
            val updated = group.copy(
                members = group.members + agentConversationMember(agent).copy(joinedAt = config.now()),
                updatedAt = config.now(),
            )
            conversationStore[groupId] = updated
            Mutation(updated, listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked())))
        }
        emitAll(step.events)
        return step.result
    }

    override suspend fun removeGroupMember(
        groupId: String,
        memberKind: String,
        memberId: String,
    ): ConversationSummary {
        pause()
        val step: Mutation<ConversationSummary> = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            failNextRemoveGroupMember?.let { failNextRemoveGroupMember = null; throw CoreException(it) }
            val group = requireGroupLocked(groupId)
            requireGroupOwnerLocked(group)
            if (memberKind == MemberKind.ACCOUNT.wire) {
                throw protocol(403, CoreErrorCodes.CANNOT_REMOVE_OWNER, "不能移除群主")
            }
            if (memberKind != MemberKind.AGENT.wire) {
                throw protocol(400, CoreErrorCodes.INVALID_MEMBER, "一期仅支持移除 agent 成员")
            }
            val index = group.members.indexOfFirst { it.kind == MemberKind.AGENT && it.id == memberId }
            if (index < 0) throw protocol(404, CoreErrorCodes.GROUP_NOT_FOUND, "群成员不存在")
            val updated = group.copy(
                members = group.members.filterIndexed { i, _ -> i != index },
                updatedAt = config.now(),
            )
            conversationStore[groupId] = updated
            Mutation(updated, listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked())))
        }
        emitAll(step.events)
        return step.result
    }

    override suspend fun dissolveGroup(groupId: String) {
        pause()
        val events: List<CoreEvent> = mutex.withLock {
            requireRunningLocked()
            requireAuthenticatedLocked()
            failNextDissolveGroup?.let { failNextDissolveGroup = null; throw CoreException(it) }
            val group = requireGroupLocked(groupId)
            requireGroupOwnerLocked(group)
            hiddenConversationIds += groupId
            hiddenAtByConversation[groupId] = config.now()
            dissolvedGroupIds += groupId
            pendingWarmStore.remove(groupId)
            listOf(CoreEvent.ConversationsChanged(visibleConversationCountLocked()))
        }
        emitAll(events)
    }

    private fun validateGroupName(raw: String): String {
        val normalized = raw.trim()
        val count = normalized.codePointCount(0, normalized.length)
        if (count !in 1..40 || normalized.any { it.isISOControl() }) {
            throw protocol(400, CoreErrorCodes.INVALID_GROUP_NAME, "群聊名称需为 1–40 个字符且不含控制字符")
        }
        return normalized
    }

    private fun defaultGroupSettings(): GroupSettings =
        GroupSettings(userInvitePolicy = "owner_only", agentInviteEnabled = true, maxMembers = 50L)

    private fun requireGroupLocked(groupId: String): ConversationSummary {
        val group = conversationStore[groupId]
        if (group == null || group.type != ConversationType.GROUP || groupId in dissolvedGroupIds) {
            throw protocol(404, CoreErrorCodes.GROUP_NOT_FOUND, "群聊不存在或已被解散：$groupId")
        }
        return group
    }

    private fun requireGroupOwnerLocked(group: ConversationSummary) {
        val ownerId = group.members.firstOrNull {
            it.kind == MemberKind.ACCOUNT && it.role == MemberRole.OWNER
        }?.id
        if (ownerId != account.accountId) {
            throw protocol(403, CoreErrorCodes.NOT_GROUP_OWNER, "只有群主可以管理群聊")
        }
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
            hiddenAtByConversation.remove(conversationId)
            Mutation(
                message,
                listOf(
                    CoreEvent.MessageAppended(message, replay = replay),
                    CoreEvent.ConversationChanged(updated),
                    // H4：普通会话 lastMessageAt 变化 → 让 ViewModel 重取 core canonical 快照（与 bridge 对齐）。
                    CoreEvent.ConversationsChanged(visibleConversationCountLocked()),
                ),
            )
        }
        emitAll(step.events)
        return step.result
    }

    /** 模拟 core 的结构变更事件（**仅 Fake**；warm 成功后的 ConversationsChanged 等测试驱动）。 */
    suspend fun simulateConversationsChanged(
        count: Int = conversationStore.size,
    ) {
        emitAll(listOf(CoreEvent.ConversationsChanged(count)))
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
        fakeUploads.clear()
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
        hiddenAtByConversation.remove(conversation.conversationId)
        return Mutation(
            SettlementOutcome(settled, failure = null),
            listOf(
                CoreEvent.MessageUpdated(settled),
                CoreEvent.ConversationChanged(updated),
                CoreEvent.ConversationsChanged(visibleConversationCountLocked()),
            ),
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

    /** H-4 Fake 镜像：仅同会话、SYNCED、seq>0、非 SYSTEM 的 messageId 可引用；失败抛 invalid_reply。 */
    private fun resolveReplyTargetLocked(conversationId: String, replyToMessageId: String): Message {
        val target = messageStore[conversationId].orEmpty().firstOrNull {
            it.messageId == replyToMessageId &&
                it.state == MessageState.SYNCED &&
                it.seq > 0L &&
                it.sender.kind != SenderKind.SYSTEM
        }
        if (target == null) {
            throw protocol(400, CoreErrorCodes.INVALID_REPLY, "被引用消息不可用或不在当前会话")
        }
        return target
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

    /**
     * Fake 的 core SQL canonical 排序镜像（H4；不是第二个 policy）：
     * hidden_at ASC（visible/hidden 分区，hidden_at ASC）→ pinned_at DESC → lastMessageAt DESC → conversationId ASC。
     * 仅测试用；生产 core 是唯一 owner。
     */
    private fun canonicalConversationOrder(): Comparator<ConversationSummary> =
        compareBy<ConversationSummary> { if (it.conversationId in hiddenConversationIds) 1 else 0 }
            .thenBy {
                if (it.conversationId in hiddenConversationIds) {
                    hiddenAtByConversation[it.conversationId] ?: Long.MAX_VALUE
                } else {
                    0L
                }
            }
            .thenByDescending { it.pinnedAt != null }
            .thenByDescending { it.pinnedAt ?: Long.MIN_VALUE }
            .thenByDescending { it.lastMessageAt }
            .thenBy { it.conversationId }

    /** Fake 的本地会话列表（与 core canonical 一致）；includeHidden 时 visible 全在前、hidden 按 hidden_at。 */
    private fun sortedConversationsLocked(
        limit: Int,
        includeHidden: Boolean,
    ): List<ConversationSummary> = conversationStore.values
        .asSequence()
        .filter { includeHidden || it.conversationId !in hiddenConversationIds }
        .sortedWith(canonicalConversationOrder())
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
        private val FILE_ID_PATTERN = Regex("[0-9a-f]{32}")

        private val GROUP_USER_INVITE_POLICIES = setOf("owner_only", "all_members")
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
/** 一次 Fake `startAttachmentDownload` 的 class/origin 记录（FFI16 适配测试用）。 */
data class AttachmentDownloadStartCall(
    val fileId: String,
    val destPath: String,
    val downloadClass: AttachmentDownloadClass,
    val origin: AttachmentDownloadOrigin,
)

class FakeAttachmentDownloadHandle(
    private val client: FakePodCoreClient,
    val fileId: String,
    val destPath: String,
    val downloadClass: AttachmentDownloadClass = AttachmentDownloadClass.CHAT_ATTACH,
    val downloadOrigin: AttachmentDownloadOrigin = AttachmentDownloadOrigin.EXPLICIT,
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

    @Volatile
    var ackCalls: Int = 0
        private set

    /** 测试钩子：改写进度快照（received/total；total 默认沿用当前值）。 */
    fun setProgress(received: Long, total: Long? = progress.total) {
        progress = AttachmentDownloadProgress(received = received, total = total)
    }

    override fun progress(): AttachmentDownloadProgress = progress

    override fun ackProcessed() {
        ackCalls += 1
        client.attachmentDownloadAckCalls += fileId
    }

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

data class NotificationDispatchCall(
    val input: NotificationGateInput,
    val host: NotificationGateHost,
    val nowMs: Long,
)

/** FFI19 Fake readMessageContext 调用记录（测试断言）。 */
data class ContextReadCall(
    val conversationId: String,
    val targetMessageId: String,
    val targetSeq: Long,
    val limit: Int,
)
