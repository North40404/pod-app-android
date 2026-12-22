package com.pod.app.feature.conversations

import com.pod.app.R
import com.pod.app.bridge.ConversationMember
import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.GroupSettings
import com.pod.app.bridge.MemberKind
import com.pod.app.bridge.MemberRole
import com.pod.app.bridge.awaitUntil
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.text.resolveForTest
import com.pod.app.ui.text.uiText
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** GroupInfoViewModel：members/settings 单一来源、owner 动作、错误/会话失效与解散收口。 */
class GroupInfoViewModelTest {

    private suspend fun createGroupWithOneAgent(client: com.pod.app.bridge.FakePodCoreClient): String {
        return client.createGroup("项目组", listOf("a1")).conversationId
    }

    @Test
    fun loadsMembersAndSettingsThenDerivesOwnerAndInviteCandidates() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val secondAgent = client.createAgent("第二助手", "private")
            val groupId = createGroupWithOneAgent(client)
            val viewModel = GroupInfoViewModel(groupId, client, scope)
            awaitUntil(description = "group info loaded") { viewModel.state.value.phase == GroupInfoPhase.CONTENT }
            val state = viewModel.state.value
            val me = (client.sessionState.value as com.pod.app.bridge.SessionState.Authenticated).account.accountId

            assertEquals("项目组", state.title)
            assertEquals(2, state.memberCount)
            assertEquals(50L, assertNotNull(state.settings).maxMembers)
            assertTrue(assertNotNull(state.settings).agentInviteEnabled)
            assertEquals("owner_only", state.settings?.userInvitePolicy)
            assertEquals(me, state.ownerAccountId)
            assertEquals(MemberRole.OWNER, state.myRole)
            assertTrue(state.isOwner)
            assertTrue(state.canManage)
            assertFalse(state.showReadOnlyHint, "owner 不显示只读提示，显示管理区")
            assertEquals(2, state.members.size)
            assertTrue(state.members.any { it.kind == MemberKind.ACCOUNT && it.role == MemberRole.OWNER })
            assertEquals(listOf(secondAgent.agentId), state.inviteCandidates.map { it.agentId })
            assertTrue(state.inviteCandidates.none { it.agentId == "a1" }, "已在群内的 agent 不得作为邀请候选")
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun ownerCanRenameAndToggleAgentInviteSetting() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val secondAgent = client.createAgent("第二助手", "private")
            val groupId = createGroupWithOneAgent(client)
            val viewModel = GroupInfoViewModel(groupId, client, scope)
            awaitUntil { viewModel.state.value.phase == GroupInfoPhase.CONTENT }

            viewModel.openRenameDialog()
            assertEquals("项目组", viewModel.state.value.renameDialog?.name)
            viewModel.onRenameInputChange("  新名字  ")
            viewModel.confirmRename()
            awaitUntil(description = "rename success") {
                viewModel.state.value.renameDialog == null && viewModel.state.value.title == "新名字"
            }
            assertEquals("新名字", client.conversations().single { it.conversationId == groupId }.title)

            viewModel.setAgentInviteEnabled(false)
            awaitUntil(description = "settings false") {
                viewModel.state.value.settings?.agentInviteEnabled == false && !viewModel.state.value.settingsSaving
            }
            val off = viewModel.state.value.settings
            assertEquals("owner_only", off?.userInvitePolicy, "只 patch agentInviteEnabled，其它 settings 字段保留 server 快照")
            assertEquals(50L, off?.maxMembers)
            assertEquals(false, client.conversations().single { it.conversationId == groupId }.settings?.agentInviteEnabled)
            assertFalse(viewModel.state.value.canInviteAgents, "开关关闭时邀请动作禁用")
            // 即使绕过 UI 直接调 VM，关闭态也不能发 addGroupAgent。
            viewModel.inviteAgent(secondAgent.agentId)
            assertEquals(2, viewModel.state.value.memberCount)
            assertTrue(viewModel.state.value.inviteCandidates.any { it.agentId == secondAgent.agentId })

            viewModel.setAgentInviteEnabled(true)
            awaitUntil(description = "settings true") {
                viewModel.state.value.settings?.agentInviteEnabled == true && !viewModel.state.value.settingsSaving
            }
            assertTrue(viewModel.state.value.agentInviteEnabled)
            assertTrue(viewModel.state.value.canInviteAgents)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun ownerCanInviteRemoveThenDissolveGroup() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val secondAgent = client.createAgent("第二助手", "private")
            val groupId = createGroupWithOneAgent(client)
            val viewModel = GroupInfoViewModel(groupId, client, scope)
            awaitUntil { viewModel.state.value.phase == GroupInfoPhase.CONTENT }

            viewModel.inviteAgent(secondAgent.agentId)
            awaitUntil(description = "invite applied") {
                viewModel.state.value.members.any { it.kind == MemberKind.AGENT && it.id == secondAgent.agentId }
            }
            assertTrue(viewModel.state.value.inviteCandidates.isEmpty())
            assertNull(viewModel.state.value.invitingAgentId)
            assertEquals(3, viewModel.state.value.memberCount)

            val a1 = viewModel.state.value.members.single { it.kind == MemberKind.AGENT && it.id == "a1" }
            viewModel.requestRemoveMember(a1)
            assertEquals(a1, viewModel.state.value.removeDialog?.member)
            viewModel.confirmRemoveMember()
            awaitUntil(description = "remove applied") {
                viewModel.state.value.removeDialog == null &&
                    viewModel.state.value.members.none { it.kind == MemberKind.AGENT && it.id == "a1" }
            }
            assertTrue(client.conversations().single { it.conversationId == groupId }.members.none { it.id == "a1" })
            assertTrue(viewModel.state.value.inviteCandidates.any { it.agentId == "a1" }, "被移除的 agent 重新成为邀请候选")

