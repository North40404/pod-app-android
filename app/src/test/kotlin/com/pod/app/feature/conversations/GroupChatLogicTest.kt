package com.pod.app.feature.conversations

import com.pod.app.R

import com.pod.app.bridge.AgentSummary
import com.pod.app.bridge.ConversationMember
import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.MemberKind
import com.pod.app.bridge.MemberRole
import com.pod.app.ui.accessibility.SemanticIds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 群聊派生逻辑（不存 memberCount/ownerAccountId/myRole）与按类型/owner 的 `…` 菜单。 */
class GroupChatLogicTest {

    private val owner = ConversationMember(MemberKind.ACCOUNT, "acc1", MemberRole.OWNER, "我")
    private val peer = ConversationMember(MemberKind.ACCOUNT, "acc2", MemberRole.MEMBER, "朋友")
    private val a1 = ConversationMember(MemberKind.AGENT, "a1", MemberRole.MEMBER, "小助手")
    private val a2 = ConversationMember(MemberKind.AGENT, "a2", MemberRole.MEMBER, "第二助手")
    private val members = listOf(owner, peer, a1)

    @Test
    fun derivesOwnerAndMyRoleFromMembersWithAccountKind() {
        assertEquals("acc1", GroupChatLogic.ownerAccountId(members))
        assertEquals(MemberRole.OWNER, GroupChatLogic.myRole(members, "acc1"))
        assertEquals(MemberRole.MEMBER, GroupChatLogic.myRole(members, "acc2"))
        assertNull(GroupChatLogic.myRole(members, "acc3"))
        assertNull(GroupChatLogic.myRole(members, null))
        assertTrue(GroupChatLogic.isOwner(members, "acc1"))
        assertFalse(GroupChatLogic.isOwner(members, "acc2"))
        assertEquals(3, GroupChatLogic.memberCount(members))

        assertTrue(GroupChatLogic.isOwnerMember(owner))
        assertFalse(GroupChatLogic.isOwnerMember(a1))
        // 只有 kind=account 的 owner 才算 owner；agent 行即使误带 owner role 也不认。
        assertNull(GroupChatLogic.ownerAccountId(listOf(a1.copy(role = MemberRole.OWNER))))
    }

    @Test
    fun inviteCandidatesAreUngroupedOwnAgentsOnly() {
        val own = listOf(
            AgentSummary("a1", "小助手"),
            AgentSummary("a2", "第二助手"),
            AgentSummary("a3", "第三助手"),
        )
        assertEquals(listOf("a2", "a3"), GroupChatLogic.inviteCandidates(own, members).map { it.agentId })
        assertEquals(emptyList(), GroupChatLogic.inviteCandidates(emptyList(), members))
        assertEquals(listOf("a1", "a2"), GroupChatLogic.inviteCandidates(own.take(2), listOf(owner)).map { it.agentId })
    }

    @Test
    fun canRemoveOnlyAgentsByOwner() {
        assertTrue(GroupChatLogic.canRemoveMember(a1, isOwner = true))
        assertFalse(GroupChatLogic.canRemoveMember(a1, isOwner = false))
        assertFalse(GroupChatLogic.canRemoveMember(owner, isOwner = true))
        assertFalse(GroupChatLogic.canRemoveMember(peer, isOwner = true))
    }

    @Test
    fun groupSemanticTestTagsAreStableAndUnique() {
        val ids = listOf(
            SemanticIds.CONVERSATIONS_GROUP_CREATE,
            SemanticIds.GROUP_CREATE_DIALOG,
            SemanticIds.GROUP_CREATE_NAME,
            SemanticIds.GROUP_CREATE_SUBMIT,
            SemanticIds.GROUP_CREATE_CANCEL,
            SemanticIds.groupCreateAgent("a1"),
            SemanticIds.GROUP_INFO_SCREEN,
            SemanticIds.GROUP_INFO_TITLE,
            SemanticIds.GROUP_INFO_MEMBER_COUNT,
            SemanticIds.GROUP_INFO_READ_ONLY,
            SemanticIds.GROUP_INFO_BACK,
            SemanticIds.GROUP_INFO_RENAME_OPEN,
            SemanticIds.GROUP_INFO_RENAME_INPUT,
            SemanticIds.GROUP_INFO_RENAME_CONFIRM,
            SemanticIds.GROUP_INFO_RENAME_CANCEL,
            SemanticIds.GROUP_INFO_INVITE_SWITCH,
            SemanticIds.GROUP_INFO_DISSOLVE_OPEN,
            SemanticIds.GROUP_INFO_DISSOLVE_CONFIRM,
            SemanticIds.GROUP_INFO_DISSOLVE_CANCEL,
            SemanticIds.GROUP_INFO_REMOVE_CONFIRM,
            SemanticIds.GROUP_INFO_REMOVE_CANCEL,
            SemanticIds.groupInfoMember("a1"),
            SemanticIds.groupInfoMemberRemove("a1"),
            SemanticIds.groupInfoInviteAgent("a1"),
            SemanticIds.CHAT_MENU_MORE,
            SemanticIds.CHAT_MENU_GROUP_INFO,
            SemanticIds.CHAT_MENU_DISSOLVE_GROUP,
            SemanticIds.CHAT_MENU_HIDE,
            SemanticIds.CHAT_MENU_CLEAR,
            SemanticIds.CHAT_GROUP_DISSOLVE_CONFIRM,
            SemanticIds.CHAT_GROUP_DISSOLVE_CANCEL,
        )
        assertEquals(ids.size, ids.toSet().size, "new group semantic ids must not collide")
        assertTrue(ids.all { it.startsWith("group_") || it.startsWith("conversations.") || it.startsWith("chat.") })
        assertEquals("group_create.agent.a1", SemanticIds.groupCreateAgent("a1"))
        assertEquals("group_info.member.a1", SemanticIds.groupInfoMember("a1"))
        assertEquals("group_info.invite.a1", SemanticIds.groupInfoInviteAgent("a1"))
    }

