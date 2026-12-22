package com.pod.app.feature.conversations

import androidx.activity.compose.BackHandler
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pod.app.R
import com.pod.app.bridge.AgentSummary
import com.pod.app.bridge.ConversationMember
import com.pod.app.bridge.MemberKind
import com.pod.app.bridge.PodCoreClient
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.components.AvatarImage
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSizes
import com.pod.app.ui.theme.PodSpacing

/**
 * 群聊信息页入口：独立全屏子页（由 ChatOverlay 在群聊 `…` → 群聊信息时显示，不是弹窗）。
 * 状态由 [GroupInfoViewModel] 从 core 的 Conversation.members/settings 单一来源读取。
 */
@Composable
internal fun GroupInfoRoute(
    conversationId: String,
    client: PodCoreClient,
    onBack: () -> Unit,
    onDissolved: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewModel: GroupInfoViewModel = viewModel(key = "group_info:$conversationId") {
        GroupInfoViewModel(conversationId = conversationId, client = client)
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    BackHandler(enabled = true, onBack = onBack)
    LaunchedEffect(state.dissolved) {
        if (state.dissolved) onDissolved()
    }
    GroupInfoScreen(
        state = state,
        onBack = onBack,
        onRetry = viewModel::retry,
        onDismissNotice = viewModel::dismissNotice,
        onOpenRename = viewModel::openRenameDialog,
        onRenameNameChange = viewModel::onRenameInputChange,
        onRenameDismiss = viewModel::dismissRenameDialog,
        onRenameConfirm = viewModel::confirmRename,
        onInviteAgent = viewModel::inviteAgent,
        onRequestRemoveMember = viewModel::requestRemoveMember,
        onRemoveDismiss = viewModel::dismissRemoveDialog,
        onRemoveConfirm = viewModel::confirmRemoveMember,
        onAgentInviteEnabledChange = viewModel::setAgentInviteEnabled,
        onRequestDissolve = viewModel::requestDissolve,
        onDissolveDismiss = viewModel::dismissDissolveDialog,
        onDissolveConfirm = viewModel::confirmDissolve,
        modifier = modifier,
    )
}

@Composable
private fun GroupInfoScreen(
    state: GroupInfoUiState,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onDismissNotice: () -> Unit,
    onOpenRename: () -> Unit,
    onRenameNameChange: (String) -> Unit,
    onRenameDismiss: () -> Unit,
    onRenameConfirm: () -> Unit,
    onInviteAgent: (String) -> Unit,
    onRequestRemoveMember: (ConversationMember) -> Unit,
    onRemoveDismiss: () -> Unit,
    onRemoveConfirm: () -> Unit,
    onAgentInviteEnabledChange: (Boolean) -> Unit,
    onRequestDissolve: () -> Unit,
    onDissolveDismiss: () -> Unit,
    onDissolveConfirm: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxSize().testTag(SemanticIds.GROUP_INFO_SCREEN)) {
        Column(modifier = Modifier.fillMaxSize()) {
            GroupInfoTopBar(onBack = onBack)
            state.notice?.let { notice ->
                NoticeBanner(message = notice.message.asString(), onDismiss = onDismissNotice)
            }
            when (state.phase) {
                GroupInfoPhase.LOADING -> LoadingBlock()
                GroupInfoPhase.ERROR -> ErrorBlock(
                    error = state.loadError,
                    onRetry = onRetry,
                    modifier = Modifier.fillMaxSize(),
                )
                GroupInfoPhase.CONTENT -> GroupInfoContent(
                    state = state,
                    onOpenRename = onOpenRename,
                    onInviteAgent = onInviteAgent,
                    onRequestRemoveMember = onRequestRemoveMember,
                    onAgentInviteEnabledChange = onAgentInviteEnabledChange,
                    onRequestDissolve = onRequestDissolve,
                )
            }
        }
        state.renameDialog?.let { dialog ->
            GroupRenameDialog(
                state = dialog,
                onNameChange = onRenameNameChange,
                onDismiss = onRenameDismiss,
                onConfirm = onRenameConfirm,
            )
        }
        state.removeDialog?.let { dialog ->
            GroupRemoveMemberDialog(
                state = dialog,
                onDismiss = onRemoveDismiss,
                onConfirm = onRemoveConfirm,
            )
        }
        if (state.dissolveDialogVisible) {
            GroupDissolveConfirmationDialog(
                dissolving = state.dissolveInFlight,
                onDismiss = onDissolveDismiss,
                onConfirm = onDissolveConfirm,
                confirmTestTag = SemanticIds.GROUP_INFO_DISSOLVE_CONFIRM,
                cancelTestTag = SemanticIds.GROUP_INFO_DISSOLVE_CANCEL,
            )
        }
    }
}

