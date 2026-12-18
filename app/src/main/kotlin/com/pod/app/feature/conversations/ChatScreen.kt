package com.pod.app.feature.conversations

import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pod.app.ui.accessibility.podAccessibilityRoot
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.R
import com.pod.app.bridge.PodCoreClient
import com.pod.app.feature.attachments.AttachmentFileAction
import com.pod.app.feature.attachments.AttachmentFileActionsDialog
import com.pod.app.feature.attachments.AttachmentPaths
import com.pod.app.feature.attachments.AttachmentReaderOverlay
import com.pod.app.feature.attachments.AttachmentRowCallbacks
import com.pod.app.feature.attachments.AttachmentViewerOverlay
import com.pod.app.feature.attachments.AttachmentViewModel
import com.pod.app.perf.PerfTrace
import com.pod.app.perf.rememberFirstDrawPerfModifier
import com.pod.app.platform.AppPrefs
import com.pod.app.platform.attachments.AndroidAttachmentExporter
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSizes
import com.pod.app.ui.theme.PodSpacing
import kotlinx.coroutines.flow.distinctUntilChanged

/** 距列表「顶部」（`reverseLayout` 下的列表尾部）不足多少项时触发历史分页。 */
private const val LOAD_OLDER_THRESHOLD = 3

/**
 * 顶栏溢出按钮的「更多」图标（自绘竖向三点）：项目没有 material-icons 依赖，
 * 不能用 Icons.Default.MoreVert，也不为此新增依赖（与 PodSystemScreen 的自绘图标一致）。
 */
private val ChatMoreIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "ChatMore",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            for (centerY in floatArrayOf(5f, 12f, 19f)) {
                moveTo(10f, centerY)
                arcToRelative(2f, 2f, 0f, false, true, 4f, 0f)
                arcToRelative(2f, 2f, 0f, false, true, -4f, 0f)
                close()
            }
        }
    }.build()
}

/**
 * 聊天页：消息列表（`reverseLayout` + 稳定 key）+ 输入框 + 顶栏。
 *
 * @param conversationId 会话 id（导航层从路由参数取）。
 * @param client 进程级 core 客户端（**必须已 `start()`**；由 `AppContainer.podCore` 注入）。
 * @param onBack 返回上一页（顶栏返回按钮）。
 * @param onHidden 隐藏会话成功：宿主关闭聊天覆盖层并回到会话列表 tab。
 *
 * 实现要点（`docs/pod-app-android/02-UI与页面.md` §3）：
 * - `LazyColumn(reverseLayout = true)`：新消息在下；数据升序存放、渲染时反向，稳定 key =
 *   [com.pod.app.bridge.Message.listKey]，因此**新消息/历史前插都不会产生重复 key 或错行**；
 * - 滚到顶部 → `messagesBefore(beforeSeq = 窗口 headSeq)`，`hasMore=false` 停止；
 * - 订阅事件：`MessageAppended/Updated`、`ConversationChanged`、`ReadUpdated`、`TypingChanged`、
 *   `ConnectionChanged` 全部在 [ChatViewModel] 里处理，Compose 不直接调 core；
 * - 输入框：多行、IME Send/回车发送（Shift+Enter 换行）、`imePadding` 贴键盘、发送后保持焦点；
 * - 页面 RESUMED 时进入即已读，离开 RESUMED 不再自动已读。
 *
 * 注意（insets）：聊天页现在是 `MainShell` 的全屏覆盖层，宿主用 `safeDrawingPadding()` 统一
 * 处理状态栏/导航栏/IME；根布局仍保留 `imePadding()` 作为兜底（insets 已消费时不会重复叠加）。
 * 如果以后改成 Scaffold/NavHost 内的普通页面，需要按宿主的 padding 约定重新核对。
 */
