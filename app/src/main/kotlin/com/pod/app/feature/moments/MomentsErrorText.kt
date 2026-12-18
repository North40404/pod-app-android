package com.pod.app.feature.moments

import com.pod.app.R
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LocalFailureKind
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText

/**
 * 把 [CoreFailure] 映射为动态页文案（按 [CoreFailure.code] 分支；文案资源见 `strings_moments.xml`）。
 *
 * 返回 `null` 表示静默（[CoreFailure.Cancelled]）。不展示 `CoreException.message`、
 * `CoreFailure.debugDetail` 或服务端原始文案。
 */
internal fun CoreFailure.toMomentsMessage(): UiMessage? = when (this) {
    is CoreFailure.Cancelled -> null
    is CoreFailure.AuthRequired -> uiText(R.string.moments_error_auth_required)
    is CoreFailure.NotReady -> uiText(R.string.moments_error_not_ready)
    is CoreFailure.Backpressure -> uiText(R.string.moments_error_backpressure)
    is CoreFailure.VersionMismatch -> uiText(R.string.moments_error_version_mismatch)
    is CoreFailure.Internal -> uiText(R.string.moments_error_internal)
    is CoreFailure.Local -> when (kind) {
        LocalFailureKind.CRYPTO -> uiText(R.string.auth_error_local_crypto)
        LocalFailureKind.CONFIG -> uiText(R.string.auth_error_local_config)
        LocalFailureKind.STORAGE -> uiText(R.string.moments_error_local)
    }
    is CoreFailure.Transport -> when (kind) {
        TransportKind.CONNECT -> uiText(R.string.moments_error_network)
        TransportKind.TIMEOUT -> uiText(R.string.moments_error_timeout)
        TransportKind.HTTP -> uiText(R.string.moments_error_http)
        TransportKind.SSE -> uiText(R.string.moments_error_sse)
        TransportKind.DECODE -> uiText(R.string.moments_error_decode)
        TransportKind.CANCELLED -> null
    }
    is CoreFailure.Protocol -> when (code) {
        CoreErrorCodes.TEXT_TOO_LONG ->
            uiText(R.string.moments_error_text_too_long, MomentsInputRules.MAX_TEXT_CHARS)
        CoreErrorCodes.INVALID_REQUEST -> uiText(R.string.moments_error_invalid_request)
        CoreErrorCodes.INVALID_CURSOR -> uiText(R.string.moments_error_invalid_cursor)
        CoreErrorCodes.NOT_FOUND -> uiText(R.string.moments_error_not_found)
        CoreErrorCodes.AGENT_NOT_FOUND -> uiText(R.string.moments_error_agent_not_found)
        CoreErrorCodes.RATE_LIMITED -> uiText(R.string.moments_error_rate_limited)
        CoreErrorCodes.UNAVAILABLE -> uiText(R.string.moments_error_unavailable)
        else -> uiText(R.string.moments_error_unknown, code)
    }
}
