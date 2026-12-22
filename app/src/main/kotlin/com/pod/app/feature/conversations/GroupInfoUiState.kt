package com.pod.app.feature.conversations

import com.pod.app.bridge.AgentSummary
import com.pod.app.bridge.ConversationMember
import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.GroupSettings
import com.pod.app.bridge.MemberRole

enum class GroupInfoPhase { LOADING, CONTENT, ERROR }

/** 群名修改弹窗状态（保存中禁用/失败保留对话框并展示文案）。 */
data class GroupRenameDialogState(
    val name: String,
    val saving: Boolean = false,
    val error: UiError? = null,
)

/** 移除 agent 二次确认状态；[removing] 时按钮禁用。 */
data class GroupRemoveMemberDialogState(
    val member: ConversationMember,
    val removing: Boolean = false,
)

/**
 * 群聊信息页唯一 UiState。
 *
 * 单一事实源：群名/成员/设置都来自 [ConversationSummary]（core `Conversation` DTO）；
 * 成员数、owner、myRole、邀请候选均由 [GroupChatLogic] 从 members 现算，不存平行字段。
 */
data class GroupInfoUiState(
    val conversationId: String,
    val phase: GroupInfoPhase = GroupInfoPhase.LOADING,
    val summary: ConversationSummary? = null,
    val currentAccountId: String? = null,
    val ownAgents: List<AgentSummary> = emptyList(),
    val loadError: UiError? = null,
    val notice: UiError? = null,
    val renameDialog: GroupRenameDialogState? = null,
    val removeDialog: GroupRemoveMemberDialogState? = null,
    val dissolveDialogVisible: Boolean = false,
    val dissolveInFlight: Boolean = false,
    val settingsSaving: Boolean = false,
    val invitingAgentId: String? = null,
    val dissolved: Boolean = false,
) {
    val members: List<ConversationMember> get() = summary?.members.orEmpty()
    val settings: GroupSettings? get() = summary?.settings
    val title: String get() = summary?.title.orEmpty()

    /** owner 从 `kind=account && role=owner` 的成员推导（不存 ownerAccountId）。 */
    val ownerAccountId: String? get() = GroupChatLogic.ownerAccountId(members)
    val myRole: MemberRole? get() = GroupChatLogic.myRole(members, currentAccountId)
    val isOwner: Boolean get() = myRole == MemberRole.OWNER
    val memberCount: Int get() = GroupChatLogic.memberCount(members)
    val inviteCandidates: List<AgentSummary> get() = GroupChatLogic.inviteCandidates(ownAgents, members)
    val agentInviteEnabled: Boolean get() = settings?.agentInviteEnabled == true

    /** 页面是否展示 owner 管理区（改名/邀请/设置/移除/解散）。 */
    val canManage: Boolean get() = isOwner

    /** 非 owner：管理区全部隐藏，并展示明确只读提示（对齐 Windows 文案）。 */
    val showReadOnlyHint: Boolean get() = phase == GroupInfoPhase.CONTENT && !canManage

    val canInviteAgents: Boolean get() = canManage && agentInviteEnabled && invitingAgentId == null && !dissolveInFlight
}
