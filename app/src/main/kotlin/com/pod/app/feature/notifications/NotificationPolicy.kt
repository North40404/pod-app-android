package com.pod.app.feature.notifications

import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.SenderKind
import com.pod.app.feature.podsystem.PodSystemContract

/**
 * 通知触发判定与内容构建（**纯函数**，JVM 单测覆盖）。
 *
 * 触发条件（契约 NOTIF-1 + 已拍板决定）：
 * `MessageAppended` 且 `!replay && !isMine && state == SYNCED && seq > 0 && sender.kind != SYSTEM`；
 * 会话未 muted；通知开关开、系统通知可用；**当前正在查看该会话**（应用可见且
 * `activeConversationId == conversationId`）不通知；其它可见 Tab / 后台都通知。
 */
object NotificationPolicy {

    /** 正文摘要上限（单行；超出截断并加省略号）。 */
    const val MAX_BODY_CHARS = 120

    private val WHITESPACE = Regex("\\s+")

    /** 会话通知元数据缓存（来自 `ConversationChanged` / 首次 `conversations()` 预载）。 */
    data class ConversationMeta(
        val conversationId: String,
        val title: String = "",
        val unreadCount: Int = 0,
        val muted: Boolean = false,
    )

    /** 事件级资格：只看事件/消息本身，不看开关/前后台。 */
    fun isEligible(event: CoreEvent.MessageAppended): Boolean {
        val message = event.message
        return !event.replay &&
            !message.isMine &&
            message.state == MessageState.SYNCED &&
            message.seq > 0L &&
            message.sender.kind != SenderKind.SYSTEM
    }

    /** 应用可见且正在查看该会话时抑制；其它可见 Tab / 后台不抑制。 */
    fun isSuppressedByForeground(
        appVisible: Boolean,
        activeConversationId: String?,
        conversationId: String,
    ): Boolean = appVisible && !activeConversationId.isNullOrBlank() &&
        activeConversationId == conversationId

    /**
     * `DeviceRequest(event=created)` 的**事件级**资格：只有 created 才通知；
     * `resolved`（已批准/已拒绝/已过期…）不产生新通知（不刷屏），未知 event 也不通知。
     */
    fun isDeviceRequestCreated(event: CoreEvent.DeviceRequest): Boolean =
        event.event.trim().equals(PodSystemContract.EVENT_CREATED, ignoreCase = true) &&
            event.requestId.isNotBlank()

    /**
     * Pod系统 设备请求通知的综合判定（**不含去重**，调用方先确认 [isDeviceRequestCreated]）：
     *
     * - 通知开关关闭 / 系统层不可用 → 不通知；
     * - 应用可见且当前正在查看 `pod_system` 会话（即用户已经看到卡片）→ 抑制；
     * - 其它可见 Tab / 后台 → 通知。
     *
     * 与消息通知（[isEligible]/[shouldNotify] 只处理非 SYSTEM 普通消息）完全独立：
     * `DeviceRequest` 不是消息事件，不会写服务端消息/会话。
     */
    fun shouldNotifyDeviceRequest(
        appVisible: Boolean,
        activeConversationId: String?,
        notificationsEnabled: Boolean,
        systemEnabled: Boolean,
    ): Boolean {
        if (!notificationsEnabled || !systemEnabled) return false
        return !isSuppressedByForeground(
            appVisible = appVisible,
            activeConversationId = activeConversationId,
            conversationId = PodSystemContract.CONVERSATION_ID,
        )
    }

    /**
     * 综合判定（不含去重；去重由 [NotificationDedupe] 负责）。
     *
     * 调用方需先确认事件通过了 [isEligible]。
     */
    fun shouldNotify(
        conversationId: String,
        meta: ConversationMeta?,
        appVisible: Boolean,
        activeConversationId: String?,
        notificationsEnabled: Boolean,
        systemEnabled: Boolean,
    ): Boolean {
        if (!notificationsEnabled || !systemEnabled) return false
        if (meta?.muted == true) return false
        if (isSuppressedByForeground(appVisible, activeConversationId, conversationId)) return false
        return true
    }

    /**
     * 去重 key：优先 `messageId`，缺失时退回会话内 `seq`（已确认消息 `seq > 0`）。
     * 前缀区分两者，避免 id 与序号字符串碰撞。
     */
    fun notificationKey(message: Message): String {
        val id = message.messageId
        return if (!id.isNullOrBlank()) "id:$id" else "seq:${message.seq}"
    }

    /** 单行摘要：折叠空白、trim；超过 [maxChars] 截断并加 `…`。空文本返回空串。 */
    fun summarize(text: String, maxChars: Int = MAX_BODY_CHARS): String {
        val oneLine = text.trim().replace(WHITESPACE, " ")
        if (oneLine.isEmpty()) return ""
        if (maxChars <= 0) return ""
        if (oneLine.length <= maxChars) return oneLine
        return oneLine.take(maxChars).trimEnd() + "…"
    }

    /**
     * 构建通知标题/正文：
     * - 标题：会话标题（缓存）→ 发送者展示名 → 发送者类型兜底 → 通用兜底；
     * - 正文：正文单行摘要 → `[附件] 文件名`（多附件带数量）→ 空正文兜底；
     * - 未读数：缓存未读 + 1（近似展示；`ConversationChanged` 到达后会更新缓存）。
     */
    fun buildContent(
        message: Message,
        meta: ConversationMeta?,
        copy: NotificationCopy,
    ): NotificationContent {
        val rawTitle = meta?.title?.takeIf { it.isNotBlank() }
            ?: message.sender.displayName?.takeIf { it.isNotBlank() }
            ?: copy.senderFallback(message.sender.kind)
        val title = rawTitle.ifBlank { copy.fallbackTitle() }

        val textSummary = summarize(message.text)
        val body = when {
            textSummary.isNotEmpty() -> textSummary
            message.attachments.isNotEmpty() -> {
                val first = message.attachments.firstOrNull()?.name.orEmpty()
                copy.attachmentSummary(first, message.attachments.size)
            }
            else -> copy.emptyBody()
        }

        val unread = (meta?.unreadCount ?: 0).coerceAtLeast(0) + 1
        return NotificationContent(
            title = title,
            body = body,
            unreadCount = unread,
            whenMs = message.atMs,
        )
    }
}
