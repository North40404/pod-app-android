package com.pod.app.feature.contacts

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pod.app.ui.accessibility.podAccessibilityRoot
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.R
import com.pod.app.bridge.AgentAttachState
import com.pod.app.bridge.AgentSummary
import com.pod.app.bridge.PodCoreClient
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSizes
import com.pod.app.ui.theme.PodSpacing

/**
 * 联系人页真实入口（由根导航注入进程级 core 与导航回调）。
 *
 * - ViewModel 通过 [ContactsViewModel.factory] 拿到 `AppContainer.podCore`，不监听生命周期以外的全局单例；
 * - [onOpenConversation] 的入参是 `ensureDmAgentConversation` 返回的 `conversationId`，
 *   导航层负责打开聊天页（本页面不持有 NavController）。
 */
@Composable
fun ContactsRoute(
    podCore: PodCoreClient,
    onOpenConversation: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewModel: ContactsViewModel = viewModel(factory = ContactsViewModel.factory(podCore))
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val currentOnOpenConversation by rememberUpdatedState(onOpenConversation)
    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is ContactsEvent.OpenConversation -> currentOnOpenConversation(event.conversationId)
            }
        }
    }
    ContactsScreenContent(
        state = state,
        onRefresh = viewModel::refresh,
        onOpenAgent = viewModel::openConversation,
        onCreateAgent = viewModel::openCreateDialog,
        onEditAgent = viewModel::openEditDialog,
        onEditorNameChange = viewModel::updateEditorName,
        onEditorDismiss = viewModel::dismissEditor,
        onEditorSave = viewModel::saveEditor,
        onRequestDelete = viewModel::requestDelete,
        onDeleteDismiss = viewModel::dismissDelete,
        onDeleteConfirm = viewModel::confirmDelete,
        onDismissNotice = viewModel::dismissNotice,
        onDismissBanner = viewModel::dismissBanner,
        modifier = modifier,
    )
}

@Composable
private fun ContactsScreenContent(
    state: ContactsUiState,
    onRefresh: () -> Unit,
    onOpenAgent: (String) -> Unit,
    onCreateAgent: () -> Unit,
    onEditAgent: (AgentSummary) -> Unit,
    onEditorNameChange: (String) -> Unit,
    onEditorDismiss: () -> Unit,
    onEditorSave: () -> Unit,
    onRequestDelete: (AgentSummary) -> Unit,
    onDeleteDismiss: () -> Unit,
    onDeleteConfirm: () -> Unit,
    onDismissNotice: () -> Unit,
    onDismissBanner: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = PodSpacing.x20,
                    end = PodSpacing.x12,
                    top = PodSpacing.x12,
                    bottom = PodSpacing.x4,
                ),
        ) {
            Text(
                text = stringResource(R.string.contacts_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (state.refreshing) {
                Spacer(modifier = Modifier.width(PodSpacing.x12))
                CircularProgressIndicator(
                    modifier = Modifier.size(PodSizes.iconMedium),
                    strokeWidth = PodSpacing.x2,
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            TextButton(
                onClick = onRefresh,
                enabled = !state.refreshing,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.CONTACTS_REFRESH),
            ) {
                Text(stringResource(R.string.contacts_action_refresh))
            }
            Spacer(modifier = Modifier.width(PodSpacing.x4))
            Button(
                onClick = onCreateAgent,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.CONTACTS_NEW_AGENT),
            ) {
                Text(stringResource(R.string.contacts_action_new_agent))
            }
        }

        state.banner?.let { message ->
            ErrorBanner(message = message, onDismiss = onDismissBanner)
        }
        state.notice?.let { message ->
            NoticeBanner(message = message, onDismiss = onDismissNotice)
        }

        when (val load = state.load) {
            ContactsLoadState.Loading -> CenteredLoading(
                text = stringResource(R.string.contacts_loading),
            )
            is ContactsLoadState.Error -> CenteredError(
                message = load.message,
                retryable = load.retryable,
                onRetry = onRefresh,
            )
            is ContactsLoadState.Content -> {
                if (load.agents.isEmpty()) {
                    EmptyAgents(onCreateAgent = onCreateAgent, onRefresh = onRefresh)
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            top = PodSpacing.x4,
                            bottom = PodSpacing.x24,
                        ),
                    ) {
                        items(load.agents, key = { it.agentId }) { agent ->
                            AgentRow(
                                agent = agent,
                                opening = state.openingAgentId == agent.agentId,
                                onOpen = { onOpenAgent(agent.agentId) },
                                onEdit = { onEditAgent(agent) },
                            )
                        }
                    }
                }
            }
        }
    }

    val deleteCandidate = state.deleteCandidate
    if (deleteCandidate != null) {
        DeleteContactDialog(
            agent = deleteCandidate,
            deleting = state.deleting,
            onDismiss = onDeleteDismiss,
            onConfirm = onDeleteConfirm,
        )
    } else {
        state.editor?.let { editor ->
            // 删除入口只在编辑已有联系人时提供；确认/取消后仍回到原编辑弹窗。
            val editTarget = if (editor.mode == AgentEditorMode.EDIT) {
                editor.agentId?.let { id -> state.agents.firstOrNull { it.agentId == id } }
            } else {
                null
            }
            AgentEditorDialog(
                editor = editor,
                onNameChange = onEditorNameChange,
                onDismiss = onEditorDismiss,
                onSave = onEditorSave,
                onRequestDelete = editTarget?.let { target -> { onRequestDelete(target) } },
            )
        }
    }
}

