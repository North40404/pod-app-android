package com.pod.app.feature.conversations

import com.pod.app.R
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LocalFailureKind
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.ProtocolErrorText
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText

/**
 * 页面级错误（会话列表 / 聊天页共用）。
 *
 * 硬规则（`docs/pod-app-android/02-UI与页面.md` §6、`tmp/.../bridge-usage.md` §4.5）：
 * - **文案由客户端侧维护**（`strings_conversations.xml`），core / Fake 只给机读字段
 *   `code/status/retryable/details`；
 * - `CoreException.message` / `CoreFailure.debugDetail` 只写日志，**不展示给用户**；
 * - `when (failure)` 必须穷尽 `CoreFailure` 的全部子类，不允许 `catch (Exception)` 静默。
 *
 * @property message 资源文案（`strings_conversations.xml`）；Compose 侧 `asString()` 解析，
 *   单测用 `resolveForTest()` 解析。只有未知服务端错误码的透传兜底使用 [UiMessage.Raw]。
 * @property code 机读错误码（`CoreFailure.code`；便于埋点/诊断，不直接展示）。
 * @property retryable 是否建议展示「重试」入口。
 */
data class UiError(
    val message: UiMessage,
    val code: String,
    val retryable: Boolean,
)

/** [CoreFailure] → 页面错误（重试建议沿用 core 的 `retryable`）。 */
fun CoreFailure.toUiError(): UiError = UiError(
    message = userMessage(),
    code = code,
    retryable = retryable,
)

/**
 * [CoreFailure] → 用户文案。
 *
 * 穷尽全部 sealed 子类；新增子类时编译器会强制在这里补分支。
 */
fun CoreFailure.userMessage(): UiMessage = when (this) {
    is CoreFailure.NotReady -> uiText(R.string.conversations_error_not_ready)
    CoreFailure.Cancelled -> uiText(R.string.conversations_error_cancelled)
    is CoreFailure.Backpressure -> uiText(R.string.conversations_error_backpressure)
    is CoreFailure.Local -> when (kind) {
        LocalFailureKind.CONFIG -> uiText(R.string.conversations_error_local_config)
        LocalFailureKind.STORAGE -> uiText(R.string.conversations_error_local_storage)
        LocalFailureKind.CRYPTO -> uiText(R.string.conversations_error_local_crypto)
    }
    is CoreFailure.Protocol -> protocolUserMessage(code, serverMessage)
    is CoreFailure.Transport -> transportUserMessage(kind)
    is CoreFailure.VersionMismatch -> uiText(R.string.conversations_error_version_mismatch)
    is CoreFailure.AuthRequired -> uiText(R.string.conversations_error_auth_required)
    // incidentId 是给上报关联用的机读值，可以展示但不含任何敏感信息。
    is CoreFailure.Internal -> uiText(R.string.conversations_error_internal, incidentId)
}

/**
 * 服务端错误码 → 文案；未知码用服务端文案兜底，服务端文案为空时再退回本地默认文案（§2 契约）。
 *
 * 服务端文案是外部透传文本，用 [UiMessage.Raw] 原样展示（不翻译、不硬编码在 Kotlin 里）。
 */
private fun protocolUserMessage(code: String, serverMessage: String): UiMessage = when (code) {
    CoreErrorCodes.EMPTY_MESSAGE -> uiText(R.string.conversations_error_empty_message)
    CoreErrorCodes.INVALID_REPLY -> uiText(R.string.conversations_error_invalid_reply)
    CoreErrorCodes.TEXT_TOO_LONG -> uiText(R.string.conversations_error_text_too_long)
    CoreErrorCodes.INVALID_CLIENT_MSG_ID -> uiText(R.string.conversations_error_invalid_client_msg_id)
    CoreErrorCodes.INVALID_LIMIT -> uiText(R.string.conversations_error_invalid_limit)
    CoreErrorCodes.CONVERSATION_NOT_FOUND -> uiText(R.string.conversations_error_conversation_not_found)
    CoreErrorCodes.NOT_FOUND -> uiText(R.string.conversations_error_not_found)
    CoreErrorCodes.RATE_LIMITED -> uiText(R.string.conversations_error_rate_limited)
    CoreErrorCodes.UNAVAILABLE -> uiText(R.string.conversations_error_unavailable)
    CoreErrorCodes.INTERNAL -> uiText(R.string.conversations_error_server_internal)
    // 群聊一期（group-chat-contract v1 §6）；页面/操作都经 toUiError 映射到本地资源文案。
    CoreErrorCodes.INVALID_GROUP_NAME -> uiText(R.string.group_error_invalid_group_name)
    CoreErrorCodes.INVALID_MEMBER -> uiText(R.string.group_error_invalid_member)
    CoreErrorCodes.NOT_GROUP_OWNER -> uiText(R.string.group_error_not_group_owner)
    CoreErrorCodes.CANNOT_REMOVE_OWNER -> uiText(R.string.group_error_cannot_remove_owner)
    CoreErrorCodes.AGENT_INVITE_DISABLED -> uiText(R.string.group_error_agent_invite_disabled)
    CoreErrorCodes.GROUP_NOT_FOUND -> uiText(R.string.group_error_group_not_found)
    CoreErrorCodes.ALREADY_MEMBER -> uiText(R.string.group_error_already_member)
    CoreErrorCodes.MEMBER_LIMIT_EXCEEDED -> uiText(R.string.group_error_member_limit_exceeded)
    CoreErrorCodes.FORBIDDEN_ROLE -> uiText(R.string.group_error_forbidden_role)
    else -> ProtocolErrorText.base(code) ?: ProtocolErrorText.unknown(
        code = code,
        formatRes = R.string.conversations_error_request_failed,
        serverMessage = serverMessage,
        allowServerMessage = true,
    )
}

/** 传输层错误 → 文案。 */
private fun transportUserMessage(kind: TransportKind): UiMessage = when (kind) {
    TransportKind.CONNECT -> uiText(R.string.conversations_error_transport_connect)
    TransportKind.TIMEOUT -> uiText(R.string.conversations_error_transport_timeout)
    TransportKind.HTTP -> uiText(R.string.conversations_error_transport_http)
    TransportKind.SSE -> uiText(R.string.conversations_error_transport_sse)
    TransportKind.DECODE -> uiText(R.string.conversations_error_transport_decode)
    TransportKind.CANCELLED -> uiText(R.string.conversations_error_transport_cancelled)
}