@Composable
fun ChatScreen(
    conversationId: String,
    client: PodCoreClient,
    appPrefs: AppPrefs,
    onBack: () -> Unit,
    onHidden: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // client 由导航层从 AppContainer 注入；ViewModel 按会话隔离并随返回栈清理。
    val viewModel: ChatViewModel = viewModel(key = "chat:$conversationId") {
        ChatViewModel(conversationId = conversationId, client = client)
    }
    // 附件（ATT-1）：独立 AttachmentViewModel，与 ChatViewModel 共用 ChatOverlay 的 per-conversation
    // ViewModelStoreOwner（关闭聊天一起清）；缓存目录与 core `attachments_cache_dir`/wipe 一致：
    // `<filesDir>/cache/attachments`；Android 平台助手（MediaStore/FileProvider）在这里注入。
    val appContext = LocalContext.current.applicationContext
    val attachmentViewModel: AttachmentViewModel = viewModel(key = "attachments:$conversationId") {
        AttachmentViewModel(
            client = client,
            cacheDir = AttachmentPaths.cacheDir(appContext.filesDir),
            exporter = AndroidAttachmentExporter(appContext),
            downloadTreeUri = { appPrefs.attachmentDownloadTreeUri.value },
        )
    }
    ChatScreenContent(
        viewModel = viewModel,
        attachmentViewModel = attachmentViewModel,
        onBack = onBack,
        onHidden = onHidden,
        modifier = modifier,
    )
}