    @Test
    fun chatMenuDependsOnConversationTypeAndDerivedOwner() {
        val officerState = ChatUiState(
            conversationId = "g1",
            conversationType = ConversationType.GROUP,
            members = members,
            currentAccountId = "acc1",
            settings = null,
        )
        assertTrue(officerState.isGroup)
        assertEquals("acc1", officerState.groupOwnerAccountId)
        assertEquals(MemberRole.OWNER, officerState.myGroupRole)
        assertTrue(officerState.isGroupOwner)
        assertEquals(
            listOf(
                ChatMenuAction.GROUP_INFO,
                ChatMenuAction.PIN,
                ChatMenuAction.MUTE,
                ChatMenuAction.HIDE_CONVERSATION,
                ChatMenuAction.CLEAR_MESSAGES,
                ChatMenuAction.DISSOLVE_GROUP,
            ),
            ChatMenuLogic.actions(officerState),
        )

        val memberState = officerState.copy(currentAccountId = "acc2")
        assertFalse(memberState.isGroupOwner)
        assertEquals(
            listOf(
                ChatMenuAction.GROUP_INFO,
                ChatMenuAction.PIN,
                ChatMenuAction.MUTE,
                ChatMenuAction.HIDE_CONVERSATION,
                ChatMenuAction.CLEAR_MESSAGES,
            ),
            ChatMenuLogic.actions(memberState),
            "owner 以外不显示解散管理动作",
        )

        val dmState = ChatUiState(
            conversationId = "c1",
            conversationType = ConversationType.DM_AGENT,
            members = listOf(owner, a1),
            currentAccountId = "acc1",
        )
        assertFalse(dmState.isGroup)
        assertEquals(
            listOf(
                ChatMenuAction.PIN,
                ChatMenuAction.MUTE,
                ChatMenuAction.HIDE_CONVERSATION,
                ChatMenuAction.CLEAR_MESSAGES,
            ),
            ChatMenuLogic.actions(dmState),
            "私聊菜单：pin/mute 后保持隐藏/清空旧项，不插入群聊项",
        )

        // PodSystem：永不置顶、不提供免打扰，也不走聊天菜单。
        val podSystemState = ChatUiState(
            conversationId = "pod_system",
            conversationType = ConversationType.DM_AGENT,
        )
        assertTrue(ChatMenuLogic.actions(podSystemState).isEmpty())
    }

    @Test
    fun `pin and mute labels toggle with state and PodSystem has no preference items`() {
        val base = ChatUiState(conversationId = "c1")
        assertEquals(R.string.chat_menu_pin, ChatMenuLogic.labelRes(ChatMenuAction.PIN, base))
        assertEquals(R.string.chat_menu_mute, ChatMenuLogic.labelRes(ChatMenuAction.MUTE, base))
        val pinnedMuted = base.copy(pinnedAt = 10L, muted = true)
        assertEquals(R.string.chat_menu_unpin, ChatMenuLogic.labelRes(ChatMenuAction.PIN, pinnedMuted))
        assertEquals(R.string.chat_menu_unmute, ChatMenuLogic.labelRes(ChatMenuAction.MUTE, pinnedMuted))
        assertTrue(ChatMenuLogic.actions(ChatUiState(conversationId = "pod_system")).none { it == ChatMenuAction.PIN || it == ChatMenuAction.MUTE })
    }

}
