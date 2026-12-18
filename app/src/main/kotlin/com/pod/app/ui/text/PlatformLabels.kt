package com.pod.app.ui.text

import com.pod.app.R
import java.util.Locale

/**
 * F10：Android 平台标签 / 设备名兜底的共享入口。
 *
 * 服务端 platformValues 仅有 windows/android/linux/macos/other；ios 是旧客户端兼容
 * （历史数据/测试仍有），未知取值原样透传。
 */
object PlatformLabels {
    const val UNKNOWN_DEVICE_NAME: String = "未命名设备"

    fun platformLabel(platform: String?): UiMessage {
        val trimmed = platform?.trim().orEmpty()
        if (trimmed.isEmpty()) return uiText(R.string.platform_label_unknown)
        return when (trimmed.lowercase(Locale.ROOT)) {
            "windows" -> uiText(R.string.platform_label_windows)
            "android" -> uiText(R.string.platform_label_android)
            "ios" -> uiText(R.string.platform_label_ios)
            "macos" -> uiText(R.string.platform_label_macos)
            "linux" -> uiText(R.string.platform_label_linux)
            else -> UiMessage.Raw(trimmed)
        }
    }

    /** 设备名：trim 后为空 → 未命名设备；其余原样展示。 */
    fun deviceDisplayName(deviceName: String?): UiMessage {
        val trimmed = deviceName?.trim().orEmpty()
        return if (trimmed.isEmpty()) uiText(R.string.device_name_unknown) else UiMessage.Raw(trimmed)
    }
}
