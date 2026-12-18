package com.pod.app.feature.podsystem

import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType

/**
 * 把 Pod系统 本地状态映射成**普通会话行**（`ConversationSummary`），供会话列表与排序共用。
 *
 * - 仅在已认证（`state.accountId != null`）时存在；登出/未认证返回 null → 列表里不出现；
 * - 标题固定 [PodSystemContract.TITLE]（无空格），**不置顶**（`pinnedAt = null`）；
 * - `lastMessageAt` = 最近活动（无记录为 0）；`unreadCount` = 未读记录数；
 * - `lastPreview` = 最新记录的摘要；无记录时是「暂无系统通知」（空线程仍是真实普通会话）；
 * - 不携带服务端消息/游标（`lastSeq = readSeq = 0`）：详情页由 `PodSystemScreen` 直接读
 *   [PodSystemStore]，**不**经 `ChatViewModel` / core `messages`。
 *
 * `type` 取 [ConversationType.DM_AGENT] 仅作为列表行的占位（三值枚举没有「system」类型）；
 * 所有分支都以 [PodSystemContract.CONVERSATION_ID] 识别系统会话，不依赖该字段。
 */
object PodSystemConversation {

    /**
     * 构造 Pod系统 的会话列表行。
     *
     * @param nowMs 用于派生过期（`pending && now >= expiresAt` → 已过期）的当前时刻；
     *   生产调用方传 `PodSystemStore.nowMs()`，测试可固定时间。
     */
    fun summary(state: PodSystemState, nowMs: Long): ConversationSummary? {
        if (state.accountId == null) return null
        val latest = state.entries.firstOrNull()
        return ConversationSummary(
            conversationId = PodSystemContract.CONVERSATION_ID,
            type = ConversationType.DM_AGENT,
            title = PodSystemContract.TITLE,
            avatar = null,
            lastSeq = 0L,
            readSeq = 0L,
            unreadCount = state.unreadCount.coerceAtLeast(0),
            lastPreview = PodSystemCopy.preview(latest, nowMs) ?: PodSystemContract.EMPTY_PREVIEW,
            lastMessageAt = state.lastActivity,
            draftText = "",
            muted = false,
            pinnedAt = null,
            updatedAt = state.lastActivity,
            members = emptyList(),
        )
    }
}
