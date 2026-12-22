package com.pod.app.feature.conversations

import com.pod.app.bridge.AgentSummary

/**
 * 会话页「发起群聊」对话框状态（不落第二份会话/成员数据；提交成功以 core 返回的
 * ConversationSummary + ConversationsChanged 为准）。
 */
data class GroupCreateUiState(
    val name: String = "",
    val ownAgents: List<AgentSummary> = emptyList(),
    val selectedAgentIds: Set<String> = emptySet(),
    val loadingAgents: Boolean = true,
    val submitting: Boolean = false,
    val error: UiError? = null,
) {
    /** 服务端仍会校验；这里只做轻量表单提示：名称为空/加载中/提交中不允许提交。 */
    val canSubmit: Boolean get() = name.trim().isNotEmpty() && !submitting && !loadingAgents

    /** 按自己 agents 的稳定顺序（不把 Set 顺序透传到 core 请求）。 */
    val selectedAgentIdsInOrder: List<String>
        get() = ownAgents.map { it.agentId }.filter { it in selectedAgentIds }
}
