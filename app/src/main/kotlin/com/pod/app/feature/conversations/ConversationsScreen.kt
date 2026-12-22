package com.pod.app.feature.conversations

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.R
import com.pod.app.bridge.ConversationSummary
import com.pod.app.ui.components.AvatarImage
import com.pod.app.bridge.PodCoreClient
import com.pod.app.feature.podsystem.PodSystemAvatar
import com.pod.app.feature.podsystem.PodSystemColors
import com.pod.app.feature.podsystem.PodSystemContract
import com.pod.app.feature.podsystem.PodSystemStore
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSizes
import com.pod.app.ui.theme.PodSpacing

/**
 * 会话列表页。
 *
 * - 行：头像、标题、最后消息预览、时间、未读角标；
 * - 下拉刷新 / 顶栏刷新：**先查本地快照** `conversations()`（core 负责同步，不在这里联网）；
 * - 空态、首屏错误（可重试）、刷新失败（横幅不遮挡内容）；
 * - 点击行回调 [onOpenConversation] 带 `conversation.title` 作为 titleHint（task-104：聊天页首帧预填真名）。
 *
 * @param client 进程级 core 客户端（**必须已 `start()`**；由 `AppContainer.podCore` 注入）。
 * @param onOpenConversation 打开会话 `(conversationId, titleHint)`；titleHint 来自列表行 ConversationSummary.title。
 * @param podSystem Pod系统 本地状态（生产由 `PodApp` 创建、`MainShell` 传入）；
 *   传入后已认证时列表始终包含本地合成的普通会话行「Pod系统」（蓝色标题 + 专用头像，
 *   不置顶，按普通会话时间参与排序；未读计入标题角标）。不传时保持旧行为。
 */
@Composable
fun ConversationsScreen(
    client: PodCoreClient,
    onOpenConversation: (String, String?) -> Unit,
    modifier: Modifier = Modifier,
    podSystem: PodSystemStore? = null,
) {
    val viewModel: ConversationsViewModel = viewModel(key = "conversations") {
        ConversationsViewModel(client = client, podSystem = podSystem)
    }
    // 一次性建群成功事件：交给导航层打开新群聊（与 Contacts 的 OpenConversation 同模式）。
    val currentOnOpenConversation by rememberUpdatedState(onOpenConversation)
    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is ConversationsEvent.OpenConversation -> currentOnOpenConversation(event.conversationId, event.titleHint)
            }
        }
    }
    ConversationsScreenContent(
        viewModel = viewModel,
        onOpenConversation = onOpenConversation,
        onWarmVisibleConversation = { conversationId ->
            client.hintWarmStartConversation(conversationId)
        },
        modifier = modifier,
    )
}

@Composable
private fun ConversationsScreenContent(
    viewModel: ConversationsViewModel,
    onOpenConversation: (String, String?) -> Unit,
    onWarmVisibleConversation: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    // 当前列表视口里真正可见的会话优先 warm-start；不把 100 个会话一次性按快照顺序当作"可见"。
    LaunchedEffect(viewModel, listState) {
        snapshotFlow {
            if (state.phase != ConversationsPhase.CONTENT) {
                emptyList()
            } else {
                listState.layoutInfo.visibleItemsInfo.mapNotNull { item ->
                    state.conversations.getOrNull(item.index)?.conversationId
                }
            }
        }.distinctUntilChanged().collect { visibleIds ->
            // hint 是 move-to-front：倒序上报使屏幕最上方可见项排在最新（最高优先）。
            visibleIds.asReversed().forEach(onWarmVisibleConversation)
        }
    }
    // 相对时间只在快照变化时重算，避免每帧读系统时钟。
    val nowMs = remember(state.conversations) { System.currentTimeMillis() }

    Column(modifier = modifier.fillMaxSize()) {
        ConversationsHeader(
            totalUnread = state.totalUnread,
            refreshing = state.refreshing,
            onRefresh = viewModel::refresh,
            onCreateGroup = viewModel::openGroupCreateDialog,
        )
        val error = state.error
        if (error != null && state.phase == ConversationsPhase.CONTENT) {
            NoticeBanner(
                message = error.message.asString(),
                onDismiss = viewModel::dismissError,
            )
        }
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = viewModel::refresh,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            when (state.phase) {
                ConversationsPhase.LOADING -> LoadingBlock()
                ConversationsPhase.ERROR -> LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    item(key = "conversations:error") {
                        ErrorBlock(
                            error = state.error,
                            onRetry = viewModel::retry,
                            modifier = Modifier.fillParentMaxSize(),
                        )
                    }
                }
                ConversationsPhase.EMPTY -> LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    item(key = "conversations:empty") {
                        StatusMessageBlock(
                            title = stringResource(R.string.conversations_empty_title),
                            hint = stringResource(R.string.conversations_empty_hint),
                            modifier = Modifier.fillParentMaxSize(),
                            actionLabel = stringResource(R.string.conversations_action_refresh),
                            onAction = viewModel::refresh,
                        )
                    }
                }
                ConversationsPhase.CONTENT -> LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = PodSpacing.x4),
                ) {
                    items(items = state.conversations, key = { it.conversationId }) { conversation ->
                        ConversationRow(
                            conversation = conversation,
                            nowMs = nowMs,
                            onClick = { onOpenConversation(conversation.conversationId, conversation.title) },
                        )
                    }
                }
            }
        }
    }

    state.groupCreate?.let { dialog ->
        GroupCreateDialog(
            state = dialog,
            onNameChange = viewModel::onGroupCreateNameChanged,
            onToggleAgent = viewModel::toggleGroupCreateAgent,
            onDismiss = viewModel::dismissGroupCreateDialog,
            onSubmit = viewModel::submitGroupCreate,
        )
    }
}

