package com.pod.app.feature.podsystem

import com.pod.app.R
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.DeviceRequestFailures
import com.pod.app.bridge.PendingRequest
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.feature.conversations.userMessage
import com.pod.app.ui.text.uiText
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch


/**
 * 「Pod系统」本地合成状态（app 级、按账号隔离）：
 *
 * 数据来源（M4 契约 §4.2）：
 * 1. `CoreEvent.DeviceRequest(event=created)` → 新建/合并 pending 记录（`newDevicePubkey` 只有
 *    事件带；重复的 `(requestId,event,state)` 会被去重，不会重复 `unread++`）。事件不带
 *    `deviceName`/`platform` → 延迟合并触发一次**只补全**的 `pendingRequests()` 对账（见
 *    [scheduleEnrichment]），不失真当前事件数据/终态/未读；
 * 2. `CoreEvent.DeviceRequest(event=resolved)` → 更新终态（approved/rejected/expired/…）；
 * 3. `SessionState.Authenticated` → 读该账号持久化快照 + `pendingRequests()` 对账：
 *    合并 `deviceName`/`platform` 等补充信息；服务端已没有的本地 pending → 记为
 *    `ended`（已到期记 `expired`）；服务端新出现的 pending → 新增（`newDevicePubkey` 缺失，
 *    指纹核对状态为 [FingerprintStatus.UNAVAILABLE]）；
 * 4. `SessionState.LoggedOut` / `PendingApproval` / `Shutdown` → 清空内存（旧账号不再显示）；
 *    `wipe()`（未认证时收到 `ConversationsChanged(0)`）→ 额外清空全部持久化记录；
 * 5. 过期是**派生**的：`state == pending && now >= expiresAt` → 展示 `expired`，不改写原始状态。
 *
 * 批准/拒绝：调用既有 [PodCoreClient.approvePendingRequest] / [PodCoreClient.rejectPendingRequest]；
 * 成功 → 立即落 `approved`/`rejected`（不再是 pending）；失败为 409/404 等 stale 码 → 重新拉
 * `pendingRequests()` 对账（不在列表 → `ended`/`expired`）；其它失败保留 pending 并提示错误。
 *
 * 生命周期：由 `PodApp` 在根 composition 创建（传 `rememberCoroutineScope()`），进程/界面销毁时
 * 调用 [close]；本类自己订阅 `core.sessionState` 与 `core.events`，页面只读 [state]。
 *
 * @param storage 账号级持久化（生产 `AndroidPodSystemStorage`，单测 `InMemoryPodSystemStorage`）。
 * @param scope 收集事件/执行批准拒绝的协程作用域；单测传 `Dispatchers.Unconfined`。
 * @param now 时钟注入（毫秒；过期判定/活动时间戳用；单测固定时间）。
 * @param enrichDebounceMs 收到新鲜 `created` 后，延迟多少毫秒再拉 `pendingRequests()` 补全
 *   `deviceName`/`platform`（多次 created 会合并；单测传 0 同步执行或传小值验证合并）。
 */
