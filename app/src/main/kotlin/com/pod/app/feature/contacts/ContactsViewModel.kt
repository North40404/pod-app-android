package com.pod.app.feature.contacts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.pod.app.R
import com.pod.app.bridge.AgentSummary
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.PodCoreClient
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

    init {
        refresh()
    }

    // -----------------------------------------------------------------
    // 列表
    // -----------------------------------------------------------------

    /** 加载/刷新 agent 列表；刷新失败时保留旧列表并用横幅提示。 */
    fun refresh() {
        if (_uiState.value.refreshing) return
        val hasContent = _uiState.value.load is ContactsLoadState.Content
        _uiState.update { state ->
            state.copy(
                load = if (hasContent) state.load else ContactsLoadState.Loading,
                refreshing = true,
                banner = null,
            )
        }
        workScope.launch {
            try {
                val agents = podCore.agents()
                _uiState.update { state ->
                    state.copy(load = ContactsLoadState.Content(agents), refreshing = false)
                }
            } catch (e: CoreException) {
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
            }
        }
    }

    /** 打开某 agent 的 `dm_agent` 会话：本地已有直接复用，否则由 core 创建。 */
    fun openConversation(agentId: String) {
        if (_uiState.value.openingAgentId != null) return
        _uiState.update { it.copy(openingAgentId = agentId, banner = null) }
        workScope.launch {
            try {
                val conversationId = podCore.ensureDmAgentConversation(agentId)
                // 与桌面 worker 的 open_agent_conversation 对齐：从联系人再次打开隐藏会话时恢复显示。
                podCore.unhideConversation(conversationId)
                _uiState.update { it.copy(openingAgentId = null) }
                _events.trySend(ContactsEvent.OpenConversation(conversationId))
            } catch (e: CoreException) {
                _uiState.update {
                    it.copy(openingAgentId = null, banner = e.failure.toContactsMessage())
                }
            }
        }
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
                        load = ContactsLoadState.Content(state.agents + created),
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
                val updated = podCore.updateAgent(
                    agentId = agentId,
                    name = editor.name.trim(),
                    visibility = null,
                )
                _uiState.update { state ->
                    val agents = state.agents.map { agent ->
                        if (agent.agentId == updated.agentId) updated else agent
                    }
                    state.copy(load = ContactsLoadState.Content(agents), editor = null)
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
                                content.agents.filterNot { it.agentId == target.agentId },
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
