package com.pod.app.ui.text

import com.pod.app.R
import com.pod.app.bridge.CoreErrorCodes

/**
 * F06：CoreFailure.Protocol 的共享文案基础表（只放跨页通用的 5 个码）。
 *
 * 各页面先写自己的覆盖项（保持页面上下文文案），未覆盖时落 [base]；
 * 未知码统一经 [unknown] 生成（页面决定自己的兜底资源；聊天页可显式启用 serverMessage 透传）。
 */
internal object ProtocolErrorText {
    fun base(code: String): UiMessage? = when (code) {
        CoreErrorCodes.INVALID_REQUEST -> uiText(R.string.protocol_error_invalid_request)
        CoreErrorCodes.RATE_LIMITED -> uiText(R.string.protocol_error_rate_limited)
        CoreErrorCodes.UNAVAILABLE -> uiText(R.string.protocol_error_unavailable)
        CoreErrorCodes.NOT_FOUND -> uiText(R.string.protocol_error_not_found)
        CoreErrorCodes.INTERNAL -> uiText(R.string.protocol_error_internal)
        else -> null
    }

    fun unknown(
        code: String,
        formatRes: Int,
        serverMessage: String = "",
        allowServerMessage: Boolean = false,
    ): UiMessage =
        if (allowServerMessage && serverMessage.isNotBlank()) {
            UiMessage.Raw(serverMessage)
        } else {
            uiText(formatRes, code)
        }
}