@Composable
private fun AgentRow(
    agent: AgentSummary,
    opening: Boolean,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
) {
    // 无底色行，与会话列表 ConversationRow 同一套边距和点击区；不要在外面再套 Material Card
    //（Card 的默认容器色会把整行染成灰底）。
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(SemanticIds.contactRow(agent.agentId))
            .clickable(onClick = onOpen)
            .heightIn(min = PodSpacing.x64)
            .padding(horizontal = PodSpacing.x16, vertical = PodSpacing.x10),
    ) {
        AgentAvatar(agent)
        Spacer(modifier = Modifier.width(PodSpacing.x12))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = agent.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(modifier = Modifier.width(PodSpacing.x8))
                VisibilityBadge(visibility = agent.visibility)
            }
            Spacer(modifier = Modifier.height(PodSpacing.x2))
            Text(
                text = attachStateLabel(agent.attachState),
                style = MaterialTheme.typography.bodySmall,
                color = attachStateColor(agent.attachState),
            )
            if (agent.conversationId == null) {
                Text(
                    text = stringResource(R.string.contacts_agent_no_conversation),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (opening) {
            CircularProgressIndicator(
                modifier = Modifier
                    .padding(horizontal = PodSpacing.x12)
                    .size(PodSizes.iconLarge),
                strokeWidth = PodSpacing.x2,
            )
        } else {
            TextButton(
                onClick = onEdit,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.contactEdit(agent.agentId)),
            ) {
                Text(stringResource(R.string.contacts_action_edit))
            }
        }
    }
}

@Composable
private fun AgentAvatar(agent: AgentSummary) {
    val label = agent.avatar?.takeIf { it.isNotBlank() } ?: agent.name.take(1)
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.size(PodSizes.avatarMedium),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

@Composable
private fun VisibilityBadge(visibility: String) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.padding(start = PodSpacing.x2),
    ) {
        Text(
            text = visibilityLabel(visibility),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(
                horizontal = PodSpacing.x6,
                vertical = PodSpacing.x2,
            ),
        )
    }
}

/** agent 承载状态中文文案（见 [AgentAttachState] 注释）；在 Composable 内解析资源。 */
@Composable
private fun attachStateLabel(state: AgentAttachState): String = when (state) {
    AgentAttachState.ATTACHED_ONLINE -> stringResource(R.string.contacts_attach_online)
    AgentAttachState.ATTACHED_OFFLINE -> stringResource(R.string.contacts_attach_offline)
    AgentAttachState.DETACHED -> stringResource(R.string.contacts_attach_detached)
}

@Composable
private fun attachStateColor(state: AgentAttachState): Color = when (state) {
    AgentAttachState.ATTACHED_ONLINE -> MaterialTheme.colorScheme.primary
    AgentAttachState.ATTACHED_OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant
    AgentAttachState.DETACHED -> MaterialTheme.colorScheme.error
}

/** 可见性展示文案；1.0 只有 private，其余原样兜底（`friends`/`group`/未知值属于协议值，不是文案）。 */
@Composable
private fun visibilityLabel(visibility: String): String = when (visibility) {
    AgentInputRules.PRIVATE_VISIBILITY -> stringResource(R.string.contacts_visibility_private)
    "friends" -> stringResource(R.string.contacts_visibility_friends)
    "group" -> stringResource(R.string.contacts_visibility_group)
    else -> visibility
}

@Composable
private fun ErrorBanner(message: UiMessage, onDismiss: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PodSpacing.x16, vertical = PodSpacing.x4),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(
                start = PodSpacing.x16,
                end = PodSpacing.x8,
                top = PodSpacing.x4,
                bottom = PodSpacing.x4,
            ),
        ) {
            Text(
                text = message.asString(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(stringResource(R.string.contacts_action_dismiss))
            }
        }
    }
}

