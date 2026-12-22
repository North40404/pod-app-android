package com.pod.app.feature.conversations

import android.content.ClipData
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pod.app.ui.accessibility.podAccessibilityRoot
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.R
import com.pod.app.bridge.Message
import com.pod.app.bridge.PodCoreClient
import com.pod.app.feature.attachments.AttachmentFileAction
import com.pod.app.feature.attachments.AttachmentFileActionsDialog
import com.pod.app.feature.attachments.AttachmentPaths
import com.pod.app.feature.attachments.AttachmentReaderOverlay
import com.pod.app.feature.attachments.AttachmentRowCallbacks
import com.pod.app.feature.attachments.AttachmentViewerOverlay
import com.pod.app.feature.attachments.AttachmentViewModel
import com.pod.app.feature.attachments.outgoing.AttachmentUploadStore
import com.pod.app.perf.PerfTrace
import com.pod.app.perf.rememberFirstDrawPerfModifier
import com.pod.app.platform.AppPrefs
import com.pod.app.platform.attachments.AndroidAttachmentExporter
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSizes
import com.pod.app.ui.theme.PodSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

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
 * 「回到底部」下箭头（自绘 ImageVector，不新增 material-icons 依赖）。
 * 24dp viewport；粗茎 + 向下箭头头，跟随 FAB contentColor 着色。
 */
private val ChatScrollBottomIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "ChatScrollBottom",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(11f, 5f)
            lineTo(13f, 5f)
            lineTo(13f, 14.17f)
            lineTo(16.59f, 10.59f)
            lineTo(18f, 12f)
            lineTo(12f, 18f)
            lineTo(6f, 12f)
            lineTo(7.41f, 10.59f)
            lineTo(11f, 14.17f)
            close()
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
 * @param titleHint 打开时来自会话列表 title / 联系人 agent 名的标题预填（仅初始 state；不跨会话泄漏）。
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
    attachmentStore: AttachmentUploadStore,
    onBack: () -> Unit,
    onHidden: () -> Unit,
    onOpenGroupInfo: () -> Unit = {},
    titleHint: String? = null,
    modifier: Modifier = Modifier,
) {
    // client 由导航层从 AppContainer 注入；ViewModel 按会话隔离并随返回栈清理。
    // 待发附件状态在 Activity 级 store（切会话保留；旋转保留；登出/换号清），ChatViewModel 只观察当前会话切片。
    val viewModel: ChatViewModel = viewModel(key = "chat:$conversationId") {
        ChatViewModel(
            conversationId = conversationId,
            client = client,
            attachmentStore = attachmentStore,
            titleHint = titleHint,
        )
    }
    val focusManager = LocalFocusManager.current
    // SAF 多选：OpenMultipleDocuments(*/*)，无需存储权限；URI 只在 Android staging 中读取，不传给 core。
    val attachmentPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) viewModel.addAttachments(uris.map { it.toString() })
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
        onOpenGroupInfo = onOpenGroupInfo,
        onAddAttachment = {
            // 点 + 前清掉输入框焦点：否则从 DocumentsUI 返回时，系统会把焦点恢复给输入框并重新弹 IME。
            focusManager.clearFocus(force = true)
            attachmentPicker.launch(arrayOf("*/*"))
        },
        modifier = modifier,
    )
}