@Composable
private fun ChatScreenContent(
    viewModel: ChatViewModel,
    attachmentViewModel: AttachmentViewModel,
    onBack: () -> Unit,
    onHidden: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // 隐藏成功：state.hidden 是一次性导航信号，通知宿主关闭覆盖层并回到会话列表 tab。
    LaunchedEffect(state.hidden) {
        if (state.hidden) onHidden()
    }
    val attachmentState = attachmentViewModel.state.collectAsStateWithLifecycle()
    // 清空聊天成功（clearRevision 单调递增）：同步取消附件传输并清掉 files/reader/viewer/fileActions 等旧状态。
    LaunchedEffect(state.clearRevision) {
        if (state.clearRevision > 0L) attachmentViewModel.onConversationCleared()
    }
    // 只在查看器/动作弹窗/notice 变化时重组聊天内容；下载/解码进度由附件卡片自己读取 attachmentState，
    // 避免一次下载状态变化触发整个消息列表重组。
    val viewer by remember(attachmentState) { derivedStateOf { attachmentState.value.viewer } }
    val readerAttachment by remember(attachmentState) { derivedStateOf { attachmentState.value.reader?.attachment } }
    val fileActions by remember(attachmentState) { derivedStateOf { attachmentState.value.fileActions } }
    val attachmentNotice by remember(attachmentState) { derivedStateOf { attachmentState.value.notice } }
    val listState = rememberLazyListState()
    val darkTheme = isSystemInDarkTheme()
    // 草稿只在 UI 侧保存（rememberSaveable），不进 core / UiState。
    var draft by rememberSaveable(viewModel) { mutableStateOf("") }
    // 附件卡片状态/回调对象在聊天页重组间保持稳定（state 为 Compose State，读取发生在卡片内部）。
    val attachmentCallbacks = remember(attachmentViewModel, attachmentState) {
        AttachmentRowCallbacks(
            state = attachmentState,
            onClick = attachmentViewModel::onAttachmentClick,
            onPreviewClick = attachmentViewModel::onAttachmentPreviewClick,
            onRetry = attachmentViewModel::onRetryDownload,
            onVisible = attachmentViewModel::onAttachmentVisible,
            onDecodeFailed = attachmentViewModel::onImageDecodeFailed,
            onCancelDownload = attachmentViewModel::onCancelDownload,
        )
    }

    // RESUMED 才自动已读；后台收到消息不标记已读。
    LifecycleResumeEffect(viewModel) {
        viewModel.onScreenResumed()
        onPauseOrDispose { viewModel.onScreenPaused() }
    }

    // 滚到顶部加载更早：reverseLayout 下「顶部」= 列表尾部。
    LaunchedEffect(viewModel, listState) {
        snapshotFlow {
            val layout = listState.layoutInfo
            val lastVisibleIndex = layout.visibleItemsInfo.lastOrNull()?.index ?: -1
            lastVisibleIndex >= layout.totalItemsCount - LOAD_OLDER_THRESHOLD
        }.distinctUntilChanged().collect { nearTop ->
            if (nearTop) viewModel.loadOlder()
        }
    }

    /**
     * 新消息：已在底部则贴底；不在底部时依赖 `LazyListState` 的 key 锚定保持当前可见项，
     * 不强行滚动（避免「看历史被拉回底部」）。
     */
    val newestKey = state.messages.lastOrNull()?.listKey
    var lastSeenNewestKey by remember(viewModel) { mutableStateOf<String?>(null) }
    LaunchedEffect(newestKey) {
        if (newestKey == null) return@LaunchedEffect
        val isFirstPage = lastSeenNewestKey == null
        val atBottom = listState.firstVisibleItemIndex == 0
        lastSeenNewestKey = newestKey
        if (isFirstPage || atBottom) listState.scrollToItem(0)
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize().imePadding()) {
            ChatTopBar(
                state = state,
                onBack = onBack,
                onMenuAction = viewModel::onMenuAction,
            )
            state.notice?.let { notice ->
                NoticeBanner(message = notice.message.asString(), onDismiss = viewModel::dismissNotice)
            }
            // 查看器打开时附件 notice 显示在查看器内部（否则会被全屏覆盖层挡住）；
            // 关闭查看器后仍未消费的 notice 在这里继续显示。
            if (viewer == null && readerAttachment == null) {
                attachmentNotice?.let { notice ->
                    NoticeBanner(
                        message = notice.asString(),
                        onDismiss = attachmentViewModel::dismissNotice,
                    )
                }
            }
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                when (state.phase) {
                    ChatPhase.LOADING -> LoadingBlock()
                    ChatPhase.ERROR -> ErrorBlock(
                        error = state.error,
                        onRetry = viewModel::retryInitial,
                        modifier = Modifier.fillMaxSize(),
                    )
                    ChatPhase.EMPTY -> StatusMessageBlock(
                        title = stringResource(R.string.chat_empty_title),
                        hint = stringResource(R.string.chat_empty_hint),
                    )
                    ChatPhase.CONTENT -> Box(
                        // debug 探针：点击会话 → 首条内容真正开始绘制的耗时（release 为空操作）。
                        modifier = rememberFirstDrawPerfModifier(
                            operation = PerfTrace.OP_CHAT,
                            key = "chat:${state.conversationId}",
                            detail = state.conversationId,
                        ).fillMaxSize(),
                    ) {
                        ChatMessageList(
                            state = state,
                            listState = listState,
                            darkTheme = darkTheme,
                            onRetrySend = viewModel::retry,
                            attachmentCallbacks = attachmentCallbacks,
                        )
                    }
                }
            }
            if (state.readOnly) {
                ChatReadOnlyFooter()
            } else {
                ChatComposer(
                    draft = draft,
                    onDraftChange = { text ->
                        draft = text
                        viewModel.onDraftChanged(text)
                    },
                    onSend = {
                        val text = draft
                        draft = ""
                        viewModel.send(text)
                    },
                )
            }
        }
        // 图片全屏查看器：盖在顶栏/消息列表/输入框之上；BackHandler 在查看器内注册（先于 MainShell 的返回）。
        viewer?.let { currentViewer ->
            AttachmentViewerOverlay(
                viewer = currentViewer,
                attachmentState = attachmentState,
                notice = attachmentNotice,
                onClose = attachmentViewModel::onCloseViewer,
                onRetry = attachmentViewModel::onRetryDownload,
                onSave = attachmentViewModel::onSaveViewerImage,
                onShare = attachmentViewModel::onShareViewerImage,
                onDecodeFailed = attachmentViewModel::onImageDecodeFailed,
                onDismissNotice = attachmentViewModel::dismissNotice,
            )
        }
        // 文本附件全屏阅读器：盖在聊天页上；reader 只挂当前打开的这一份，关闭/取消即清空。
        readerAttachment?.let { target ->
            AttachmentReaderOverlay(
                attachment = target,
                attachmentState = attachmentState,
                onClose = attachmentViewModel::onCloseReader,
            )
        }
        // 非图片附件就绪后的动作弹窗（用其他应用打开 / 分享 / 取消）。
        fileActions?.let { target ->
            AttachmentFileActionsDialog(
                attachment = target,
                onOpen = { attachmentViewModel.onFileAction(AttachmentFileAction.OPEN) },
                onShare = { attachmentViewModel.onFileAction(AttachmentFileAction.SHARE) },
                onSave = attachmentViewModel::onSaveFile,
                onDismiss = attachmentViewModel::dismissFileActions,
            )
        }
        // 「清空聊天记录？」普通二次确认（CLEARING 时按钮禁用防重复提交）。
        when (state.clearDialog) {
            ChatClearDialogState.NONE -> Unit
            ChatClearDialogState.CONFIRM,
            ChatClearDialogState.CLEARING,
            -> ChatClearMessagesDialog(
                clearing = state.clearDialog == ChatClearDialogState.CLEARING,
                onDismiss = viewModel::dismissClearDialog,
                onConfirm = viewModel::confirmClearMessages,
            )
        }
    }
}

