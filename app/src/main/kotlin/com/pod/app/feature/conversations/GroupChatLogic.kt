package com.pod.app.feature.conversations

import com.pod.app.bridge.AgentSummary
import com.pod.app.bridge.ConversationMember
import com.pod.app.bridge.MemberKind
import com.pod.app.bridge.MemberRole

/**
 * 群聊一期的纯推导规则：成员数 / owner / myRole 全部从 Conversation.members 现算，
 * 不保存 memberCount / ownerAccountId / myRole 平行字段；权限判定仍只在服务端。
 */
object GroupChatLogic {
    fun ownerAccountId(members: List<ConversationMember>): String? =
        members.firstOrNull { it.kind == MemberKind.ACCOUNT && it.role == MemberRole.OWNER }?.id

    fun myRole(members: List<ConversationMember>, accountId: String?): MemberRole? {
        if (accountId.isNullOrBlank()) return null
        return members.firstOrNull { it.kind == MemberKind.ACCOUNT && it.id == accountId }?.role
    }

    fun isOwner(members: List<ConversationMember>, accountId: String?): Boolean =
        myRole(members, accountId) == MemberRole.OWNER

    fun isOwnerMember(member: ConversationMember): Boolean =
        member.kind == MemberKind.ACCOUNT && member.role == MemberRole.OWNER

    fun activeAgentIds(members: List<ConversationMember>): Set<String> =
        members.asSequence().filter { it.kind == MemberKind.AGENT }.map { it.id }.toSet()

    /** 邀请候选 = 自己的 agents 中不在当前活跃成员里的；不读 visibility。 */
    fun inviteCandidates(ownAgents: List<AgentSummary>, members: List<ConversationMember>): List<AgentSummary> {
        val active = activeAgentIds(members)
        return ownAgents.filter { it.agentId !in active }
    }

    fun memberCount(members: List<ConversationMember>): Int = members.size

    /** owner 才能管理；一期只有 owner 能移除 agent。 */
    fun canRemoveMember(member: ConversationMember, isOwner: Boolean): Boolean =
        isOwner && member.kind == MemberKind.AGENT && member.role != MemberRole.OWNER

    /** 只给 owner 的业务动作可用性（最终仍由 server 拒绝）。 */
    fun canManageGroup(members: List<ConversationMember>, accountId: String?): Boolean =
        isOwner(members, accountId)
}
