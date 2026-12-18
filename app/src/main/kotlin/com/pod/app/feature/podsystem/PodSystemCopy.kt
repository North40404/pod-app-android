package com.pod.app.feature.podsystem

import com.pod.app.R
import com.pod.app.ui.text.PlatformLabels
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Pod系统 的文案映射与格式化（纯 Kotlin，JVM 单测可用 `resolveForTest()` 解析资源文案）。
 *
 * - 会话列表预览是纯数据（由 [PodSystemConversation] 放进 `ConversationSummary.lastPreview`），
 *   不走 Android Resources，所以这里用固定中文字符串（与 `strings_podsystem.xml` 对应用词一致）；
 * - 详情页/状态标签/确认弹窗等文案走 `UiMessage` 资源（`strings_podsystem.xml`），
 *   Compose 侧 `asString()` 解析、单测用 `resolveForTest()`。
 *
 * 注意：发送者/标题固定是「Pod系统」，**不是**「服务器」。
 */
object PodSystemCopy {

    private val FULL_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /** 列表行/会话预览：最新一条记录的一句话摘要；无记录返回 null（空态文案由会话层兜底）。 */
    fun preview(entry: PodSystemEntry?, nowMs: Long): String? {
        if (entry == null) return null
        val device = entry.displayName
        return when (entry.effectiveState(nowMs).lowercase(Locale.ROOT)) {
            PodSystemContract.STATE_PENDING -> "新设备请求待批准：$device"
            PodSystemContract.STATE_APPROVED -> "已批准新设备：$device"
            PodSystemContract.STATE_REJECTED -> "已拒绝新设备：$device"
            PodSystemContract.STATE_EXPIRED -> "新设备请求已过期：$device"
            PodSystemContract.STATE_INVALIDATED -> "新设备请求已作废：$device"
            PodSystemContract.STATE_ENDED -> "新设备请求已结束：$device"
            else -> "新设备请求：$device"
        }
    }

    /**
     * 状态 → 展示文案（先派生过期：pending 且已到 `expiresAt` → 已过期）。
     * 未知状态原样透传（不丢服务端新状态）。
     */
    fun stateLabel(entry: PodSystemEntry, nowMs: Long): UiMessage =
        stateLabelFor(entry.effectiveState(nowMs))

    /** 状态串 → 展示文案（`pending`/`approved`/`rejected`/`expired`/`invalidated`/`ended`；未知原样）。 */
    fun stateLabelFor(state: String): UiMessage {
        val trimmed = state.trim()
        return when (trimmed.lowercase(Locale.ROOT)) {
            PodSystemContract.STATE_PENDING -> uiText(R.string.pod_system_state_pending)
            PodSystemContract.STATE_APPROVED -> uiText(R.string.pod_system_state_approved)
            PodSystemContract.STATE_REJECTED -> uiText(R.string.pod_system_state_rejected)
            PodSystemContract.STATE_EXPIRED -> uiText(R.string.pod_system_state_expired)
            PodSystemContract.STATE_INVALIDATED -> uiText(R.string.pod_system_state_invalidated)
            PodSystemContract.STATE_ENDED -> uiText(R.string.pod_system_state_ended)
            "" -> uiText(R.string.pod_system_state_unknown)
            else -> UiMessage.Raw(trimmed)
        }
    }

    /** 平台展示名（F10 共享 PlatformLabels；null/空白→未知平台，未知值原样透传）。 */
    fun platformLabel(platform: String?): UiMessage = PlatformLabels.platformLabel(platform)

    /** roles 展示值：trim/去空后原样拼接（不翻译协议角色）；空列表返回 null（UI 走「未声明」）。 */
    fun rolesValue(roles: List<String>, separator: String): String? {
        val normalized = roles.map { it.trim() }.filter { it.isNotEmpty() }
        if (normalized.isEmpty()) return null
        return normalized.joinToString(separator)
    }

    /**
     * 本地时区 `yyyy-MM-dd HH:mm` 时间文本；`epochMillis <= 0` 返回空串
     * （调用方用 `pod_system_value_missing` 兜底，不显示 1970-01-01）。
     */
    fun formatTime(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        if (epochMillis <= 0L) return ""
        return FULL_TIME.format(Instant.ofEpochMilli(epochMillis).atZone(zone))
    }
}
