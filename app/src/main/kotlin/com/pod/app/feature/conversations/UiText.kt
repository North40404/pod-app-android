package com.pod.app.feature.conversations

import com.pod.app.R
import com.pod.app.bridge.ConnectionPhase
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.SenderKind
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText

/**
 * 纯展示文案/格式化（不依赖 Compose / Android 运行时；JVM 单测可直接覆盖并通过
 * `resolveForTest()` 解析资源文案）。
 *
 * 文案资源在 `res/values/strings_conversations.xml`；这里只做「枚举/状态 → 资源」映射，
 * 返回 [UiMessage]，由 Compose 侧 `asString()` 解析、JVM 单测用 `resolveForTest()` 解析。
 *
 * 不做翻译的只有两类：
 * - [unreadBadge]：纯数字与 `99+` 是数量格式，不含自然语言文案，保留普通 String；
 * - [senderName] 的非空 `displayName`：core 透传的动态展示名，以 [UiMessage.Raw] 原样承载。
 */
object UiText {

    /** 连接阶段短文案（聊天页顶栏状态行）。 */
    fun connectionLabel(phase: ConnectionPhase): UiMessage = when (phase) {
        ConnectionPhase.OFFLINE -> uiText(R.string.chat_connection_offline)
        ConnectionPhase.CONNECTING -> uiText(R.string.chat_connection_connecting)
        ConnectionPhase.HANDSHAKING -> uiText(R.string.chat_connection_handshaking)
        ConnectionPhase.CATCHING_UP -> uiText(R.string.chat_connection_catching_up)
        ConnectionPhase.ONLINE -> uiText(R.string.chat_connection_online)
        ConnectionPhase.BACKOFF -> uiText(R.string.chat_connection_backoff)
        ConnectionPhase.DEGRADED -> uiText(R.string.chat_connection_degraded)
        ConnectionPhase.TERMINAL -> uiText(R.string.chat_connection_terminal)
    }

    /** 自己消息的发送状态文案；`SYNCED` 不展示。 */
    fun messageStateLabel(state: MessageState): UiMessage? = when (state) {
        MessageState.SYNCED -> null
        MessageState.PENDING -> uiText(R.string.chat_message_state_pending)
        MessageState.FAILED -> uiText(R.string.chat_message_state_failed)
        MessageState.ABANDONED -> uiText(R.string.chat_message_state_abandoned)
    }

    /**
     * 未读角标：`0` 不展示，`>99` 折叠成 `99+`（`ConversationSummary.unreadCount` KDoc）。
     *
     * 纯数字/`99+` 是数量格式而非本地化文案，保留简单 String。
     */
    fun unreadBadge(count: Int): String? = when {
        count <= 0 -> null
        count > 99 -> "99+"
        else -> count.toString()
    }

    /**
     * 发送者名字；`displayName` 缺失时按类型兜底。
     *
     * 非空 `displayName` 是 core 透传的动态展示名（不翻译），用 [UiMessage.Raw] 承载；
     * 兜底文案走资源。
     */
    fun senderName(kind: SenderKind, displayName: String?): UiMessage =
        displayName?.takeIf { it.isNotBlank() }?.let { UiMessage.Raw(it) }
            ?: when (kind) {
                SenderKind.ACCOUNT -> uiText(R.string.chat_sender_fallback_account)
                SenderKind.AGENT -> uiText(R.string.chat_sender_fallback_agent)
                SenderKind.SYSTEM -> uiText(R.string.chat_sender_fallback_system)
            }
}