@Composable
private fun ChatReadOnlyFooter() {
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = PodSpacing.x1) {
        Text(
            text = stringResource(R.string.chat_read_only_deleted_contact),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PodSpacing.x16, vertical = PodSpacing.x12),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ChatTopBar(
    state: ChatUiState,
    onBack: () -> Unit,
    onMenuAction: (ChatMenuAction) -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = PodSpacing.x1) {
        val titleText = if (state.title.isBlank()) {
            stringResource(R.string.conversations_title)
        } else {
            state.title
        }
        val typing = state.peerTyping
        val statusText = if (typing != null) {
            val name = if (typing.displayName.isBlank()) {
                stringResource(R.string.chat_sender_fallback_account)
            } else {
                typing.displayName
            }
            stringResource(R.string.chat_typing_indicator, name)
        } else {
            UiText.connectionLabel(state.connectionPhase).asString()
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = PodSizes.topBarMinHeight)
                .padding(start = PodSpacing.x4, end = PodSpacing.x12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.chat_action_back)) }
            Column(Modifier.weight(1f).padding(horizontal = PodSpacing.x4)) {
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    enabled = state.menuActionsEnabled,
                    modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                ) {
                    Icon(
                        imageVector = ChatMoreIcon,
                        contentDescription = stringResource(R.string.chat_action_more),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_menu_hide_conversation)) },
                        onClick = {
                            menuExpanded = false
                            onMenuAction(ChatMenuAction.HIDE_CONVERSATION)
                        },
                        enabled = state.menuActionsEnabled,
                        modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_menu_clear_messages)) },
                        onClick = {
                            menuExpanded = false
                            onMenuAction(ChatMenuAction.CLEAR_MESSAGES)
                        },
                        // 无本地消息时「清空聊天记录」置灰（隐藏/清空在途时也禁用）。
                        enabled = state.canClearMessages,
                        modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatClearMessagesDialog(
    clearing: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        // 清空在途时忽略返回/点外关闭，避免状态与请求错位。
        onDismissRequest = { if (!clearing) onDismiss() },
        title = { Text(stringResource(R.string.chat_clear_dialog_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.chat_clear_dialog_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(PodSpacing.x8))
                Text(
                    text = stringResource(R.string.chat_clear_dialog_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !clearing,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.CHAT_CLEAR_CONFIRM),
            ) {
                Text(stringResource(R.string.chat_clear_dialog_confirm))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !clearing,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.CHAT_CLEAR_CANCEL),
            ) {
                Text(stringResource(R.string.chat_clear_dialog_cancel))
            }
        },
    )
}

@Composable
private fun ChatMessageList(
    state: ChatUiState,
    listState: LazyListState,
    darkTheme: Boolean,
    onRetrySend: (String) -> Unit,
    attachmentCallbacks: AttachmentRowCallbacks?,
) {
    // 升序存放、反向渲染：index 0 = 最新消息（reverseLayout 下贴底）。
    val displayMessages = remember(state.messages) { state.messages.asReversed() }
    LazyColumn(
        state = listState,
        reverseLayout = true,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = PodSpacing.x12, vertical = PodSpacing.x12),
        verticalArrangement = Arrangement.spacedBy(PodSpacing.x6),
    ) {
        items(items = displayMessages, key = { message -> message.listKey }) { message ->
            ChatMessageRow(
                message = message,
                darkTheme = darkTheme,
                onRetry = onRetrySend,
                modifier = Modifier.testTag(SemanticIds.message(message.listKey)),
                attachmentCallbacks = attachmentCallbacks,
            )
        }
        if (state.loadingOlder) {
            item(key = "chat:loading-older") { LoadingOlderRow() }
        }
        if (!state.hasMore && state.messages.isNotEmpty()) {
            item(key = "chat:history-start") {
                Text(
                    text = stringResource(R.string.chat_history_start),
                    modifier = Modifier.fillMaxWidth().padding(vertical = PodSpacing.x8),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun LoadingOlderRow() {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = PodSpacing.x8),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(PodSizes.iconSmall), strokeWidth = PodSpacing.x2)
        Spacer(Modifier.width(PodSpacing.x8))
        Text(
            text = stringResource(R.string.chat_loading_older),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
