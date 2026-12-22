package com.pod.app.feature.contacts

import com.pod.app.R
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LocalFailureKind
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText

/**
 * 把 [CoreFailure] 映射为联系人页文案（按 [CoreFailure.code] 分支；文案资源见 `strings_contacts.xml`）。
 *
 * - 返回 `null` 表示该失败应静默（[CoreFailure.Cancelled]，例如页面已销毁）；
 * - 只使用机读字段，不展示 `CoreException.message` / `CoreFailure.debugDetail` / 服务端原始文案。
 */
internal fun CoreFailure.toContactsMessage(): UiMessage? = when (this) {
    is CoreFailure.Cancelled -> null
    is CoreFailure.AuthRequired -> uiText(R.string.contacts_error_auth_required)
    is CoreFailure.NotReady -> uiText(R.string.contacts_error_not_ready)
    is CoreFailure.Backpressure -> uiText(R.string.contacts_error_backpressure)
    is CoreFailure.VersionMismatch -> uiText(R.string.contacts_error_version_mismatch)
    is CoreFailure.Internal -> uiText(R.string.contacts_error_internal)
    is CoreFailure.Local -> when (kind) {
        LocalFailureKind.CRYPTO -> uiText(R.string.auth_error_local_crypto)
        LocalFailureKind.CONFIG -> uiText(R.string.auth_error_local_config)
        LocalFailureKind.STORAGE -> uiText(R.string.contacts_error_local)
    }
    is CoreFailure.Transport -> when (kind) {
        TransportKind.CONNECT -> uiText(R.string.contacts_error_network)
        TransportKind.TIMEOUT -> uiText(R.string.contacts_error_timeout)
        TransportKind.HTTP -> uiText(R.string.contacts_error_http)
        TransportKind.SSE -> uiText(R.string.contacts_error_sse)
        TransportKind.DECODE -> uiText(R.string.contacts_error_decode)
        TransportKind.CANCELLED -> null
    }
    is CoreFailure.Protocol -> when (code) {
        CoreErrorCodes.INVALID_AGENT_NAME ->
            uiText(R.string.contacts_error_invalid_agent_name, AgentInputRules.MAX_NAME_CHARS)
        CoreErrorCodes.INVALID_AVATAR -> uiText(R.string.contacts_error_invalid_avatar)
        CoreErrorCodes.INVALID_VISIBILITY -> uiText(R.string.contacts_error_invalid_visibility)
        CoreErrorCodes.AGENT_NOT_FOUND -> uiText(R.string.contacts_error_agent_not_found)
        CoreErrorCodes.AGENT_LIMIT_REACHED -> uiText(R.string.contacts_error_agent_limit)
        CoreErrorCodes.INVALID_REQUEST -> uiText(R.string.contacts_error_invalid_request)
        CoreErrorCodes.RATE_LIMITED -> uiText(R.string.contacts_error_rate_limited)
        CoreErrorCodes.UNAVAILABLE -> uiText(R.string.contacts_error_unavailable)
        else -> uiText(R.string.contacts_error_unknown, code)
    }
}
