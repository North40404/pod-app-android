package com.pod.app.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.pod.app.R
import com.pod.app.bridge.AttachmentCleanupScope
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.DeviceInfo
import com.pod.app.bridge.DeviceRequestFailures
import com.pod.app.bridge.PendingRequest
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.bridge.normalizeServerUrl
import com.pod.app.bridge.sameServerOrigin
import com.pod.app.feature.attachments.AttachmentPaths
import com.pod.app.feature.auth.AuthFormRules
import com.pod.app.feature.notifications.AlwaysAllowedNotificationPermission
import com.pod.app.feature.notifications.NotificationPermissionChecker
import com.pod.app.feature.notifications.NotificationTester
import com.pod.app.platform.AppPrefs
import com.pod.app.platform.InMemoryAppPrefs
import com.pod.app.ui.text.PlatformLabels
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.random.Random

private const val WIPE_CHALLENGE_LENGTH = 6

/** 本地 6 位数字确认码（只用于防误触，不参与认证，不进 core/日志/持久化）。 */
private fun randomWipeChallenge(): String =
    Random.Default.nextInt(1_000_000).toString().padStart(WIPE_CHALLENGE_LENGTH, '0')


/** 待批准请求的设备名展示值：缺失/空白时走资源兜底，其余原样透传（外部数据）。 */
private fun pendingDeviceName(deviceName: String): UiMessage =
    PlatformLabels.deviceDisplayName(deviceName)

/** 清空所有聊天记录后需上报已读的目标：只取清空前快照里 `lastSeq > 0` 的会话（保持快照顺序）。 */
internal fun clearAllChatsReadTargets(
    snapshot: List<ConversationSummary>,
): List<Pair<String, Long>> =
    snapshot.filter { it.lastSeq > 0L }.map { it.conversationId to it.lastSeq }

/**
 * 设置页 ViewModel：账号与设备（含待批准请求）、服务器、外观（只读）、关于。
 *
 * 约束：
 * - 所有 core 调用都在协程里（默认 `viewModelScope`），Compose 只读 [uiState]；
 * - 账号/设备身份从 `podCore.sessionState` 快照投影，本页不回写；
 * - 错误按 `CoreFailure.code` 映射文案资源（[toSettingsMessage]），不静默；
 * - 待批准请求（本机作为老设备批准/拒绝新设备）与登录前的入网 pending 是不同协议域：
 *   这里只用 `pendingRequests()` / `approvePendingRequest()` / `rejectPendingRequest()`；
 * - 退出/清空/切换服务器完成后发一次性 [SettingsEvent]，由根路由决定跳转与重新认证。
 *
 * @param scope 单测/预览可注入 `CoroutineScope`；生产传 `null` 使用 `viewModelScope`。
 * @param wipeChallengeGenerator 6 位确认码生成器（单测注入固定值，保证确定性）。
 * @param appPrefs App 级偏好（通知开关/一次性标记；单测注入内存实现；生产 = `AndroidAppPrefs`）。
 * @param notificationPermission 系统通知权限/开关状态（单测可注入 fake）。
 * @param notificationTester 「发送测试通知」端口（生产 = `AndroidMessageNotifier`；null 时返回失败）。
 */
