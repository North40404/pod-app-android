package com.pod.app.feature.settings

import com.pod.app.R
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText

/**
 * 「重命名当前设备」的本地校验规则（与 core / 服务端 `NormalizeDeviceName` 同口径）。
 *
 * - trim 后 1–32 个 Unicode 码点（与 Go `utf8.RuneCountInString` 一致）；
 * - 不允许控制字符（ISO control）；
 * - 允许重名（不做唯一性校验）。
 *
 * 本地校验只为即时反馈、少一次失败往返；权威校验仍在 core/服务端：
 * 服务端返回的 `invalid_device_name` 仍按 [toSettingsMessage] 映射展示。
 */
object DeviceNameRules {
    const val MAX_NAME_CHARS: Int = 32

    /** 返回第一条错误文案（资源见 `strings_settings.xml`）；`null` 表示通过。 */
    fun validateName(raw: String): UiMessage? {
        val name = raw.trim()
        val length = name.codePointCount(0, name.length)
        return when {
            name.isEmpty() -> uiText(R.string.settings_rename_error_empty)
            length > MAX_NAME_CHARS ->
                uiText(R.string.settings_rename_error_too_long, MAX_NAME_CHARS)
            name.any { it.isISOControl() } ->
                uiText(R.string.settings_rename_error_control_chars)
            else -> null
        }
    }

    /** 提交给 core 的规范化名字（只 trim；长度/控制字符由 [validateName] 负责）。 */
    fun normalizedName(raw: String): String = raw.trim()
}