            viewModel.requestDissolve()
            assertTrue(viewModel.state.value.dissolveDialogVisible)
            viewModel.confirmDissolve()
            awaitUntil(description = "dissolve applied") { viewModel.state.value.dissolved }
            assertFalse(viewModel.state.value.dissolveInFlight)
            assertFalse(viewModel.state.value.dissolveDialogVisible)
            assertTrue(client.conversations().none { it.conversationId == groupId })
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun actionFailuresUseMappedGroupCopyAndKeepUsableState() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val secondAgent = client.createAgent("第二助手", "private")
            val groupId = createGroupWithOneAgent(client)
            val viewModel = GroupInfoViewModel(groupId, client, scope)
            awaitUntil { viewModel.state.value.phase == GroupInfoPhase.CONTENT }

            viewModel.openRenameDialog()
            viewModel.onRenameInputChange("   ")
            viewModel.confirmRename()
            awaitUntil(description = "rename error") { viewModel.state.value.renameDialog?.error != null }
            val renameError = assertNotNull(viewModel.state.value.renameDialog?.error)
            assertEquals(CoreErrorCodes.INVALID_GROUP_NAME, renameError.code)
            assertEquals("群聊名称需为 1–40 个字符，且不能包含控制字符", renameError.message.resolveForTest())
            assertFalse(viewModel.state.value.renameDialog?.saving ?: true)
            assertEquals("项目组", viewModel.state.value.title)
            viewModel.dismissRenameDialog()
            assertNull(viewModel.state.value.renameDialog)

            client.failNextUpdateGroupSettings = CoreFailure.Protocol("not_group_owner", 403, "no", false)
            viewModel.setAgentInviteEnabled(false)
            awaitUntil(description = "settings error") { viewModel.state.value.notice?.code == "not_group_owner" }
            assertTrue(viewModel.state.value.settings?.agentInviteEnabled == true)
            assertFalse(viewModel.state.value.settingsSaving)
            viewModel.dismissNotice()

            client.failNextAddGroupAgent = CoreFailure.Protocol("already_member", 409, "dup", false)
            viewModel.inviteAgent(secondAgent.agentId)
            awaitUntil(description = "invite error") { viewModel.state.value.notice?.code == "already_member" }
            assertNull(viewModel.state.value.invitingAgentId)
            assertEquals(2, viewModel.state.value.memberCount)
            viewModel.dismissNotice()

            client.failNextDissolveGroup = CoreFailure.Protocol("group_not_found", 404, "gone", false)
            viewModel.requestDissolve()
            assertTrue(viewModel.state.value.dissolveDialogVisible)
            viewModel.confirmDissolve()
            awaitUntil(description = "dissolve error") { viewModel.state.value.notice?.code == "group_not_found" }
            assertFalse(viewModel.state.value.dissolved)
            assertFalse(viewModel.state.value.dissolveInFlight)
            assertFalse(viewModel.state.value.dissolveDialogVisible)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun hiddenActiveGroupInfoStillLoadsForContactsGear() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val group = client.createGroup("暗号组", listOf("a1"))
            client.hideConversation(group.conversationId, 1L)
            assertTrue(
                client.conversations().none { it.conversationId == group.conversationId },
                "同一条群在 conversations() 可见列表里已隐藏",
            )
            val viewModel = GroupInfoViewModel(group.conversationId, client, scope)
            awaitUntil(description = "hidden group info loaded") {
                viewModel.state.value.phase == GroupInfoPhase.CONTENT
            }
            val state = viewModel.state.value
            assertEquals("暗号组", state.title)
            assertEquals(2, state.memberCount)
            assertTrue(state.isOwner)
            assertNull(state.loadError, "隐藏群仍可从联系人群聊行齿轮打开群聊信息")
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun nonOwnerStateHasNoManagementActions() {
        val otherOwner = ConversationMember(MemberKind.ACCOUNT, "acc-other", MemberRole.OWNER, "别的群主")
        val meMember = ConversationMember(MemberKind.ACCOUNT, "acc-me", MemberRole.MEMBER, "我")
        val agent = ConversationMember(MemberKind.AGENT, "a1", MemberRole.MEMBER, "小助手")
        val summary = ConversationSummary(
            conversationId = "g1",
            type = ConversationType.GROUP,
            title = "别人的群",
            members = listOf(otherOwner, meMember, agent),
            settings = GroupSettings("owner_only", true, 50L),
        )
        val state = GroupInfoUiState(
            conversationId = "g1",
            phase = GroupInfoPhase.CONTENT,
            summary = summary,
            currentAccountId = "acc-me",
            ownAgents = emptyList(),
        )
        assertEquals("acc-other", state.ownerAccountId)
        assertEquals(MemberRole.MEMBER, state.myRole)
        assertFalse(state.isOwner)
        assertFalse(state.canManage)
        assertTrue(state.showReadOnlyHint, "member 可见明确只读提示")
        assertFalse(state.canInviteAgents)
        assertFalse(GroupChatLogic.canRemoveMember(agent, state.canManage))
    }

    @Test
    fun nonOwnerReadOnlyHintCopyAndSemanticTagMatch() {
        assertEquals(
            "只有群主可以修改群名、成员和设置。",
            uiText(R.string.group_info_read_only_hint).resolveForTest(),
        )
        assertEquals("group_info.read_only", SemanticIds.GROUP_INFO_READ_ONLY)
    }
}
