package com.pod.app.bridge

/**
 * 同步连接阶段（字段对齐 pod-core `ffi::dto::FfiSyncPhase` 的八态）。
 *
 * UI 只做「已在线/连接中/离线/终态」粗粒度展示；重连细节由 core 管。
 */
enum class ConnectionPhase(val wire: String) {
    OFFLINE("offline"),
    CONNECTING("connecting"),
    HANDSHAKING("handshaking"),
    CATCHING_UP("catching_up"),
    ONLINE("online"),
    BACKOFF("backoff"),
    DEGRADED("degraded"),
    TERMINAL("terminal"),
    ;

    /** 是否可收发实时消息（`CatchingUp` 也算在线，只是还在补拉）。 */
    val isOnline: Boolean get() = this == ONLINE || this == CATCHING_UP
}

/**
 * core 投递给 UI 的事件（语义对齐 pod-core `runtime::event::Event` / `ffi::dto::FfiEvent`）。
 *
 * 不变量（由 core 保证，UI 必须按此假设处理）：
 * - 同一消费者内事件**全序**；[MessageAppended] 先于其派生的 [MessageUpdated]；
 * - [Shutdown] 是最终事件，之后不应再有事件；UI 收到后结束轮询协程/清理状态；
 * - 事件流**不重放**：ViewModel 必须先订阅再发命令；晚订阅用快照查询补齐；
 * - 消息事件只带最小窗口（1.0 Fake 直接带完整 [Message]，但 UI 不得依赖事件做全量历史）。
 */
sealed interface CoreEvent {
    /** 内核已启动（`start()` 之后的第一条事件）。 */
    data class SessionStarted(val accountId: String, val deviceId: String) : CoreEvent

    /** 会话身份变化（登录/注册/找回成功、登出、401 清 token、新设备 pending）。 */
    data class SessionStateChanged(val state: SessionState) : CoreEvent

    /** 会话列表整体刷新（结构同步/下拉刷新后 UI 重查会话列表）。 */
    data class ConversationsChanged(val count: Int) : CoreEvent

    /** 单个会话的增量更新（最后消息/未读/已读/草稿变化）。 */
    data class ConversationChanged(val conversation: ConversationSummary) : CoreEvent

    /**
     * 会话本地偏好变化（FFI19）：仅 core pin/mute setter 成功（含幂等）后发出。
     * 顺序固定：本事件 → ConversationsChanged（全快照）。不做 Reset、不清 H2 dedupe/throttle。
     */
    data class ConversationPreferenceChanged(
        val conversationId: String,
        val pinnedAt: Long?,
        val muted: Boolean,
    ) : CoreEvent

    /** 新消息（本地乐观落库或同步新增）。[replay] 为补发帧。 */
    data class MessageAppended(val message: Message, val replay: Boolean = false) : CoreEvent

    /** 已存在消息更新（乐观结算/失败/字段修正）。[replay] 为补发帧。 */
    data class MessageUpdated(val message: Message, val replay: Boolean = false) : CoreEvent

    /** 已读游标更新：`peer == true` 为对端设备（仅展示）；false 为本机推进。 */
    data class ReadUpdated(
        val conversationId: String,
        val readSeq: Long,
        val unread: Int,
        val peer: Boolean = false,
    ) : CoreEvent

    /**
     * 成员输入状态。UI 按 [expiresAt]（毫秒）做本地节流合并：
     * 到点或收到 `typing == false` 时清除指示器。
     */
    data class TypingChanged(
        val conversationId: String,
        val member: MemberRef,
        val typing: Boolean,
        val expiresAt: Long,
    ) : CoreEvent

    /**
     * 新设备请求通知（`device_request` 帧；M4 §4.1 / FFI interface 6）。
     *
     * - [event]：`created` / `resolved`（未知值原样保留，UI 不得因此崩溃）；
     * - [state]：`pending` / `approved` / `rejected`……（未知值原样保留）；
     * - [newDevicePubkey] 是公开值，[fingerprint] 用于本地核对；
     * - 事件仅通知状态变化，不改变会话/消息；「Pod系统」会话与桌面弹窗据此更新。
     */
    data class DeviceRequest(
        val event: String,
        val requestId: String,
        val state: String,
        val deviceId: String,
        val newDevicePubkey: String,
        val fingerprint: String,
        val roles: List<String>,
        val expiresAt: Long,
        val serverTime: Long,
    ) : CoreEvent

    /** 同步连接阶段变化。 */
    data class ConnectionChanged(
        val phase: ConnectionPhase,
        val reconnectAttempt: Int = 0,
    ) : CoreEvent

    /** 需要重新认证（token 失效/设备被吊销等）；UI 跳登录页。 */
    data class AuthRequired(val reason: String) : CoreEvent

    /** 动态已创建（1.0 本地动态）。 */
    data class MomentCreated(val moment: Moment) : CoreEvent

    /** 动态已编辑（[Moment.momentId] 不变）。 */
    data class MomentUpdated(val moment: Moment) : CoreEvent

    /** 动态已删除（1.0 本地软删）。 */
    data class MomentDeleted(val momentId: String) : CoreEvent

    /** 非致命错误（域标签 + 已脱敏诊断文本；UI 不直接展示 [debugMessage]）。 */
    data class Error(val scope: String, val debugMessage: String) : CoreEvent

    /** 附件上传状态/进度更新（FFI interface 14；uploadId 在本进程内唯一，已映射为 bridge 模型）。 */
    data class AttachmentUploadUpdated(val upload: AttachmentUploadView) : CoreEvent

    /** core 已停止（最终事件）。 */
    data object Shutdown : CoreEvent
}
