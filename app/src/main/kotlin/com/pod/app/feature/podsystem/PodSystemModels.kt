package com.pod.app.feature.podsystem

import com.pod.app.ui.text.PlatformLabels

import com.pod.app.ui.text.UiMessage

/**
 * Pod系统 中的一条设备请求记录（本地合成、按账号持久化；**不是**服务端消息）。
 *
 * 来源（合并规则见 [PodSystemStore]）：
 * - `CoreEvent.DeviceRequest(event=created)` → 新建/合并 pending 记录（含 `newDevicePubkey`）；
 * - `CoreEvent.DeviceRequest(event=resolved)` → 更新终态（approved/rejected/expired/…）；
 * - 登录后 `pendingRequests()` 重建 → 补充 `deviceName`/`platform`、发现缺失的 pending 并落
 *   [PodSystemContract.STATE_ENDED] / [PodSystemContract.STATE_EXPIRED]。
 *
 * `newDevicePubkey` 只来自 `DeviceRequest` 事件（`PendingRequest` 模型没有该字段），能拿到时
 * [fingerprintCheck] 会本地重算并与服务端 `fingerprint` 比对；拿不到时状态为
 * [FingerprintStatus.UNAVAILABLE]（展示服务端指纹 + 提示，不冒充「已本地重算」）。
 *
 * @property state 协议线上状态串（未知取值原样保留）；过期是**派生**的，见 [effectiveState]。
 * @property fingerprint 服务端/事件给出的 16 位 hex（可能带分组/大写；展示时规范化）。
 * @property newDevicePubkey 事件携带的新设备公钥（base64url 无填充 32 字节）；仅用于本地重算指纹。
 * @property serverTime 事件 `serverTime`（0 = 未知；真实服务端帧当前为 0）。
 * @property createdAt 首次看到/创建时间（毫秒，用于展示与稳定排序）。
 * @property updatedAt 最近一次活动时间（毫秒；会话列表的 `lastMessageAt` 取所有记录最大值）。
 * @property unread 该记录是否有尚未在 Pod系统 会话中查看过的活动（`created` 会置 true）。
 * @property lastEvent 最近一次落库来源（诊断/测试用：created/resolved/reconciled/local_approve…）。
 */
data class PodSystemEntry(
    val requestId: String,
    val state: String = PodSystemContract.STATE_PENDING,
    val deviceId: String = "",
    val newDevicePubkey: String = "",
    val fingerprint: String = "",
    val roles: List<String> = emptyList(),
    val expiresAt: Long = 0L,
    val serverTime: Long = 0L,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val deviceName: String = "",
    val platform: String? = null,
    val unread: Boolean = false,
    val lastEvent: String = "",
) {
    /**
     * 展示/判定用的状态（**派生过期**，不回写存储）：
     * 原始状态为 `pending` 且 `expiresAt > 0 && nowMs >= expiresAt` → `expired`；其它原样返回。
     */
    fun effectiveState(nowMs: Long): String {
        val raw = state.trim()
        if (PodSystemContract.isPending(raw) && expiresAt > 0L && nowMs >= expiresAt) {
            return PodSystemContract.STATE_EXPIRED
        }
        return raw
    }

    /** 在 [nowMs] 时刻是否仍待批准（已到期的 pending 视为否）。 */
    fun isPendingNow(nowMs: Long): Boolean = PodSystemContract.isPending(effectiveState(nowMs))

    /** 本地指纹核对结果（见 [DeviceFingerprint.check]）。 */
    val fingerprintCheck: FingerprintCheck
        get() = DeviceFingerprint.check(newDevicePubkey, fingerprint)

    /** 设备名展示值（缺失/空白用 [PodSystemContract.UNKNOWN_DEVICE]）。 */
    val displayName: String
        get() = deviceName.trim().ifEmpty { PlatformLabels.UNKNOWN_DEVICE_NAME }

    /** 平台展示值（缺失/空白为 null，由 UI 走资源兜底）。 */
    val displayPlatform: String?
        get() = platform?.trim()?.takeIf { it.isNotEmpty() }

    /** 最近活动时间：`updatedAt` 缺失时退回 `createdAt`（毫秒；可能为 0）。 */
    val activityAt: Long
        get() = if (updatedAt > 0L) updatedAt else createdAt
}

/** 待批准/拒绝的决策（确认弹窗与 store 共用）。 */
enum class PodSystemDecision { APPROVE, REJECT }

/** 正在进行的批准/拒绝（任一时刻最多一个；UI 据此禁用全部按钮并切换文案）。 */
data class PodSystemAction(
    val requestId: String,
    val decision: PodSystemDecision,
)

/** 提示级别：操作结果（INFO）与失败/过期（ERROR）。 */
enum class PodSystemNoticeKind { INFO, ERROR }

/** 非阻塞提示（成功/失败/已过期/请求已被处理）；文案走 `UiMessage` 资源。 */
data class PodSystemNotice(
    val message: UiMessage,
    val kind: PodSystemNoticeKind = PodSystemNoticeKind.INFO,
)

/**
 * Pod系统 store 的唯一状态快照。
 *
 * @property accountId 当前已认证账号 id；`null` = 未认证/已登出（此时不显示系统会话、不含任何旧账号记录）。
 * @property entries 设备请求记录，**按最近活动倒序**（`updatedAt` desc；最新的在最前）。
 * @property reconciling 正在用 `pendingRequests()` 重建待批准列表（登录后/刷新）。
 * @property action 正在进行的批准/拒绝（防重复）。
 * @property notice 最近一次操作提示（可关闭）。
 */
data class PodSystemState(
    val accountId: String? = null,
    val entries: List<PodSystemEntry> = emptyList(),
    val reconciling: Boolean = false,
    val action: PodSystemAction? = null,
    val notice: PodSystemNotice? = null,
) {
    /** 已认证（Pod系统 会话应作为普通会话出现）。 */
    val isAuthenticated: Boolean get() = accountId != null

    /** 未读条数 = 带未读标记的记录数（`created` 新增/合并时置位，`markRead()` 清零）。 */
    val unreadCount: Int get() = entries.count { it.unread }

    /** 最近活动时间（会话列表 `lastMessageAt`）；无记录为 0。 */
    val lastActivity: Long get() = entries.maxOfOrNull { it.activityAt } ?: 0L

    /** 最新一条记录（预览/标题来源）；无记录为 null。 */
    val latest: PodSystemEntry? get() = entries.firstOrNull()

    /** 当前仍待批准（派生过期后）的数量。 */
    fun pendingCount(nowMs: Long): Int = entries.count { it.isPendingNow(nowMs) }

    /**
     * 当前时刻可被「清空记录」删除的条数：非待批准记录（已批准/已拒绝/已过期/已作废/已结束等），
     * 以及逻辑过期（`pending` 且 `nowMs >= expiresAt`）的 pending。`0` 时顶部菜单项禁用。
     */
    fun clearableCount(nowMs: Long): Int = entries.count { !it.isPendingNow(nowMs) }

    /** 按 requestId 取记录。 */
    fun entry(requestId: String): PodSystemEntry? = entries.firstOrNull { it.requestId == requestId }
}
