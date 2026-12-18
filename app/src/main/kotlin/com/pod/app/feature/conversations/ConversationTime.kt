package com.pod.app.feature.conversations

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 会话列表行的时间展示结果。
 *
 * 时间格式本身不是本地化文案（`HH:mm` / `MM-dd` / `yyyy-MM-dd`），直接作为 [Text] 返回；
 * 只有「昨天」需要本地化，用 [Yesterday] 标记，由 Compose 侧取
 * `R.string.conversations_time_yesterday`（单测可用 `resolveForTest()` 校验资源文案）。
 */
sealed interface ListTimeLabel {
    /** 无时间（`atMs <= 0`），不渲染。 */
    data object None : ListTimeLabel

    /** 已格式化的日期/时间文本。 */
    data class Text(val value: String) : ListTimeLabel

    /** 昨天（文案走资源）。 */
    data object Yesterday : ListTimeLabel
}

/**
 * 会话列表 / 消息时间格式化（纯函数，无 Android 依赖，JVM 单测可固定时区）。
 *
 * 规则与桌面端保持同一语义：
 * - 今天：`HH:mm`；昨天：`昨天`；今年：`MM-dd`；更早：`yyyy-MM-dd`。
 * - `atMs <= 0` 视为无时间（[ListTimeLabel.None]），不渲染 `1970-01-01`。
 *
 * minSdk 26，可直接用 `java.time`（无需 desugaring）。
 */
object ConversationTime {

    private val HOUR_MINUTE: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    private val MONTH_DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd")
    private val FULL_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    /** 会话列表行时间。 */
    fun listTime(
        atMs: Long,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): ListTimeLabel {
        if (atMs <= 0L) return ListTimeLabel.None
        val at = Instant.ofEpochMilli(atMs).atZone(zone)
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val date = at.toLocalDate()
        return when {
            date == today -> ListTimeLabel.Text(HOUR_MINUTE.format(at))
            date == today.minusDays(1) -> ListTimeLabel.Yesterday
            date.year == today.year -> ListTimeLabel.Text(MONTH_DAY.format(date))
            else -> ListTimeLabel.Text(FULL_DATE.format(date))
        }
    }

    /** 消息气泡时间：始终 `HH:mm`。 */
    fun messageTime(
        atMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        if (atMs <= 0L) return ""
        return HOUR_MINUTE.format(Instant.ofEpochMilli(atMs).atZone(zone))
    }
}
