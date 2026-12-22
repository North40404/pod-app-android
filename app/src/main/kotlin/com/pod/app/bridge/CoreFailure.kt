package com.pod.app.bridge

/** 本地错误域（对齐 pod-core `ffi::error::FfiLocalErrorKind`）。 */
enum class LocalFailureKind(val wire: String) {
    CONFIG("config"),
    STORAGE("storage"),
    CRYPTO("crypto"),
}

/** 传输层错误种类（对齐 pod-core 的稳定标签）。 */
enum class TransportKind(val wire: String) {
    CONNECT("connect"),
    TIMEOUT("timeout"),
    HTTP("http"),
    SSE("sse"),
    DECODE("decode"),
    CANCELLED("cancelled"),
}

/**
 * 跨桥接边界的错误（字段与 pod-core `ffi::error::FfiError` 对齐）。
 *
 * 硬规则（见 docs/pod-app-android/02-UI与页面.md §6）：
 * - **文案由 Kotlin UI 层按 [code] 映射**，core/Fake 只给机读字段；
 * - UI 必须用 `when` 穷尽 `CoreFailure` 分支，禁止 `catch (e: Exception)` 后静默；
 * - [details] 是服务端白名单结构的 JSON 文本，UI 不解析也能正常展示；
 * - [debugDetail] / `CoreException.message` 只写日志/诊断，**不要直接展示给用户**。
 */
sealed class CoreFailure {
    /** 稳定机读错误码：本地错误用固定标签，服务端错误透传协议 `code`。 */
    abstract val code: String

    /** HTTP 状态码；本地/传输错误为 `null`。 */
    abstract val status: Int?

    /** 是否值得退避重试（UI 的「重试」按钮据此显示）。 */
    abstract val retryable: Boolean

    /** 服务端 `details` 的 JSON 文本（可选；UI 不解析也能正常展示）。 */
    abstract val details: String?

    /** 诊断用原始文案（已脱敏；不展示给用户）。 */
    open val debugDetail: String? get() = null

    /** 内核未就绪（未启动/未登录/切换中/已停止）。 */
    data class NotReady(val reason: String) : CoreFailure() {
        override val code: String get() = "not_ready"
        override val status: Int? get() = null
        override val retryable: Boolean get() = true
        override val details: String? get() = null
        override val debugDetail: String? get() = reason
    }

    /** 操作被取消（静默收尾，不弹错误）。 */
    data object Cancelled : CoreFailure() {
        override val code: String get() = "cancelled"
        override val status: Int? get() = null
        override val retryable: Boolean get() = false
        override val details: String? get() = null
    }

    /** 队列/背压满（退避后重试）。 */
    data class Backpressure(val reason: String) : CoreFailure() {
        override val code: String get() = "backpressure"
        override val status: Int? get() = null
        override val retryable: Boolean get() = true
        override val details: String? get() = null
        override val debugDetail: String? get() = reason
    }

    /** 本地错误（配置/存储/密钥域）。 */
    data class Local(
        val kind: LocalFailureKind,
        val detail: String,
    ) : CoreFailure() {
        override val code: String get() = "local.${kind.wire}"
        override val status: Int? get() = null
        override val retryable: Boolean get() = false
        override val details: String? get() = null
        override val debugDetail: String? get() = detail
    }

    /**
     * 服务端失败信封（保留原始 `code` / `status` / `retryable` / `details`）。
     *
     * [serverMessage] 为服务端文案（原样保留，UI 决定是否兜底展示；正常应走本地文案）。
     */
    data class Protocol(
        override val code: String,
        val httpStatus: Int,
        val serverMessage: String,
        override val retryable: Boolean,
        override val details: String? = null,
    ) : CoreFailure() {
        override val status: Int? get() = httpStatus
        override val debugDetail: String? get() = serverMessage
    }

    /** 传输/网络错误。 */
    data class Transport(
        val kind: TransportKind,
        val detail: String,
        override val retryable: Boolean,
    ) : CoreFailure() {
        override val code: String get() = "transport.${kind.wire}"
        override val status: Int? get() = null
        override val details: String? get() = null
        override val debugDetail: String? get() = detail
    }

    /** 协议版本不匹配（UI 提示升级，不重试）。 */
    data class VersionMismatch(val expected: Int, val got: Int) : CoreFailure() {
        override val code: String get() = "version_mismatch"
        override val status: Int? get() = null
        override val retryable: Boolean get() = false
        override val details: String? get() = null
        override val debugDetail: String? get() = "expected=$expected got=$got"
    }

    /** 需要重新认证（UI 跳登录；[reason] 为稳定标签，`closed:<reason>` 表示服务端终态断开）。 */
    data class AuthRequired(val reason: String) : CoreFailure() {
        override val code: String get() = "auth_required"
        override val status: Int? get() = null
        override val retryable: Boolean get() = false
        override val details: String? get() = null
        override val debugDetail: String? get() = reason
    }