class PodSystemStore(
    private val core: PodCoreClient,
    private val storage: PodSystemStorage,
    private val scope: CoroutineScope,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val enrichDebounceMs: Long = DEFAULT_ENRICH_DEBOUNCE_MS,
) {
    private val _state = MutableStateFlow(PodSystemState())

    /** 唯一状态快照（Compose/会话列表/通知协调器共用）。 */
    val state: StateFlow<PodSystemState> = _state.asStateFlow()

    /** 已处理事件去重 key（`requestId\u0000event\u0000state`；持久化，重启后仍去重）。 */
    private val seenEvents = LinkedHashSet<String>()

    private var accountId: String? = null

    /** 账号/会话代次：登录/登出/切账号递增，迟到结果按代次丢弃。 */
    private var generation: Long = 0L

    /** 记录变更代次：事件/操作递增；`pendingRequests()` 对账期间有变更则丢弃过期快照。 */
    private var mutationSeq: Long = 0L

    private var reconcileJob: Job? = null

    /** 完整对账的轮次；清空历史触发重拉或会话切换时递增，旧轮次的结果一律不再写状态。 */
    private var reconcileEpoch: Long = 0L
    private var enrichJob: Job? = null
    private var enrichDirty: Boolean = false
    private val jobs = ArrayList<Job>(2)

    init {
        jobs += scope.launch { core.sessionState.collect(::onSessionState) }
        jobs += scope.launch { core.events.collect(::onEvent) }
    }

    /** 停止收集（释放协程；由根 composition 的 DisposableEffect 调用）。 */
    fun close() {
        reconcileJob?.cancel()
        reconcileJob = null
        resetEnrichment()
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    /** 当前未读数（仅已认证时可能非 0）。 */
    val unreadCount: Int get() = _state.value.unreadCount

    /** 最近活动时间（毫秒；无记录为 0）。 */
    val lastActivity: Long get() = _state.value.lastActivity

    /** 注入时钟的当前时刻（UI 派生过期时读取，保持与 store 的时钟一致）。 */
    fun nowMs(): Long = now()

    /**
     * 标记 Pod系统 会话已读：清掉所有记录的未读标记并持久化（幂等）。
     *
     * 打开 Pod系统 详情页/停留在详情页期间调用；通知协调器观察到 `unreadCount == 0` 时
     * 会取消 `pod_system` 的通知。
     */
    fun markRead() {
        val current = _state.value
        if (current.accountId == null) return
        if (current.entries.none { it.unread }) return
        val entries = current.entries.map { if (it.unread) it.copy(unread = false) else it }
        _state.value = current.copy(entries = entries)
        persist(entries)
    }

    /**
     * 清空本机 Pod系统历史（仅本机；不联网、不写服务端审计）：
     * 删除此刻所有非待批准记录（已批准/已拒绝/已过期/已作废/已结束，以及逻辑过期的 pending），
     * 只保留 [PodSystemEntry.isPendingNow] 为 true 的请求，保留项原样不动（包括 unread 标记）。
     * 过滤后的 entries 立即持久化；`seenEvents` 原样保留，迟到的重复事件不会复活已清空记录。
     *
     * @return 实际清除的条数；未认证或没有可清空记录时返回 0，状态/存储不变。
     */
    fun clearHistory(nowMs: Long = now()): Int {
        val current = _state.value
        if (current.accountId == null) return 0
        val entries = current.entries.filter { it.isPendingNow(nowMs) }
        val removed = current.entries.size - entries.size
        if (removed == 0) return 0
        // 在途的登录后对账必须被本清空作废（避免旧快照回写），但清空不能把它丢掉不补：
        // 作废旧轮次后立刻按当前 mutationSeq 重拉一份服务端 pending 快照重建。
        val hadInFlightReconcile = reconcileJob?.isActive == true
        mutationSeq += 1
        _state.value = current.copy(
            entries = entries,
            notice = PodSystemNotice(
                message = uiText(R.string.pod_system_notice_history_cleared, removed),
                kind = PodSystemNoticeKind.INFO,
            ),
            reconciling = if (hadInFlightReconcile) true else current.reconciling,
        )
        persist(entries)
        if (hadInFlightReconcile) {
            val oldReconcile = reconcileJob
            val token = generation
            val epoch = ++reconcileEpoch
            reconcileJob = scope.launch {
                reconcilePending(token, current.accountId!!, enrichOnly = false, fullReconcileEpoch = epoch)
            }
            oldReconcile?.cancel()
        }
        return removed
    }

    /** 关闭操作提示横幅。 */
    fun dismissNotice() {
        _state.update { it.copy(notice = null) }
    }

    /** 批准一条待批准请求（确认弹窗确认后调用；进行中/非 pending/已过期时忽略）。 */
    fun approve(requestId: String) {
        decide(requestId, PodSystemDecision.APPROVE)
    }

    /** 拒绝一条待批准请求（确认弹窗确认后调用；进行中/非 pending/已过期时忽略）。 */
    fun reject(requestId: String) {
        decide(requestId, PodSystemDecision.REJECT)
    }

    // -----------------------------------------------------------------
    // 会话 / 账号
    // -----------------------------------------------------------------

    private fun onSessionState(state: SessionState) {
        when (state) {
            is SessionState.Authenticated -> onAuthenticated(state.account.accountId)
            SessionState.LoggedOut, is SessionState.PendingApproval -> clearSession()
        }
    }

    private fun onAuthenticated(rawAccountId: String) {
        val newAccountId = rawAccountId.trim()
        if (newAccountId.isEmpty()) {
            clearSession()
            return
        }
        if (accountId == newAccountId && _state.value.accountId == newAccountId) return
        generation += 1
        mutationSeq = 0L
        reconcileJob?.cancel()
        reconcileJob = null
        resetEnrichment()
        accountId = newAccountId

        val persisted = storage.load(newAccountId) ?: PodSystemPersisted()
        seenEvents.clear()
        seenEvents.addAll(persisted.seenEvents)
        trimSeenEvents()
        val entries = sortEntries(persisted.entries.distinctBy { it.requestId }).take(MAX_ENTRIES)
        _state.value = PodSystemState(
            accountId = newAccountId,
            entries = entries,
            reconciling = true,
            action = null,
            notice = null,
        )
        val token = generation
        val epoch = ++reconcileEpoch
        reconcileJob = scope.launch {
            reconcilePending(token, newAccountId, enrichOnly = false, fullReconcileEpoch = epoch)
        }
    }

    private fun clearSession() {
        generation += 1
        mutationSeq = 0L
        reconcileEpoch += 1
        reconcileJob?.cancel()
        reconcileJob = null
        resetEnrichment()
        accountId = null
        seenEvents.clear()
        _state.value = PodSystemState()
    }

    private fun onEvent(event: CoreEvent) {
        when (event) {
            is CoreEvent.DeviceRequest -> onDeviceRequest(event)
            is CoreEvent.ConversationsChanged -> {
                // 只有 wipe() 会在未认证态投递 ConversationsChanged(0)（logout 只投 SessionStateChanged）。
                // 这是本层能拿到的唯一「清空本机数据」信号：清内存 + 清全部账号的持久化记录。
                if (event.count == 0 && core.sessionState.value !is SessionState.Authenticated) {
                    if (accountId != null) clearSession()
                    storage.clearAll()
                }
            }
            // 认证失效（401/设备被吊销）：core 会切 LoggedOut；这里也主动清内存，旧账号记录不残留。
            is CoreEvent.AuthRequired, CoreEvent.Shutdown -> clearSession()
            // FFI19：PodSystem 永不置顶/不提供免打扰，偏好事件与本层无关（显式 no-op）。
            is CoreEvent.ConversationPreferenceChanged -> Unit
            else -> Unit // 其余事件与 Pod系统 无关
        }
    }

    // -----------------------------------------------------------------
    // DeviceRequest 事件
    // -----------------------------------------------------------------

    private fun onDeviceRequest(event: CoreEvent.DeviceRequest) {
        val activeAccount = accountId ?: return
        val requestId = event.requestId.trim()
        if (requestId.isEmpty()) return
        val eventName = event.event.trim().lowercase(Locale.ROOT)
        if (eventName != PodSystemContract.EVENT_CREATED &&
            eventName != PodSystemContract.EVENT_RESOLVED
        ) {
            return // 未知 event 原样容忍：不崩溃、不缺省改状态
        }
        val state = event.state.trim().ifEmpty {
            if (eventName == PodSystemContract.EVENT_CREATED) {
                PodSystemContract.STATE_PENDING
            } else {
                PodSystemContract.STATE_ENDED
            }
        }
        val key = dedupeKey(requestId, eventName, state)
        if (key in seenEvents) return
        seenEvents += key
        trimSeenEvents()
        val current = _state.value
        if (current.accountId != activeAccount) return
        mutationSeq += 1
        val existing = current.entries.firstOrNull { it.requestId == requestId }
        val updated = if (eventName == PodSystemContract.EVENT_CREATED) {
            mergeCreated(existing, event, state, requestId)
        } else {
            mergeResolved(existing, event, state, requestId)
        }
        val next = if (existing == null) {
            current.entries + updated
        } else {
            current.entries.map { if (it.requestId == requestId) updated else it }
        }
        val entries = sortEntries(next).take(MAX_ENTRIES)
        _state.value = current.copy(entries = entries)
        persist(entries)
        // created 事件没有 deviceName/platform（服务端 pending 列表才有）；延迟合并拉一次
        // pendingRequests() 做「只补全」对账（不按缺失结束、不回退终态/未读/事件字段）。
        // resolved 若仍缺名字（例如 created 后很快被别处处理、补全还没轮到）也顺带补一次：
        // 服务端 pending 快照若仍含该请求就能补上，否则无变化。
        val wantsEnrichment = when (eventName) {
            PodSystemContract.EVENT_CREATED -> PodSystemContract.isPending(updated.state)
            PodSystemContract.EVENT_RESOLVED -> updated.deviceName.isBlank()
            else -> false
        }
        if (wantsEnrichment) {
            scheduleEnrichment(activeAccount)
        }
    }

    private fun mergeCreated(
        existing: PodSystemEntry?,
        event: CoreEvent.DeviceRequest,
        state: String,
        requestId: String,
    ): PodSystemEntry {
        val eventTime = event.serverTime.takeIf { it > 0L } ?: now()
        val normalizedState = state.ifBlank { PodSystemContract.STATE_PENDING }
        if (existing == null) {
            return PodSystemEntry(
                requestId = requestId,
                state = normalizedState,
                deviceId = event.deviceId.trim(),
                newDevicePubkey = event.newDevicePubkey.trim(),
                fingerprint = event.fingerprint.trim(),
                roles = event.roles,
                expiresAt = event.expiresAt,
                serverTime = event.serverTime,
                createdAt = eventTime,
                updatedAt = eventTime,
                unread = true,
                lastEvent = PodSystemContract.EVENT_CREATED,
            )
        }
        val merged = existing.copy(
            deviceId = event.deviceId.trim().ifEmpty { existing.deviceId },
            newDevicePubkey = event.newDevicePubkey.trim().ifEmpty { existing.newDevicePubkey },
            fingerprint = event.fingerprint.trim().ifEmpty { existing.fingerprint },
            roles = event.roles.ifEmpty { existing.roles },
            expiresAt = event.expiresAt.takeIf { it > 0L } ?: existing.expiresAt,
            serverTime = event.serverTime.takeIf { it > 0L } ?: existing.serverTime,
            createdAt = if (existing.createdAt > 0L) existing.createdAt else eventTime,
        )
        val existingRaw = existing.state.trim().lowercase(Locale.ROOT)
        val revivable = existingRaw == PodSystemContract.STATE_PENDING ||
            existingRaw == PodSystemContract.STATE_ENDED ||
            existingRaw == PodSystemContract.STATE_EXPIRED
        return if (revivable) {
            // 新建/合并 pending：这是新的活动 → unread++（记录级未读标记；去重已挡住重复 created）。
            merged.copy(
                state = normalizedState,
                updatedAt = maxOf(existing.updatedAt, eventTime),
                unread = true,
                lastEvent = PodSystemContract.EVENT_CREATED,
            )
        } else {
            // 已批准/已拒绝/已作废等已知终态：迟到的 created 不得复活/回退状态，也不加未读。
            merged.copy(
                state = existing.state,
                updatedAt = existing.updatedAt,
                unread = existing.unread,
                lastEvent = existing.lastEvent,
            )
        }
    }

    private fun mergeResolved(
        existing: PodSystemEntry?,
        event: CoreEvent.DeviceRequest,
        state: String,
        requestId: String,
    ): PodSystemEntry {
        val eventTime = event.serverTime.takeIf { it > 0L } ?: now()
        val terminalState = state.ifBlank { PodSystemContract.STATE_ENDED }
        if (existing == null) {
            // 没见过的请求直接拿到 resolved（例如别的设备已批准）：落终态；这是一条新的系统活动。
            return PodSystemEntry(
                requestId = requestId,
                state = terminalState,
                deviceId = event.deviceId.trim(),
                newDevicePubkey = event.newDevicePubkey.trim(),
                fingerprint = event.fingerprint.trim(),
                roles = event.roles,
                expiresAt = event.expiresAt,
                serverTime = event.serverTime,
                createdAt = eventTime,
                updatedAt = eventTime,
                unread = true,
                lastEvent = PodSystemContract.EVENT_RESOLVED,
            )
        }
        return existing.copy(
            state = terminalState,
            deviceId = event.deviceId.trim().ifEmpty { existing.deviceId },
            newDevicePubkey = event.newDevicePubkey.trim().ifEmpty { existing.newDevicePubkey },
            fingerprint = event.fingerprint.trim().ifEmpty { existing.fingerprint },
            roles = event.roles.ifEmpty { existing.roles },
            expiresAt = event.expiresAt.takeIf { it > 0L } ?: existing.expiresAt,
            serverTime = event.serverTime.takeIf { it > 0L } ?: existing.serverTime,
            createdAt = if (existing.createdAt > 0L) existing.createdAt else eventTime,
            updatedAt = maxOf(existing.updatedAt, eventTime),
            // 未读标记保持不变：pending 时未读则仍显示未读；已读后 resolved 不再把它重新标未读。
            unread = existing.unread,
            lastEvent = PodSystemContract.EVENT_RESOLVED,
        )
    }

    // -----------------------------------------------------------------
    // 登录后 pendingRequests() 对账
    // -----------------------------------------------------------------

    /**
     * `pendingRequests()` 对账（两种模式，同一套合并逻辑）：
     *
     * - `enrichOnly = false`（登录/切账号后的重建）：额外把「本地 pending、服务端已无」的记录
     *   按到期情况落 `expired`/`ended`；结束时清 `reconciling`。对账期间有事件/操作落地 →
     *   丢弃这份可能过期的快照（事件更权威）。
     * - `enrichOnly = true`（收到新鲜 `created` 后的延迟补全）：只合并服务端快照里仍存在/新出现的
     *   pending 的 `deviceName`/`platform` 等字段；**不**把服务端快照里缺席的本地 pending 标
     *   `ended`（created 刚到时列表可能尚未收敛，不能误杀当前事件），也不改未读/活动时间；
     *   无变化时不写状态/存储。
     */
    private suspend fun reconcilePending(
        token: Long,
        targetAccount: String,
        enrichOnly: Boolean,
        fullReconcileEpoch: Long? = null,
    ) {
        val seqAtStart = mutationSeq
        val serverPending: List<PendingRequest> = try {
            core.pendingRequests()
        } catch (_: CoreException) {
            // 对账失败不致命：保留持久化内容；不向用户弹错误（下次认证/操作再对账）。
            if (!enrichOnly && isCurrentFullReconcile(token, targetAccount, fullReconcileEpoch)) {
                _state.update { state ->
                    if (state.accountId == targetAccount) state.copy(reconciling = false) else state
                }
            }
            return
        }
        if (token != generation || accountId != targetAccount) return
        if (!enrichOnly && !isCurrentFullReconcile(token, targetAccount, fullReconcileEpoch)) return
        if (mutationSeq != seqAtStart) {
            // 对账期间有事件/操作落地：事件更新更权威，丢弃这份可能过期的快照。
            // 只有当前轮次有权清 reconciling；已被清空重拉/会话切换作废的旧轮次直接退出。
            if (!enrichOnly && isCurrentFullReconcile(token, targetAccount, fullReconcileEpoch)) {
                _state.update { state ->
                    if (state.accountId == targetAccount) state.copy(reconciling = false) else state
                }
            }
            return
        }
        val current = _state.value
        if (current.accountId != targetAccount) return
        val entries = reconcileEntries(
            current = current.entries,
            serverPending = serverPending,
            nowMs = now(),
            markMissing = !enrichOnly,
        ).take(MAX_ENTRIES)
        if (enrichOnly) {
            // 补全对账：没有实际变化就不改状态、不写存储（避免无意义的列表重排/重组）。
            if (entries == current.entries) return
            _state.value = current.copy(entries = entries)
            persist(entries)
            return
        }
        _state.value = current.copy(entries = entries, reconciling = false)
        persist(entries)
    }

    private fun isCurrentFullReconcile(token: Long, targetAccount: String, fullReconcileEpoch: Long?): Boolean =
        token == generation &&
            accountId == targetAccount &&
            (fullReconcileEpoch == null || fullReconcileEpoch == reconcileEpoch)

    /**
     * 收到新鲜 `created`（pending）后安排一次**延迟合并**的补全对账（`resolved` 仍缺设备名时也触发）：
     *
     * - `enrichDebounceMs` 窗口内的多次 created 只触发一次 `pendingRequests()`（debounce）；
     * - 若补全请求在途时又有新 created，不取消在途命令，只记 dirty；本轮结束后再补一次
     *   （coalesce，最多每轮一次）；
     * - 会话切换/登出（代次变化）时直接放弃，不污染新账号；
     * - 补全期间若发生其它事件/批准动作（`mutationSeq` 变化），`reconcilePending` 会丢弃快照。
     */
    private fun scheduleEnrichment(account: String) {
        val token = generation
        if (enrichJob?.isActive == true) {
            enrichDirty = true
            return
        }
        enrichJob = scope.launch {
            if (enrichDebounceMs > 0L) delay(enrichDebounceMs)
            while (true) {
                enrichDirty = false
                if (token != generation || accountId != account) return@launch
                reconcilePending(token, account, enrichOnly = true)
                if (!enrichDirty) break
            }
        }
    }

    private fun resetEnrichment() {
        enrichJob?.cancel()
        enrichJob = null
        enrichDirty = false
    }

    /**
     * 用服务端待批准快照重建/补全 pending：
     * - 服务端有、本地无 → 新增 pending（`newDevicePubkey` 未知，指纹核对为 UNAVAILABLE）；
     * - 两边都有 → **只补全** `deviceName`/`platform`（服务端优先）；`deviceId`/`fingerprint`/`roles`/
     *   `expiresAt` 等以本地事件数据为准（仅本地缺省时用服务端值）；`newDevicePubkey`/
     *   未读标记/活动时间保持本地事件值；已批准/已拒绝/已作废/已过期等已知终态不回退；
     * - 本地 pending、服务端没有 → **仅 `markMissing = true` 时**按到期情况落 `expired`/`ended`
     *   （`enrichOnly` 补全对账绝不按缺席结束，避免刚 created 的请求因列表延迟被误杀）；
     * - `ended`（未知终态）可被重新发现恢复为 pending；已知终态不可。
     */
    private fun reconcileEntries(
        current: List<PodSystemEntry>,
        serverPending: List<PendingRequest>,
        nowMs: Long,
        markMissing: Boolean,
    ): List<PodSystemEntry> {
        val byId = LinkedHashMap<String, PodSystemEntry>()
        for (entry in current) byId[entry.requestId] = entry
        val serverIds = HashSet<String>()
        for (request in serverPending) {
            val id = request.requestId.trim()
            if (id.isEmpty()) continue
            serverIds += id
            val serverState = request.state.trim().ifEmpty { PodSystemContract.STATE_PENDING }
            val existing = byId[id]
            if (existing == null) {
                byId[id] = PodSystemEntry(
                    requestId = id,
                    state = serverState,
                    deviceId = request.deviceId.trim(),
                    newDevicePubkey = "",
                    fingerprint = request.fingerprint.trim(),
                    roles = request.roles,
                    expiresAt = request.expiresAt,
                    serverTime = 0L,
                    createdAt = request.createdAt.takeIf { it > 0L } ?: nowMs,
                    updatedAt = nowMs,
                    deviceName = request.deviceName.trim(),
                    platform = request.platform?.trim()?.takeIf { it.isNotEmpty() },
                    unread = true,
                    lastEvent = LAST_RECONCILED,
                )
            } else {
                val existingRaw = existing.state.trim().lowercase(Locale.ROOT)
                val terminalKnown = existingRaw != PodSystemContract.STATE_PENDING &&
                    existingRaw != PodSystemContract.STATE_ENDED
                byId[id] = existing.copy(
                    state = if (terminalKnown) existing.state else serverState,
                    // 事件数据（deviceId/fingerprint/roles/expiresAt）优先保留；服务端只在本地缺省时补。
                    deviceId = existing.deviceId.ifEmpty { request.deviceId.trim() },
                    fingerprint = existing.fingerprint.ifEmpty { request.fingerprint.trim() },
                    roles = existing.roles.ifEmpty { request.roles },
                    expiresAt = existing.expiresAt.takeIf { it > 0L } ?: request.expiresAt,
                    createdAt = if (existing.createdAt > 0L) {
                        existing.createdAt
                    } else {
                        request.createdAt.takeIf { it > 0L } ?: nowMs
                    },
                    // deviceName/platform 事件里没有，只有服务端 pending 列表有 → 服务端优先补全。
                    deviceName = request.deviceName.trim().ifEmpty { existing.deviceName },
                    platform = request.platform?.trim()?.takeIf { it.isNotEmpty() } ?: existing.platform,
                )
            }
        }
        if (!markMissing) return sortEntries(byId.values.toList())
        for ((id, entry) in byId.toList()) {
            if (id in serverIds) continue
            if (!PodSystemContract.isPending(entry.state)) continue
            val expired = entry.expiresAt > 0L && nowMs >= entry.expiresAt
            byId[id] = entry.copy(
                state = if (expired) PodSystemContract.STATE_EXPIRED else PodSystemContract.STATE_ENDED,
                updatedAt = maxOf(entry.updatedAt, nowMs),
                lastEvent = LAST_RECONCILED,
            )
        }
        return sortEntries(byId.values.toList())
    }

    // -----------------------------------------------------------------
    // 批准 / 拒绝
    // -----------------------------------------------------------------

    private fun decide(requestId: String, decision: PodSystemDecision) {
        val current = _state.value
        val account = current.accountId ?: return
        if (current.action != null) return
        val entry = current.entries.firstOrNull { it.requestId == requestId } ?: return
        if (!PodSystemContract.isPending(entry.state)) return
        val nowMs = now()
        if (entry.expiresAt > 0L && nowMs >= entry.expiresAt) {
            // 派生过期：不调用 core；本地落 expired 终态并提示（按钮在过期后本就禁用）。
            mutationSeq += 1
            val entries = sortEntries(
                current.entries.map { item ->
                    if (item.requestId == requestId) {
                        item.copy(
                            state = PodSystemContract.STATE_EXPIRED,
                            updatedAt = maxOf(item.updatedAt, nowMs),
                            lastEvent = "expired",
                        )
                    } else {
                        item
                    }
                },
            )
            _state.value = current.copy(
                entries = entries,
                action = null,
                notice = PodSystemNotice(
                    message = uiText(R.string.pod_system_notice_expired),
                    kind = PodSystemNoticeKind.ERROR,
                ),
            )
            persist(entries)
            return
        }
        _state.value = current.copy(action = PodSystemAction(requestId, decision), notice = null)
        val token = generation
        scope.launch { runDecision(token, account, requestId, decision) }
    }

    private suspend fun runDecision(
        token: Long,
        account: String,
        requestId: String,
        decision: PodSystemDecision,
    ) {
        try {
            when (decision) {
                PodSystemDecision.APPROVE -> core.approvePendingRequest(requestId)
                PodSystemDecision.REJECT -> core.rejectPendingRequest(requestId)
            }
        } catch (error: CoreException) {
            if (token != generation || accountId != account) return
            mutationSeq += 1
            handleDecisionFailure(token, account, requestId, error.failure)
            return
        }
        if (token != generation || accountId != account) return
        mutationSeq += 1
        handleDecisionSuccess(account, requestId, decision)
    }

    private fun handleDecisionSuccess(account: String, requestId: String, decision: PodSystemDecision) {
        val current = _state.value
        if (current.accountId != account) return
        val nowMs = now()
        val targetState = when (decision) {
            PodSystemDecision.APPROVE -> PodSystemContract.STATE_APPROVED
            PodSystemDecision.REJECT -> PodSystemContract.STATE_REJECTED
        }
        val entries = sortEntries(
            current.entries.map { entry ->
                if (entry.requestId == requestId) {
                    entry.copy(
                        state = targetState,
                        updatedAt = maxOf(entry.updatedAt, nowMs),
                        lastEvent = when (decision) {
                            PodSystemDecision.APPROVE -> "local_approve"
                            PodSystemDecision.REJECT -> "local_reject"
                        },
                    )
                } else {
                    entry
                }
            },
        ).take(MAX_ENTRIES)
        val name = entries.firstOrNull { it.requestId == requestId }?.displayName
            ?: PodSystemContract.UNKNOWN_DEVICE
        val noticeId = when (decision) {
            PodSystemDecision.APPROVE -> R.string.pod_system_notice_approved
            PodSystemDecision.REJECT -> R.string.pod_system_notice_rejected
        }
        _state.value = current.copy(
            entries = entries,
            action = null,
            notice = PodSystemNotice(
                message = uiText(noticeId, name),
                kind = PodSystemNoticeKind.INFO,
            ),
        )
        persist(entries)
    }

    private fun handleDecisionFailure(
        token: Long,
        account: String,
        requestId: String,
        failure: CoreFailure,
    ) {
        val stale = DeviceRequestFailures.isStale(failure)
        if (stale) {
            _state.update { state ->
                if (state.accountId != account) {
                    state
                } else {
                    state.copy(
                        action = null,
                        notice = PodSystemNotice(
                            message = uiText(R.string.pod_system_notice_stale),
                            kind = PodSystemNoticeKind.INFO,
                        ),
                    )
                }
            }
            scope.launch { reconcileAfterStale(token, account, requestId) }
        } else {
            _state.update { state ->
                if (state.accountId != account) {
                    state
                } else {
                    state.copy(
                        action = null,
                        notice = PodSystemNotice(
                            message = failure.userMessage(),
                            kind = PodSystemNoticeKind.ERROR,
                        ),
                    )
                }
            }
        }
    }

    /**
     * stale 失败后的对账：重新拉 `pendingRequests()`——
     * - 该请求已不在列表 → `ended`/`expired`（未知终态用「已结束」，已到期用「已过期」）；
     * - 仍在列表（罕见）→ 保持 pending，让用户可重试；
     * - 对账请求本身失败 → 仍按 stale 语义把该 pending 落 `ended`/`expired`（stale 已证明它不在待批准）。
     */
    private suspend fun reconcileAfterStale(token: Long, account: String, requestId: String) {
        val serverPending: List<PendingRequest>? = try {
            core.pendingRequests()
        } catch (_: CoreException) {
            null
        }
        if (token != generation || accountId != account) return
        val current = _state.value
        if (current.accountId != account) return
        val nowMs = now()
        val entries: List<PodSystemEntry> = if (serverPending != null) {
            reconcileEntries(current.entries, serverPending, nowMs, markMissing = true).take(MAX_ENTRIES)
        } else {
            sortEntries(
                current.entries.map { entry ->
                    if (entry.requestId == requestId && PodSystemContract.isPending(entry.state)) {
                        val expired = entry.expiresAt > 0L && nowMs >= entry.expiresAt
                        entry.copy(
                            state = if (expired) {
                                PodSystemContract.STATE_EXPIRED
                            } else {
                                PodSystemContract.STATE_ENDED
                            },
                            updatedAt = maxOf(entry.updatedAt, nowMs),
                            lastEvent = "stale_reconciled",
                        )
                    } else {
                        entry
                    }
                },
            )
        }
        _state.value = current.copy(entries = entries, action = null)
        persist(entries)
    }

    // -----------------------------------------------------------------
    // 内部工具
    // -----------------------------------------------------------------

    private fun sortEntries(entries: List<PodSystemEntry>): List<PodSystemEntry> =
        entries.sortedWith(
            compareByDescending<PodSystemEntry> { it.activityAt }
                .thenByDescending { it.createdAt }
                .thenBy { it.requestId },
        )

    private fun dedupeKey(requestId: String, eventName: String, state: String): String =
        "$requestId\u0000$eventName\u0000${state.lowercase(Locale.ROOT)}"

    private fun trimSeenEvents() {
        while (seenEvents.size > MAX_SEEN_EVENTS) {
            val oldest = seenEvents.firstOrNull() ?: break
            seenEvents.remove(oldest)
        }
    }

    private fun persist(entries: List<PodSystemEntry>) {
        val account = accountId ?: return
        storage.save(
            account,
            PodSystemPersisted(
                entries = entries.take(MAX_ENTRIES),
                seenEvents = seenEvents.toList().takeLast(MAX_SEEN_EVENTS),
            ),
        )
    }

    companion object {
        /** 每个账号最多保留的历史记录数（有界，防长期增长；超出丢弃最旧活动）。 */
        const val MAX_ENTRIES: Int = 200

        /** 已处理事件去重 key 上限（有界；足够覆盖重启时的重复事件）。 */
        const val MAX_SEEN_EVENTS: Int = 400

        /** 收到新鲜 created 后补全 deviceName/platform 的默认延迟（毫秒；窗口内多次 created 合并）。 */
        const val DEFAULT_ENRICH_DEBOUNCE_MS: Long = 300L

        /** 对账来源标记（`PodSystemEntry.lastEvent`）。 */
        private const val LAST_RECONCILED: String = "reconciled"
    }
}
