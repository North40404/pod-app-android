package com.pod.app.feature.contacts

import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType
import com.pod.app.feature.conversations.GroupChatLogic

/**
 * 联系人页「群聊」栏的一行（展示数据来自 ConversationSummary 的 members/settings 单一来源）。
 *
 * - [memberCount] = `members.size`，不存独立 memberCount 字段；
 * - [maxMembers] = `settings.maxMembers`（缺失时 UI 只展示「成员 n」）；
 * - [hidden] 由「含隐藏列表 - 可见列表」的 id 差集得出（FFI 摘要不暴露 hidden 标记）；
 * - [isOwner] 由 `ConversationSummary.members` + 当前账号 id 经 [GroupChatLogic.canManageGroup]
 *   现算（不新增服务端字段；无账号信息时为 false 的 fail-safe）。
 */
data class ContactsGroupRow(
    val conversationId: String,
    val title: String,
    val avatar: String?,
    val memberCount: Int,
    val maxMembers: Long?,
    val hidden: Boolean,
    val isOwner: Boolean = false,
)

/** 群聊行右操作：群主看到与 AgentRow 同款的「编辑」，群友只看「查看」。 */
enum class ContactsGroupRowAction {
    EDIT,
    VIEW,
}

/**
 * 联系人页群聊目录的纯逻辑（不涉网络/Compose，便于 JVM 测试）。
 *
 * 数据源：`conversationsIncludingHidden()`（本地含隐藏快照） + `conversations()`（可见快照，
 * 用于 hidden 标记）。FFI `FfiConversationSummary` 没有 hidden 字段，因此 hidden 只能取差集。
 *
 * 已解散的群在 core 里同样只是 `hidden_at`，无法从本地摘要区分；Android 另用
 * [activeGroupIds]（来自服务端 `refreshConversations` 的活跃 group id，对齐 Windows
 * `active_group_ids`）过滤：hidden 且不在活跃集合的群是已解散群，不再显示。
 * [activeGroupIds] 为 null 表示服务端快照尚不可用（首次刷新失败/未到）→ 按本地已知群展示
 * （与 Windows 相同降级边界）；visible 列表里的群始终保留，避免刚创建的群因旧快照被误滤。
 */
object ContactsGroupLogic {
    fun groupRows(
        includingHidden: List<ConversationSummary>,
        visible: List<ConversationSummary>,
        accountId: String?,
        activeGroupIds: Set<String>? = null,
    ): List<ContactsGroupRow> {
        val visibleIds = visible.asSequence().map { it.conversationId }.toSet()
        return includingHidden.asSequence()
            .filter { it.type == ConversationType.GROUP }
            .filter { group ->
                group.conversationId in visibleIds ||
                    activeGroupIds == null ||
                    group.conversationId in activeGroupIds
            }
            .distinctBy { it.conversationId }
            .map { group ->
                ContactsGroupRow(
                    conversationId = group.conversationId,
                    title = group.title,
                    avatar = group.avatar,
                    memberCount = group.members.size,
                    maxMembers = group.settings?.maxMembers,
                    hidden = group.conversationId !in visibleIds,
                    // 单一权限规则：复用 conversations 包的 GroupChatLogic（members 现算）。
                    // accountId == null 时 canManageGroup=false：fail-safe 不显示「编辑」。
                    isOwner = GroupChatLogic.canManageGroup(group.members, accountId),
                )
            }
            .toList()
    }

    /** 群主 → 编辑；群友 / 账号信息缺失（非 owner）→ 查看。 */
    fun actionFor(row: ContactsGroupRow): ContactsGroupRowAction =
        if (row.isOwner) ContactsGroupRowAction.EDIT else ContactsGroupRowAction.VIEW
}
