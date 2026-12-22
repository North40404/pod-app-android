package com.pod.app.feature.contacts

import com.pod.app.bridge.AccountInfo
import com.pod.app.bridge.AgentSummary
import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.bridge.awaitUntil
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking

/**
 * task-33 账号作用域：ContactsViewModel 是 Activity 级 ViewModel、MainShell 退出不会 clear；
 * session 变 LoggedOut 或 accountId 改变时必须由 session collector 集中清空旧目录/activeGroupIds。
 */
class ContactsSessionScopeTest {

    private fun newScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Test
    fun logoutClearsActiveGroupIdsOldDirectoryAndBannerThenLoginRefreshes() = runBlocking {
        val scope = newScope()
        val core = FakePodCoreClient()
        core.start()
        val client = SessionSwitchClient(core)
        try {
            val group = core.createGroup("旧账号群", listOf("a1"))
            val viewModel = ContactsViewModel(client, scope)
            awaitUntil(description = "old account content loaded") {
                viewModel.uiState.value.load is ContactsLoadState.Content
            }
            assertEquals(setOf(group.conversationId), viewModel.activeGroupIds)
            assertTrue(viewModel.uiState.value.groups.any { it.conversationId == group.conversationId })

            // 制造一个可见 banner，验证登出会清掉旧账号错误横幅。
            client.nextAgentsFailure = CoreFailure.NotReady("transient")
            viewModel.refresh()
            awaitUntil(description = "banner set") { viewModel.uiState.value.banner != null }
            val account = assertNotNullAccount(client.sessionState.value)

            client.setSession(SessionState.LoggedOut)
            awaitUntil(description = "logged out cleared") {
                viewModel.uiState.value.load is ContactsLoadState.Loading &&
                    viewModel.uiState.value.currentAccount == null
            }
            assertNull(viewModel.activeGroupIds, "登出必须清空 activeGroupIds")
            assertTrue(viewModel.uiState.value.agents.isEmpty(), "旧 agents 清空")
            assertTrue(viewModel.uiState.value.groups.isEmpty(), "旧 groups 清空")
            assertNull(viewModel.uiState.value.banner, "旧 banner 清空")
            assertFalse(viewModel.uiState.value.refreshing)
            assertNull(viewModel.uiState.value.editor)

            // 新登录（同一账号）：sessionAccountId 从 null → account，应自动 refresh 回填目录。
            client.setSession(SessionState.Authenticated(account, "d-test"))
            awaitUntil(description = "relogin triggers refresh") {
                viewModel.uiState.value.load is ContactsLoadState.Content &&
                    !viewModel.uiState.value.refreshing
            }
            assertEquals(setOf(group.conversationId), viewModel.activeGroupIds)
            assertTrue(viewModel.uiState.value.groups.any { it.conversationId == group.conversationId })
        } finally {
            scope.cancel()
            core.stop()
        }
    }

    @Test
    fun switchAccountClearsOldActiveGroupIdsAndOldGroupsAndRefreshesNewAccount() = runBlocking {
        val scope = newScope()
        val core = FakePodCoreClient()
        core.start()
        val client = SessionSwitchClient(core)
        try {
            val oldGroup = core.createGroup("旧账号群", listOf("a1"))
            val viewModel = ContactsViewModel(client, scope)
            awaitUntil(description = "old account loaded") {
                viewModel.uiState.value.load is ContactsLoadState.Content
            }
            assertEquals(setOf(oldGroup.conversationId), viewModel.activeGroupIds)
            assertEquals(1, client.refreshConversationsCalls)

            // 新账号的资料/群都为空；先卡住新账号 refresh 的 agents()，观察清空瞬间。
            val gate = CompletableDeferred<Unit>()
            client.nextAgentsGate = gate
            client.newAccountEmpty = true
            val newAccount = AccountInfo("acc-new-account", "新账号")
            client.setSession(SessionState.Authenticated(newAccount, "d-new"))

            assertNull(viewModel.activeGroupIds, "换号瞬间不得沿用旧 activeGroupIds")
            assertTrue(viewModel.uiState.value.load is ContactsLoadState.Loading, "换号回 Loading")
            assertTrue(viewModel.uiState.value.agents.isEmpty(), "旧 agents 不得带到新账号")
            assertTrue(viewModel.uiState.value.groups.isEmpty(), "旧 groups 不得带到新账号")
            assertNull(viewModel.uiState.value.banner)
            assertEquals("acc-new-account", viewModel.uiState.value.currentAccount?.accountId)
            assertTrue(viewModel.uiState.value.refreshing, "新账号必须自动触发 refresh")

            gate.complete(Unit)
            awaitUntil(description = "new account refresh settled") {
                viewModel.uiState.value.load is ContactsLoadState.Content &&
                    !viewModel.uiState.value.refreshing
            }
            assertEquals(emptySet(), viewModel.activeGroupIds, "旧 activeGroupIds 不沿用")
            assertTrue(viewModel.uiState.value.groups.isEmpty())
            assertTrue(viewModel.uiState.value.agents.isEmpty())
            assertTrue(client.refreshConversationsCalls >= 2, "换号后对服务端重新取 active 快照")
        } finally {
            scope.cancel()
            core.stop()
        }
    }