@Composable
private fun ConversationsHeader(
    totalUnread: Int,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onCreateGroup: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = PodSpacing.x20,
                end = PodSpacing.x12,
                top = PodSpacing.x12,
                bottom = PodSpacing.x4,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.conversations_title),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        UiText.unreadBadge(totalUnread)?.let { badge ->
            Badge { Text(badge) }
            Spacer(Modifier.width(PodSpacing.x8))
        }
        TextButton(onClick = onRefresh, enabled = !refreshing) {
            Text(
                stringResource(
                    if (refreshing) {
                        R.string.conversations_action_refreshing
                    } else {
                        R.string.conversations_action_refresh
                    },
                ),
            )
        }
        Spacer(Modifier.width(PodSpacing.x4))
        Button(
            onClick = onCreateGroup,
            modifier = Modifier
                .heightIn(min = PodSizes.minTouchTarget)
                .testTag(SemanticIds.CONVERSATIONS_GROUP_CREATE),
        ) {
            Text(stringResource(R.string.conversations_action_group_create))
        }
    }
}

@Composable
private fun ConversationRow(
    conversation: ConversationSummary,
    nowMs: Long,
    onClick: () -> Unit,
) {
    val isPodSystem = PodSystemContract.isPodSystemConversation(conversation.conversationId)
    val title = if (conversation.title.isBlank()) {
        stringResource(R.string.conversations_untitled)
    } else {
        conversation.title
    }
    val preview = conversation.lastPreview?.takeIf { it.isNotBlank() }
    val previewText = if (preview != null) preview else stringResource(R.string.conversations_no_messages)
    val mutedUnread = !isPodSystem && ConversationsLogic.showsMutedUnreadDot(conversation)
    val mutedUnreadDescription = stringResource(R.string.chat_muted_unread_description)
    val timeText = when (val label = ConversationTime.listTime(conversation.lastMessageAt, nowMs)) {
        ListTimeLabel.None -> ""
        is ListTimeLabel.Text -> label.value
        ListTimeLabel.Yesterday -> stringResource(R.string.conversations_time_yesterday)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(SemanticIds.conversationRow(conversation.conversationId))
            .clickable(onClick = onClick)
            .padding(horizontal = PodSpacing.x16, vertical = PodSpacing.x10),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isPodSystem) {
            // Pod系统 专用头像（`R.drawable.pod_system_avatar`，PNG 已圆角；不 tint）。
            PodSystemAvatar(size = PodSizes.avatarLarge)
        } else {
            ConversationAvatar(conversation)
        }
        Spacer(Modifier.width(PodSpacing.x12))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    // 「Pod系统」必须显式用链接蓝（主题 primary 是紫色系，不能直接用）。
                    color = if (isPodSystem) {
                        PodSystemColors.accent()
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!isPodSystem && conversation.pinnedAt != null) {
                    Spacer(Modifier.width(PodSpacing.x4))
                    ConversationPinIcon()
                }
                if (!isPodSystem && conversation.muted) {
                    Spacer(Modifier.width(PodSpacing.x4))
                    ConversationMuteIcon()
                }
                Spacer(Modifier.width(PodSpacing.x8))
                Text(
                    text = timeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.size(PodSpacing.x2))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = previewText,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (mutedUnread) {
                    // Q-ENH-03：muted 行未读 >0 → 灰点无红、无数字；unreadCount/totalUnread 保留。
                    Spacer(Modifier.width(PodSpacing.x8))
                    Box(
                        modifier = Modifier
                            .size(PodSpacing.x8)
                            .background(
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                CircleShape,
                            )
                            .semantics { contentDescription = mutedUnreadDescription },
                    )
                } else {
                    UiText.unreadBadge(conversation.unreadCount)?.let { badge ->
                        Spacer(Modifier.width(PodSpacing.x8))
                        Badge { Text(badge) }
                    }
                }
            }
        }
    }
}

/** 头像：合法 data URL 图片，空/旧 emoji 文本回退会话标题首字。 */
@Composable
private fun ConversationAvatar(conversation: ConversationSummary) {
    AvatarImage(
        avatar = conversation.avatar,
        fallbackName = conversation.title,
        size = PodSizes.avatarLarge,
        containerColor = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    )
}
