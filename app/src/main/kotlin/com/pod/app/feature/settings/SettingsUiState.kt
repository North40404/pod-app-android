package com.pod.app.feature.settings

import com.pod.app.bridge.AccountInfo
import com.pod.app.bridge.AttachmentCleanupPreview
import com.pod.app.bridge.AttachmentCleanupScope
import com.pod.app.bridge.AttachmentUsage
import com.pod.app.bridge.DeviceInfo
import com.pod.app.bridge.DeviceRequestState
import com.pod.app.bridge.PendingRequest
import com.pod.app.bridge.SessionState
import com.pod.app.bridge.bucketFor
import com.pod.app.ui.text.UiMessage


/** 对待批准请求的处理决定（批准 / 拒绝）。 */
enum class PendingDecision {
    APPROVE,
    REJECT,
}

/**
 * 正在执行的待批准操作（[requestId] + [decision]）。
 *
 * 非空时禁止再次发起批准/拒绝（UI 禁用按钮、ViewModel 忽略重复调用），成功后清空。
 */
data class PendingActionState(
    val requestId: String,
    val decision: PendingDecision,
)

/**
 * 待批准请求的二次确认目标。
 *
 * 弹窗展示设备名、平台、roles 与**完整指纹**；确认后调用
 * `approvePendingRequest(requestId)` / `rejectPendingRequest(requestId)`。
 */
data class PendingConfirmState(
    val request: PendingRequest,
    val decision: PendingDecision,
)

/**
 * 修改服务器地址弹窗状态。
 *
 * @property input 用户输入（原样保留，保存时 trim + 校验 http/https）。
 * @property saving 提交中（按钮禁用）。
 * @property error 最近一次失败的文案（本地校验或 CoreFailure 映射），渲染时解析资源。
 */
data class ServerEditorState(
    val input: String,
    val saving: Boolean = false,
    val error: UiMessage? = null,
)

/**
 * 异址切换服务器的二次确认状态（EX-3）。
 *
 * 已登录时保存一个**不同 origin** 的地址不会立刻调用 `configureServer`，而是先弹本确认；
 * 确认后才会清会话并回到登录页。同址保存不走本状态（直接提示「服务器地址未变化」）。
 *
 * @property fromUrl 当前服务器地址（展示用）。
 * @property toUrl 目标地址（已 trim/校验；规范化由 core 保存后回填）。
 * @property saving 正在切换（按钮禁用防重复）。
 */
data class ServerSwitchConfirmState(
    val fromUrl: String,
    val toUrl: String,
    val saving: Boolean = false,
)

/**
 * 清空本机数据弹窗状态。
 *
 * 本地生成 [challenge]（6 位数字）让用户抄写确认；[input] 与之完全一致才允许调用 `wipe()`。
 * 该确认码只在内存中生成/校验，不经过 core、不落盘。
 *
 * @property wiping 正在执行 `wipe()`。
 */
data class WipeDialogState(
    val challenge: String,
    val input: String = "",
    val error: UiMessage? = null,
    val wiping: Boolean = false,
) {
    val confirmed: Boolean get() = input == challenge
}

/**
 * 「清空所有聊天记录」普通二次确认弹窗状态（不输入确认码，与清空本机数据的数字流程无关）。
 *
 * 非空即展示弹窗；确认后 [clearing] 为真，依次取含已隐藏会话的快照、清空本机消息、逐会话上报已读。
 * 取快照/清空失败保留弹窗并写入 [error]（恢复可重试）；成功后关闭弹窗并在
 * [SettingsUiState.notice] 中提示，已读上报失败只体现在成功提示里。
 *
 * @property clearing 正在执行清空（确认/取消禁用，VM 忽略重复调用）。
 * @property error 最近一次取快照/清空失败文案（CoreFailure 映射），仅显示在弹窗内。
 */
data class ClearAllChatsDialogState(
    val clearing: Boolean = false,
    val error: UiMessage? = null,
)

