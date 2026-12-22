package com.pod.app.feature.conversations

import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.MemberKind
import com.pod.app.bridge.awaitUntil
import com.pod.app.ui.text.resolveForTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 会话页「发起群聊」：own agents 载入/多选/可空/错误重试 + 成功事件打开新群聊。 */
class GroupCreateViewModelTest {

    @Test
    fun dialogLoadsOwnAgentsAndCreatesSelectedGroupThenOpensIt(): Unit = runBlocking {
        val scope = testScope()
        val client = startedClient()
        val second = client.createAgent("第二助手", "private")
        val viewModel = ConversationsViewModel(client = client, externalScope = scope)
        val events = mutableListOf<ConversationsEvent>()
        val collector = scope.launch { viewModel.events.collect { events += it } }
        try {
            viewModel.openGroupCreateDialog()
            awaitUntil(description = "own agents loaded") {
                viewModel.state.value.groupCreate?.loadingAgents == false
            }
            var draft = assertNotNull(viewModel.state.value.groupCreate)
            assertEquals(listOf("a1", second.agentId), draft.ownAgents.map { it.agentId })
            assertTrue(draft.selectedAgentIds.isEmpty())
            assertFalse(draft.canSubmit, "空群名不提交（轻量表单提示）")
            assertEquals(0, client.conversations().count { it.type == ConversationType.GROUP })

            viewModel.onGroupCreateNameChanged("  拼团组  ")
            assertTrue(viewModel.state.value.groupCreate?.canSubmit == true)
            viewModel.toggleGroupCreateAgent("a1")
            viewModel.toggleGroupCreateAgent(second.agentId)
            viewModel.toggleGroupCreateAgent("a1") // 取消 a1，只留 a2
            draft = assertNotNull(viewModel.state.value.groupCreate)
            assertEquals(listOf(second.agentId), draft.selectedAgentIdsInOrder)

            viewModel.submitGroupCreate()
            awaitUntil(description = "group created + open event") {
                viewModel.state.value.groupCreate == null && events.isNotEmpty()
            }
            val group = viewModel.state.value.conversations.single { it.conversationId == "g1" }
            assertEquals(ConversationType.GROUP, group.type)
            assertEquals("拼团组", group.title)
            assertEquals(listOf(second.agentId), group.members.filter { it.kind == MemberKind.AGENT }.map { it.id })
            assertEquals(ConversationsEvent.OpenConversation("g1", titleHint = "拼团组"), events.single())
            assertEquals("拼团组", client.conversations().single { it.conversationId == "g1" }.title)
            assertNotNull(group.settings)
        } finally {
            collector.cancel()
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun createGroupWithNoAgentsIsAllowedAndCancelDoesNotCreate(): Unit = runBlocking {
        val scope = testScope()
        val client = startedClient()
        val viewModel = ConversationsViewModel(client = client, externalScope = scope)
        val events = mutableListOf<ConversationsEvent>()
        val collector = scope.launch { viewModel.events.collect { events += it } }
        try {
            viewModel.openGroupCreateDialog()
            awaitUntil { viewModel.state.value.groupCreate?.loadingAgents == false }
            viewModel.onGroupCreateNameChanged("只有我")
            assertTrue(viewModel.state.value.groupCreate?.canSubmit == true, "agent 多选可空")
            viewModel.submitGroupCreate()
            awaitUntil { viewModel.state.value.groupCreate == null && events.isNotEmpty() }
            val group = client.conversations().single { it.conversationId == "g1" }
            assertEquals(1, group.members.size, "只有 owner account 也可建群")
            assertTrue(group.members.single().role == com.pod.app.bridge.MemberRole.OWNER)
            assertEquals(ConversationsEvent.OpenConversation("g1", titleHint = "只有我"), events.single())

            // 取消：不发请求、不建群、不发打开事件。
            events.clear()
            viewModel.openGroupCreateDialog()
            awaitUntil { viewModel.state.value.groupCreate?.loadingAgents == false }
            viewModel.onGroupCreateNameChanged("不要创建")
            viewModel.dismissGroupCreateDialog()
            assertNull(viewModel.state.value.groupCreate)
            assertTrue(client.conversations().none { it.conversationId == "g2" })
            assertTrue(events.isEmpty())
        } finally {
            collector.cancel()
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun createFailureKeepsDialogWithMappedCopyThenRetrySucceeds(): Unit = runBlocking {
        val scope = testScope()
        val client = startedClient()
        val viewModel = ConversationsViewModel(client = client, externalScope = scope)
        val events = mutableListOf<ConversationsEvent>()
        val collector = scope.launch { viewModel.events.collect { events += it } }
        try {
            viewModel.openGroupCreateDialog()
            awaitUntil { viewModel.state.value.groupCreate?.loadingAgents == false }
            viewModel.onGroupCreateNameChanged("已经存在的群")
            client.failNextCreateGroup = CoreFailure.Protocol("invalid_group_name", 400, "bad", false)
            viewModel.submitGroupCreate()
            awaitUntil(description = "create error") { viewModel.state.value.groupCreate?.error != null }
            val draft = assertNotNull(viewModel.state.value.groupCreate)
            assertFalse(draft.submitting)
            val error = assertNotNull(draft.error)
            assertEquals(CoreErrorCodes.INVALID_GROUP_NAME, error.code)
            assertEquals("群聊名称需为 1–40 个字符，且不能包含控制字符", error.message.resolveForTest())
            assertTrue(client.conversations().none { it.conversationId == "g1" })
            assertTrue(events.isEmpty())

            viewModel.onGroupCreateNameChanged("重试成功")
            assertNull(viewModel.state.value.groupCreate?.error, "改输入清掉上一轮错误")
            viewModel.submitGroupCreate()
            awaitUntil { viewModel.state.value.groupCreate == null && events.isNotEmpty() }
            assertEquals(ConversationsEvent.OpenConversation("g1", titleHint = "重试成功"), events.single())
            assertEquals("重试成功", client.conversations().single { it.conversationId == "g1" }.title)
        } finally {
            collector.cancel()
            scope.cancel()
            client.stop()
        }
    }
}
