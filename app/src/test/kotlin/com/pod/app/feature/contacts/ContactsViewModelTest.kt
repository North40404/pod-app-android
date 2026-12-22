package com.pod.app.feature.contacts

import com.pod.app.R
import com.pod.app.bridge.AgentSummary
import com.pod.app.bridge.AgentAttachState
import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.resolveForTest
import com.pod.app.ui.text.uiText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * 联系人 ViewModel 的 JVM 单测：用 [FakePodCoreClient] + 注入 `Unconfined` Scope，
 * 不依赖 `kotlinx-coroutines-test` / Robolectric。
 */
class ContactsViewModelTest {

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

    @Test
    fun `加载自有 agent 列表并映射错误分支`() = runBlocking {
        core.start()
        val client = FailNextAgentsClient(core)
        val viewModel = ContactsViewModel(client, scope)

        val state = viewModel.uiState.awaitWhere { it.load is ContactsLoadState.Content }
        val load = state.load as ContactsLoadState.Content
        assertEquals(1, load.agents.size)
        val agent = load.agents.single()
        assertEquals("a1", agent.agentId)
        assertEquals("小助手", agent.name)
        assertEquals(AgentAttachState.ATTACHED_ONLINE, agent.attachState)
        assertEquals(AgentInputRules.PRIVATE_VISIBILITY, agent.visibility)
        assertEquals("c1", agent.conversationId)
        assertNull(state.banner)

        // 临时刷新失败（不是登出）：保留旧列表，错误以中文横幅展示（不静默、不崩溃）。
        // 注：登出（sessionState→LoggedOut）现在必须清空旧列表，见 ContactsSessionScopeTest。
        client.nextAgentsFailure = CoreFailure.NotReady("transient_refresh_failure")
        viewModel.refresh()
        val failed = viewModel.uiState.awaitWhere { it.banner != null }
        assertEquals(1, failed.agents.size, "刷新失败不应清空已有 agent 列表")
        val bannerText = failed.banner?.resolveForTest().orEmpty()
        assertTrue(
            bannerText.contains("服务尚未就绪"),
            "错误应按 CoreFailure.code 映射中文，实际：$bannerText",
        )
    }


    @Test
    fun `silent refresh does not show spinner while manual refresh does`() = runBlocking {
        core.start()
        val client = GateAgentsClient(core)
        val viewModel = ContactsViewModel(client, scope)
        viewModel.uiState.awaitWhere { it.load is ContactsLoadState.Content && !it.refreshing }

        // 静默刷新在 gate 挂起期间：内容保持、refreshing 不变 false。
        val silentGate = CompletableDeferred<Unit>()
        client.gate = silentGate
        viewModel.refreshSilently()
        assertEquals(2, client.agentsCalls)
        assertFalse(viewModel.uiState.value.refreshing)
        assertTrue(viewModel.uiState.value.load is ContactsLoadState.Content)
        silentGate.complete(Unit)
        // Unconfined 下 complete 后刷新同步收尾。
        viewModel.uiState.awaitWhere { it.load is ContactsLoadState.Content && !it.refreshing }
        assertFalse(viewModel.uiState.value.refreshing)

        // 手动刷新仍必须显示 refreshing=true，完成后恢复。
        val manualGate = CompletableDeferred<Unit>()
        client.gate = manualGate
        viewModel.refresh()
        assertEquals(3, client.agentsCalls)
        assertTrue(viewModel.uiState.value.refreshing, "手动刷新应显示刷新动效")
        manualGate.complete(Unit)
        viewModel.uiState.awaitWhere { it.load is ContactsLoadState.Content && !it.refreshing }
        assertFalse(viewModel.uiState.value.refreshing)
    }