/**
 * 「重命名当前设备」弹窗状态（改名唯一入口：设置 → 信任设备 → 当前设备行 → 重命名）。
 *
 * 只有当前设备（`current && revokedAt == null`）可打开；[deviceId] 打开时取自当前设备，
 * 提交前 ViewModel 会再次校验仍是当前设备。输入原样保留，保存时 trim 后校验 1–32 字符。
 * 设备名只是本地显示缓存，权威在服务端；成功后由 ViewModel 同步 `AppPrefs.setDeviceName`。
 *
 * @property deviceId 被重命名的当前设备 id。
 * @property input 输入框原始内容（打开时预填当前设备名）。
 * @property saving 正在调用 `renameDevice`（输入与按钮禁用）。
 * @property error 最近一次失败的文案（本地校验或 CoreFailure 映射），渲染时解析资源。
 */
data class DeviceRenameState(
    val deviceId: String,
    val input: String,
    val saving: Boolean = false,
    val error: UiMessage? = null,
)


/**
 * 服务器附件清理弹窗状态（task-64）。
 *
 * - [preview] 只在打开弹窗时由 server 拉取一次（scope 切换/重试不重复预取，无持久缓存、无日期计算）；
 * - [scope] 默认 `7 天外`；按 preview 的 bucket 展示 count/bytes；
 * - [confirmVisible] 普通二次确认层；[cleaning] 提交中（防双击）。
 */
data class AttachmentCleanupDialogState(
    val loading: Boolean = true,
    val preview: AttachmentCleanupPreview? = null,
    val error: UiMessage? = null,
    val scope: AttachmentCleanupScope = AttachmentCleanupScope.OLDER_THAN_7D,
    val confirmVisible: Boolean = false,
    val cleaning: Boolean = false,
) {
    val selectedBucket get() = preview?.bucketFor(scope)
    val selectedFileCount: Long get() = selectedBucket?.fileCount ?: 0L
    val selectedBytes: Long get() = selectedBucket?.bytes ?: 0L

    /** 主按钮「清理…」可点：preview 已到、非 loading/cleaning，且当前范围 count>0。 */
    val canRequestCleanup: Boolean
        get() = preview != null && !loading && !cleaning && selectedFileCount > 0L
}

/**
 * 设置页 UiState（分节：账号与信任设备 / 服务器 / 通知 / 外观 / 文件与缓存 / 关于；「待批准请求」单列）。
 *
 * @property session 会话快照（根路由门禁的只读投影；本页不回写）。
 * @property account 当前账号（`SessionState.Authenticated.account`）。
 * @property currentDeviceId 当前设备 id（`SessionState.Authenticated.deviceId`）。
 * @property devices 账号设备列表（含已吊销项，UI 置灰）；当前设备不可吊销。
 * @property serverBaseUrl 当前服务端地址（展示在「服务器」节）。
 * @property pendingRequests 本账号待批准的新设备请求（`pendingRequests()`，按创建时间倒序）。
 * @property pendingLoading 待批准列表加载中。
 * @property pendingError 待批准加载/批准/拒绝失败文案；[pendingErrorRetryable] 为真时展示「重试」。
 * @property pendingErrorRetryable 失败是否值得重试（`CoreFailure.retryable`）。
 * @property pendingAction 正在执行的批准/拒绝（非空时按钮禁用防重复）。
 * @property pendingConfirm 非空时展示批准/拒绝二次确认弹窗。
 * @property notice 一次性成功/提示横幅（如「已批准设备：X」）；与错误 [banner] 分开，不用错误色。
 * @property notificationsEnabled 「消息通知」开关（App 级偏好；默认 true）。
 * @property notificationsSystemEnabled 系统层是否允许通知（权限/总开关/渠道）。
 * @property notificationsRuntimePermissionRequired 是否还需要 Android 13+ 通知运行时权限。
 * @property attachmentDownloadTreeUri 自定义下载位置 SAF tree URI；null = 默认（图片→相册
 *   `Pictures/Pod`，非图片→`下载/Pod`）。App 级偏好，登出/wipe 不清。
 * @property serverSwitchConfirm 非空时展示「切换服务器并重新登录」二次确认弹窗。
 * @property revokeCandidate 非空时展示吊销二次确认。
 * @property revoking 正在调用 `revokeDevice`（吊销按钮禁用防重复）。
 * @property purgeCandidate 非空时展示「删除已吊销设备」普通二次确认（不输入数字）。
 * @property purging 正在调用 `purgeDevice`（删除按钮禁用防重复）。
 * @property renameDialog 非空时展示「重命名设备」弹窗（仅当前设备自己的行可打开）。
 * @property logoutConfirmVisible 退出登录二次确认。
 * @property wipeDialog 非空时展示清空本机数据弹窗。
 * @property clearAllChatsDialog 非空时展示「清空所有聊天记录」普通二次确认弹窗。
 */
