package com.pod.app.feature.contacts

import com.pod.app.R
import com.pod.app.bridge.AccountInfo
import com.pod.app.bridge.AgentSummary
import com.pod.app.bridge.PodCoreLimits
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText

/**
 * 联系人页加载态：Loading / Content / Error。
 *
 * 空列表用 `Content(emptyList())` 表达（页面渲染空态），不额外增加 Empty 分支，
 * 避免「空」与「刚加载完」两个状态组合出重复分支。
 */
sealed interface ContactsLoadState {
    data object Loading : ContactsLoadState

    data class Content(
        val agents: List<AgentSummary>,
        /** 联系人页「群聊」栏（来自 conversationsIncludingHidden；含隐藏活跃群）。 */
        val groups: List<ContactsGroupRow> = emptyList(),
    ) : ContactsLoadState

    data class Error(val message: UiMessage, val retryable: Boolean) : ContactsLoadState
}

/** 新建/编辑 agent 弹窗模式。 */
enum class AgentEditorMode {
    CREATE,
    EDIT,
}

/**
 * 新建/编辑 agent 弹窗状态。
 *
 * [visibility] 1.0 只允许 [AgentInputRules.PRIVATE_VISIBILITY]（private）；字段保留是为了
 * 后续协议扩展时无需改 UI 结构。
 */
data class AgentEditorState(
    val mode: AgentEditorMode,
    val agentId: String? = null,
    val name: String = "",
    /** 编辑草稿头像；null 表示无头像（若 [originalAvatar] 非 null 则是待清空）。 */
    val avatar: String? = null,
    /** 打开编辑弹窗时的服务端头像基准，用于判断头像是否被修改/清空。 */
    val originalAvatar: String? = null,
    val visibility: String = AgentInputRules.PRIVATE_VISIBILITY,
    val nameError: UiMessage? = null,
    val error: UiMessage? = null,
    val saving: Boolean = false,
) {
    val isCreate: Boolean get() = mode == AgentEditorMode.CREATE

    /** 名称本地校验是否通过（不校验「是否修改」）。 */
    val isNameValid: Boolean get() = nameError == null
}

/**
 * 联系人页 UiState（Screen 只读本状态，不持有业务状态）。
 *
 * @property load 列表加载态（首次 Loading，刷新失败时保留旧 Content + [banner]）。
 * @property refreshing 是否正在刷新（保留旧列表，顶部显示进度）。
 * @property openingAgentId 正在 `ensureDmAgentConversation` 的 agent（行内显示进度）。
 * @property editor 非空时展示新建/编辑弹窗。
 * @property deleteCandidate 非空时展示「删除联系人」二次确认（由编辑弹窗的入口发起；
 *   确认或取消前 [editor] 保留，再次取消可回到编辑弹窗）。
 * @property deleting 正在调用 `deleteAgent`（确认按钮禁用、重复确认忽略）。
 * @property notice 一次性成功提示（如「已删除联系人：X」）；与错误 [banner] 分开，不用错误色。
 * @property banner 可关闭的错误横幅（操作失败文案，已按 CoreFailure.code 映射为本地资源文案）。
 */
data class ContactsUiState(
    /** 当前登录账号（联系人页置顶「昵称（我）」行；未认证时 null）。 */
    val currentAccount: AccountInfo? = null,
    val load: ContactsLoadState = ContactsLoadState.Loading,
    val refreshing: Boolean = false,
    val openingAgentId: String? = null,
    val editor: AgentEditorState? = null,
    val deleteCandidate: AgentSummary? = null,
    val deleting: Boolean = false,
    val notice: UiMessage? = null,
    val banner: UiMessage? = null,
    /** 「我的 agent (N)」可折叠分区是否展开（默认展开；内存状态，刷新不清）。 */
    val agentsExpanded: Boolean = true,
    /** 「群聊 (N)」可折叠分区是否展开（默认展开；内存状态，刷新不清）。 */
    val groupsExpanded: Boolean = true,
    /** 正在打开（必要时先 unhide）的群聊 id；防止重复点击迷路。 */
    val openingGroupId: String? = null,
) {
    val agents: List<AgentSummary>
        get() = (load as? ContactsLoadState.Content)?.agents.orEmpty()

    val groups: List<ContactsGroupRow>
        get() = (load as? ContactsLoadState.Content)?.groups.orEmpty()

    /** 已加载完成且没有任何 agent 也没有任何群聊（两个分区会各自给空态提示）。 */
    val isEmpty: Boolean
        get() = load is ContactsLoadState.Content && agents.isEmpty() && groups.isEmpty()
}

/** 联系人页一次性事件（导航由 Route 处理，ViewModel 不持有 NavController）。 */
sealed interface ContactsEvent {
    /**
     * 已解析出 `dm_agent` / 群聊会话 id（本地已有或新建），交给导航层打开聊天页。
     * [titleHint] = 当前联系人 agent name 或群聊行 title（task-104：聊天页首帧预填真名）。
     */
    data class OpenConversation(
        val conversationId: String,
        val titleHint: String? = null,
    ) : ContactsEvent

    /** 联系人页群聊行常驻齿轮：直达群聊信息全屏页；导航停留联系人，返回回联系人。 */
    data class OpenGroupInfo(val conversationId: String) : ContactsEvent
}

/**
 * agent 名称/可见性的本地校验规则（与 pod-core 保持一致，提交前即时反馈）。
 *
 * 服务端/core 仍会再校验一次；本地校验只为减少一次失败往返。
 */
object AgentInputRules {
    const val MAX_NAME_CHARS: Int = PodCoreLimits.MAX_AGENT_NAME_CHARS

    const val PRIVATE_VISIBILITY: String = PodCoreLimits.DEFAULT_AGENT_VISIBILITY

    /** 返回第一条错误文案（资源见 `strings_contacts.xml`）；`null` 表示通过。 */
    fun validateName(raw: String): UiMessage? {
        val name = raw.trim()
        return when {
            name.isEmpty() -> uiText(R.string.contacts_validation_name_empty)
            name.length > MAX_NAME_CHARS ->
                uiText(R.string.contacts_validation_name_too_long, MAX_NAME_CHARS)
            name.any { it.isISOControl() } ->
                uiText(R.string.contacts_validation_name_control_chars)
            else -> null
        }
    }
}
