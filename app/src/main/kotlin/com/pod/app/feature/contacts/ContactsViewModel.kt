package com.pod.app.feature.contacts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.pod.app.R
import com.pod.app.bridge.AccountInfo
import com.pod.app.bridge.AgentSummary
import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.feature.profile.AvatarDataUrl
import com.pod.app.feature.profile.ProfileRules
import com.pod.app.ui.text.uiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 联系人页 ViewModel：自有 agent 列表、新建/编辑、打开 `dm_agent` 会话。
 *
 * 约束（docs/pod-app-android/01-架构与模块.md、02-UI与页面.md）：
 * - 所有 core 调用都在协程里（默认 `viewModelScope`），Compose 只读 [uiState]；
 * - core 失败只抛 [CoreException]，这里按 `CoreFailure.code` 映射中文文案，不静默；
 * - 不直接 new [com.pod.app.bridge.FakePodCoreClient]：实现由 `AppContainer.podCore` 注入；
 * - 一次性导航事件走 [events]（Channel），不塞进 UiState。
 *
 * @param scope 单测/预览可注入 `CoroutineScope`（如 `Dispatchers.Unconfined`）替代
 *   `viewModelScope`，从而不依赖 `kotlinx-coroutines-test`；生产传 `null`。
 */
class ContactsViewModel(
    private val podCore: PodCoreClient,
    private val scope: CoroutineScope? = null,
) : ViewModel() {

    private val workScope: CoroutineScope get() = scope ?: viewModelScope

    private val _uiState = MutableStateFlow(ContactsUiState())
    val uiState: StateFlow<ContactsUiState> = _uiState.asStateFlow()

    private val _events = Channel<ContactsEvent>(Channel.BUFFERED)
    val events: Flow<ContactsEvent> = _events.receiveAsFlow()

    /**
     * 最近一次成功从服务端拿到的活跃 group id 集合（对齐 Windows `active_group_ids`）。
     * null = 尚未拿到完整活跃快照 → 本地包含隐藏群的降级展示（与 Windows 一致）。
     * 这是账号作用域内存：session 登出/换号时必须清空（见 [onSessionState]）。
     * internal 只读给同模块单测断言，setter 仍私有。
     */
    internal var activeGroupIds: Set<String>? = null
        private set

    /** 当前 session 账号作用域；null = 未登录/无账号。 */
    private var sessionAccountId: String? = null

    /** 账号作用域代次：登出/换号 ++；在途 refresh 返回时 epoch 不匹配就丢弃，防旧账号快照写回。 */
    private var accountEpoch: Long = 0L

    /** 同一账号 epoch 内是否已有刷新在途（含静默刷新）；换号后取新 epoch，不被旧刷新挡。 */
    private var refreshInFlightEpoch: Long? = null

    init {
        // 账号作用域的唯一状态转换入口：首次登录 / 登出 / 换号 / 同账号重连都在这里处理，
        // 不散落 logout 回调 if。StateFlow 会同步给出当前值（含初始 Authenticated）。
        workScope.launch {
            podCore.sessionState.collect(::onSessionState)
        }
    }

    /**
     * sessionState 集中状态转换：
     *
     * - account 变 null（LoggedOut / PendingApproval）或 accountId 改变（A→B）：
     *   `activeGroupIds=null`、旧目录回 [ContactsLoadState.Loading]、清旧 agents/groups/弹窗/banner，
     *   并 `accountEpoch++` 让旧账号的在途刷新不能写回；新账号（非 null）立即触发 refresh。
     * - 同一 accountId（重连 / 资料刷新）：**不清空** activeGroupIds 与已加载目录，只同步 currentAccount，
     *   不额外发 refresh（避免无故闪烁/网络请求）。
     */
    private fun onSessionState(session: SessionState) {
        val account: AccountInfo? = (session as? SessionState.Authenticated)?.account
        val nextAccountId = account?.accountId
        if (nextAccountId == sessionAccountId) {
            // 同账号重连/资料更新：仅更新资料；activeGroupIds、agents/groups、banner 全部保持。
            _uiState.update { it.copy(currentAccount = account) }
            return
        }

        // 账号作用域变化：null↔account（首次登录/登出）或 A→B。
        sessionAccountId = nextAccountId
        accountEpoch += 1
        activeGroupIds = null
        _uiState.update { state ->
            state.copy(
                currentAccount = account,
                load = ContactsLoadState.Loading,
                refreshing = false,
                openingAgentId = null,
                openingGroupId = null,
                editor = null,
                deleteCandidate = null,
                deleting = false,
                notice = null,
                banner = null,
            )
        }
        if (account != null) refresh()
    }

    // -----------------------------------------------------------------
    // 列表
    // -----------------------------------------------------------------

    /**
     * 加载/刷新联系人目录（自有 agents + 群聊栏）；刷新失败时保留旧列表并用横幅提示。
     *
     * 群聊栏快照来自两个本地列表：`conversationsIncludingHidden()`（含本机隐藏）与
     * `conversations()`（可见快照，用来算 hidden / 避免已解散群混入）。已解散群在 core 里也
     * 只是 hidden，无法从摘要区分，因此额外 best-effort 调用 `refreshConversations()` 取
     * 服务端活跃 group id（对齐 Windows active_group_ids）；它失败时保留上次集合/null 降级，
     * 不把已加载的联系人/群聊整页打回错误。
     */
    fun refresh() = refreshInternal(showProgress = true)

    /** 进入/返回联系人页时后台更新：不置 refreshing、不禁用刷新键，不打断切换。 */
    fun refreshSilently() = refreshInternal(showProgress = false)

    private fun refreshInternal(showProgress: Boolean) {
        // 登出状态不刷（onSessionState 已把状态清回 Loading；等新账号登录自动 refresh）。
        if (sessionAccountId == null) return
        val epoch = accountEpoch
        if (refreshInFlightEpoch == epoch) return
        refreshInFlightEpoch = epoch
        val hasContent = _uiState.value.load is ContactsLoadState.Content
        _uiState.update { state ->
            state.copy(
                load = if (hasContent) state.load else ContactsLoadState.Loading,
                refreshing = showProgress,
                // 静默刷新不改 banner，避免切页时顶部布局跳变；手动刷新保留清除旧提示的语义。
                banner = if (showProgress) null else state.banner,
            )
        }
        workScope.launch {
            try {
                val agents = podCore.agents()
                if (epoch != accountEpoch) return@launch
                val active = refreshActiveGroupIds()
                if (epoch != accountEpoch) return@launch
                if (active != null) activeGroupIds = active
                val includingHidden = podCore.conversationsIncludingHidden()
                if (epoch != accountEpoch) return@launch
                val visible = podCore.conversations()
                if (epoch != accountEpoch) return@launch
                // 当前账号从 state.currentAccount 取（session collector 的单一来源）；collector 尚未
                // 落定时用 sessionState 同源兜底，避免短暂把 owner 误判成群友。两者都缺 → null，
                // groupRows 的 isOwner 即 false（fail-safe 不显示「编辑」）。
                val accountId = _uiState.value.currentAccount?.accountId
                    ?: (podCore.sessionState.value as? SessionState.Authenticated)?.account?.accountId
                val groups = ContactsGroupLogic.groupRows(
                    includingHidden = includingHidden,
                    visible = visible,
                    accountId = accountId,
                    activeGroupIds = activeGroupIds,
                )
                if (epoch != accountEpoch) return@launch
                _uiState.update { state ->
                    if (epoch != accountEpoch) {
                        state
                    } else {
                        state.copy(
                            load = ContactsLoadState.Content(agents = agents, groups = groups),
                            refreshing = false,
                        )
                    }
                }
            } catch (e: CoreException) {
                // 旧账号在途刷新失败不能把 banner/错误写进新账号页面。
                if (epoch != accountEpoch) return@launch
                val message = e.failure.toContactsMessage()
                _uiState.update { state ->
                    when {
                        message == null -> state.copy(refreshing = false)
                        state.load is ContactsLoadState.Content ->
                            state.copy(refreshing = false, banner = message)
                        else -> state.copy(
                            load = ContactsLoadState.Error(message, e.failure.retryable),
                            refreshing = false,
                        )
                    }
                }
            } finally {
                if (refreshInFlightEpoch == epoch) refreshInFlightEpoch = null
            }
        }
    }

    /**
     * 取服务端活跃 group id（`refreshConversations` 返回的完整会话快照，含本地隐藏但活跃的群）。
     * 非 AuthRequired 的网络/协议失败不让联系人页失败：返回 null 以保留上次 active 集合。
     */
    private suspend fun refreshActiveGroupIds(): Set<String>? =
        try {
            podCore.refreshConversations().asSequence()
                .filter { it.type == ConversationType.GROUP }
                .map { it.conversationId }
                .toSet()
        } catch (e: CoreException) {
            if (e.failure is com.pod.app.bridge.CoreFailure.AuthRequired) throw e
            null
        }

    /** 打开某 agent 的 `dm_agent` 会话：本地已有直接复用，否则由 core 创建。 */
    fun openConversation(agentId: String) {
        if (_uiState.value.openingAgentId != null || _uiState.value.openingGroupId != null) return
        val agentNameHint = _uiState.value.agents.firstOrNull { it.agentId == agentId }?.name
        _uiState.update { it.copy(openingAgentId = agentId, banner = null) }
        workScope.launch {
            try {
                val conversationId = podCore.ensureDmAgentConversation(agentId)
                // 与桌面 worker 的 open_agent_conversation 对齐：从联系人再次打开隐藏会话时恢复显示。
                podCore.unhideConversation(conversationId)
                _uiState.update { it.copy(openingAgentId = null) }
                _events.trySend(
                    ContactsEvent.OpenConversation(
                        conversationId = conversationId,
                        titleHint = agentNameHint?.takeIf { it.isNotBlank() },
                    ),
                )
            } catch (e: CoreException) {
                _uiState.update {
                    it.copy(openingAgentId = null, banner = e.failure.toContactsMessage())
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // 联系人页群聊栏：折叠 / 进入群聊（隐藏群先 unhide）/ 行尾「编辑 / 查看」直达群聊信息
    // -----------------------------------------------------------------

    /** 折叠/展开「我的 agent (N)」；默认展开，纯内存状态，刷新不清。 */
    fun toggleAgentsExpanded() {
        _uiState.update { it.copy(agentsExpanded = !it.agentsExpanded) }
    }

    /** 折叠/展开「群聊 (N)」；默认展开，纯内存状态，刷新不清。 */
    fun toggleGroupsExpanded() {
        _uiState.update { it.copy(groupsExpanded = !it.groupsExpanded) }
    }

    /**
     * 点群聊行：可见群直接发 OpenConversation（与打开 agent 会话同路径）；隐藏活跃群先调用
     * `unhideConversation` 恢复显示（与 Android 当前联系人打开隐藏 DM 语义一致），再打开聊天。
     */
    fun openGroupConversation(conversationId: String) {
        val state = _uiState.value
        val group = state.groups.firstOrNull { it.conversationId == conversationId } ?: return
        if (state.openingAgentId != null || state.openingGroupId != null) return
        val groupTitleHint = group.title.takeIf { it.isNotBlank() }
        if (!group.hidden) {
            _events.trySend(ContactsEvent.OpenConversation(conversationId, titleHint = groupTitleHint))
            return
        }
        _uiState.update { it.copy(openingGroupId = conversationId, banner = null) }
        workScope.launch {
            try {
                podCore.unhideConversation(conversationId)
                // 本地立即清 hidden（unhide 的 ConversationsChanged 不会丢；下次刷新以快照校准）。
                _uiState.update { current ->
                    val content = current.load as? ContactsLoadState.Content
                    current.copy(
                        openingGroupId = null,
                        load = if (content == null) {
                            current.load
                        } else {
                            content.copy(
                                groups = content.groups.map { row ->
                                    if (row.conversationId == conversationId) row.copy(hidden = false) else row
                                },
                            )
                        },
                    )
                }
                _events.trySend(ContactsEvent.OpenConversation(conversationId, titleHint = groupTitleHint))
            } catch (e: CoreException) {
                _uiState.update {
                    it.copy(openingGroupId = null, banner = e.failure.toContactsMessage())
                }
            }
        }
    }

    /** 群聊行常驻「编辑 / 查看」：只发导航事件直达群聊信息，不改变当前联系人页/不 unhide。 */
    fun openGroupInfo(conversationId: String) {
        if (_uiState.value.groups.none { it.conversationId == conversationId }) return
        _events.trySend(ContactsEvent.OpenGroupInfo(conversationId))
    }

    // -----------------------------------------------------------------
    // 新建 / 编辑
    // -----------------------------------------------------------------

    fun openCreateDialog() {
        if (_uiState.value.editor != null) return
        _uiState.update {
            it.copy(editor = AgentEditorState(mode = AgentEditorMode.CREATE), banner = null)
        }
    }

    fun openEditDialog(agent: AgentSummary) {
        if (_uiState.value.editor != null) return
        _uiState.update {
            it.copy(
                editor = AgentEditorState(
                    mode = AgentEditorMode.EDIT,
                    agentId = agent.agentId,
                    name = agent.name,
                    avatar = agent.avatar,
                    originalAvatar = agent.avatar,
                    visibility = agent.visibility,
                ),
                banner = null,
            )
        }
    }

    fun updateEditorName(name: String) {
        _uiState.update { state ->
            val editor = state.editor ?: return@update state
            if (editor.saving) return@update state
            state.copy(
                editor = editor.copy(
                    name = name.take(MAX_EDITOR_INPUT_CHARS),
                    nameError = null,
                    error = null,
                ),
            )
        }
    }

    /**
     * 编辑自有 agent 的头像草稿。仅 EDIT 模式（createAgent FFI 没有 avatar 参数；列表只来自自有 agents）；
     * null 表示清空，保存时会变成 `avatar=""`。
     */
    fun updateEditorAvatar(avatar: String?) {
        _uiState.update { state ->
            val editor = state.editor ?: return@update state
            if (editor.saving || editor.isCreate) return@update state
            if (avatar != null &&
                (!AvatarDataUrl.isDataImageUrl(avatar) || !ProfileRules.isWithinAvatarLimit(avatar))
            ) {
                return@update state.copy(
                    editor = editor.copy(error = uiText(R.string.profile_error_invalid_avatar)),
                )
            }
            state.copy(editor = editor.copy(avatar = avatar, error = null))
        }
    }

    fun dismissEditor() {
        val editor = _uiState.value.editor ?: return
        if (editor.saving) return
        _uiState.update { it.copy(editor = null) }
    }

    /** 保存新建/编辑：先本地校验，再调用 `createAgent` / `updateAgent`。 */
    fun saveEditor() {
        val editor = _uiState.value.editor ?: return
        if (editor.saving) return
        val nameError = AgentInputRules.validateName(editor.name)
        if (nameError != null) {
            _uiState.update { state ->
                val current = state.editor ?: editor
                state.copy(editor = current.copy(nameError = nameError, error = null))
            }
            return
        }
        when (editor.mode) {
            AgentEditorMode.CREATE -> createAgent(editor)
            AgentEditorMode.EDIT -> updateAgent(editor)
        }
    }

    private fun createAgent(editor: AgentEditorState) {
        _uiState.update {
            it.copy(editor = editor.copy(saving = true, nameError = null, error = null))
        }
        workScope.launch {
            try {
                val created = podCore.createAgent(
                    name = editor.name.trim(),
                    visibility = AgentInputRules.PRIVATE_VISIBILITY,
                )
                _uiState.update { state ->
                    state.copy(
                        load = ContactsLoadState.Content(
                            agents = state.agents + created,
                            groups = state.groups,
                        ),
                        editor = null,
                    )
                }
            } catch (e: CoreException) {
                failEditor(e)
            }
        }
    }

    private fun updateAgent(editor: AgentEditorState) {
        val agentId = editor.agentId
        if (agentId == null) {
            _uiState.update { it.copy(editor = null) }
            return
        }
        _uiState.update {
            it.copy(editor = editor.copy(saving = true, nameError = null, error = null))
        }
        workScope.launch {
            try {
                val avatarArg = when {
                    editor.avatar == editor.originalAvatar -> null
                    editor.avatar == null -> ""
                    else -> editor.avatar
                }
                val updated = podCore.updateAgent(
                    agentId = agentId,
                    name = editor.name.trim(),
                    avatar = avatarArg,
                    visibility = null,
                )
                _uiState.update { state ->
                    val agents = state.agents.map { agent ->
                        if (agent.agentId == updated.agentId) updated else agent
                    }
                    state.copy(
                        load = ContactsLoadState.Content(agents = agents, groups = state.groups),
                        editor = null,
                    )
                }
            } catch (e: CoreException) {
                failEditor(e)
            }
        }
    }

    private fun failEditor(failure: CoreException) {
        val message = failure.failure.toContactsMessage()
            ?: uiText(R.string.contacts_error_cancelled)
        _uiState.update { state ->
            val editor = state.editor
                ?: AgentEditorState(mode = AgentEditorMode.CREATE)
            state.copy(editor = editor.copy(saving = false, error = message))
        }
    }

    // -----------------------------------------------------------------
    // 删除联系人（仅删当前选择的联系人；不解绑桥接、不删会话/历史消息）
    // -----------------------------------------------------------------

    /**
     * 请求删除联系人：只打开普通二次确认，不调用 core。
     *
     * 只接受当前列表里的联系人；不传数字确认码，也不触发任何桥接/会话操作。
     */
    fun requestDelete(agent: AgentSummary) {
        val state = _uiState.value
        if (state.deleting) return
        val target = state.agents.firstOrNull { it.agentId == agent.agentId } ?: return
        _uiState.update {
            it.copy(deleteCandidate = target, banner = null, notice = null)
        }
    }

    /** 取消删除确认：不调用 core，联系人仍在列表中；编辑弹窗保持原状。 */
    fun dismissDelete() {
        if (_uiState.value.deleting) return
        _uiState.update { it.copy(deleteCandidate = null) }
    }

    /**
     * 确认删除联系人：调用 `deleteAgent(agentId)`。
     *
     * - 成功：仅从本地列表移除该联系人并关闭编辑/确认弹窗，展示一次性成功提示；
     *   不主动刷新会话/联系人，也不触碰历史消息（core 只软删 agent，会话与消息保持不变）；
     * - 失败：保留列表，关闭确认与编辑弹窗，用 [ContactsUiState.banner] 展示映射后的错误文案；
     * - 进行中再次调用直接忽略（UI 同时禁用按钮）。
     */
    fun confirmDelete() {
        val state = _uiState.value
        val target = state.deleteCandidate ?: return
        if (state.deleting) return
        _uiState.update { it.copy(deleting = true, banner = null, notice = null) }
        workScope.launch {
            try {
                podCore.deleteAgent(target.agentId)
                _uiState.update { current ->
                    val content = current.load
                    current.copy(
                        load = if (content is ContactsLoadState.Content) {
                            ContactsLoadState.Content(
                                agents = content.agents.filterNot { it.agentId == target.agentId },
                                groups = content.groups,
                            )
                        } else {
                            content
                        },
                        editor = current.editor?.takeIf { it.agentId != target.agentId },
                        deleteCandidate = null,
                        deleting = false,
                        notice = uiText(R.string.contacts_notice_deleted, target.name),
                    )
                }
            } catch (e: CoreException) {
                val message = e.failure.toContactsMessage()
                    ?: uiText(R.string.contacts_error_cancelled)
                _uiState.update { current ->
                    current.copy(
                        editor = null,
                        deleteCandidate = null,
                        deleting = false,
                        banner = message,
                    )
                }
            }
        }
    }

    /** 关闭成功/提示横幅（如「已删除联系人：X」）。 */
    fun dismissNotice() {
        _uiState.update { it.copy(notice = null) }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(banner = null) }
    }

    companion object {
        /** 输入框允许的最大长度（超出 32 后仍可编辑，保存时给出校验错误）。 */
        private const val MAX_EDITOR_INPUT_CHARS = 64

        /** 供 `viewModel(factory = ...)` 使用；只接收调用方注入的 `AppContainer.podCore`。 */
        fun factory(podCore: PodCoreClient): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(ContactsViewModel::class.java)) {
                        "Unknown ViewModel class: ${modelClass.name}"
                    }
                    return ContactsViewModel(podCore) as T
                }
            }
    }
}