    @Test
    fun sameAccountReconnectAndRefreshDoNotClearLoadedDirectory() = runBlocking {
        val scope = newScope()
        val core = FakePodCoreClient()
        core.start()
        val client = SessionSwitchClient(core)
        try {
            val group = core.createGroup("同账号群", listOf("a1"))
            val viewModel = ContactsViewModel(client, scope)
            awaitUntil(description = "account loaded") {
                viewModel.uiState.value.load is ContactsLoadState.Content
            }
            val activeBefore = viewModel.activeGroupIds
            assertEquals(setOf(group.conversationId), activeBefore)
            val callsBefore = client.refreshConversationsCalls
            val groupsBefore = viewModel.uiState.value.groups

            // 同 accountId、仅资料变化（模拟同账号重连/资料推送）→ 不清目录、不自动 refresh。
            val account = assertNotNullAccount(client.sessionState.value)
            client.setSession(SessionState.Authenticated(account.copy(nickname = "改名后"), "d-test"))
            assertEquals("改名后", viewModel.uiState.value.currentAccount?.nickname)
            assertEquals(activeBefore, viewModel.activeGroupIds, "同账号重连不清 activeGroupIds")
            assertEquals(groupsBefore, viewModel.uiState.value.groups, "同账号重连不清 groups")
            assertEquals(1, viewModel.uiState.value.agents.size, "同账号重连不清 agents")
            assertEquals(callsBefore, client.refreshConversationsCalls, "同账号重连不无故 refresh")
            assertFalse(viewModel.uiState.value.refreshing)

            // 同账号手动刷新：active 集合与目录保持（成功刷新也仍属于同账号）。
            viewModel.refresh()
            awaitUntil(description = "same account manual refresh settled") {
                viewModel.uiState.value.load is ContactsLoadState.Content &&
                    !viewModel.uiState.value.refreshing
            }
            assertEquals(activeBefore, viewModel.activeGroupIds)
            assertEquals(1, viewModel.uiState.value.groups.size)
            assertEquals(callsBefore + 1, client.refreshConversationsCalls)
        } finally {
            scope.cancel()
            core.stop()
        }
    }

    @Test
    fun inFlightOldAccountRefreshCannotWriteOldSnapshotAfterSwitch() = runBlocking {
        val scope = newScope()
        val core = FakePodCoreClient()
        core.start()
        val client = SessionSwitchClient(core)
        try {
            core.createGroup("旧账号群", listOf("a1"))
            val oldGate = CompletableDeferred<Unit>()
            client.nextAgentsGate = oldGate
            val viewModel = ContactsViewModel(client, scope)
            // 首屏 refresh 被 gate 卡在 agents()。
            assertTrue(viewModel.uiState.value.load is ContactsLoadState.Loading)

            client.newAccountEmpty = true
            client.setSession(SessionState.Authenticated(AccountInfo("acc-new-account", "新账号"), "d-new"))
            awaitUntil(description = "new account content ready") {
                viewModel.uiState.value.load is ContactsLoadState.Content &&
                    !viewModel.uiState.value.refreshing
            }
            assertEquals(emptySet(), viewModel.activeGroupIds)
            assertTrue(viewModel.uiState.value.groups.isEmpty())

            // 释放旧账号 refresh：它晚到也不能把旧 agents/groups 写回新账号状态。
            oldGate.complete(Unit)
            assertTrue(viewModel.uiState.value.load is ContactsLoadState.Content)
            assertTrue(viewModel.uiState.value.groups.isEmpty(), "迟到的旧账号快照不得写回")
            assertTrue(viewModel.uiState.value.agents.isEmpty())
            assertEquals(emptySet(), viewModel.activeGroupIds)
            assertEquals("acc-new-account", viewModel.uiState.value.currentAccount?.accountId)
        } finally {
            scope.cancel()
            core.stop()
        }
    }
}

private fun assertNotNullAccount(session: SessionState): AccountInfo =
    (session as? SessionState.Authenticated)?.account ?: error("expected authenticated session: $session")

/**
 * 可切换 session 的测试客户端：会话状态由测试控制（模拟 LoggedOut / 换号 / 同账号资料更新），
 * 其余数据委托 Fake；newAccountEmpty 时新账号的目录/active 快照为空，便于断言不沿用旧快照。
 */
private class SessionSwitchClient(private val delegate: FakePodCoreClient) : PodCoreClient by delegate {
    private val _sessionState = MutableStateFlow<SessionState>(delegate.sessionState.value)
    override val sessionState: StateFlow<SessionState> = _sessionState

    var nextAgentsFailure: CoreFailure? = null
    var nextAgentsGate: CompletableDeferred<Unit>? = null
    var newAccountEmpty: Boolean = false
    var refreshConversationsCalls: Int = 0
        private set

    fun setSession(state: SessionState) {
        _sessionState.value = state
    }

    override suspend fun agents(): List<AgentSummary> {
        val gate = nextAgentsGate
        // 调用入口固定当次账号的数据语义（gate 释放时即使已换号也不改变本次结果）。
        val emptyForThisCall = newAccountEmpty
        if (gate != null) {
            nextAgentsGate = null
            gate.await()
        }
        nextAgentsFailure?.let {
            nextAgentsFailure = null
            throw CoreException(it)
        }
        return if (emptyForThisCall) emptyList() else delegate.agents()
    }

    override suspend fun conversationsIncludingHidden(limit: Int): List<ConversationSummary> =
        if (newAccountEmpty) emptyList() else delegate.conversationsIncludingHidden(limit)

    override suspend fun conversations(limit: Int): List<ConversationSummary> =
        if (newAccountEmpty) emptyList() else delegate.conversations(limit)

    override suspend fun refreshConversations(limit: Int): List<ConversationSummary> {
        refreshConversationsCalls += 1
        return if (newAccountEmpty) emptyList() else delegate.refreshConversations(limit)
    }
}
