package com.pod.app.feature.conversations

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.pod.app.R
import com.pod.app.bridge.AgentSummary
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.accessibility.podAccessibilityRoot
import com.pod.app.ui.components.AvatarImage
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSizes
import com.pod.app.ui.theme.PodSpacing

/**
 * 「发起群聊」对话框：群名 + 从自己的 agents 多选（可空）→ createGroup。
 * 只读状态/回调由 ConversationsViewModel 提供；不复制 name/agent 校验规则（除空名禁用提交）。
 */
@Composable
internal fun GroupCreateDialog(
    state: GroupCreateUiState,
    onNameChange: (String) -> Unit,
    onToggleAgent: (String) -> Unit,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
) {
    AlertDialog(
        modifier = Modifier.podAccessibilityRoot().testTag(SemanticIds.GROUP_CREATE_DIALOG),
        onDismissRequest = { if (!state.submitting) onDismiss() },
        title = { Text(stringResource(R.string.group_create_dialog_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = state.name,
                    onValueChange = onNameChange,
                    label = { Text(stringResource(R.string.group_create_name_label)) },
                    placeholder = { Text(stringResource(R.string.group_create_name_hint)) },
                    singleLine = true,
                    enabled = !state.submitting,
                    modifier = Modifier.fillMaxWidth().testTag(SemanticIds.GROUP_CREATE_NAME),
                )
                Spacer(Modifier.height(PodSpacing.x12))
                Text(
                    text = stringResource(R.string.group_create_agents_label),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(PodSpacing.x4))
                when {
                    state.loadingAgents -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = PodSpacing.x8),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(PodSizes.iconSmall),
                            strokeWidth = PodSpacing.x2,
                        )
                        Spacer(Modifier.width(PodSpacing.x8))
                        Text(
                            text = stringResource(R.string.group_create_agents_loading),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    state.ownAgents.isEmpty() -> Text(
                        text = stringResource(R.string.group_create_agents_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = PodSpacing.x4),
                    )
                    else -> Column {
                        state.ownAgents.forEach { agent ->
                            GroupCreateAgentRow(
                                agent = agent,
                                checked = agent.agentId in state.selectedAgentIds,
                                enabled = !state.submitting,
                                onToggle = { onToggleAgent(agent.agentId) },
                            )
                        }
                    }
                }
                state.error?.let { error ->
                    Spacer(Modifier.height(PodSpacing.x8))
                    Text(
                        text = error.message.asString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onSubmit,
                enabled = state.canSubmit,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.GROUP_CREATE_SUBMIT),
            ) {
                Text(
                    stringResource(
                        if (state.submitting) R.string.group_create_submitting else R.string.group_create_submit,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !state.submitting,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.GROUP_CREATE_CANCEL),
            ) {
                Text(stringResource(R.string.group_create_cancel))
            }
        },
    )
}

@Composable
private fun GroupCreateAgentRow(
    agent: AgentSummary,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(SemanticIds.groupCreateAgent(agent.agentId))
            .clickable(enabled = enabled, onClick = onToggle)
            .padding(vertical = PodSpacing.x2),
    ) {
        // 整行 clickable 已处理切换；Checkbox 自身不再挂第二个点击回调，避免嵌套 clickable 双重切换。
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        AvatarImage(
            avatar = agent.avatar,
            fallbackName = agent.name,
            size = PodSizes.avatarSmall,
        )
        Spacer(Modifier.width(PodSpacing.x8))
        Text(
            text = agent.name,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}
