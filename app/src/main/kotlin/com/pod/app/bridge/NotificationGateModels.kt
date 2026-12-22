package com.pod.app.bridge

/** H2 / FFI18：core NotificationGate 的 bridge 域输入/输出模型（不把生成的 FfiNotification* 漏给 UI/Coordinator）。 */

data class NotificationGateConversation(
    val isGroup: Boolean,
    val title: String,
    val unreadCount: Long,
    val muted: Boolean,
)

data class NotificationGateHost(
    val authenticated: Boolean,
    val notificationsEnabled: Boolean,
    val systemEnabled: Boolean,
    val appVisible: Boolean,
    val activeConversationId: String? = null,
)

data class NotificationGateContent(
    val conversationId: String,
    val title: String,
    val body: String,
    val unreadCount: Long,
    val whenMs: Long,
)

sealed interface NotificationGateInput {
    data class MessageAppended(
        val message: Message,
        val replay: Boolean,
        val conversation: NotificationGateConversation,
    ) : NotificationGateInput

    data class DeviceRequest(
        val event: String,
        val requestId: String,
        val serverTimeMs: Long,
    ) : NotificationGateInput

    data class ReadUpdated(
        val conversationId: String,
        val readSeq: Long,
        val peer: Boolean,
    ) : NotificationGateInput

    data object Reset : NotificationGateInput
}

sealed interface NotificationGateAction {
    data object None : NotificationGateAction
    data class Show(val content: NotificationGateContent) : NotificationGateAction
    data class Cancel(val conversationId: String) : NotificationGateAction
}

/** 会话摘要 → gate meta；isGroup 来自 conversation.type，title 保持原始值（不传 UI 归一化后的 id）。 */
fun ConversationSummary.toNotificationGateConversation(): NotificationGateConversation =
    NotificationGateConversation(
        isGroup = type == ConversationType.GROUP,
        title = title,
        unreadCount = unreadCount.toLong(),
        muted = muted,
    )

/** cache miss fallback（设计 B4）：空标题/0 未读/非群/非静音，不因缺 meta 丢通知。 */
val EmptyNotificationGateConversation = NotificationGateConversation(
    isGroup = false,
    title = "",
    unreadCount = 0L,
    muted = false,
)