class SettingsViewModel(
    private val podCore: PodCoreClient,
    private val scope: CoroutineScope? = null,
    private val wipeChallengeGenerator: () -> String = ::randomWipeChallenge,
    private val appPrefs: AppPrefs = InMemoryAppPrefs(),
    private val notificationPermission: NotificationPermissionChecker = AlwaysAllowedNotificationPermission,
    private val notificationTester: NotificationTester? = null,
    /** 设置页「清空本地缓存」的目录（生产 = filesDir/cache/attachments；测试可注入临时目录）。 */
    private val attachmentCacheDir: File? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val workScope: CoroutineScope get() = scope ?: viewModelScope

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private val _events = Channel<SettingsEvent>(Channel.BUFFERED)
    val events: Flow<SettingsEvent> = _events.receiveAsFlow()

    /** 待批准列表刷新的单调版本号：退出/确认操作/新刷新会使其递增，用来丢弃迟到结果。 */
    private var pendingFetchEpoch: Long = 0L

    /** 服务器附件 usage 读取代次：preview/cleanup 校准 usage 或会话结束时递增，旧读取不覆盖新值。 */
    private var attachmentUsageEpoch: Long = 0L

    /** 附件清理 preview/cleanup 弹窗代次：关闭/重新打开/成功后递增，晚到结果不写回新弹窗。 */
    private var attachmentCleanupEpoch: Long = 0L

    /** 在途的待批准列表刷新（确认批准/拒绝前取消，避免旧列表回填已处理的请求）。 */
    private var pendingJob: Job? = null

    init {
        _uiState.update {
            it.copy(
                serverBaseUrl = podCore.serverBaseUrl,
                notificationsEnabled = appPrefs.notificationsEnabled.value,
                notificationsSystemEnabled = notificationPermission.isSystemEnabled(),
                notificationsRuntimePermissionRequired = notificationPermission.needsRuntimePermission(),
                attachmentDownloadTreeUri = appPrefs.attachmentDownloadTreeUri.value,
            )
        }
        observeSession()
        observeNotificationPrefs()
        observeAttachmentDownloadPrefs()
    }

    private fun observeNotificationPrefs() {
        workScope.launch {
            appPrefs.notificationsEnabled.collect { enabled ->
                _uiState.update { it.copy(notificationsEnabled = enabled) }
            }
        }
    }

    private fun observeAttachmentDownloadPrefs() {
        workScope.launch {
            appPrefs.attachmentDownloadTreeUri.collect { uri ->
                _uiState.update { it.copy(attachmentDownloadTreeUri = uri) }
            }
        }
    }

    // -----------------------------------------------------------------
    // 会话与设备
    // -----------------------------------------------------------------

    private fun observeSession() {
        workScope.launch {
            podCore.sessionState.collect { session ->
                val authenticated = session as? SessionState.Authenticated
                if (authenticated == null) {
                    // 会话结束：作废在途的待批准/usage/cleanup 请求，避免旧账号数据回填。
                    pendingFetchEpoch += 1
                    attachmentUsageEpoch += 1
                    attachmentCleanupEpoch += 1
                }
                _uiState.update { state ->
                    if (authenticated == null) {
                        // 退出/清空/换服/被登出：待批准列表、确认弹窗与进行中状态一起清空，
                        // 避免旧账号的请求残留到下一次登录或根路由切换期间。
                        state.copy(
                            session = session,
                            account = null,
                            currentDeviceId = null,
                            devices = emptyList(),
                            devicesError = null,
                            devicesErrorRetryable = false,
                            pendingRequests = emptyList(),
                            pendingLoading = false,
                            pendingError = null,
                            pendingErrorRetryable = false,
                            pendingAction = null,
                            pendingConfirm = null,
                            serverSwitchConfirm = null,
                            revokeCandidate = null,
                            revoking = false,
                            purgeCandidate = null,
                            purging = false,
                            renameDialog = null,
                            clearAllChatsDialog = null,
                            attachmentUsage = null,
                            attachmentUsageLoading = false,
                            attachmentUsageError = null,
                            attachmentCleanupDialog = null,
                            notice = null,
                        )
                    } else {
                        state.copy(
                            session = session,
                            account = authenticated.account,
                            currentDeviceId = authenticated.deviceId,
                        )
                    }
                }
                if (authenticated != null) {
                    refreshDevices()
                    refreshPending()
                    refreshServerAttachmentUsage()
                }
            }
        }
    }

    /** 刷新账号设备列表（失败时保留旧列表并显示重试入口）。 */
    fun refreshDevices() {
        val state = _uiState.value
        if (state.devicesLoading) return
        if (state.account == null) return
        _uiState.update {
            it.copy(devicesLoading = true, devicesError = null, devicesErrorRetryable = false)
        }
        workScope.launch {
            try {
                val devices = podCore.devices()
                _uiState.update {
                    it.copy(
                        devices = devices,
                        devicesLoading = false,
                        devicesError = null,
                        devicesErrorRetryable = false,
                    )
                }
            } catch (e: CoreException) {
                _uiState.update {
                    it.copy(
                        devicesLoading = false,
                        devicesError = e.failure.toSettingsMessage(),
                        devicesErrorRetryable = e.failure.retryable,
                    )
                }
            }
        }
    }

    /**
     * 同时刷新设备列表与待批准请求（设置页「刷新设备」入口的唯一实现）。
     *
     * 两部分各自有 loading 守卫：已有请求在途时对应部分跳过，不重复发命令。
     */
    fun refreshAll() {
        refreshDevices()
        refreshPending()
        refreshServerAttachmentUsage()
    }

    /**
     * 刷新待批准请求列表（`pendingRequests()`）。
     *
     * - 失败保留旧列表并展示中文错误，`pendingErrorRetryable` 透传 `CoreFailure.retryable`；
     * - 会话已结束（退出/清空/换服）时丢弃迟到的结果，避免旧账号数据回填。
     */
    fun refreshPending() {
        val state = _uiState.value
        if (state.pendingLoading) return
        if (state.account == null) return
        val epoch = ++pendingFetchEpoch
        _uiState.update {
            it.copy(pendingLoading = true, pendingError = null, pendingErrorRetryable = false)
        }
        pendingJob = workScope.launch {
            try {
                val requests = podCore.pendingRequests()
                if (epoch != pendingFetchEpoch) return@launch
                if (!_uiState.value.isAuthenticated) {
                    clearPendingAfterSessionEnd()
                    return@launch
                }
                _uiState.update {
                    it.copy(
                        pendingRequests = requests,
                        pendingLoading = false,
                        pendingError = null,
                        pendingErrorRetryable = false,
                    )
                }
            } catch (e: CoreException) {
                if (epoch != pendingFetchEpoch) return@launch
                if (!_uiState.value.isAuthenticated) {
                    clearPendingAfterSessionEnd()
                    return@launch
                }
                _uiState.update {
                    it.copy(
                        pendingLoading = false,
                        pendingError = e.failure.toSettingsMessage(),
                        pendingErrorRetryable = e.failure.retryable,
                    )
                }
            }
        }
    }

    private fun clearPendingAfterSessionEnd() {
        _uiState.update {
            it.copy(
                pendingRequests = emptyList(),
                pendingLoading = false,
                pendingError = null,
                pendingErrorRetryable = false,
                pendingAction = null,
                pendingConfirm = null,
            )
        }
    }

    // -----------------------------------------------------------------
    // 待批准请求（本机作为老设备批准/拒绝新设备）
    // -----------------------------------------------------------------

    /** 点「批准」：只打开二次确认弹窗，不调用 core。 */
    fun requestApprove(request: PendingRequest) {
        requestPendingDecision(request, PendingDecision.APPROVE)
    }

    /** 点「拒绝」：只打开二次确认弹窗，不调用 core。 */
    fun requestReject(request: PendingRequest) {
        requestPendingDecision(request, PendingDecision.REJECT)
    }

    private fun requestPendingDecision(request: PendingRequest, decision: PendingDecision) {
        val state = _uiState.value
        if (state.pendingAction != null || state.pendingConfirm != null || state.pendingLoading) return
        if (state.account == null) return
        if (state.pendingRequests.none { it.requestId == request.requestId }) return
        _uiState.update {
            it.copy(
                pendingConfirm = PendingConfirmState(request = request, decision = decision),
                pendingError = null,
                pendingErrorRetryable = false,
                notice = null,
            )
        }
    }

    /** 取消二次确认：不调用 core，请求仍在列表中。 */
    fun dismissPendingConfirm() {
        if (_uiState.value.pendingAction != null) return
        _uiState.update { it.copy(pendingConfirm = null) }
    }

    /**
     * 确认批准/拒绝：调用 `approvePendingRequest` / `rejectPendingRequest`。
     *
     * - 成功：清空进行中状态，展示一次性 [SettingsUiState.notice]（「已批准/已拒绝设备：X」），
     *   随后刷新待批准列表与设备列表（批准后新设备会出现在设备列表）；
     * - 失败：清空进行中状态并按 `CoreFailure.code` 映射文案；若请求已被其它设备处理/不存在
     *   （409/404，[DeviceRequestFailures.isStale]）则用 [SettingsUiState.notice] 提示并自动刷新
     *   （该请求会从列表消失）；其余失败写入 [SettingsUiState.pendingError]，并保留
     *   [SettingsUiState.pendingErrorRetryable]；
     * - 进行中再次调用直接忽略（UI 按钮同时禁用），避免重复批准/拒绝。
     */
    fun confirmPendingDecision() {
        val confirm = _uiState.value.pendingConfirm ?: return
        if (_uiState.value.pendingAction != null) return
        val requestId = confirm.request.requestId
        // 列表刷新若仍在途，其结果会包含即将被处理的请求（过期数据）：先作废并取消。
        pendingFetchEpoch += 1
        pendingJob?.cancel()
        pendingJob = null
        _uiState.update {
            it.copy(
                pendingLoading = false,
                pendingConfirm = null,
                pendingAction = PendingActionState(requestId = requestId, decision = confirm.decision),
                pendingError = null,
                pendingErrorRetryable = false,
                notice = null,
            )
        }
        workScope.launch {
            try {
                when (confirm.decision) {
                    PendingDecision.APPROVE -> podCore.approvePendingRequest(requestId)
                    PendingDecision.REJECT -> podCore.rejectPendingRequest(requestId)
                }
                if (!_uiState.value.isAuthenticated) {
                    _uiState.update { it.copy(pendingAction = null) }
                    return@launch
                }
                val noticeId = when (confirm.decision) {
                    PendingDecision.APPROVE -> R.string.settings_pending_notice_approved
                    PendingDecision.REJECT -> R.string.settings_pending_notice_rejected
                }
                _uiState.update {
                    it.copy(
                        pendingAction = null,
                        notice = uiText(noticeId, pendingDeviceName(confirm.request.deviceName)),
                        // 先本地移除已处理请求，刷新返回前列表不会闪回旧项。
                        pendingRequests = it.pendingRequests.filterNot { item ->
                            item.requestId == requestId
                        },
                    )
                }
                refreshPending()
                refreshDevices()
            } catch (e: CoreException) {
                val failure = e.failure
                if (!_uiState.value.isAuthenticated) {
                    _uiState.update { it.copy(pendingAction = null) }
                    return@launch
                }
                val message = failure.toSettingsMessage()
                if (message == null) {
                    _uiState.update { it.copy(pendingAction = null) }
                    return@launch
                }
                if (DeviceRequestFailures.isStale(failure)) {
                    // 请求已被其它设备处理/已过期：提示后刷新，列表不再显示该请求。
                    _uiState.update {
                        it.copy(
                            pendingAction = null,
                            notice = message,
                            pendingError = null,
                            pendingErrorRetryable = false,
                            pendingRequests = it.pendingRequests.filterNot { item ->
                                item.requestId == requestId
                            },
                        )
                    }
                    refreshPending()
                    refreshDevices()
                } else {
                    _uiState.update {
                        it.copy(
                            pendingAction = null,
                            pendingError = message,
                            pendingErrorRetryable = failure.retryable,
                        )
                    }
                }
            }
        }
    }

    /** 请求吊销设备（先弹二次确认；当前设备/已吊销设备直接拒绝）。 */
    fun requestRevoke(device: DeviceInfo) {
        when {
            device.current -> {
                _uiState.update {
                    it.copy(banner = uiText(R.string.settings_error_forbidden_device))
                }
                return
            }
            device.revokedAt != null -> {
                _uiState.update {
                    it.copy(banner = uiText(R.string.settings_error_device_revoked))
                }
                return
            }
        }
        _uiState.update { it.copy(revokeCandidate = device, banner = null) }
    }

    fun dismissRevoke() {
        if (_uiState.value.revoking) return
        _uiState.update { it.copy(revokeCandidate = null) }
    }

    fun confirmRevoke() {
        val device = _uiState.value.revokeCandidate ?: return
        if (_uiState.value.revoking) return
        _uiState.update { it.copy(revoking = true) }
        workScope.launch {
            try {
                podCore.revokeDevice(device.deviceId)
                _uiState.update { state ->
                    state.copy(
                        // 吊销是软删：设备行保留并标为已吊销，之后可在该行「删除已吊销设备」。
                        devices = state.devices.map { row ->
                            if (row.deviceId == device.deviceId) {
                                row.copy(
                                    revokedAt = row.revokedAt
                                        ?: System.currentTimeMillis(),
                                )
                            } else {
                                row
                            }
                        },
                        revokeCandidate = null,
                        revoking = false,
                    )
                }
            } catch (e: CoreException) {
                val message = e.failure.toSettingsMessage()
                _uiState.update {
                    it.copy(revokeCandidate = null, revoking = false, banner = message)
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // 删除已吊销设备（purge；普通二次确认，不输入数字）
    // -----------------------------------------------------------------

    /**
     * 请求删除已吊销设备：只打开普通二次确认，不调用 core。
     *
     * 当前设备、未吊销设备在本地直接拒绝（不弹确认）；其余情况只记录候选，等确认后才调用
     * `purgeDevice`。不提供任何数字确认码。
     */
    fun requestPurge(device: DeviceInfo) {
        val state = _uiState.value
        if (state.purging) return
        when {
            device.current -> {
                _uiState.update {
                    it.copy(banner = uiText(R.string.settings_error_cannot_purge_current_device))
                }
                return
            }
            device.revokedAt == null -> {
                _uiState.update {
                    it.copy(banner = uiText(R.string.settings_error_device_not_revoked))
                }
                return
            }
        }
        if (state.devices.none { it.deviceId == device.deviceId }) return
        _uiState.update {
            it.copy(purgeCandidate = device, banner = null, notice = null)
        }
    }

    /** 取消删除确认：不调用 core，已吊销设备仍在列表中。 */
    fun dismissPurge() {
        if (_uiState.value.purging) return
        _uiState.update { it.copy(purgeCandidate = null) }
    }

    /**
     * 确认删除已吊销设备：调用 `purgeDevice(deviceId)`。
     *
     * - 成功：从本地列表移除该行并展示一次性成功提示（仅非当前、已吊销的设备可走到这里）；
     * - 失败：关闭确认弹窗并按 `CoreFailure.code` 映射错误横幅（列表保持不变，可重试/刷新）；
     * - 进行中再次调用直接忽略（UI 同时禁用按钮），避免重复硬删。
     */
    fun confirmPurge() {
        val state = _uiState.value
        val device = state.purgeCandidate ?: return
        if (state.purging) return
        _uiState.update { it.copy(purging = true) }
        workScope.launch {
            try {
                podCore.purgeDevice(device.deviceId)
                _uiState.update { current ->
                    current.copy(
                        devices = current.devices.filterNot { it.deviceId == device.deviceId },
                        purgeCandidate = null,
                        purging = false,
                        notice = uiText(R.string.settings_purge_notice, device.name),
                        banner = null,
                    )
                }
            } catch (e: CoreException) {
                if (!_uiState.value.isAuthenticated) {
                    _uiState.update { it.copy(purgeCandidate = null, purging = false) }
                    return@launch
                }
                val message = e.failure.toSettingsMessage()
                    ?: uiText(R.string.settings_error_cancelled)
                _uiState.update {
                    it.copy(purgeCandidate = null, purging = false, banner = message)
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // 重命名当前设备（唯一改名入口：设置 → 信任设备 → 当前设备行；仅当前设备）
    // -----------------------------------------------------------------

    /**
     * 请求重命名设备：只打开弹窗，不调用 core。
     *
     * 仅当前设备（`current && revokedAt == null`）可打开；非当前/已吊销设备直接拒绝并提示，
     * 不提供任何改名入口。输入框预填当前设备名。
     */
    fun requestRename(device: DeviceInfo) {
        val state = _uiState.value
        if (state.renameDialog != null) return
        val current = state.devices.firstOrNull { it.current && it.revokedAt == null }
        if (current == null || current.deviceId != device.deviceId) {
            _uiState.update {
                it.copy(banner = uiText(R.string.settings_error_rename_current_only))
            }
            return
        }
        _uiState.update {
            it.copy(
                renameDialog = DeviceRenameState(deviceId = current.deviceId, input = current.name),
                banner = null,
                notice = null,
            )
        }
    }

    /** 更新重命名输入（原样保留；保存时 trim 后校验）；进行中忽略。 */
    fun updateRenameInput(raw: String) {
        _uiState.update { state ->
            val dialog = state.renameDialog ?: return@update state
            if (dialog.saving) return@update state
            state.copy(
                renameDialog = dialog.copy(
                    input = raw.take(MAX_RENAME_INPUT_CHARS),
                    error = null,
                ),
            )
        }
    }

    /** 取消重命名：不调用 core，不修改设备名与本地缓存。 */
    fun dismissRename() {
        val dialog = _uiState.value.renameDialog ?: return
        if (dialog.saving) return
        _uiState.update { it.copy(renameDialog = null) }
    }

    /**
     * 确认重命名当前设备：本地校验（trim 非空、≤32 字符、无控制字符）后调用
     * `renameDevice(deviceId, name)`。
     *
     * - 本地校验失败：错误显示在弹窗内，不调用 core、不改缓存；
     * - 成功：关闭弹窗、用返回值更新设备列表并 `refreshDevices()`、`appPrefs.setDeviceName(新名)`
     *   写本地显示缓存、展示成功提示；`device()` 的普通加载/刷新**不**写缓存；
     * - 失败：保留弹窗与输入，错误按 [toSettingsMessage] 映射显示在弹窗内；不改列表/缓存；
     * - 进行中再次确认/取消/输入均被忽略（UI 同时禁用）。
     */
    fun confirmRename() {
        val state = _uiState.value
        val dialog = state.renameDialog ?: return
        if (dialog.saving) return
        val newName = DeviceNameRules.normalizedName(dialog.input)
        val localError = DeviceNameRules.validateName(dialog.input)
        if (localError != null) {
            _uiState.update { current ->
                val open = current.renameDialog ?: return@update current
                current.copy(renameDialog = open.copy(error = localError))
            }
            return
        }
        // 防御性再校验：弹窗期间列表可能刷新/会话可能变化；只允许改当前设备自己。
        val stillCurrent = state.devices.any {
            it.deviceId == dialog.deviceId && it.current && it.revokedAt == null
        }
        if (!stillCurrent) {
            _uiState.update {
                it.copy(
                    renameDialog = null,
                    banner = uiText(R.string.settings_error_rename_current_only),
                )
            }
            return
        }
        _uiState.update {
            it.copy(
                renameDialog = dialog.copy(saving = true, error = null),
                banner = null,
                notice = null,
            )
        }
        workScope.launch {
            try {
                val updated = podCore.renameDevice(dialog.deviceId, newName)
                // 服务端响应为准：先更新列表与本地显示缓存（供下次登录页只读显示）。
                appPrefs.setDeviceName(updated.name)
                _uiState.update { current ->
                    current.copy(
                        devices = current.devices.map { row ->
                            if (row.deviceId == updated.deviceId) updated else row
                        },
                        renameDialog = null,
                        notice = uiText(R.string.settings_rename_notice, updated.name),
                        banner = null,
                    )
                }
                refreshDevices()
            } catch (e: CoreException) {
                if (!_uiState.value.isAuthenticated) {
                    _uiState.update { it.copy(renameDialog = null) }
                    return@launch
                }
                val message = e.failure.toSettingsMessage()
                    ?: uiText(R.string.settings_error_cancelled)
                _uiState.update { current ->
                    val open = current.renameDialog ?: return@update current
                    current.copy(renameDialog = open.copy(saving = false, error = message))
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // 退出 / 清空本机数据
    // -----------------------------------------------------------------

    fun requestLogout() {
        if (_uiState.value.loggingOut) return
        _uiState.update { it.copy(logoutConfirmVisible = true, banner = null) }
    }

    fun dismissLogout() {
        if (_uiState.value.loggingOut) return
        _uiState.update { it.copy(logoutConfirmVisible = false) }
    }

    fun confirmLogout() {
        if (_uiState.value.loggingOut) return
        _uiState.update { it.copy(loggingOut = true) }
        workScope.launch {
            try {
                podCore.logout()
                _uiState.update {
                    it.copy(logoutConfirmVisible = false, loggingOut = false, devices = emptyList())
                }
                _events.trySend(SettingsEvent.LoggedOut)
            } catch (e: CoreException) {
                val message = e.failure.toSettingsMessage()
                _uiState.update {
                    it.copy(logoutConfirmVisible = false, loggingOut = false, banner = message)
                }
            }
        }
    }

    /** 打开清空本机数据弹窗：本地生成 6 位确认码，用户需逐位抄写。 */
    fun openWipeDialog() {
        if (_uiState.value.wipeDialog != null) return
        _uiState.update {
            it.copy(wipeDialog = WipeDialogState(challenge = wipeChallengeGenerator()), banner = null)
        }
    }

    fun updateWipeInput(raw: String) {
        _uiState.update { state ->
            val dialog = state.wipeDialog ?: return@update state
            if (dialog.wiping) return@update state
            state.copy(
                wipeDialog = dialog.copy(
                    input = raw.filter { it.isDigit() }.take(WIPE_CHALLENGE_LENGTH),
                    error = null,
                ),
            )
        }
    }

    fun dismissWipeDialog() {
        if (_uiState.value.wipeDialog?.wiping == true) return
        _uiState.update { it.copy(wipeDialog = null) }
    }

    /** 确认清空：输入必须与本地确认码完全一致；成功发 [SettingsEvent.Wiped]。 */
    fun confirmWipe() {
        val dialog = _uiState.value.wipeDialog ?: return
        if (dialog.wiping) return
        if (dialog.input != dialog.challenge) {
            _uiState.update {
                it.copy(
                    wipeDialog = dialog.copy(error = uiText(R.string.settings_wipe_error_mismatch)),
                )
            }
            return
        }
        _uiState.update { it.copy(wipeDialog = dialog.copy(wiping = true, error = null)) }
        workScope.launch {
            try {
                podCore.wipe()
                // 清空本机数据成功：本地设备名显示缓存一并清掉（其它 App 偏好如通知开关不动）。
                appPrefs.setDeviceName(null)
                _uiState.update { it.copy(wipeDialog = null, devices = emptyList()) }
                _events.trySend(SettingsEvent.Wiped)
            } catch (e: CoreException) {
                val message = e.failure.toSettingsMessage()
                    ?: uiText(R.string.settings_error_cancelled)
                _uiState.update { state ->
                    val current = state.wipeDialog ?: return@update state
                    state.copy(wipeDialog = current.copy(wiping = false, error = message))
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // 清空所有聊天记录（设置 → 文件与缓存；普通二次确认）
    // -----------------------------------------------------------------

    /**
     * 点「清空所有聊天记录…」：只打开普通二次确认弹窗，不调用 core。
     *
     * 仅已登录且不在退出登录中可用（UI 入口同门禁）；清空进行中或弹窗已打开时忽略。
     */
    fun requestClearAllChats() {
        val state = _uiState.value
        if (!state.isAuthenticated || state.loggingOut) return
        if (state.clearAllChatsDialog != null) return
        _uiState.update {
            it.copy(
                clearAllChatsDialog = ClearAllChatsDialogState(),
                banner = null,
                notice = null,
            )
        }
    }

    /** 取消「清空所有聊天记录」确认：只关闭弹窗、不调用 core；进行中忽略。 */
    fun dismissClearAllChats() {
        val dialog = _uiState.value.clearAllChatsDialog ?: return
        if (dialog.clearing) return
        _uiState.update { it.copy(clearAllChatsDialog = null) }
    }

    /**
     * 确认「清空所有聊天记录」。
     *
     * 1. 先取清空前快照 `conversationsIncludingHidden()`（含已隐藏普通会话；不用 `conversations()`）；
     * 2. 调用 `clearAllConversationMessages()` 清空本机全部普通会话消息，返回删除条数；
     * 3. 对快照里每个 `lastSeq > 0` 的会话逐个 `markRead(conversationId, lastSeq)`；单个失败
     *    不中断后续，仅记录第一个失败（按 [toSettingsMessage] 映射）；
     * 4. 成功后关闭弹窗并展示 [SettingsUiState.notice]（含删除条数；有已读上报失败时附在末尾）。
     *
     * 取快照/清空失败：不进入后续步骤，保留弹窗并写入映射后的 [ClearAllChatsDialogState.error]，
     * 恢复可重试状态（[ClearAllChatsDialogState.clearing] = false）。进行中再次确认/取消/重新打开
     * 均被忽略（UI 同时禁用按钮），防止重复提交。
     */
    fun confirmClearAllChats() {
        val state = _uiState.value
        val dialog = state.clearAllChatsDialog ?: return
        if (dialog.clearing) return
        if (!state.isAuthenticated || state.loggingOut) return
        _uiState.update {
            it.copy(
                clearAllChatsDialog = ClearAllChatsDialogState(clearing = true),
                banner = null,
                notice = null,
            )
        }
        workScope.launch {
            val snapshot = try {
                podCore.conversationsIncludingHidden()
            } catch (e: CoreException) {
                failClearAllChats(e.failure)
                return@launch
            }
            if (!_uiState.value.isAuthenticated) {
                _uiState.update { it.copy(clearAllChatsDialog = null) }
                return@launch
            }
            val deleted = try {
                podCore.clearAllConversationMessages()
            } catch (e: CoreException) {
                failClearAllChats(e.failure)
                return@launch
            }
            var firstReadFailure: CoreFailure? = null
            for ((conversationId, lastSeq) in clearAllChatsReadTargets(snapshot)) {
                try {
                    podCore.markRead(conversationId, lastSeq)
                } catch (e: CoreException) {
                    if (firstReadFailure == null) firstReadFailure = e.failure
                }
            }
            if (!_uiState.value.isAuthenticated) {
                _uiState.update { it.copy(clearAllChatsDialog = null) }
                return@launch
            }
            val firstReadFailureMessage = firstReadFailure?.let {
                it.toSettingsMessage() ?: uiText(R.string.settings_error_cancelled)
            }
            val notice = if (firstReadFailureMessage == null) {
                uiText(R.string.settings_clear_all_chats_notice, deleted)
            } else {
                uiText(
                    R.string.settings_clear_all_chats_notice_read_failed,
                    deleted,
                    firstReadFailureMessage,
                )
            }
            _uiState.update {
                it.copy(
                    clearAllChatsDialog = null,
                    notice = notice,
                    banner = null,
                )
            }
        }
    }

    /** 取快照/清空失败：保留弹窗、恢复可重试状态并显示映射后的错误。 */
    private fun failClearAllChats(failure: CoreFailure) {
        if (!_uiState.value.isAuthenticated) {
            _uiState.update { it.copy(clearAllChatsDialog = null) }
            return
        }
        val message = failure.toSettingsMessage()
            ?: uiText(R.string.settings_error_cancelled)
        _uiState.update { state ->
            val dialog = state.clearAllChatsDialog ?: return@update state
            state.copy(
                clearAllChatsDialog = dialog.copy(clearing = false, error = message),
            )
        }
    }

    // -----------------------------------------------------------------
    // 文件与缓存
    // -----------------------------------------------------------------

    /** 设置→文件与缓存「清空本地缓存」：后台删除缓存本体与 share 副本，不取消任何传输（此页打开时聊天已关闭）。 */
    fun clearAttachmentCache() {
        val dir = attachmentCacheDir ?: return
        if (_uiState.value.attachmentCacheClearing) return
        _uiState.update { it.copy(attachmentCacheClearing = true, banner = null, notice = null) }
        workScope.launch {
            val ok = try {
                withContext(ioDispatcher) { AttachmentPaths.clearCache(dir) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            _uiState.update { state ->
                state.copy(
                    attachmentCacheClearing = false,
                    notice = if (ok) uiText(R.string.settings_cache_cleared) else state.notice,
                    banner = if (ok) state.banner else uiText(R.string.settings_cache_clear_failed),
                )
            }
        }
    }

    // -----------------------------------------------------------------
    // 服务器附件配额清理（task-64 / FFI interface 15）
    // -----------------------------------------------------------------

    /** 拉取/校准服务器附件 usage（GET /attachments/usage）；失败保留旧值并显示可重试错误。 */
    fun refreshServerAttachmentUsage() {
        val state = _uiState.value
        if (state.attachmentUsageLoading) return
        if (!state.isAuthenticated) return
        val accountId = state.account?.accountId
        val epoch = ++attachmentUsageEpoch
        _uiState.update { it.copy(attachmentUsageLoading = true, attachmentUsageError = null) }
        workScope.launch {
            try {
                val usage = podCore.refreshAttachmentUsage()
                if (epoch != attachmentUsageEpoch) return@launch
                if (accountId != _uiState.value.account?.accountId) return@launch
                _uiState.update {
                    it.copy(
                        attachmentUsage = usage,
                        attachmentUsageLoading = false,
                        attachmentUsageError = null,
                    )
                }
            } catch (e: CoreException) {
                if (epoch != attachmentUsageEpoch) return@launch
                if (accountId != _uiState.value.account?.accountId) return@launch
                _uiState.update {
                    it.copy(
                        attachmentUsageLoading = false,
                        attachmentUsageError = attachmentCleanupErrorMessage(e.failure),
                    )
                }
            }
        }
    }

    /** 点击「清理服务器附件…」：先展示 loading，再拉一次 server preview（不缓存、不自动刷新）。 */
    fun openAttachmentCleanupDialog() {
        val state = _uiState.value
        if (!state.isAuthenticated || state.loggingOut || state.attachmentCleanupDialog != null) return
        _uiState.update {
            it.copy(
                attachmentCleanupDialog = AttachmentCleanupDialogState(loading = true),
                banner = null,
            )
        }
        loadAttachmentCleanupPreview()
    }

    /** preview 失败后的重试（弹窗内「重试」）：保留当前 scope，重新 GET preview。 */
    fun retryAttachmentCleanupPreview() {
        val dialog = _uiState.value.attachmentCleanupDialog ?: return
        if (dialog.loading || dialog.cleaning || dialog.confirmVisible || dialog.preview != null) return
        loadAttachmentCleanupPreview()
    }

    /** 下拉切换清理范围：仅切换 preview 中对应 bucket（不重新请求/不自动清理）；刚清理失败后切换清掉旧 error。 */
    fun selectAttachmentCleanupScope(scope: AttachmentCleanupScope) {
        _uiState.update { state ->
            val dialog = state.attachmentCleanupDialog ?: return@update state
            if (dialog.loading || dialog.cleaning || dialog.confirmVisible || dialog.preview == null) {
                return@update state
            }
            state.copy(attachmentCleanupDialog = dialog.copy(scope = scope, error = null))
        }
    }

    /** 主按钮「清理…」：count>0 才进入普通二次确认；count=0 忽略（按钮禁用 + VM 兜底）。 */
    fun requestAttachmentCleanupConfirm() {
        _uiState.update { state ->
            val dialog = state.attachmentCleanupDialog ?: return@update state
            if (!dialog.canRequestCleanup) return@update state
            state.copy(attachmentCleanupDialog = dialog.copy(confirmVisible = true, error = null))
        }
    }

    /** 普通二次确认取消：回到清理弹窗，保持 scope/preview；不调用 core。 */
    fun dismissAttachmentCleanupConfirm() {
        _uiState.update { state ->
            val dialog = state.attachmentCleanupDialog ?: return@update state
            if (dialog.cleaning) return@update state
            state.copy(attachmentCleanupDialog = dialog.copy(confirmVisible = false))
        }
    }

    /** 确认清理（二次确认里的「确认清理」）：提交中忽略重复调用（防双击）；成功后关闭+notice+usage。 */
    fun confirmAttachmentCleanup() {
        val dialog = _uiState.value.attachmentCleanupDialog ?: return
        if (!dialog.confirmVisible) return
        submitAttachmentCleanup()
    }

    /** 清理失败后弹窗内「重试」：同 scope 直接重提交（不再走二次确认）；仍受 cleaning/count 守卫。 */
    fun retryAttachmentCleanup() {
        val dialog = _uiState.value.attachmentCleanupDialog ?: return
        if (dialog.confirmVisible || dialog.error == null || dialog.preview == null) return
        submitAttachmentCleanup()
    }

    /** 取消/关闭主弹窗（Esc/点击外部/取消）：不调用 core；提交中不可关闭。 */
    fun dismissAttachmentCleanupDialog() {
        val dialog = _uiState.value.attachmentCleanupDialog ?: return
        if (dialog.cleaning) return
        attachmentCleanupEpoch += 1
        _uiState.update { it.copy(attachmentCleanupDialog = null) }
    }

    private fun loadAttachmentCleanupPreview() {
        val state = _uiState.value
        if (state.attachmentCleanupDialog == null) return
        val accountId = state.account?.accountId ?: return
        val epoch = ++attachmentCleanupEpoch
        _uiState.update { current ->
            val dialog = current.attachmentCleanupDialog ?: return@update current
            current.copy(
                attachmentCleanupDialog = dialog.copy(
                    loading = true,
                    preview = null,
                    error = null,
                    confirmVisible = false,
                    cleaning = false,
                ),
            )
        }
        workScope.launch {
            try {
                val preview = podCore.attachmentCleanupPreview()
                if (epoch != attachmentCleanupEpoch) return@launch
                if (accountId != _uiState.value.account?.accountId) return@launch
                // preview 的 usage 比页面此前缓存新：校准「已用/配额」；作废在途的 usage refresh。
                attachmentUsageEpoch += 1
                _uiState.update { current ->
                    val dialog = current.attachmentCleanupDialog ?: return@update current
                    current.copy(
                        attachmentCleanupDialog = dialog.copy(loading = false, preview = preview, error = null),
                        attachmentUsage = preview.usage,
                        attachmentUsageLoading = false,
                        attachmentUsageError = null,
                    )
                }
            } catch (e: CoreException) {
                if (epoch != attachmentCleanupEpoch) return@launch
                if (accountId != _uiState.value.account?.accountId) return@launch
                _uiState.update { current ->
                    val dialog = current.attachmentCleanupDialog ?: return@update current
                    current.copy(
                        attachmentCleanupDialog = dialog.copy(
                            loading = false,
                            error = attachmentCleanupErrorMessage(e.failure),
                        ),
                    )
                }
            }
        }
    }

    private fun submitAttachmentCleanup() {
        val state = _uiState.value
        val dialog = state.attachmentCleanupDialog ?: return
        if (!dialog.canRequestCleanup) return
        val accountId = state.account?.accountId ?: return
        val epoch = attachmentCleanupEpoch
        _uiState.update { current ->
            val active = current.attachmentCleanupDialog ?: return@update current
            current.copy(attachmentCleanupDialog = active.copy(cleaning = true, error = null))
        }
        workScope.launch {
            try {
                val result = podCore.cleanupAttachments(dialog.scope.wire)
                if (epoch != attachmentCleanupEpoch) return@launch
                if (accountId != _uiState.value.account?.accountId) return@launch
                // 成功提示使用响应 removedFiles/removedBytes；usage 用响应快照（可能含 pending，勿与 bucket 比）。
                attachmentUsageEpoch += 1
                attachmentCleanupEpoch += 1
                val notice = uiText(
                    R.string.settings_attachment_cleanup_done,
                    result.removedFiles,
                    formatAttachmentCleanupBytes(result.removedBytes),
                )
                _uiState.update { current ->
                    current.copy(
                        attachmentCleanupDialog = null,
                        attachmentUsage = result.usage,
                        attachmentUsageLoading = false,
                        attachmentUsageError = null,
                        notice = notice,
                        banner = null,
                    )
                }
            } catch (e: CoreException) {
                if (epoch != attachmentCleanupEpoch) return@launch
                if (accountId != _uiState.value.account?.accountId) return@launch
                _uiState.update { current ->
                    val active = current.attachmentCleanupDialog ?: return@update current
                    current.copy(
                        attachmentCleanupDialog = active.copy(
                            cleaning = false,
                            confirmVisible = false,
                            error = attachmentCleanupErrorMessage(e.failure),
                        ),
                    )
                }
            }
        }
    }

    private fun attachmentCleanupErrorMessage(failure: CoreFailure): UiMessage =
        failure.toSettingsMessage() ?: uiText(R.string.settings_attachment_cleanup_error_unknown)

    // -----------------------------------------------------------------
    // 服务器
    // -----------------------------------------------------------------

    fun openServerEditor() {
        if (_uiState.value.serverEditor != null) return
        _uiState.update {
            it.copy(serverEditor = ServerEditorState(input = it.serverBaseUrl), banner = null)
        }
    }

    fun updateServerInput(input: String) {
        _uiState.update { state ->
            val editor = state.serverEditor ?: return@update state
            if (editor.saving) return@update state
            state.copy(serverEditor = editor.copy(input = input, error = null))
        }
    }

    fun dismissServerEditor() {
        val editor = _uiState.value.serverEditor ?: return
        if (editor.saving) return
        _uiState.update { it.copy(serverEditor = null) }
    }

    /**
     * 保存服务器地址（EX-3）：
     * - 本地校验走共用 `AuthFormRules.isValidServerUrl`（与 core `normalize_base_url` 同口径）；
     * - **已登录 + 同 origin**：不调用 `configureServer`、不登出，提示「服务器地址未变化」；
     * - **已登录 + 异址**：先进入 [SettingsUiState.serverSwitchConfirm] 二次确认（不立即切换）；
     * - **未登录**：直接 `configureServer`（同址也调用，保持网络层配置幂等；无需重新认证提示）。
     */
    fun saveServer() {
        val editor = _uiState.value.serverEditor ?: return
        if (editor.saving) return
        val normalized = normalizeServerUrl(editor.input)
        val localError = when {
            normalized.isEmpty() -> uiText(R.string.settings_server_error_empty)
            !AuthFormRules.isValidServerUrl(normalized) ->
                uiText(R.string.settings_server_error_scheme)
            else -> null
        }
        if (localError != null) {
            _uiState.update { it.copy(serverEditor = editor.copy(error = localError)) }
            return
        }
        val state = _uiState.value
        if (state.isAuthenticated) {
            if (sameServerOrigin(normalized, podCore.serverBaseUrl)) {
                // 同址短路：不调用 core.configureServer、不踢会话，仅提示地址未变化。
                _uiState.update {
                    it.copy(
                        serverEditor = null,
                        serverSwitchConfirm = null,
                        notice = uiText(R.string.settings_server_same_notice),
                        banner = null,
                    )
                }
                return
            }
            // 异址：先二次确认；确认后才调用 core 并按 core 语义登出/回登录页。
            _uiState.update {
                it.copy(
                    serverEditor = null,
                    serverSwitchConfirm = ServerSwitchConfirmState(
                        fromUrl = podCore.serverBaseUrl,
                        toUrl = normalized,
                    ),
                    banner = null,
                    notice = null,
                )
            }
            return
        }
        // 未登录：直接配置（不改会话、不需要重新认证提示）。
        _uiState.update { it.copy(serverEditor = editor.copy(saving = true, error = null)) }
        workScope.launch {
            try {
                podCore.configureServer(normalized)
                val applied = podCore.serverBaseUrl
                _uiState.update {
                    it.copy(
                        serverBaseUrl = applied,
                        serverEditor = null,
                        serverSwitchConfirm = null,
                    )
                }
                _events.trySend(SettingsEvent.ServerConfigured(applied))
            } catch (e: CoreException) {
                val message = e.failure.toSettingsMessage()
                    ?: uiText(R.string.settings_error_cancelled)
                _uiState.update { state ->
                    val current = state.serverEditor ?: return@update state
                    state.copy(serverEditor = current.copy(saving = false, error = message))
                }
            }
        }
    }

    /** 取消异址切换确认：不调用 core、不登出。 */
    fun dismissServerSwitch() {
        if (_uiState.value.serverSwitchConfirm?.saving == true) return
        _uiState.update { it.copy(serverSwitchConfirm = null) }
    }

    /**
     * 确认异址切换服务器。
     *
     * 1. 先置一次性标记（根路由在 `LoggedOut` 时消费并展示「服务器已切换，请重新登录；…」）；
     * 2. 调 `configureServer`：成功 → core 清会话/停同步 → 根门禁切回登录页（`ServerConfigured` 事件保留）；
     * 3. 失败 → 回滚一次性标记、关闭确认弹窗并显示错误横幅（不登出）。
     */
    fun confirmServerSwitch() {
        val confirm = _uiState.value.serverSwitchConfirm ?: return
        if (confirm.saving) return
        _uiState.update {
            it.copy(serverSwitchConfirm = confirm.copy(saving = true), banner = null)
        }
        appPrefs.markServerSwitchedNotice()
        workScope.launch {
            try {
                podCore.configureServer(confirm.toUrl)
                val applied = podCore.serverBaseUrl
                _uiState.update {
                    it.copy(
                        serverBaseUrl = applied,
                        serverSwitchConfirm = null,
                    )
                }
                _events.trySend(SettingsEvent.ServerConfigured(applied))
            } catch (e: CoreException) {
                appPrefs.clearServerSwitchedNotice()
                val message = e.failure.toSettingsMessage()
                    ?: uiText(R.string.settings_error_cancelled)
                _uiState.update {
                    it.copy(serverSwitchConfirm = null, banner = message)
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // 通知（本地通知；不接 FCM）
    // -----------------------------------------------------------------

    /** 刷新通知开关/系统权限状态（设置页恢复、权限请求返回后调用）。 */
    fun refreshNotificationState() {
        _uiState.update {
            it.copy(
                notificationsEnabled = appPrefs.notificationsEnabled.value,
                notificationsSystemEnabled = notificationPermission.isSystemEnabled(),
                notificationsRuntimePermissionRequired = notificationPermission.needsRuntimePermission(),
            )
        }
    }

    /** 持久化通知开关（App 级偏好；登出保留，wipe 不清）。关闭后由通知协调器取消已有通知。 */
    fun setNotificationsEnabled(enabled: Boolean) {
        appPrefs.setNotificationsEnabled(enabled)
        _uiState.update {
            it.copy(
                notificationsEnabled = enabled,
                notificationsSystemEnabled = notificationPermission.isSystemEnabled(),
                notificationsRuntimePermissionRequired = notificationPermission.needsRuntimePermission(),
                banner = if (enabled) null else it.banner,
            )
        }
    }

    /** Android 13+ 运行时权限被拒绝：开关回到关闭并给出可重试提示。 */
    fun onNotificationPermissionDenied() {
        appPrefs.setNotificationsEnabled(false)
        _uiState.update {
            it.copy(
                notificationsEnabled = false,
                notificationsRuntimePermissionRequired = notificationPermission.needsRuntimePermission(),
                banner = uiText(R.string.settings_notifications_permission_denied),
            )
        }
    }

    /** 发送测试通知（设置页按钮）：系统通知不可用时给错误横幅，不静默。 */
    fun sendTestNotification() {
        if (!notificationPermission.isSystemEnabled()) {
            _uiState.update {
                it.copy(banner = uiText(R.string.settings_notifications_test_failed))
            }
            return
        }
        val posted = notificationTester?.showTestNotification() ?: false
        _uiState.update {
            if (posted) {
                it.copy(
                    banner = null,
                    notice = uiText(R.string.settings_notifications_test_sent),
                )
            } else {
                it.copy(banner = uiText(R.string.settings_notifications_test_failed))
            }
        }
    }

    // -----------------------------------------------------------------
    // 文件与缓存：下载位置（SAF tree URI；App 级偏好，登出/wipe 不清）
    // -----------------------------------------------------------------

    /** 写入自定义下载位置（权限已由 SettingsRoute 的 Android helper 持久化后才调用）。 */
    fun setAttachmentDownloadLocation(treeUri: String) {
        val value = treeUri.trim()
        if (value.isEmpty()) return
        appPrefs.setAttachmentDownloadTreeUri(value)
        _uiState.update {
            it.copy(
                attachmentDownloadTreeUri = value,
                banner = null,
                notice = uiText(R.string.settings_download_location_selected),
            )
        }
    }

    /** 恢复默认下载位置：图片保存到相册 `Pictures/Pod`，非图片保存到 `下载/Pod`。 */
    fun resetAttachmentDownloadLocation() {
        appPrefs.setAttachmentDownloadTreeUri(null)
        _uiState.update {
            it.copy(
                attachmentDownloadTreeUri = null,
                banner = null,
                notice = uiText(R.string.settings_download_location_reset_notice),
            )
        }
    }

    /** 目录选择/持久授权失败：保留旧下载位置并显示错误横幅。 */
    fun onAttachmentDownloadLocationFailed() {
        _uiState.update {
            it.copy(
                banner = uiText(R.string.settings_download_location_pick_failed),
                notice = null,
            )
        }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(banner = null) }
    }

    /** 关闭成功/提示横幅（如「已批准设备：X」）。 */
    fun dismissNotice() {
        _uiState.update { it.copy(notice = null) }
    }

    companion object {
        /** 重命名输入框允许的最大长度（超出 32 后仍可编辑，保存时给出校验错误）。 */
        private const val MAX_RENAME_INPUT_CHARS = 64

        /**
         * 供 `viewModel(factory = ...)` 使用；只接收调用方注入的 `AppContainer.podCore` 与平台端口
         * （`AppPrefs` / 通知权限 / 测试通知发送器；单测可注入内存 fake）。
         */
        fun factory(
            podCore: PodCoreClient,
            appPrefs: AppPrefs = InMemoryAppPrefs(),
            notificationPermission: NotificationPermissionChecker = AlwaysAllowedNotificationPermission,
            notificationTester: NotificationTester? = null,
            attachmentCacheDir: File? = null,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(SettingsViewModel::class.java)) {
                        "Unknown ViewModel class: ${modelClass.name}"
                    }
                    return SettingsViewModel(
                        podCore = podCore,
                        appPrefs = appPrefs,
                        notificationPermission = notificationPermission,
                        notificationTester = notificationTester,
                        attachmentCacheDir = attachmentCacheDir,
                        ioDispatcher = ioDispatcher,
                    ) as T
                }
            }
    }
}