    @Test
    fun `新建与编辑 agent 先本地校验名称再调用 core 并可打开 DM 会话`() = runBlocking {
        core.start()
        val viewModel = ContactsViewModel(core, scope)
        viewModel.uiState.awaitWhere { it.load is ContactsLoadState.Content }

        // 空白名称：本地拦截，不触达 core。
        viewModel.openCreateDialog()
        viewModel.updateEditorName("   ")
        viewModel.saveEditor()
        val invalid = assertNotNull(viewModel.uiState.value.editor)
        assertEquals("名称不能为空", invalid.nameError?.resolveForTest())
        assertEquals(1, core.agents().size, "本地校验失败时不应调用 createAgent")

        // 合法名称：调用 createAgent 并更新列表。
        viewModel.updateEditorName("资料助手")
        viewModel.saveEditor()
        val createdState = viewModel.uiState.awaitWhere { state ->
            state.editor == null &&
                (state.load as? ContactsLoadState.Content)?.agents?.size == 2
        }
        val created = createdState.agents.single { it.agentId != "a1" }
        assertEquals("资料助手", created.name)
        assertEquals(AgentInputRules.PRIVATE_VISIBILITY, created.visibility)
        assertNull(created.conversationId, "新建 agent 时尚未创建 dm_agent 会话")

        // 编辑：调用 updateAgent 并原位更新列表。
        viewModel.openEditDialog(created)
        viewModel.updateEditorName("资料助手 v2")
        viewModel.saveEditor()
        val editedState = viewModel.uiState.awaitWhere { state ->
            state.editor == null && state.agents.any { it.name == "资料助手 v2" }
        }
        assertEquals(2, editedState.agents.size)
        assertEquals("资料助手 v2", editedState.agents.single { it.agentId == created.agentId }.name)

        // 打开：ensureDmAgentConversation 新建 dm_agent 会话，并发一次性导航事件。
        viewModel.openConversation(created.agentId)
        val opened = withTimeout(2_000) { viewModel.events.first() }
        check(opened is ContactsEvent.OpenConversation) { "期望 OpenConversation，实际：$opened" }
        assertEquals("资料助手 v2", opened.titleHint, "打开 DM 时带 agent name titleHint（task-104）")
        val conversationId = opened.conversationId
        val conversation = core.conversations().single { it.conversationId == conversationId }
        assertEquals(ConversationType.DM_AGENT, conversation.type)
        assertEquals("资料助手 v2", conversation.title)
        assertNull(viewModel.uiState.value.openingAgentId)
    }

    @Test
    fun `删除联系人取消不调用core 确认后仅移除联系人且保留会话与历史消息`() = runBlocking {
        core.start()
        val client = DeleteFlowClient(core)
        val viewModel = ContactsViewModel(client, scope)
        val initial = viewModel.uiState.awaitWhere { it.load is ContactsLoadState.Content }
        val agent = initial.agents.single()
        val conversationsBefore = core.conversations()
        val messagesBefore = core.messagesLatest("c1")
        val agentsCallsBefore = client.agentsCalls
        val conversationCallsBefore = client.conversationCalls

        // 编辑弹窗入口：请求删除只展示普通二次确认，不调用 core、不输入数字。
        viewModel.openEditDialog(agent)
        viewModel.requestDelete(agent)
        val confirming = viewModel.uiState.value
        assertEquals("a1", confirming.deleteCandidate?.agentId)
        assertFalse(confirming.deleting)
        assertNotNull(confirming.editor, "打开删除确认时保留编辑弹窗，取消后可返回")
        assertEquals(0, client.deleteCalls)

        // 取消：不调用 core，列表与编辑弹窗保持原状。
        viewModel.dismissDelete()
        val cancelled = viewModel.uiState.value
        assertNull(cancelled.deleteCandidate)
        assertNotNull(cancelled.editor)
        assertNull(cancelled.banner)
        assertEquals(0, client.deleteCalls)
        assertEquals(initial.agents, cancelled.agents)
        assertTrue(core.agents().any { it.agentId == agent.agentId })

        // 确认：调用 deleteAgent；成功后只移除该联系人并关闭编辑/确认弹窗。
        viewModel.requestDelete(agent)
        viewModel.confirmDelete()
        val done = viewModel.uiState.awaitWhere { state ->
            state.deleteCandidate == null && state.editor == null &&
                !state.deleting && state.agents.none { it.agentId == agent.agentId }
        }
        assertEquals(1, client.deleteCalls)
        assertEquals(listOf("a1"), client.deletedIds)
        assertNull(done.banner)
        assertEquals("已删除联系人：小助手", done.notice?.resolveForTest())
        assertTrue(done.agents.isEmpty())
        assertTrue(core.agents().isEmpty(), "core 中该 agent 已删除")

        // 仅移除本地列表项：不额外刷新 agents()/conversations()，也不删会话/历史消息。
        assertEquals(agentsCallsBefore, client.agentsCalls, "删除成功不应重新拉取 agent 列表")
        assertEquals(
            conversationCallsBefore,
            client.conversationCalls,
            "删除联系人不应调用 conversations()",
        )
        assertEquals(conversationsBefore, core.conversations(), "删除联系人不得改动会话")
        assertTrue(
            core.conversations().any { it.conversationId == "c1" },
            "dm_agent 会话必须保留",
        )
        assertEquals(messagesBefore, core.messagesLatest("c1"), "历史消息必须原样保留")
        assertTrue(core.messagesLatest("c1").messages.isNotEmpty(), "历史消息不能清空")
    }