@Composable
private fun ChatScreenContent(
    viewModel: ChatViewModel,
    attachmentViewModel: AttachmentViewModel,
    onBack: () -> Unit,
    onHidden: () -> Unit,
    onOpenGroupInfo: () -> Unit,
    onAddAttachment: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // 隐藏成功 / 解散成功都是一次性导航信号：关闭聊天覆盖层并回到会话列表 tab。
    LaunchedEffect(state.hidden, state.groupDissolved) {
        if (state.hidden || state.groupDissolved) onHidden()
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
    // 每个 ChatViewModel（= 会话）独立 LazyListState：切会话/新 VM 时从 0 开始（默认贴底、按钮隐藏），
    // 不会把旧会话的 firstVisibleItemIndex 带到新会话。
    val listState = key(viewModel) { rememberLazyListState() }
    // transient 引用 jump 的独立列表状态；绝不与主窗口共用滚动位置/anchors。
    val jumpListState = key(viewModel) { rememberLazyListState() }
    val coroutineScope = rememberCoroutineScope()
    // task-125：消息操作菜单「复制文本」→ 系统剪贴板 + 短暂「已复制」提示（纯 UI，不改消息/DB/已读）。
    val clipboard = LocalClipboard.current
    val clipboardLabel = stringResource(R.string.chat_copy_clip_label)
    var copiedNotice by remember(viewModel) { mutableStateOf(false) }
    LaunchedEffect(copiedNotice) {
        if (copiedNotice) {
            delay(1_600L)
            copiedNotice = false
        }
    }
    val onCopyMessage: (Message) -> Unit = { message ->
        ChatMessageActionLogic.copyText(message)?.let { text ->
            coroutineScope.launch {
                try {
                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(clipboardLabel, text)))
                    copiedNotice = true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 剪贴板不可用时不崩溃、不显示成功提示。
                }
            }
        }
    }
    // 点「回到底部」后动画滚动在途：立即隐藏按钮，避免动画经过非贴底 index 时又闪出箭头。
    var jumpToBottomInFlight by remember(viewModel) { mutableStateOf(false) }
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
            val nearTop = lastVisibleIndex >= layout.totalItemsCount - LOAD_OLDER_THRESHOLD
            // 本地分页可以自动补齐；远端更早回源只认用户正在拖动/惯性滚动的手势。
            nearTop to listState.isScrollInProgress
        }.distinctUntilChanged().collect { (nearTop, scrolling) ->
            // transient 引用 jump 只读期间不触发主窗口历史加载。
            if (nearTop && viewModel.state.value.quoteJump == null) viewModel.loadOlder(userInitiated = scrolling)
        }
    }

    // 引用 jump 的本地命中/jump 成功高亮：按 highlightNonce 重跑，滚到目标并短时高亮（约 2s 由 VM 清）。
    LaunchedEffect(state.highlightNonce, state.quoteJump) {
        val key = state.highlightMessageKey ?: return@LaunchedEffect
        val targetMessages = state.quoteJump?.messages ?: state.messages
        val index = targetMessages.indexOfFirst { it.messageId == key }
        if (index < 0) return@LaunchedEffect
        val reversedIndex = targetMessages.size - 1 - index
        val targetState = if (state.quoteJump != null) jumpListState else listState
        targetState.animateScrollToItem(reversedIndex.coerceAtLeast(0))
    }

    // 「回到底部 / N 条新消息」：UI 位置是事实 → 同步到 ChatViewModel 的本地 scrollFollow。
    // 只在位置（firstVisibleItemIndex/可见项数）变化时回调；贴底回调会把 missed 清零。
    LaunchedEffect(viewModel, listState) {
        snapshotFlow {
            listState.firstVisibleItemIndex to listState.layoutInfo.visibleItemsInfo.size
        }.distinctUntilChanged().collect { (firstVisibleIndex, visibleItemCount) ->
            viewModel.onListPositionChanged(firstVisibleIndex, visibleItemCount)
        }
    }

    /**
     * 新消息：已在底部则贴底；不在底部时依赖 `LazyListState` 的 key 锚定保持当前可见项，
     * 不强行滚动（避免「看历史被拉回底部」）。missed 计数见 ChatViewModel/ChatScrollFollowLogic。
     */
    val newestKey = state.messages.lastOrNull()?.listKey
    var lastSeenNewestKey by remember(viewModel) { mutableStateOf<String?>(null) }
    LaunchedEffect(newestKey) {
        if (newestKey == null) return@LaunchedEffect
        val isFirstPage = lastSeenNewestKey == null
        val atBottom = ChatScrollFollowLogic.isAtBottom(listState.firstVisibleItemIndex)
        lastSeenNewestKey = newestKey
        if (ChatScrollFollowLogic.shouldAutoScrollOnNewest(isFirstPage, atBottom)) {
            listState.scrollToItem(0)
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize().imePadding()) {
            ChatTopBar(
                state = state,
                onBack = if (state.quoteJump != null) viewModel::returnFromQuoteJump else onBack,
                onMenuAction = viewModel::onMenuAction,
                onOpenGroupInfo = onOpenGroupInfo,
            )
            state.notice?.let { notice ->
                NoticeBanner(message = notice.message.asString(), onDismiss = viewModel::dismissNotice)
            }
            if (copiedNotice) {
                CopySuccessBanner()
            }
            // 引用 jump 无门 context 请求在途（主窗口保留；成功才进入只读 transient 页）。
            if (state.quoteJumpLoading) {
                QuoteJumpLoadingBanner()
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
                val jump = state.quoteJump
                if (jump != null) {
                    QuoteJumpPane(
                        state = state,
                        quoteJump = jump,
                        listState = jumpListState,
                        darkTheme = darkTheme,
                        onRetry = viewModel::retryQuoteJump,
                        onReturnLatest = viewModel::returnFromQuoteJump,
                        attachmentCallbacks = attachmentCallbacks,
                        onCopyText = onCopyMessage,
                    )
                } else {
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
                                onRetryRemoteOlder = viewModel::retryRemoteOlder,
                                attachmentCallbacks = attachmentCallbacks,
                                messages = state.messages,
                                onQuote = viewModel::onQuote,
                                onQuoteJump = viewModel::jumpToQuote,
                                onCopyText = onCopyMessage,
                                quoteEnabled = !state.readOnly,
                                quoteJumpEnabled = true,
                                highlightedMessageKey = state.highlightMessageKey,
                            )
                        }
                    }
                }
                // 右下角「回到底部 / N 条新消息」：只盖在消息列表区（不压 composer）；
                // 非贴底 && (missed>0 || 离底>一屏) 才显示（ChatScrollFollowLogic 单一判断）。
                if (jump == null && state.phase == ChatPhase.CONTENT && state.showScrollToBottom && !jumpToBottomInFlight) {
                    ChatScrollBottomButton(
                        scrollFollow = state.scrollFollow,
                        onClick = {
                            viewModel.onJumpToBottomClicked()
                            jumpToBottomInFlight = true
                            coroutineScope.launch {
                                try {
                                    listState.animateScrollToItem(0)
                                } finally {
                                    // 动画被取消/打断也按用户意图清零；若未到底，后续位置回调会重新校准。
                                    viewModel.onJumpToBottomClicked()
                                    jumpToBottomInFlight = false
                                }
                            }
                        },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = PodSpacing.x16, bottom = PodSpacing.x12),
                    )
                }
            }
            // transient 引用 jump 只读：隐藏 composer（既无发送也无新引用入口）。
            if (state.quoteJump == null) {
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
                            // 只有发送门接受（返回 clientMsgId）才清草稿；被发送门拦住时保留文本与附件。
                            if (viewModel.send(text) != null) draft = ""
                        },
                        pendingAttachments = state.pendingAttachments,
                        attachmentGate = state.attachmentGate,
                        attachmentNotice = state.attachmentNotice,
                        onAddAttachment = onAddAttachment,
                        onCancelAttachment = viewModel::removeOrCancelAttachment,
                        onRetryAttachment = viewModel::retryAttachment,
                        onRemoveAttachment = viewModel::removeOrCancelAttachment,
                        onDismissAttachmentNotice = viewModel::dismissAttachmentNotice,
                        quotePreview = state.quotePreview,
                        quoteUnavailable = state.quoteTarget != null && state.quotePreview == null,
                        onCancelQuote = viewModel::cancelQuote,
                    )
                }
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
        // 群聊「解散群聊」二次确认（owner only；DISSOLVING 时按钮禁用）。
        when (state.groupDissolveDialog) {
            ChatGroupDissolveDialogState.NONE -> Unit
            ChatGroupDissolveDialogState.CONFIRM,
            ChatGroupDissolveDialogState.DISSOLVING,
            -> GroupDissolveConfirmationDialog(
                dissolving = state.groupDissolveDialog == ChatGroupDissolveDialogState.DISSOLVING,
                onDismiss = viewModel::dismissGroupDissolveDialog,
                onConfirm = viewModel::confirmDissolveGroup,
                confirmTestTag = SemanticIds.CHAT_GROUP_DISSOLVE_CONFIRM,
                cancelTestTag = SemanticIds.CHAT_GROUP_DISSOLVE_CANCEL,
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
private fun ChatScrollBottomButton(
    scrollFollow: ChatScrollFollowState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val badge = scrollFollow.missedBadgeText
    val description = when {
        badge == null -> stringResource(R.string.chat_scroll_to_bottom)
        scrollFollow.missedNewMessages > ChatScrollFollowLogic.MAX_BADGE_COUNT ->
            stringResource(R.string.chat_scroll_new_messages_overflow)
        else -> stringResource(R.string.chat_scroll_new_messages, scrollFollow.missedNewMessages)
    }
    // missed==0：Material3 圆形 FAB + 下箭头；missed>0：同尺寸圆形按钮换成
    // 主题 accent（Android Material primary）底 + onPrimary 粗体数字徽标（99+ 封顶）。
    val containerColor = if (badge == null) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.primary
    }
    val contentColor = if (badge == null) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onPrimary
    }
    SmallFloatingActionButton(
        onClick = onClick,
        modifier = modifier
            .size(PodSizes.minTouchTarget)
            .testTag(SemanticIds.CHAT_SCROLL_BOTTOM)
            .semantics { contentDescription = description },
        shape = CircleShape,
        containerColor = containerColor,
        contentColor = contentColor,
    ) {
        if (badge == null) {
            Icon(imageVector = ChatScrollBottomIcon, contentDescription = null)
        } else {
            Text(
                text = badge,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun ChatTopBar(
    state: ChatUiState,
    onBack: () -> Unit,
    onMenuAction: (ChatMenuAction) -> Unit,
    onOpenGroupInfo: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = PodSpacing.x1) {
        // task-104：空 title 加载中显示中性占位（不是“会话”）；真实 meta 已解析仍空才 fallback。
        val titleText = ChatTitleLogic.displayTitle(
            state = state,
            fallbackTitle = stringResource(R.string.conversations_title),
        )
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
                    modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.CHAT_MENU_MORE),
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
                    ChatMenuLogic.actions(state).forEach { action ->
                        val labelRes = ChatMenuLogic.labelRes(action, state)
                        val itemTag = when (action) {
                            ChatMenuAction.GROUP_INFO -> SemanticIds.CHAT_MENU_GROUP_INFO
                            ChatMenuAction.PIN -> SemanticIds.CHAT_MENU_PIN
                            ChatMenuAction.MUTE -> SemanticIds.CHAT_MENU_MUTE
                            ChatMenuAction.HIDE_CONVERSATION -> SemanticIds.CHAT_MENU_HIDE
                            ChatMenuAction.CLEAR_MESSAGES -> SemanticIds.CHAT_MENU_CLEAR
                            ChatMenuAction.DISSOLVE_GROUP -> SemanticIds.CHAT_MENU_DISSOLVE_GROUP
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(labelRes)) },
                            onClick = {
                                menuExpanded = false
                                if (action == ChatMenuAction.GROUP_INFO) {
                                    onOpenGroupInfo()
                                } else {
                                    onMenuAction(action)
                                }
                            },
                            enabled = when (action) {
                                ChatMenuAction.CLEAR_MESSAGES -> state.canClearMessages
                                ChatMenuAction.GROUP_INFO -> true
                                ChatMenuAction.PIN,
                                ChatMenuAction.MUTE,
                                ChatMenuAction.HIDE_CONVERSATION,
                                ChatMenuAction.DISSOLVE_GROUP,
                                -> state.menuActionsEnabled
                            },
                            modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(itemTag),
                        )
                    }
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

/**
 * 消息列表（主窗口与 transient 引用 jump 共用）。
 * - [messages] 可传主窗口或 Context 映射的临时只读列表；transient 不显示历史 footer。
 * - 长按整个气泡→onQuote；quote block 点击→onQuoteJump（transient 两者禁用）。
 */
@Composable
private fun ChatMessageList(
    state: ChatUiState,
    listState: LazyListState,
    darkTheme: Boolean,
    onRetrySend: (String) -> Unit,
    onRetryRemoteOlder: () -> Unit,
    attachmentCallbacks: AttachmentRowCallbacks?,
    messages: List<Message> = state.messages,
    onQuote: (Message) -> Unit = {},
    onQuoteJump: (Message) -> Unit = {},
    onCopyText: (Message) -> Unit = {},
    quoteEnabled: Boolean = false,
    quoteJumpEnabled: Boolean = true,
    highlightedMessageKey: String? = null,
    showHistoryState: Boolean = true,
    modifier: Modifier = Modifier,
) {
    // 升序存放、反向渲染：index 0 = 最新消息（reverseLayout 下贴底）。
    val displayMessages = remember(messages) { messages.asReversed() }
    val windowHeadSeq = state.headSeq
    LazyColumn(
        state = listState,
        reverseLayout = true,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = PodSpacing.x12, vertical = PodSpacing.x12),
        verticalArrangement = Arrangement.spacedBy(PodSpacing.x6),
    ) {
        items(items = displayMessages, key = { message -> message.listKey }) { message ->
            val quoteBlock = state.quoteBlockFor(message)
            val messageActions = ChatMessageActionLogic.actions(message, quoteEnabled)
            ChatMessageRow(
                message = message,
                darkTheme = darkTheme,
                onRetry = onRetrySend,
                modifier = Modifier.testTag(SemanticIds.message(message.listKey)),
                attachmentCallbacks = attachmentCallbacks,
                quote = quoteBlock,
                highlighted = highlightedMessageKey != null && message.messageId == highlightedMessageKey,
                messageActions = messageActions,
                onMessageAction = { action ->
                    when (action) {
                        ChatMessageAction.QUOTE -> onQuote(message)
                        ChatMessageAction.COPY_TEXT -> onCopyText(message)
                    }
                },
                onQuoteJump = if (quoteJumpEnabled && quoteBlock?.canJump == true) {
                    { onQuoteJump(message) }
                } else {
                    null
                },
            )
        }
        if (showHistoryState) {
            if (state.loadingOlder) {
                item(key = "chat:loading-older") { LoadingOlderRow() }
            }
            if (!state.hasMore && messages.isNotEmpty() && state.remoteOlderState == RemoteOlderState.FAILED) {
                item(key = "chat:remote-older-error") {
                    RemoteOlderErrorRow(onRetry = onRetryRemoteOlder)
                }
            }
            if (!state.hasMore && messages.isNotEmpty() &&
                (state.remoteOlderState == RemoteOlderState.COMPLETED || windowHeadSeq == 1L)
            ) {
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
            if (!state.hasMore && messages.isNotEmpty() && state.remoteOlderState == RemoteOlderState.IDLE &&
                !state.loadingOlder && windowHeadSeq != null && windowHeadSeq > 1L
            ) {
                item(key = "chat:remote-older-hint") {
                    Text(
                        text = stringResource(R.string.chat_remote_older_hint),
                        modifier = Modifier.fillMaxWidth().padding(vertical = PodSpacing.x8),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

/** 「已复制」短暂成功提示（自 1.6s 后由 ChatScreenContent 清；语义文本「已复制」可访问）。 */
@Composable
private fun CopySuccessBanner() {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth().testTag(SemanticIds.CHAT_COPY_NOTICE),
    ) {
        Text(
            text = stringResource(R.string.chat_message_copied),
            modifier = Modifier.padding(horizontal = PodSpacing.x16, vertical = PodSpacing.x8),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

@Composable
private fun QuoteJumpLoadingBanner() {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.chat_quote_jump_loading),
            modifier = Modifier.padding(horizontal = PodSpacing.x16, vertical = PodSpacing.x8),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

/**
 * 只读 transient 引用 jump 页：目标+前文（+after 若成功）临时窗口；不回写主窗口/DB。
 * 顶部「回最新」；after 失败时显示提示并可显式重试；隐藏 composer、无长按引用入口，quote 块不可再跳。
 */
@Composable
private fun QuoteJumpPane(
    state: ChatUiState,
    quoteJump: QuoteJumpState,
    listState: LazyListState,
    darkTheme: Boolean,
    onRetry: () -> Unit,
    onReturnLatest: () -> Unit,
    attachmentCallbacks: AttachmentRowCallbacks?,
    onCopyText: (Message) -> Unit = {},
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = PodSpacing.x12, vertical = PodSpacing.x4),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = onReturnLatest,
                modifier = Modifier.testTag(SemanticIds.CHAT_QUOTE_JUMP_BACK_LATEST),
            ) {
                Text(stringResource(R.string.chat_quote_back_latest))
            }
        }
        if (!quoteJump.afterLoaded) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = PodSpacing.x16, end = PodSpacing.x8, top = PodSpacing.x4, bottom = PodSpacing.x4),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.chat_quote_after_failed),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    TextButton(
                        onClick = onRetry,
                        modifier = Modifier.testTag(SemanticIds.CHAT_QUOTE_JUMP_RETRY),
                    ) {
                        Text(stringResource(R.string.chat_quote_after_retry))
                    }
                }
            }
        }
        ChatMessageList(
            state = state,
            listState = listState,
            darkTheme = darkTheme,
            onRetrySend = {},
            onRetryRemoteOlder = {},
            attachmentCallbacks = attachmentCallbacks,
            messages = quoteJump.messages,
            onQuote = {},
            onQuoteJump = {},
            onCopyText = onCopyText,
            quoteEnabled = false,
            quoteJumpEnabled = false,
            highlightedMessageKey = state.highlightMessageKey,
            showHistoryState = false,
            modifier = Modifier.weight(1f),
        )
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

@Composable
private fun RemoteOlderErrorRow(onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = PodSpacing.x8),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.chat_remote_older_failed),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
        )
        TextButton(onClick = onRetry) { Text(stringResource(R.string.chat_remote_older_retry)) }
    }
}
