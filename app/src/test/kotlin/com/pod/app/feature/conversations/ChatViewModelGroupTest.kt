package com.pod.app.feature.conversations

import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.GroupSettingsPatch
import com.pod.app.bridge.MemberKind
import com.pod.app.bridge.MessageSender
import com.pod.app.bridge.SenderKind
import com.pod.app.bridge.SessionState
import com.pod.app.bridge.awaitUntil
import com.pod.app.ui.text.resolveForTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 群聊复用 ChatViewModel：元数据来自 ConversationSummary、群菜单 owner 判定、解散收口、sender displayName。 */
class ChatViewModelGroupTest {

    @Test
    fun groupMetaDrivesMenuAndOwnerDissolveFlow() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val group = client.createGroup("项目组", listOf("a1"))
            val viewModel = ChatViewModel(conversationId = group.conversationId, client = client, externalScope = scope)
            awaitUntil(description = "group metadata loaded") { viewModel.state.value.isGroup }
            val state = viewModel.state.value
            val me = (client.sessionState.value as SessionState.Authenticated).account.accountId
            assertEquals(ConversationType.GROUP, state.conversationType)
            assertEquals("项目组", state.title)
            assertEquals(2, state.members.size)
            assertEquals(me, state.groupOwnerAccountId)
            assertEquals(com.pod.app.bridge.MemberRole.OWNER, state.myGroupRole)
            assertTrue(state.isGroupOwner)
            assertEquals(
                listOf(
                    ChatMenuAction.GROUP_INFO,
                    ChatMenuAction.PIN,
                    ChatMenuAction.MUTE,
                    ChatMenuAction.HIDE_CONVERSATION,
                    ChatMenuAction.CLEAR_MESSAGES,
                    ChatMenuAction.DISSOLVE_GROUP,
                ),
                ChatMenuLogic.actions(state),
            )

            viewModel.onMenuAction(ChatMenuAction.DISSOLVE_GROUP)
            assertEquals(ChatGroupDissolveDialogState.CONFIRM, viewModel.state.value.groupDissolveDialog)
            viewModel.dismissGroupDissolveDialog()
            assertEquals(ChatGroupDissolveDialogState.NONE, viewModel.state.value.groupDissolveDialog)

            viewModel.onMenuAction(ChatMenuAction.DISSOLVE_GROUP)
            viewModel.confirmDissolveGroup()
            awaitUntil(description = "group dissolved") { viewModel.state.value.groupDissolved }
            assertEquals(ChatGroupDissolveDialogState.NONE, viewModel.state.value.groupDissolveDialog)
            assertTrue(client.conversations().none { it.conversationId == group.conversationId })
            assertNull(viewModel.state.value.notice)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun groupAdminConversationsChangedRefreshesChatTitleMembersAndSettings() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val group = client.createGroup("旧群名", listOf("a1"))
            val viewModel = ChatViewModel(conversationId = group.conversationId, client = client, externalScope = scope)
            awaitUntil { viewModel.state.value.isGroup }

            client.renameGroup(group.conversationId, "新群名")
            awaitUntil(description = "title refreshed") { viewModel.state.value.title == "新群名" }
            assertEquals("新群名", viewModel.state.value.title)

            val second = client.createAgent("第二助手", "private")
            client.addGroupAgent(group.conversationId, second.agentId)
            awaitUntil(description = "members refreshed") {
                viewModel.state.value.members.any { it.kind == MemberKind.AGENT && it.id == second.agentId }
            }
            assertEquals(3, viewModel.state.value.members.size)

            client.updateGroupSettings(
                group.conversationId,
                GroupSettingsPatch(agentInviteEnabled = false),
            )
            awaitUntil(description = "settings refreshed") {
                viewModel.state.value.settings?.agentInviteEnabled == false
            }
            assertEquals(false, viewModel.state.value.settings?.agentInviteEnabled)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun groupMessageUsesSenderDisplayNameAndExistingMessagePipeline() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            client.createAgent("第二助手", "private")
            val group = client.createGroup("项目组", listOf("a1", "a2"))
            val viewModel = ChatViewModel(conversationId = group.conversationId, client = client, externalScope = scope)
            awaitUntil { viewModel.state.value.isGroup }

            client.simulateIncomingMessage(
                group.conversationId,
                "大家好",
                sender = MessageSender(SenderKind.AGENT, "a2", "第二助手"),
            )
            awaitUntil { viewModel.state.value.messages.any { it.text == "大家好" } }
            val message = viewModel.state.value.messages.single { it.text == "大家好" }
            assertEquals(SenderKind.AGENT, message.sender.kind)
            assertEquals("第二助手", message.sender.displayName)
            assertFalse(message.isMine)
            assertEquals("第二助手", UiText.senderName(message.sender.kind, message.sender.displayName).resolveForTest())
            assertEquals(ChatPhase.CONTENT, viewModel.state.value.phase)
        } finally {
            scope.cancel()
            client.stop()
        }
    }
}