/** 成功/提示横幅（非错误色，如「已删除联系人：X」）；一次性，可手动关闭。 */
@Composable
private fun NoticeBanner(message: UiMessage, onDismiss: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PodSpacing.x16, vertical = PodSpacing.x4),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(
                start = PodSpacing.x16,
                end = PodSpacing.x8,
                top = PodSpacing.x4,
                bottom = PodSpacing.x4,
            ),
        ) {
            Text(
                text = message.asString(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(stringResource(R.string.contacts_action_dismiss))
            }
        }
    }
}

@Composable
private fun CenteredLoading(text: String) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CenteredError(message: UiMessage, retryable: Boolean, onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = PodSpacing.x24),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = message.asString(),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(PodSpacing.x16))
        if (retryable) {
            Button(
                onClick = onRetry,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(stringResource(R.string.contacts_action_retry))
            }
        }
    }
}

@Composable
private fun EmptyAgents(onCreateAgent: () -> Unit, onRefresh: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = PodSpacing.x24),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.contacts_empty_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(PodSpacing.x8))
        Text(
            text = stringResource(R.string.contacts_empty_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(PodSpacing.x16))
        Button(
            onClick = onCreateAgent,
            modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
        ) {
            Text(stringResource(R.string.contacts_action_new_agent))
        }
        TextButton(
            onClick = onRefresh,
            modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
        ) {
            Text(stringResource(R.string.contacts_action_refresh))
        }
    }
}

@Composable
private fun AgentEditorDialog(
    editor: AgentEditorState,
    onNameChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onRequestDelete: (() -> Unit)? = null,
) {
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (editor.isCreate) {
                        R.string.contacts_editor_title_create
                    } else {
                        R.string.contacts_editor_title_edit
                    },
                ),
            )
        },
        text = {
            Column {
                OutlinedTextField(
                    value = editor.name,
                    onValueChange = onNameChange,
                    label = { Text(stringResource(R.string.contacts_editor_name_label)) },
                    singleLine = true,
                    enabled = !editor.saving,
                    isError = editor.nameError != null,
                    supportingText = {
                        Text(
                            stringResource(
                                R.string.contacts_editor_name_counter,
                                editor.name.trim().length,
                                AgentInputRules.MAX_NAME_CHARS,
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth().testTag(SemanticIds.CONTACTS_EDITOR_INPUT),
                )
                editor.nameError?.let { errorText ->
                    Text(
                        text = errorText.asString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Spacer(modifier = Modifier.height(PodSpacing.x12))
                Text(
                    text = stringResource(R.string.contacts_editor_visibility_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(PodSpacing.x4))
                Text(
                    text = stringResource(R.string.contacts_editor_visibility_private_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                editor.error?.let { errorText ->
                    Spacer(modifier = Modifier.height(PodSpacing.x12))
                    Text(
                        text = errorText.asString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (editor.mode == AgentEditorMode.EDIT && onRequestDelete != null) {
                    Spacer(modifier = Modifier.height(PodSpacing.x16))
                    TextButton(
                        onClick = onRequestDelete,
                        enabled = !editor.saving,
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                        modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.CONTACTS_EDITOR_DELETE),
                    ) {
                        Text(stringResource(R.string.contacts_action_delete))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onSave,
                enabled = !editor.saving,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.CONTACTS_EDITOR_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (editor.saving) {
                            R.string.contacts_action_saving
                        } else {
                            R.string.contacts_action_save
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !editor.saving,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.CONTACTS_EDITOR_CANCEL),
            ) {
                Text(stringResource(R.string.contacts_action_cancel))
            }
        },
    )
}

/**
 * 删除联系人普通二次确认（不输入数字；危险色确认按钮，不默认聚焦）。
 *
 * 文案明确：仅删除此联系人、保留历史消息、不影响桥接（harness）及其它联系人；
 * 不出现「解绑/吊销」动作或暗示。取消后回到编辑弹窗。
 */
@Composable
private fun DeleteContactDialog(
    agent: AgentSummary,
    deleting: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.contacts_delete_dialog_title)) },
        text = {
            Text(
                text = stringResource(R.string.contacts_delete_dialog_message, agent.name),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !deleting,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.CONTACTS_DELETE_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (deleting) {
                            R.string.contacts_action_deleting
                        } else {
                            R.string.contacts_action_delete
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !deleting,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.CONTACTS_DELETE_CANCEL),
            ) {
                Text(stringResource(R.string.contacts_action_cancel))
            }
        },
    )
}
