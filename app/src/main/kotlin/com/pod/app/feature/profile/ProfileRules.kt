package com.pod.app.feature.profile

import com.pod.app.R
import com.pod.app.bridge.PodCoreLimits
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText
import java.util.Base64

/** 用户资料编辑的本地规则（服务端仍会权威校验）。 */
object ProfileRules {
    const val MAX_NICKNAME_CHARS: Int = 32
    /** 与文本框输入上限保持一致：32 个码点可能是 64 个 UTF-16 code unit。 */
    const val MAX_NICKNAME_INPUT_CHARS: Int = 64

    fun normalizeNickname(raw: String): String = raw.trim()

    /** 返回第一条错误；`null` 表示通过。 */
    fun validateNickname(raw: String): UiMessage? {
        val trimmed = raw.trim()
        return when {
            trimmed.isEmpty() -> uiText(R.string.profile_error_nickname_empty)
            trimmed.codePointCount(0, trimmed.length) > MAX_NICKNAME_CHARS ->
                uiText(R.string.profile_error_nickname_too_long, MAX_NICKNAME_CHARS)
            trimmed.any { it.isISOControl() } -> uiText(R.string.profile_error_nickname_control) 
            else -> null
        }
    }

    fun isWithinAvatarLimit(value: String): Boolean =
        value.toByteArray(Charsets.UTF_8).size <= PodCoreLimits.MAX_AVATAR_DATA_URL_BYTES
}

/**
 * data URL 头像的纯逻辑解析。显示端只接受 `data:image/...;base64,...`；
 * 其它值（空、emoji、坏 base64）均返回 null，由 UI 回退为昵称首字。
 */
object AvatarDataUrl {
    const val JPEG_PREFIX: String = "data:image/jpeg;base64,"
    const val MAX_BYTES: Int = PodCoreLimits.MAX_AVATAR_DATA_URL_BYTES

    fun isDataImageUrl(value: String?): Boolean {
        if (value == null) return false
        if (!value.startsWith("data:image/", ignoreCase = true)) return false
        val comma = value.indexOf(',')
        if (comma <= 0 || comma >= value.lastIndex) return false
        val metadata = value.substring(5, comma)
        return metadata.contains(";base64", ignoreCase = true)
    }

    /** 供显示解码；解析失败返回 null（不抛异常）。 */
    fun decodeBytes(value: String?): ByteArray? {
        if (value == null || !isDataImageUrl(value)) return null
        val comma = value.indexOf(',')
        val payload = value.substring(comma + 1)
        return try {
            Base64.getMimeDecoder().decode(payload).takeIf { it.isNotEmpty() }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** 昵称首字（按 Unicode 码点取，emoji/代理对不会被截成半个字符）；空名回退 `?`。 */
    fun initial(name: String?): String {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) return "?"
        return String(Character.toChars(trimmed.codePointAt(0)))
    }
}
