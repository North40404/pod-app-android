package com.pod.app.feature.contacts

import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.TransportKind
import com.pod.app.bridge.awaitUntil
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** 联系人页群聊目录：隐藏/活跃过滤、隐藏群点击恢复、齿轮事件、折叠与刷新后快照。 */
class ContactsGroupDirectoryViewModelTest {

    private lateinit var core: FakePodCoreClient
    private lateinit var scope: CoroutineScope

    @BeforeTest
    fun setUp() {
        core = FakePodCoreClient()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() = runBlocking {
        scope.cancel()
        core.stop()
    }

    private suspend fun awaitLoaded(viewModel: ContactsViewModel): ContactsUiState {
        awaitUntil(description = "contacts content loaded") {
            viewModel.uiState.value.load is ContactsLoadState.Content && !viewModel.uiState.value.refreshing
        }
        return viewModel.uiState.value
    }

    @Test
    fun initialLoadListsActiveGroupsIncludingHiddenAndFiltersDissolved() = runBlocking {
        core.start()
        val g1 = core.createGroup("项目组", listOf("a1"))
        val g2 = core.createGroup("暗号组", emptyList())
        core.hideConversation(g2.conversationId, 1L)
        val g3 = core.createGroup("已解散", emptyList())
        core.dissolveGroup(g3.conversationId)

        val viewModel = ContactsViewModel(core, scope)
        val state = awaitLoaded(viewModel)
        assertEquals(listOf("a1"), state.agents.map { it.agentId }, "原 agent 目录不受影响")
        val rows = state.groups
        assertEquals(setOf(g1.conversationId, g2.conversationId), rows.map { it.conversationId }.toSet())
        val visible = rows.single { it.conversationId == g1.conversationId }
        assertEquals("项目组", visible.title)
        assertEquals(2, visible.memberCount, "成员数来自 members")
        assertEquals(50L, visible.maxMembers, "上限来自 settings")
        assertFalse(visible.hidden)
        assertTrue(visible.isOwner, "currentAccount 为群 owner → 行 action 为编辑")
        assertEquals(ContactsGroupRowAction.EDIT, ContactsGroupLogic.actionFor(visible))
        val hidden = rows.single { it.conversationId == g2.conversationId }
        assertTrue(hidden.hidden, "含隐藏快照有、可见快照无 → 已隐藏")
        assertEquals(1, hidden.memberCount)
        assertTrue(rows.none { it.conversationId == g3.conversationId }, "已解散群不进入联系人群聊栏")
        assertTrue(state.agentsExpanded, "两个分区默认展开")
        assertTrue(state.groupsExpanded)
        assertEquals(200, core.refreshConversationsCalls.single(), "读服务端 active group 快照")
    }

    @Test
    fun hiddenGroupRowClickUnhidesThenOpensConversationAndClearsHidden() = runBlocking {
        core.start()
        val group = core.createGroup("暗号组", listOf("a1"))
        core.hideConversation(group.conversationId, 1L)
        val viewModel = ContactsViewModel(core, scope)
        assertTrue(awaitLoaded(viewModel).groups.single().hidden)
        assertTrue(core.conversations().none { it.conversationId == group.conversationId })

        viewModel.openGroupConversation(group.conversationId)
        awaitUntil(description = "hidden group unhidden + event") {
            viewModel.uiState.value.groups.singleOrNull()?.hidden == false &&
                viewModel.uiState.value.openingGroupId == null
        }
        val event = withTimeout(2_000) { viewModel.events.first() }
        assertEquals(ContactsEvent.OpenConversation(group.conversationId, titleHint = "暗号组"), event)
        assertTrue(
            core.conversations().any { it.conversationId == group.conversationId },
            "隐藏群点行先 unhide，恢复显示后进入聊天",
        )
        assertFalse(viewModel.uiState.value.groups.single().hidden)
    }

    @Test
    fun visibleGroupRowOpensDirectlyWithoutUnhideCall() = runBlocking {
        core.start()
        val group = core.createGroup("公开群", listOf("a1"))
        val counting = UnhideCountingClient(core)
        val viewModel = ContactsViewModel(counting, scope)
        assertFalse(awaitLoaded(viewModel).groups.single().hidden)
        viewModel.openGroupConversation(group.conversationId)
        val event = withTimeout(2_000) { viewModel.events.first() }
        assertEquals(ContactsEvent.OpenConversation(group.conversationId, titleHint = "公开群"), event)
        assertEquals(0, counting.unhideCalls, "可见群直接进入，不调用 unhide")
    }

    @Test
    fun gearSendsGroupInfoEventWithoutUnhideOrChatOpen() = runBlocking {
        core.start()
        val group = core.createGroup("暗号组", emptyList())
        core.hideConversation(group.conversationId, 1L)
        val counting = UnhideCountingClient(core)
        val viewModel = ContactsViewModel(counting, scope)
        assertTrue(awaitLoaded(viewModel).groups.single().hidden)

        viewModel.openGroupInfo(group.conversationId)
        val event = withTimeout(2_000) { viewModel.events.first() }
        assertEquals(ContactsEvent.OpenGroupInfo(group.conversationId), event)
        assertEquals(0, counting.unhideCalls, "齿轮直达群聊信息不应顺带恢复显示")
        assertTrue(core.conversations().none { it.conversationId == group.conversationId })
        assertTrue(viewModel.uiState.value.groups.single().hidden)
        assertNull(viewModel.uiState.value.openingGroupId)
    }

    @Test
    fun collapseTogglesDefaultExpandedAndSurviveRefresh() = runBlocking {
        core.start()
        val viewModel = ContactsViewModel(core, scope)
        awaitLoaded(viewModel)
        assertTrue(viewModel.uiState.value.agentsExpanded)
        assertTrue(viewModel.uiState.value.groupsExpanded)
        viewModel.toggleAgentsExpanded()
        viewModel.toggleGroupsExpanded()
        assertFalse(viewModel.uiState.value.agentsExpanded)
        assertFalse(viewModel.uiState.value.groupsExpanded)

        viewModel.refresh()
        awaitLoaded(viewModel)
        assertFalse(viewModel.uiState.value.agentsExpanded, "刷新不清折叠内存态")
        assertFalse(viewModel.uiState.value.groupsExpanded)
        viewModel.toggleAgentsExpanded()
        viewModel.toggleGroupsExpanded()
        assertTrue(viewModel.uiState.value.agentsExpanded)
        assertTrue(viewModel.uiState.value.groupsExpanded)
    }

    @Test
    fun refreshReflectsRenameNewMemberAndDissolveThroughActiveSnapshot() = runBlocking {
        core.start()
        val group = core.createGroup("旧群名", listOf("a1"))
        val viewModel = ContactsViewModel(core, scope)
        awaitLoaded(viewModel)
        assertEquals("旧群名", viewModel.uiState.value.groups.single().title)

        core.renameGroup(group.conversationId, "新群名")
        viewModel.refresh()
        awaitUntil(description = "renamed group refreshed") {
            viewModel.uiState.value.groups.singleOrNull()?.title == "新群名" &&
                !viewModel.uiState.value.refreshing
        }

        val second = core.createAgent("第二助手", "private")
        core.addGroupAgent(group.conversationId, second.agentId)
        viewModel.refresh()
        awaitUntil(description = "member count refreshed") {
            viewModel.uiState.value.groups.singleOrNull()?.memberCount == 3 &&
                !viewModel.uiState.value.refreshing
        }

        core.dissolveGroup(group.conversationId)
        viewModel.refresh()
        awaitUntil(description = "dissolved group removed") {
            viewModel.uiState.value.groups.isEmpty() && !viewModel.uiState.value.refreshing
        }
        assertTrue(viewModel.uiState.value.load is ContactsLoadState.Content)
        assertTrue(viewModel.uiState.value.groups.isEmpty(), "解散后返回联系人刷新，群聊栏归零")
        assertEquals(listOf("a1", "a2"), viewModel.uiState.value.agents.map { it.agentId })
    }

    @Test
    fun activeSnapshotFailureIsBestEffortAndKeepsLoadedDirectory() = runBlocking {
        core.start()
        val group = core.createGroup("项目组", listOf("a1"))
        val viewModel = ContactsViewModel(core, scope)
        awaitLoaded(viewModel)
        assertEquals(1, viewModel.uiState.value.groups.size)

        core.failNextRefreshConversations = CoreFailure.Transport(
            kind = TransportKind.CONNECT,
            detail = "down",
            retryable = true,
        )
        viewModel.refresh()
        awaitUntil(description = "attempted refresh finished") { !viewModel.uiState.value.refreshing }
        assertEquals(listOf(group.conversationId), viewModel.uiState.value.groups.map { it.conversationId })
        assertNull(viewModel.uiState.value.banner, "active 快照 best-effort 失败不把联系人页打回错误")
    }
}

private class UnhideCountingClient(private val delegate: FakePodCoreClient) : PodCoreClient by delegate {
    var unhideCalls: Int = 0
        private set

    override suspend fun unhideConversation(conversationId: String) {
        unhideCalls += 1
        delegate.unhideConversation(conversationId)
    }
}
