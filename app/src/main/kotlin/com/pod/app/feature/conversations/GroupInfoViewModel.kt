package com.pod.app.feature.conversations

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pod.app.R
import com.pod.app.bridge.AgentSummary
import com.pod.app.bridge.ConversationMember
import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.GroupSettingsPatch
import com.pod.app.bridge.MemberKind
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.ui.text.uiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 群聊信息页状态机（独立全屏子页）：读取 Conversation.members/settings 单一来源，
 * 提供 owner 改名/邀请/移除/开关/解散；权限最终由 server 判定。
 */
class GroupInfoViewModel(
    private val conversationId: String,
    private val client: PodCoreClient,
    private val externalScope: CoroutineScope? = null,
) : ViewModel() {

    private val scope: CoroutineScope get() = externalScope ?: viewModelScope

    private val _state = MutableStateFlow(GroupInfoUiState(conversationId = conversationId))
    val state: StateFlow<GroupInfoUiState> = _state.asStateFlow()

    private var loadJob: Job? = null

    init {
        observeEvents()
        load()
    }

    /** 加载/重试群摘要 + 自己的 agents（本地快照，不联网）。 */
    fun retry() {
        load()
    }

    private fun load() {
        loadJob?.cancel()
        _state.update { current ->
            current.copy(
                phase = if (current.summary == null) GroupInfoPhase.LOADING else current.phase,
                loadError = null,
            )
        }
        loadJob = scope.launch {
            try {
                // 含隐藏：联系人页群聊行的常驻齿轮可以直接打开「隐藏但活跃」的群信息，不能再只查
                // conversations() 可见列表（否则会误报群聊不存在/已解散）。已解散群由联系人页
                // active-group 过滤，不依赖本页；群内管理动作仍以 server 为准。
                val summary = client.conversationsIncludingHidden()
                    .firstOrNull { it.conversationId == conversationId }
                if (summary == null || summary.type != ConversationType.GROUP) {
                    // 自己的解散流程中 core 会先隐藏本地会话；不要短暂翻成错误页。
                    if (_state.value.dissolveInFlight || _state.value.dissolved) return@launch
                    _state.update {
                        it.copy(
                            phase = GroupInfoPhase.ERROR,
                            loadError = UiError(
                                message = uiText(R.string.group_info_not_found),
                                code = CoreErrorCodes.GROUP_NOT_FOUND,
                                retryable = false,
                            ),
                        )
                    }
                    return@launch
                }
                val ownAgents = client.agents()
                val accountId = (client.sessionState.value as? SessionState.Authenticated)?.account?.accountId
                _state.update { current ->
                    current.copy(
                        phase = GroupInfoPhase.CONTENT,
                        summary = summary,
                        currentAccountId = accountId,
                        ownAgents = ownAgents,
                        loadError = null,
                    )
                }
            } catch (e: CoreException) {
                if (e.failure is com.pod.app.bridge.CoreFailure.Cancelled) return@launch
                _state.update { current ->
                    current.copy(
                        phase = if (current.summary == null) GroupInfoPhase.ERROR else GroupInfoPhase.CONTENT,
                        loadError = e.failure.toUiError(),
                        // 已有内容时页面不显示 ErrorBlock，用既有 NoticeBanner 提示刷新失败；不丢旧内容。
                        notice = if (current.summary != null) e.failure.toUiError() else current.notice,
                    )
                }
            }
        }
    }

    private fun observeEvents() {
        scope.launch {
            client.events.collect { event ->
                when (event) {
                    is CoreEvent.ConversationChanged -> if (event.conversation.conversationId == conversationId) {
                        _state.update { current ->
                            current.copy(
                                summary = event.conversation,
                                phase = GroupInfoPhase.CONTENT,
                                loadError = null,
                            )
                        }
                    }
                    is CoreEvent.ConversationsChanged -> {
                        // core 群管理成功只发 ConversationsChanged；群列表/成员/设置以此快照重新校准。
                        // 自己解散在途时忽略（core 已隐藏该群，下面会以 dissolved 信号收口）。
                        if (!_state.value.dissolved && !_state.value.dissolveInFlight) load()
                    }
                    // FFI19：群 info 摘要也即时跟上 pin/mute（随后全快照重查校准）。
                    is CoreEvent.ConversationPreferenceChanged -> if (event.conversationId == conversationId) {
                        _state.update { current ->
                            val summary = current.summary ?: return@update current
                            current.copy(summary = summary.copy(pinnedAt = event.pinnedAt, muted = event.muted))
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // 改名
    // -----------------------------------------------------------------

    fun openRenameDialog() {
        val snapshot = _state.value
        if (!snapshot.canManage || snapshot.renameDialog != null) return
        _state.update { it.copy(renameDialog = GroupRenameDialogState(name = snapshot.title)) }
    }

    fun dismissRenameDialog() {
        if (_state.value.renameDialog?.saving == true) return
        _state.update { it.copy(renameDialog = null) }
    }

    fun onRenameInputChange(value: String) {
        _state.update { current ->
            val dialog = current.renameDialog ?: return@update current
            if (dialog.saving) return@update current
            current.copy(renameDialog = dialog.copy(name = value, error = null))
        }
    }

    fun confirmRename() {
        val snapshot = _state.value
        val dialog = snapshot.renameDialog ?: return
        if (!snapshot.canManage || dialog.saving) return
        _state.update { it.copy(renameDialog = dialog.copy(saving = true, error = null)) }
        scope.launch {
            try {
                val updated = client.renameGroup(conversationId, dialog.name)
                _state.update { current ->
                    current.copy(summary = updated, phase = GroupInfoPhase.CONTENT, renameDialog = null)
                }
            } catch (e: CoreException) {
                _state.update { current ->
                    val active = current.renameDialog ?: return@update current
                    current.copy(renameDialog = active.copy(saving = false, error = e.failure.toUiError()))
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // agentInviteEnabled 开关
    // -----------------------------------------------------------------

    fun setAgentInviteEnabled(enabled: Boolean) {
        val snapshot = _state.value
        if (!snapshot.canManage || snapshot.settingsSaving) return
        if (snapshot.agentInviteEnabled == enabled) return
        _state.update { it.copy(settingsSaving = true, notice = null) }
        scope.launch {
            try {
                val settings = client.updateGroupSettings(
                    conversationId,
                    GroupSettingsPatch(agentInviteEnabled = enabled),
                )
                _state.update { current ->
                    current.copy(
                        summary = current.summary?.copy(settings = settings),
                        settingsSaving = false,
                        notice = null,
                    )
                }
            } catch (e: CoreException) {
                _state.update { current ->
                    current.copy(settingsSaving = false, notice = e.failure.toUiError())
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // 邀请我的 agent / 移除 agent
    // -----------------------------------------------------------------

    fun inviteAgent(agentId: String) {
        val snapshot = _state.value
        if (!snapshot.canInviteAgents) return
        if (snapshot.inviteCandidates.none { it.agentId == agentId }) return
        _state.update { it.copy(invitingAgentId = agentId, notice = null) }
        scope.launch {
            try {
                val updated = client.addGroupAgent(conversationId, agentId)
                _state.update { current ->
                    current.copy(
                        summary = updated,
                        invitingAgentId = null,
                        notice = null,
                    )
                }
            } catch (e: CoreException) {
                _state.update { current ->
                    current.copy(invitingAgentId = null, notice = e.failure.toUiError())
                }
            }
        }
    }

    fun requestRemoveMember(member: ConversationMember) {
        val snapshot = _state.value
        if (!GroupChatLogic.canRemoveMember(member, snapshot.canManage)) return
        if (snapshot.removeDialog?.removing == true) return
        _state.update { it.copy(removeDialog = GroupRemoveMemberDialogState(member = member), notice = null) }
    }

    fun dismissRemoveDialog() {
        if (_state.value.removeDialog?.removing == true) return
        _state.update { it.copy(removeDialog = null) }
    }

    fun confirmRemoveMember() {
        val snapshot = _state.value
        val dialog = snapshot.removeDialog ?: return
        if (!snapshot.canManage || dialog.removing) return
        _state.update { it.copy(removeDialog = dialog.copy(removing = true), notice = null) }
        scope.launch {
            try {
                val updated = client.removeGroupMember(
                    conversationId,
                    MemberKind.AGENT.wire,
                    dialog.member.id,
                )
                _state.update { current ->
                    current.copy(summary = updated, removeDialog = null, notice = null)
                }
            } catch (e: CoreException) {
                _state.update { current ->
                    current.copy(removeDialog = null, notice = e.failure.toUiError())
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // 解散群聊（owner）
    // -----------------------------------------------------------------

    fun requestDissolve() {
        val snapshot = _state.value
        if (!snapshot.canManage || snapshot.dissolveInFlight || snapshot.dissolved) return
        _state.update { it.copy(dissolveDialogVisible = true, notice = null) }
    }

    fun dismissDissolveDialog() {
        if (_state.value.dissolveInFlight) return
        _state.update { it.copy(dissolveDialogVisible = false) }
    }

    fun confirmDissolve() {
        val snapshot = _state.value
        if (!snapshot.canManage || snapshot.dissolveInFlight || snapshot.dissolved) return
        if (!snapshot.dissolveDialogVisible) return
        _state.update { it.copy(dissolveInFlight = true, notice = null) }
        scope.launch {
            try {
                client.dissolveGroup(conversationId)
                _state.update { current ->
                    current.copy(
                        dissolveInFlight = false,
                        dissolveDialogVisible = false,
                        dissolved = true,
                    )
                }
            } catch (e: CoreException) {
                _state.update { current ->
                    current.copy(
                        dissolveInFlight = false,
                        dissolveDialogVisible = false,
                        notice = e.failure.toUiError(),
                    )
                }
            }
        }
    }

    fun dismissNotice() {
        _state.update { it.copy(notice = null) }
    }
}
