package com.pod.app.feature.conversations

import com.pod.app.bridge.ConversationSummary
import com.pod.app.feature.podsystem.PodSystemContract

/**
 * 会话列表的纯逻辑：快照替换、增量更新与 Pod系统 行合并（无协程/Compose 依赖，JVM 单测可覆盖）。
 *
 * 排序硬规则（H4 / pinned-order-design-v0）：**普通会话顺序唯一 owner = core**（SQL 已按
 * `hidden_at ASC NULLS FIRST → pinned_at IS NOT NULL DESC → pinned_at DESC → last_message_at DESC →
 * conversation_id ASC` 排序）。host 不得重排普通行；这里只有 PodSystem 的单行插入。
 * - 没有 Pod系统 行时：仅 `distinctBy(conversationId)` 防护，原样保留 core 顺序；
 * - 有 Pod系统 行时：[mergeSystem] 先移除旧 pod_system，再把**永不置顶**的 PodSystem 插入
 *   core 未置顶段中第一条 `lastMessageAt < system.lastMessageAt` 之前（相等时普通行在前）；
 *   pinned 段、普通行相对顺序、无系统/重复调用幂等全部不变。
 */
object ConversationsLogic {

    /**
     * 快照替换：以 core 返回顺序为准，仅按 `conversationId` 去重（防御脏数据）；不排序。
     * Pod系统 的合并由 [mergeSystem] 负责（只做单行 insertion，不重排 core）。
     */
    fun applySnapshot(snapshot: List<ConversationSummary>): List<ConversationSummary> =
        snapshot.distinctBy { it.conversationId }

    /**
     * 合并 Pod系统 本地合成行（唯一 host 排序相关代码；不是第二个排序 policy）：
     *
     * - 先剔除旧 `pod_system` 与 core 里的重复 id（`distinctBy`，保持第一次出现顺序），**不 sort 普通行**；
     * - `system == null`：直接返回该 core 列表；
     * - `system != null`：`pod.pinnedAt = null`（PodSystem 永不置顶）；令 pinnedEnd = 第一条
     *   `pinnedAt == null` 的下标（全 pinned 时为 size）；只在 `core[pinnedEnd..]` 中找第一条
     *   `lastMessageAt < pod.lastMessageAt` 的普通行，插在其前；没有则插到末尾。
     * - 因此 PodSystem 永在 pinned 后；unpinned 普通行保持 core 相对顺序；时间相等时普通行在系统行前；
     *   0 活动排所有正时间 unpinned 后；重复 merge 幂等。
     *
     * 前置不变量：`current` 的普通行已按 core canonical 顺序（core 唯一 owner）。host 不验证/兜底重排。
     */
    fun mergeSystem(
        current: List<ConversationSummary>,
        system: ConversationSummary?,
    ): List<ConversationSummary> {
        val core = current
            .filterNot { it.conversationId == PodSystemContract.CONVERSATION_ID }
            .distinctBy { it.conversationId }
        if (system == null) return core
        val pod = system.copy(pinnedAt = null)
        val pinnedEnd = core.indexOfFirst { it.pinnedAt == null }.let { if (it < 0) core.size else it }
        val offset = core.subList(pinnedEnd, core.size).indexOfFirst { it.lastMessageAt < pod.lastMessageAt }
        val at = if (offset < 0) core.size else pinnedEnd + offset
        return core.subList(0, at) + pod + core.subList(at, core.size)
    }

    /**
     * 增量更新：[updated] 命中已有行则原位替换；未命中则追加到末尾；**绝不排序**。
     * 涉及 lastMessageAt/pinned_at/hidden 等顺序变化的更新由 core/bridge 的 `ConversationsChanged`
     * 触发 `ConversationsViewModel.load()` 取完整有序快照定位。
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

    /** 列表总未读（页面标题角标用；包含 Pod系统 行的未读；**也包含 muted**：Q-ENH-03）。 */
    fun totalUnread(current: List<ConversationSummary>): Int = current.sumOf { it.unreadCount }

    /** 免打扰行有未读时行内显示灰点（无红底、无数字），但 unreadCount/totalUnread 仍保留。 */
    fun showsMutedUnreadDot(conversation: ConversationSummary): Boolean =
        conversation.muted && conversation.unreadCount > 0
}