    @Test
    fun `删除联系人失败时保留列表并显示映射后的错误横幅`() = runBlocking {
        core.start()
        val client = DeleteFlowClient(core)
        val viewModel = ContactsViewModel(client, scope)
        val loaded = viewModel.uiState.awaitWhere { it.load is ContactsLoadState.Content }
        val agent = loaded.agents.single()

        viewModel.openEditDialog(agent)
        viewModel.requestDelete(agent)
        client.deleteFailure = CoreFailure.Protocol(
            code = CoreErrorCodes.AGENT_NOT_FOUND,
            httpStatus = 404,
            serverMessage = "server says gone",
            retryable = false,
        )
        viewModel.confirmDelete()
        val failed = viewModel.uiState.awaitWhere { it.banner != null && !it.deleting }
        assertEquals(1, client.deleteCalls)
        assertEquals("该 agent 不存在或已被删除", failed.banner?.resolveForTest())
        assertFalse(
            failed.banner?.resolveForTest().orEmpty().contains("server says gone"),
            "不得展示服务端原文",
        )
        assertNull(failed.deleteCandidate)
        assertNull(failed.editor, "失败后关闭编辑弹窗，让横幅在列表页可见")
        assertNull(failed.notice)
        assertEquals(1, failed.agents.size, "失败时保留联系人列表")
        assertEquals("a1", failed.agents.single().agentId)
        assertTrue(core.agents().any { it.agentId == "a1" }, "core 中的 agent 不应被移除")

        // 候选已清空，再次确认不会重复调用 core。
        viewModel.confirmDelete()
        assertEquals(1, client.deleteCalls)

        // 提示可关闭；随后可重新编辑并再次尝试。
        viewModel.dismissBanner()
        assertNull(viewModel.uiState.value.banner)
        viewModel.openEditDialog(agent)
        assertTrue(viewModel.uiState.value.editor != null, "错误横幅关闭后应可重新进入编辑弹窗")
    }

    @Test
    fun `删除联系人进行中忽略重复确认与取消`() = runBlocking {
        core.start()
        val client = DeleteFlowClient(core)
        val viewModel = ContactsViewModel(client, scope)
        val loaded = viewModel.uiState.awaitWhere { it.load is ContactsLoadState.Content }
        val agent = loaded.agents.single()

        viewModel.openEditDialog(agent)
        viewModel.requestDelete(agent)
        val gate = CompletableDeferred<Unit>()
        client.deleteGate = gate
        viewModel.confirmDelete()

        val inFlight = viewModel.uiState.value
        assertTrue(inFlight.deleting, "确认后应立即进入删除中")
        assertEquals("a1", inFlight.deleteCandidate?.agentId)
        assertEquals(1, client.deleteCalls)

        // 进行中：重复确认被忽略，取消也被忽略；列表尚未移除。
        viewModel.confirmDelete()
        viewModel.dismissDelete()
        assertEquals(1, client.deleteCalls)
        assertTrue(viewModel.uiState.value.deleting)
        assertEquals("a1", viewModel.uiState.value.deleteCandidate?.agentId)
        assertTrue(viewModel.uiState.value.agents.any { it.agentId == "a1" })

        gate.complete(Unit)
        val done = viewModel.uiState.awaitWhere { !it.deleting && it.deleteCandidate == null }
        assertEquals(1, client.deleteCalls)
        assertTrue(done.agents.isEmpty())
        assertEquals("已删除联系人：小助手", done.notice?.resolveForTest())
    }

