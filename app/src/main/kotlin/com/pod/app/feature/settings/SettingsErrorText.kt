package com.pod.app.feature.settings

import com.pod.app.R
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LocalFailureKind
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.ProtocolErrorText
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText

/**
 * 把 [CoreFailure] 映射为设置页文案资源（按 [CoreFailure.code] 分支）。
 *
 * 返回 `null` 表示静默（[CoreFailure.Cancelled]）。不展示 `CoreException.message`、
 * `CoreFailure.debugDetail` 或服务端原始文案。
 */
internal fun CoreFailure.toSettingsMessage(): UiMessage? = when (this) {
    is CoreFailure.Cancelled -> null
    is CoreFailure.AuthRequired -> uiText(R.string.settings_error_auth_required)
    is CoreFailure.NotReady -> uiText(R.string.settings_error_not_ready)
    is CoreFailure.Backpressure -> uiText(R.string.settings_error_backpressure)
    is CoreFailure.VersionMismatch -> uiText(R.string.settings_error_version_mismatch)
    is CoreFailure.Internal -> uiText(R.string.settings_error_internal)
    is CoreFailure.Local -> when (kind) {
        // 与 auth 的错误映射同一套用户文案（lead 要求按 kind 分支；不再一律“重启应用”）。
        LocalFailureKind.CRYPTO -> uiText(R.string.auth_error_local_crypto)
        LocalFailureKind.CONFIG -> uiText(R.string.auth_error_local_config)
        LocalFailureKind.STORAGE -> uiText(R.string.settings_error_local)
    }
    is CoreFailure.Transport -> when (kind) {
        TransportKind.CONNECT -> uiText(R.string.settings_error_transport_connect)
        TransportKind.TIMEOUT -> uiText(R.string.settings_error_transport_timeout)
        TransportKind.HTTP -> uiText(R.string.settings_error_transport_http)
        TransportKind.SSE -> uiText(R.string.settings_error_transport_sse)
        TransportKind.DECODE -> uiText(R.string.settings_error_transport_decode)
        TransportKind.CANCELLED -> null
    }
    is CoreFailure.Protocol -> when (code) {
        CoreErrorCodes.FORBIDDEN_DEVICE -> uiText(R.string.settings_error_forbidden_device)
        CoreErrorCodes.DEVICE_NOT_FOUND -> uiText(R.string.settings_error_device_not_found)
        CoreErrorCodes.DEVICE_REVOKED -> uiText(R.string.settings_error_device_revoked)
        CoreErrorCodes.DEVICE_NOT_REVOKED ->
            uiText(R.string.settings_error_device_not_revoked)
        CoreErrorCodes.CANNOT_PURGE_CURRENT_DEVICE ->
            uiText(R.string.settings_error_cannot_purge_current_device)
        CoreErrorCodes.INVALID_DEVICE_NAME ->
            uiText(R.string.settings_error_invalid_device_name, DeviceNameRules.MAX_NAME_CHARS)
        CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED ->
            uiText(R.string.settings_error_pending_already_resolved)
        CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND -> uiText(R.string.settings_error_pending_not_found)
        CoreErrorCodes.REQUEST_NOT_PENDING -> uiText(R.string.settings_error_pending_not_pending)
        CoreErrorCodes.INVALID_REQUEST -> uiText(R.string.settings_error_invalid_request)
        CoreErrorCodes.RATE_LIMITED -> uiText(R.string.settings_error_rate_limited)
        CoreErrorCodes.UNAVAILABLE -> uiText(R.string.settings_error_unavailable)
        else -> ProtocolErrorText.base(code) ?: ProtocolErrorText.unknown(code, R.string.settings_error_unknown)
    }
}