data class SettingsUiState(
    val session: SessionState = SessionState.LoggedOut,
    val account: AccountInfo? = null,
    val currentDeviceId: String? = null,
    val devices: List<DeviceInfo> = emptyList(),
    val devicesLoading: Boolean = false,
    val devicesError: UiMessage? = null,
    val devicesErrorRetryable: Boolean = false,
    val pendingRequests: List<PendingRequest> = emptyList(),
    val pendingLoading: Boolean = false,
    val pendingError: UiMessage? = null,
    val pendingErrorRetryable: Boolean = false,
    val pendingAction: PendingActionState? = null,
    val pendingConfirm: PendingConfirmState? = null,
    val notice: UiMessage? = null,
    val notificationsEnabled: Boolean = true,
    val notificationsSystemEnabled: Boolean = true,
    val notificationsRuntimePermissionRequired: Boolean = false,
    val attachmentDownloadTreeUri: String? = null,
    /** 「清空本地缓存」正在执行（IO 删除中，按钮禁用）。 */
    val attachmentCacheClearing: Boolean = false,
    /** 服务器附件用量（usage 包含 pending+attached；server 权威；preview/cleanup 成功也会校准）。 */
    val attachmentUsage: AttachmentUsage? = null,
    val attachmentUsageLoading: Boolean = false,
    val attachmentUsageError: UiMessage? = null,
    /** 非空即展示「清理服务器附件」弹窗；普通二次确认层由内部 confirmVisible 控制。 */
    val attachmentCleanupDialog: AttachmentCleanupDialogState? = null,
    val serverBaseUrl: String = "",
    val serverEditor: ServerEditorState? = null,
    val serverSwitchConfirm: ServerSwitchConfirmState? = null,
    val revokeCandidate: DeviceInfo? = null,
    val revoking: Boolean = false,
    val purgeCandidate: DeviceInfo? = null,
    val purging: Boolean = false,
    val renameDialog: DeviceRenameState? = null,
    val logoutConfirmVisible: Boolean = false,
    val loggingOut: Boolean = false,
    val wipeDialog: WipeDialogState? = null,
    val clearAllChatsDialog: ClearAllChatsDialogState? = null,
    val banner: UiMessage? = null,
) {
    val isAuthenticated: Boolean get() = session is SessionState.Authenticated

    val currentDevice: DeviceInfo? get() = devices.firstOrNull { it.current }

    /** 是否有批准/拒绝正在执行（按钮禁用防重复）。 */
    val pendingBusy: Boolean get() = pendingAction != null
}

/**
 * 设置页一次性事件（导航由根路由处理）。
 *
 * - [LoggedOut] / [Wiped]：会话已结束，根路由应回登录/服务器页；
 * - [ServerConfigured]：`configureServer` 成功（登录态会失效），根路由提示重新认证。
 */
sealed interface SettingsEvent {
    data object LoggedOut : SettingsEvent

    data object Wiped : SettingsEvent

    data class ServerConfigured(val baseUrl: String) : SettingsEvent
}
