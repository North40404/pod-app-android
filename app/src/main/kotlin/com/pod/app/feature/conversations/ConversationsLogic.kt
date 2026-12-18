package com.pod.app.feature.conversations

import com.pod.app.bridge.ConversationSummary
import com.pod.app.feature.podsystem.PodSystemContract

/**
 * 会话列表的纯逻辑：快照替换、增量更新与 Pod系统 行合并（无协程/Compose 依赖，JVM 单测可覆盖）。
 *
 * 排序硬规则（`ConversationSummary` KDoc、`docs/pod-app-android/02-UI与页面.md` §3）：
 * **普通会话顺序由 core 决定（置顶优先、最后消息时间倒序）**；
 * - 没有 Pod系统 行时（如旧调用方/测试），快照只做 `distinctBy(conversationId)` 防护，不重排；
 * - 有 Pod系统 行时，[mergeSystem] 按同一普通会话规则合并：置顶的普通会话在前（保持 core 相对
 *   顺序），其余（含 Pod系统，**不置顶**）按 `lastMessageAt` 倒序；Pod系统 的时间 = 最近系统活动，
 *   无活动为 0（排最后）。Pod系统 与普通会话完全同规则，不做任何置顶特殊处理。
 */
object ConversationsLogic {

    /**
     * 快照替换：没有 Pod系统 时以 core 返回顺序为准，仅按 `conversationId` 去重（防御脏数据）。
     * Pod系统 的合并由 [mergeSystem] 负责（会按普通会话规则重排）。
     */
    fun applySnapshot(snapshot: List<ConversationSummary>): List<ConversationSummary> =
        snapshot.distinctBy { it.conversationId }

    /**
     * 合并 Pod系统 本地合成行：
     *
     * - `system == null`（未认证/已登出/无 store）：移除任何残留的 `pod_system` 行，其余保持原顺序；
     * - `system != null`：先剔除旧 `pod_system` 行，再按普通会话排序——
     *   1. 置顶的普通会话（`pinnedAt != null`）在前，保持 core 快照里的相对顺序；
     *   2. 其余普通会话 + Pod系统 按 `lastMessageAt` 倒序（稳定排序；时间相同普通会话在前）。
     *
     * Pod系统 行的 `pinnedAt` 恒为 null（不置顶）；即使它的活动时间最新，也只能排在置顶会话之后。
     */
    fun mergeSystem(
        current: List<ConversationSummary>,
        system: ConversationSummary?,
    ): List<ConversationSummary> {
        val core = current
            .filterNot { it.conversationId == PodSystemContract.CONVERSATION_ID }
            .distinctBy { it.conversationId }
        if (system == null) return core
        val pinned = core.filter { it.pinnedAt != null }
        val unpinned = core.filter { it.pinnedAt == null } + system
        return pinned + unpinned.sortedByDescending { it.lastMessageAt }
    }

    /**
     * 增量更新：[updated] 命中已有行则原位替换；未命中则追加到末尾
     * （新会话的结构性变化由 `ConversationsChanged` 触发快照刷新来定位）。
     */
    fun upsert(
        current: List<ConversationSummary>,
        updated: ConversationSummary,
    ): List<ConversationSummary> {
        val index = current.indexOfFirst { it.conversationId == updated.conversationId }
        if (index < 0) return current + updated
        if (current[index] == updated) return current
        return current.toMutableList().apply { this[index] = updated }
    }

    /** 本机已读游标推进（`ReadUpdated(peer=false)`）：未读与 readSeq 只进不退，过期事件直接忽略。 */
    fun applyRead(
        current: List<ConversationSummary>,
        conversationId: String,
        readSeq: Long,
        unread: Int,
    ): List<ConversationSummary> {
        val index = current.indexOfFirst { it.conversationId == conversationId }
        if (index < 0) return current
        val existing = current[index]
        if (readSeq < existing.readSeq) return current // 补发/乱序的旧已读事件不回退游标
        val updated = existing.copy(
            readSeq = maxOf(existing.readSeq, readSeq),
            unreadCount = unread.coerceAtLeast(0),
        )
        if (updated == existing) return current
        return current.toMutableList().apply { this[index] = updated }
    }

    /** 列表总未读（页面标题角标用；包含 Pod系统 行的未读）。 */
    fun totalUnread(current: List<ConversationSummary>): Int = current.sumOf { it.unreadCount }
}
