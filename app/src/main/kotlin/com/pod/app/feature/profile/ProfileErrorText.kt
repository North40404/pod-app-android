package com.pod.app.feature.profile

import com.pod.app.R
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LocalFailureKind
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.ProtocolErrorText
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText

/** 用户资料保存失败的用户文案；不直接展示 CoreException.message/debugDetail。 */
internal fun CoreFailure.toProfileMessage(): UiMessage? = when (this) {
    is CoreFailure.Cancelled -> null
    is CoreFailure.AuthRequired -> uiText(R.string.profile_error_auth_required)
    is CoreFailure.NotReady -> uiText(R.string.profile_error_not_ready)
    is CoreFailure.Backpressure -> uiText(R.string.profile_error_backpressure)
    is CoreFailure.VersionMismatch -> uiText(R.string.profile_error_version_mismatch)
    is CoreFailure.Internal -> uiText(R.string.profile_error_internal)
    is CoreFailure.Local -> when (kind) {
        LocalFailureKind.CRYPTO -> uiText(R.string.profile_error_local_crypto)
        LocalFailureKind.CONFIG -> uiText(R.string.profile_error_local_config)
        LocalFailureKind.STORAGE -> uiText(R.string.profile_error_local)
    }
    is CoreFailure.Transport -> when (kind) {
        TransportKind.CONNECT -> uiText(R.string.profile_error_network)
        TransportKind.TIMEOUT -> uiText(R.string.profile_error_timeout)
        TransportKind.HTTP -> uiText(R.string.profile_error_http)
        TransportKind.SSE -> uiText(R.string.profile_error_sse)
        TransportKind.DECODE -> uiText(R.string.profile_error_decode)
        TransportKind.CANCELLED -> null
    }
    is CoreFailure.Protocol -> when (code) {
        CoreErrorCodes.INVALID_NICKNAME -> uiText(R.string.profile_error_invalid_nickname)
        CoreErrorCodes.INVALID_AVATAR -> uiText(R.string.profile_error_invalid_avatar)
        CoreErrorCodes.INVALID_REQUEST -> uiText(R.string.profile_error_invalid_request)
        CoreErrorCodes.RATE_LIMITED -> uiText(R.string.profile_error_rate_limited)
        CoreErrorCodes.UNAVAILABLE -> uiText(R.string.profile_error_unavailable)
        else -> ProtocolErrorText.base(code) ?: ProtocolErrorText.unknown(code, R.string.profile_error_unknown)
    }
}