    @Test
    fun `删除联系人文案来自资源 明确保留历史且不出现解绑或吊销`() {
        val message = uiText(R.string.contacts_delete_dialog_message, UiMessage.Raw("小助手"))
            .resolveForTest()
        assertTrue(message.contains("小助手"), "确认文案应带联系人名：$message")
        assertTrue(message.contains("仅删除此联系人"), "实际：$message")
        assertTrue(message.contains("保留历史消息"), "实际：$message")
        assertTrue(message.contains("不影响桥接（harness）及其它联系人"), "实际：$message")
        assertFalse(message.contains("解绑"), "删除联系人文案不得出现解绑：$message")
        assertFalse(message.contains("吊销"), "删除联系人文案不得出现吊销：$message")

        assertEquals("删除联系人", uiText(R.string.contacts_action_delete).resolveForTest())
        assertEquals("删除联系人", uiText(R.string.contacts_delete_dialog_title).resolveForTest())
        assertEquals("删除中…", uiText(R.string.contacts_action_deleting).resolveForTest())
        assertEquals(
            "已删除联系人：小助手",
            uiText(R.string.contacts_notice_deleted, UiMessage.Raw("小助手")).resolveForTest(),
        )
    }

    @Test
    fun `错误映射与名称校验文案从资源解析`() {
        // 已知错误码走对应资源文案（保留按 code / TransportKind 分支）。
        assertEquals(
            "服务尚未就绪，请稍后重试",
            CoreFailure.NotReady("not_started").toContactsMessage()?.resolveForTest(),
        )
        assertEquals(
            "agent 名称需为 1–32 个字符，且不能包含控制字符",
            CoreFailure.Protocol(
                code = CoreErrorCodes.INVALID_AGENT_NAME,
                httpStatus = 400,
                serverMessage = "server text",
                retryable = false,
            ).toContactsMessage()?.resolveForTest(),
        )
        assertEquals(
            "客户端与服务器协议版本不一致，请升级应用后重试",
            CoreFailure.VersionMismatch(expected = 4, got = 3)
                .toContactsMessage()?.resolveForTest(),
        )
        assertEquals(
            "实时连接中断，请稍后重试",
            CoreFailure.Transport(
                kind = TransportKind.SSE,
                detail = "stream closed",
                retryable = true,
            ).toContactsMessage()?.resolveForTest(),
        )
        // 未知错误码：默认文案 + 机读 code（位置参数）。
        assertEquals(
            "操作失败，请稍后重试（some_new_code）",
            CoreFailure.Protocol(
                code = "some_new_code",
                httpStatus = 500,
                serverMessage = "server text",
                retryable = false,
            ).toContactsMessage()?.resolveForTest(),
        )
        // 取消静默。
        assertNull(CoreFailure.Cancelled.toContactsMessage())

        // 名称本地校验从资源解析：空 / 超长 / 控制字符。
        assertEquals("名称不能为空", AgentInputRules.validateName("   ")?.resolveForTest())
        assertEquals(
            "名称最多 ${AgentInputRules.MAX_NAME_CHARS} 个字符",
            AgentInputRules.validateName("a".repeat(AgentInputRules.MAX_NAME_CHARS + 1))
                ?.resolveForTest(),
        )
        assertEquals(
            "名称不能包含控制字符",
            AgentInputRules.validateName("a\u0001b")?.resolveForTest(),
        )
        assertNull(AgentInputRules.validateName("资料助手"))
    }