    /** 内部错误（只给 incident id 供上报关联，不含堆栈）。 */
    data class Internal(val incidentId: String) : CoreFailure() {
        override val code: String get() = "internal"
        override val status: Int? get() = null
        override val retryable: Boolean get() = false
        override val details: String? get() = null
        override val debugDetail: String? get() = "incident=$incidentId"
    }
}

/** core 命令失败时抛出的唯一异常；UI 必须映射 [failure]，不要展示 [message]。 */
class CoreException(val failure: CoreFailure) : Exception(failure.debugSummary()) {
    override fun toString(): String = "CoreException(${failure.debugSummary()})"
}

/** 诊断串（不含 token/正文；不用于 UI 文案）。 */
internal fun CoreFailure.debugSummary(): String = buildString {
    append(code)
    status?.let { append(" status=").append(it) }
    if (retryable) append(" retryable")
    debugDetail?.let { append(" detail=").append(it) }
    if (details != null) append(" details=<json>")
}

/**
 * UI 错误文案映射会用到的稳定服务端错误码（取值来自 pod-core `protocol::errors::codes`）。
 *
 * 不是全集：只列 1.0 页面需要分支的码；未知码走默认文案 + [CoreFailure.Protocol.serverMessage] 兜底。
 */
object CoreErrorCodes {
    const val INVALID_REQUEST = "invalid_request"
    const val INVALID_LIMIT = "invalid_limit"
    const val INVALID_PASSWORD = "invalid_password"
    const val INVALID_NICKNAME = "invalid_nickname"
    const val INVALID_AVATAR = "invalid_avatar"
    const val INVALID_ACCOUNT_ID = "invalid_account_id"
    const val INVALID_CREDENTIALS = "invalid_credentials"
    const val INVALID_PROOF = "invalid_proof"
    const val INVALID_CURSOR = "invalid_cursor"
    const val INVALID_CLIENT_MSG_ID = "invalid_client_msg_id"
    const val INVALID_AGENT_NAME = "invalid_agent_name"
    const val INVALID_VISIBILITY = "invalid_visibility"
    const val INVALID_DEVICE_NAME = "invalid_device_name"
    const val EMPTY_MESSAGE = "empty_message"
    const val TEXT_TOO_LONG = "text_too_long"
    /** H4 引用目标不可引用（SYSTEM/pending/failed/异会话/seq0/缺失）。 */
    const val INVALID_REPLY = "invalid_reply"
    const val DEVICE_REVOKED = "device_revoked"
    const val DEVICE_NOT_FOUND = "device_not_found"
    // ---- M4（14-M4契约 §3.1；删除已吊销设备）----
    const val DEVICE_NOT_REVOKED = "device_not_revoked"
    const val CANNOT_PURGE_CURRENT_DEVICE = "cannot_purge_current_device"
    const val DEVICE_REQUEST_NOT_FOUND = "device_request_not_found"
    const val DEVICE_REQUEST_ALREADY_RESOLVED = "device_request_already_resolved"
    const val REQUEST_NOT_PENDING = "request_not_pending"
    const val FORBIDDEN_DEVICE = "forbidden_device"
    const val ACCOUNT_BANNED = "account_banned"
    // ---- M2 新增（ffi-contract §4.3.2；由 feature/*ErrorText 的 code 分支消费）----
    const val TOO_MANY_ATTEMPTS = "too_many_attempts"
    const val CHALLENGE_EXPIRED = "challenge_expired"
    const val INVALID_ROLES = "invalid_roles"
    const val INVALID_PUBKEY = "invalid_pubkey"
    const val INVALID_SIGNATURE = "invalid_signature"
    const val REGISTRATION_CLOSED = "registration_closed"
    const val INVALID_INVITE_CODE = "invalid_invite_code"
    const val DEVICE_LIMIT_REACHED = "device_limit_reached"
    const val DEVICE_ALREADY_REGISTERED = "device_already_registered"
    const val DEVICE_REQUEST_EXISTS = "device_request_exists"
    const val FORBIDDEN_ROLE = "forbidden_role"
    const val INVALID_TOKEN = "invalid_token"
    const val AGENT_NOT_FOUND = "agent_not_found"
    const val AGENT_LIMIT_REACHED = "agent_limit_reached"
    const val CONVERSATION_NOT_FOUND = "conversation_not_found"
    const val RATE_LIMITED = "rate_limited"
    const val UNAVAILABLE = "unavailable"
    const val NOT_FOUND = "not_found"
    const val INTERNAL = "internal"
    // ---- 群聊一期（group-chat-contract v1 §6）----
    const val INVALID_GROUP_NAME = "invalid_group_name"
    const val INVALID_MEMBER = "invalid_member"
    const val NOT_GROUP_OWNER = "not_group_owner"
    const val CANNOT_REMOVE_OWNER = "cannot_remove_owner"
    const val AGENT_INVITE_DISABLED = "agent_invite_disabled"
    const val GROUP_NOT_FOUND = "group_not_found"
    const val ALREADY_MEMBER = "already_member"
    const val MEMBER_LIMIT_EXCEEDED = "member_limit_exceeded"
}