@Composable
private fun GroupInfoTopBar(onBack: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = PodSpacing.x1) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = PodSizes.topBarMinHeight)
                .padding(start = PodSpacing.x4, end = PodSpacing.x12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = onBack,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.GROUP_INFO_BACK),
            ) { Text(stringResource(R.string.group_info_back)) }
            Text(
                text = stringResource(R.string.group_info_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun GroupInfoContent(
    state: GroupInfoUiState,
    onOpenRename: () -> Unit,
    onInviteAgent: (String) -> Unit,
    onRequestRemoveMember: (ConversationMember) -> Unit,
    onAgentInviteEnabledChange: (Boolean) -> Unit,
    onRequestDissolve: () -> Unit,
) {
    val members = state.members
    val limit = state.settings?.maxMembers
    val memberCountText = if (limit != null) {
        stringResource(R.string.group_info_member_count, members.size, limit)
    } else {
        stringResource(R.string.group_info_member_count_unknown_limit, members.size)
    }
    val inviteCandidates = state.inviteCandidates
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = PodSpacing.x32),
    ) {
        item(key = "group-info:header") {
            Column(modifier = Modifier.fillMaxWidth().padding(start = PodSpacing.x20, end = PodSpacing.x20, top = PodSpacing.x16)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = state.title.ifBlank { stringResource(R.string.group_info_title) },
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag(SemanticIds.GROUP_INFO_TITLE),
                        )
                        Spacer(Modifier.height(PodSpacing.x4))
                        Text(
                            text = memberCountText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag(SemanticIds.GROUP_INFO_MEMBER_COUNT),
                        )
                    }
                    if (state.canManage) {
                        TextButton(
                            onClick = onOpenRename,
                            modifier = Modifier.heightIn(min = PodSizes.minTouchTarget)
                                .testTag(SemanticIds.GROUP_INFO_RENAME_OPEN),
                        ) { Text(stringResource(R.string.group_info_rename_action)) }
                    }
                }
                Spacer(Modifier.height(PodSpacing.x12))
                GroupSectionTitle(stringResource(R.string.group_info_members_section))
            }
        }
        items(items = members, key = { member -> "member:${member.kind.wire}:${member.id}" }) { member ->
            GroupMemberRow(
                member = member,
                currentAccountId = state.currentAccountId,
                canRemove = GroupChatLogic.canRemoveMember(member, state.canManage),
                onRemove = { onRequestRemoveMember(member) },
            )
        }
        if (state.showReadOnlyHint) {
            item(key = "group-info:read-only-hint") {
                Text(
                    text = stringResource(R.string.group_info_read_only_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(SemanticIds.GROUP_INFO_READ_ONLY)
                        .padding(start = PodSpacing.x20, end = PodSpacing.x20, top = PodSpacing.x16, bottom = PodSpacing.x8),
                )
            }
        }
        if (state.canManage) {
            item(key = "group-info:invite") {
                Column(modifier = Modifier.fillMaxWidth().padding(start = PodSpacing.x20, end = PodSpacing.x20, top = PodSpacing.x20)) {
                    GroupSectionTitle(stringResource(R.string.group_info_invite_section))
                    Spacer(Modifier.height(PodSpacing.x2))
                    Text(
                        text = stringResource(R.string.group_info_invite_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!state.agentInviteEnabled) {
                        Spacer(Modifier.height(PodSpacing.x6))
                        Text(
                            text = stringResource(R.string.group_info_invite_disabled),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (inviteCandidates.isEmpty()) {
                        Spacer(Modifier.height(PodSpacing.x8))
                        Text(
                            text = stringResource(R.string.group_info_invite_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            items(items = inviteCandidates, key = { agent -> "invite:${agent.agentId}" }) { agent ->
                GroupInviteCandidateRow(
                    agent = agent,
                    inviting = state.invitingAgentId == agent.agentId,
                    enabled = state.canInviteAgents,
                    onInvite = { onInviteAgent(agent.agentId) },
                )
            }
            item(key = "group-info:settings") {
                Column(modifier = Modifier.fillMaxWidth().padding(start = PodSpacing.x20, end = PodSpacing.x20, top = PodSpacing.x20)) {
                    GroupSectionTitle(stringResource(R.string.group_info_settings_section))
                    Spacer(Modifier.height(PodSpacing.x4))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.group_info_agent_invite_setting),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(Modifier.height(PodSpacing.x2))
                            Text(
                                text = stringResource(R.string.group_info_agent_invite_setting_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(PodSpacing.x12))
                        Switch(
                            checked = state.agentInviteEnabled,
                            onCheckedChange = onAgentInviteEnabledChange,
                            enabled = !state.settingsSaving,
                            modifier = Modifier.heightIn(min = PodSizes.minTouchTarget)
                                .testTag(SemanticIds.GROUP_INFO_INVITE_SWITCH),
                        )
                    }
                }
            }
            item(key = "group-info:dissolve") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = PodSpacing.x20, end = PodSpacing.x20, top = PodSpacing.x24),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    TextButton(
                        onClick = onRequestDissolve,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.heightIn(min = PodSizes.minTouchTarget)
                            .testTag(SemanticIds.GROUP_INFO_DISSOLVE_OPEN),
                    ) { Text(stringResource(R.string.group_info_dissolve_action)) }
                }
            }
        }
    }
}

@Composable
private fun GroupSectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
private fun GroupMemberRow(
    member: ConversationMember,
    currentAccountId: String?,
    canRemove: Boolean,
    onRemove: () -> Unit,
) {
    val displayName = member.displayName.ifBlank {
        if (member.kind == MemberKind.ACCOUNT) {
            stringResource(R.string.group_info_member_account_fallback)
        } else {
            stringResource(R.string.group_info_member_agent_fallback)
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().testTag(SemanticIds.groupInfoMember(member.id))
            .padding(horizontal = PodSpacing.x20, vertical = PodSpacing.x8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AvatarImage(
            avatar = member.avatar,
            fallbackName = displayName,
            size = PodSizes.avatarMedium,
        )
        Spacer(Modifier.width(PodSpacing.x12))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (GroupChatLogic.isOwnerMember(member)) {
                    Spacer(Modifier.width(PodSpacing.x6))
                    Text(
                        text = stringResource(R.string.group_info_owner_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (member.kind == MemberKind.ACCOUNT && member.id == currentAccountId) {
                    Spacer(Modifier.width(PodSpacing.x6))
                    Text(
                        text = stringResource(R.string.group_info_me_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (canRemove) {
            TextButton(
                onClick = onRemove,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget)
                    .testTag(SemanticIds.groupInfoMemberRemove(member.id)),
            ) { Text(stringResource(R.string.group_info_member_remove)) }
        }
    }
}

@Composable
private fun GroupInviteCandidateRow(
    agent: AgentSummary,
    inviting: Boolean,
    enabled: Boolean,
    onInvite: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = PodSpacing.x20, vertical = PodSpacing.x4),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AvatarImage(
            avatar = agent.avatar,
            fallbackName = agent.name,
            size = PodSizes.avatarSmall,
        )
        Spacer(Modifier.width(PodSpacing.x12))
        Text(
            text = agent.name,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            onClick = onInvite,
            enabled = enabled,
            modifier = Modifier.heightIn(min = PodSizes.minTouchTarget)
                .testTag(SemanticIds.groupInfoInviteAgent(agent.agentId)),
        ) {
            Text(
                stringResource(
                    if (inviting) R.string.group_info_inviting else R.string.group_info_invite_action,
                ),
            )
        }
    }
}