    @Test
    fun `编辑自有 agent 可改头像并清空且新建模式不提供头像`() = runBlocking {
        core.start()
        val viewModel = ContactsViewModel(core, scope)
        val initial = viewModel.uiState.awaitWhere { it.load is ContactsLoadState.Content }
        val original = initial.agents.single()
        val avatar = "data:image/jpeg;base64,AAAA"

        viewModel.openEditDialog(original)
        assertEquals(original.avatar, viewModel.uiState.value.editor?.originalAvatar)
        viewModel.updateEditorAvatar(avatar)
        viewModel.saveEditor()
        val edited = viewModel.uiState.awaitWhere { state ->
            state.editor == null && state.agents.any { it.avatar == avatar }
        }
        assertEquals(avatar, edited.agents.single().avatar)
        assertEquals(avatar, core.agents().single().avatar)

        val withAvatar = edited.agents.single()
        viewModel.openEditDialog(withAvatar)
        viewModel.updateEditorAvatar(null)
        viewModel.saveEditor()
        val cleared = viewModel.uiState.awaitWhere { state ->
            state.editor == null && state.agents.any { it.avatar == null }
        }
        assertNull(cleared.agents.single().avatar)
        assertNull(core.agents().single().avatar)

        // 新建时不能传头像（createAgent FFI 无 avatar）；创建表单草稿保证不会误带。
        viewModel.openCreateDialog()
        viewModel.updateEditorAvatar(avatar)
        assertNull(viewModel.uiState.value.editor?.avatar)
        viewModel.dismissEditor()
    }
}

/** 测试用：下一次 `agents()` 抛指定 [CoreFailure]（不改变 sessionState，区别于登出）。 */
private class FailNextAgentsClient(
    private val delegate: FakePodCoreClient,
) : PodCoreClient by delegate {
    var nextAgentsFailure: CoreFailure? = null

    override suspend fun agents(): List<AgentSummary> {
        nextAgentsFailure?.let {
            nextAgentsFailure = null
            throw CoreException(it)
        }
        return delegate.agents()
    }
}

/**
 * 测试用 `PodCoreClient` 包装：委托 [FakePodCoreClient]，只覆盖删除联系人相关方法。
 *
 * 用途：统计 `deleteAgent` 调用次数并支持挂起/注入失败；同时统计 `agents()` / `conversations()`，
 * 验证删除成功只移除本地列表项、不额外刷新或触碰会话。
 */
private class DeleteFlowClient(
    private val delegate: FakePodCoreClient,
) : PodCoreClient by delegate {

    var deleteCalls: Int = 0
        private set

    val deletedIds: MutableList<String> = mutableListOf()

    /** 非空时 `deleteAgent` 在调用 core 前等待该闸门（观察「删除中」与防重复）。 */
    var deleteGate: CompletableDeferred<Unit>? = null

    /** 非空时下一次 `deleteAgent` 直接失败（一次性）。 */
    var deleteFailure: CoreFailure? = null

    var agentsCalls: Int = 0
        private set

    var conversationCalls: Int = 0
        private set

    override suspend fun agents(): List<AgentSummary> {
        agentsCalls += 1
        return delegate.agents()
    }

    override suspend fun conversations(limit: Int): List<ConversationSummary> {
        conversationCalls += 1
        return delegate.conversations(limit)
    }

    override suspend fun deleteAgent(agentId: String) {
        deleteCalls += 1
        deleteGate?.let { gate ->
            deleteGate = null
            gate.await()
        }
        deleteFailure?.let { failure ->
            deleteFailure = null
            throw CoreException(failure)
        }
        delegate.deleteAgent(agentId)
        deletedIds += agentId
    }
}

/** 等待 UiState 满足条件（2s 超时；`Unconfined` 下通常已同步就绪）。 */
private suspend fun <T> StateFlow<T>.awaitWhere(predicate: (T) -> Boolean): T =
    withTimeout(2_000) { first(predicate) }

/** 测试用：在 `agents()` 处挂起，观察刷新期间的 refreshing 状态。 */
private class GateAgentsClient(
    private val delegate: FakePodCoreClient,
) : PodCoreClient by delegate {
    var gate: CompletableDeferred<Unit>? = null
    var agentsCalls: Int = 0
        private set

    override suspend fun agents(): List<AgentSummary> {
        agentsCalls += 1
        gate?.await()
        return delegate.agents()
    }
}
