package com.pod.app.feature.conversations

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pod.app.R
import com.pod.app.bridge.ClientMsgIds
import com.pod.app.bridge.ConnectionPhase
import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.MemberKind
import com.pod.app.bridge.MemberRef
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessageSender
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.PodCoreLimits
import com.pod.app.bridge.SenderKind
import com.pod.app.bridge.SessionState
import com.pod.app.feature.attachments.outgoing.AttachmentSendLogic
import com.pod.app.feature.attachments.outgoing.AttachmentUploadStore
import com.pod.app.feature.attachments.outgoing.PendingAttachmentState
import com.pod.app.ui.text.uiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 聊天页状态持有者。
 *
 * 分层约束（`docs/pod-app-android/01-架构与模块.md` §1）：
 * - Compose 只读 [state] + 调本类方法，**不直接调 core**；
 * - 本类只依赖 [PodCoreClient] 接口与 `bridge` 模型，不 import UniFFI/Android 类型；
 * - 所有 core 命令在协程里执行；事件经 [PodCoreClient.events] 单向下发。
 *
 * 关键约定：
 * - **先订阅事件再发命令**（事件流不重放）；首屏/晚到用 `messagesLatest` 快照补齐；
 * - 乐观消息：发送前本地插入 `PENDING` 行即时回显，core 的 `MessageAppended/Updated`
 *   按 `messageId/clientMsgId` 幂等替换（[ChatMessageLogic]），结算后同一行内变成 `SYNCED`；
 * - 失败行按 `clientMsgId` 重试，**不重新生成 key**（否则会多一行）；
 * - 进入会话/收到新消息时 `markRead`：本地先清未读，网络失败不回滚；
 * - 输入 `setTyping` 由 [TypingThrottle] 节流（默认 2s）。
 *
 * @param externalScope 单测注入 `CoroutineScope(Dispatchers.Unconfined)`；生产传 `null` 用
 *   `viewModelScope`（随 `ViewModel.clear()` 自动取消）。注意：注入 scope 时调用方负责 cancel。
 * @param now 时钟注入（typing 节流与对端输入过期判定）。
 * @param titleHint 打开聊天时由会话列表/联系人（ConversationSummary.title 或 agent name）带的
 *   标题预填：仅用于本 ViewModel 的初始 state（避免空 title 首帧闪“会话”）；不是全局缓存，不跨会话。
 *   core meta 到达后以真实 title 为准；无 hint 时用 [ChatUiState.titleResolved]/[ChatTitleLogic] 决定
 *   加载占位与空标题兜底。
 */
class ChatViewModel(
    private val conversationId: String,
    private val client: PodCoreClient,
    private val externalScope: CoroutineScope? = null,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val attachmentStore: AttachmentUploadStore? = null,
    titleHint: String? = null,
) : ViewModel() {

    private val scope: CoroutineScope get() = externalScope ?: viewModelScope
    private val typingThrottle = TypingThrottle(now = now)

    /** titleHint 只是首帧预填；仅用于初始 state，不是全局缓存，也不覆盖真实 meta。 */
    private val initialTitleHint: String = titleHint?.takeIf { it.isNotBlank() } ?: ""

    private val _state = MutableStateFlow(
        ChatUiState(
            conversationId = conversationId,
            // 仅本次进入的提示（来自列表 title / 联系人 agent 名）；空/纯空白视为无 hint。
            title = initialTitleHint,
            connectionPhase = client.connectionPhase.value,
            currentAccountId = (client.sessionState.value as? SessionState.Authenticated)?.account?.accountId,
        ),
    )

    /** 聊天页唯一状态源（Compose 用 `collectAsStateWithLifecycle` 订阅）。 */
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var olderJob: Job? = null
    private var warmCheckJob: Job? = null
    private var windowReloadJob: Job? = null
    private var typingIdleJob: Job? = null
    private var peerTypingJob: Job? = null
    private var quoteJumpJob: Job? = null
    private var highlightJob: Job? = null
    private var quoteJumpEpoch: Long = 0L

    /** 页面是否处于 RESUMED：决定收到新消息时是否自动已读。 */
    private var screenActive = false

    /** 本地乐观行的临时 rowId（Long.MIN_VALUE 起递增，保证排在所有已确认行之后且保持发送顺序）。 */
    private var tempRowIdSeed: Long = Long.MIN_VALUE

    /**
     * 清空/窗口替换代次：清空成功或 warm 成功后替换窗口时 +1。此前发出的首屏/历史分页/
     * 会话元数据响应返回时代次已变，直接丢弃，避免把旧消息（或旧未读）重新写回新状态。
     */
    private var clearEpoch: Long = 0L

    /**
     * 清空成功时已见到的服务器高水位（会话 lastSeq / 已读游标 / 最大消息 seq）。
     * 迟到事件若仍落在水位内，就是清空前旧消息或旧未读的残留，必须丢弃。
     */
    private var clearedThroughSeq: Long = 0L

    /** 清空时已见消息的 messageId/clientMsgId；用于识别清空后才到的 seq=0 旧乐观消息事件。 */
    private var clearedMessageKeys: Set<String> = emptySet()

    init {
        // 契约：事件无重放，必须先订阅再发命令。
        observeEvents()
        observeWarmStartResults()
        observeAttachments()
        loadInitial()
    }

    /** 观察账号级待发附件 store 中当前会话的切片；切换会话后重新打开仍能拿到原状态。 */
    private fun observeAttachments() {
        val store = attachmentStore ?: return
        scope.launch {
            store.state.collect { uploadState ->
                val items = uploadState.itemsFor(conversationId)
                _state.update { current ->
                    current.copy(
                        pendingAttachments = items,
                        attachmentGate = AttachmentSendLogic.gate(items, now()),
                        attachmentNotice = uploadState.noticeFor(conversationId),
                    )
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // 查询 / 分页
    // -----------------------------------------------------------------

    /** 首屏错误页的「重试」。 */
    fun retryInitial() {
        loadInitial()
    }

    /**
     * ChatScreen 的 LazyListState 位置回调（UI 事实 → 本地 scrollFollow 状态）。
     *
     * firstVisibleItemIndex 是 reverseLayout 下最快可见的（最新）消息索引：0=贴底。
     * visibleItemCount 用当前可见 item 数近似「一屏」，用于 missed==0 时是否显示纯箭头。
     * 贴底回调会把 missedNewMessages 清零；离开贴底不会把已有 missed 重置。
     */
    fun onListPositionChanged(firstVisibleItemIndex: Int, visibleItemCount: Int) {
        _state.update { current ->
            val base = ChatScrollFollowLogic.onConversationSwitched(current.scrollFollow, conversationId)
            current.copy(
                scrollFollow = ChatScrollFollowLogic.onListPosition(
                    state = base,
                    firstVisibleItemIndex = firstVisibleItemIndex,
                    visibleItemCount = visibleItemCount,
                ),
            )
        }
    }

    /** 点右下角「回到底部 / N 条新消息」：本地立即清零并标贴底；滚动由 ChatScreen 发起。 */
    fun onJumpToBottomClicked() {
        _state.update { current ->
            val base = ChatScrollFollowLogic.onConversationSwitched(current.scrollFollow, conversationId)
            current.copy(scrollFollow = ChatScrollFollowLogic.onJumpToBottom(base))
        }
    }

    /**
     * 上滑加载更早：先读本地 `messagesBefore`（纯本地分页）；本地 `hasMore` 用尽后，**只有**
     * [userInitiated]（UI 正在用户拖动/惯性滚动时）才调用一次显式远端 `loadOlderMessages`。
     * 自动布局/首屏/后台不会触发远端回源。
     *
     * 本地 `MessagePage.hasMore` 只由本地页写；远端结果只写独立的 [ChatUiState.remoteOlderState/
     * remoteHasMore]，绝不把 `serverHasMore` 写回 `hasMore`。两个请求都以 [clearEpoch] 失效。
     */
    fun loadOlder(userInitiated: Boolean = true) {
        val snapshot = _state.value
        if (snapshot.loadingOlder || olderJob?.isActive == true) return
        if (snapshot.canLoadOlder) {
            loadLocalOlder(snapshot)
            return
        }
        if (!userInitiated || snapshot.awaitingWarmStart) return
        val beforeSeq = snapshot.headSeq ?: return
        if (beforeSeq <= 1L) {
            if (snapshot.remoteOlderState != RemoteOlderState.COMPLETED) {
                _state.update { it.copy(remoteOlderState = RemoteOlderState.COMPLETED) }
            }
            return
        }
        if (!snapshot.canRequestRemoteOlder) return
        loadRemoteOlder(beforeSeq)
    }

    private fun loadLocalOlder(snapshot: ChatUiState) {
        val beforeSeq = snapshot.headSeq ?: return
        val epoch = clearEpoch
        _state.update { it.copy(loadingOlder = true, remoteOlderError = null) }
        olderJob = scope.launch {
            try {
                val page = client.messagesBefore(conversationId, beforeSeq, PodCoreLimits.MESSAGE_PAGE_SIZE)
                if (epoch != clearEpoch) return@launch
                _state.update { current ->
                    current.copy(
                        messages = ChatMessageLogic.mergePage(current.messages, page),
                        hasMore = page.hasMore,
                        loadingOlder = false,
                        lastSeq = maxOf(current.lastSeq, page.lastSeq),
                    )
                }
            } catch (e: CoreException) {
                if (epoch != clearEpoch) return@launch
                _state.update { it.copy(loadingOlder = false) }
                onNonFatal(e.failure)
            }
        }
    }

    private fun loadRemoteOlder(beforeSeq: Long) {
        val epoch = clearEpoch
        _state.update {
            it.copy(
                loadingOlder = true,
                remoteOlderState = RemoteOlderState.LOADING,
                remoteOlderError = null,
            )
        }
        olderJob = scope.launch {
            try {
                val outcome = client.loadOlderMessages(
                    conversationId,
                    beforeSeq,
                    PodCoreLimits.MESSAGE_PAGE_SIZE,
                )
                if (epoch != clearEpoch) return@launch
                // core 已提交窗口并发出 replay 消息事件；这里再读一次本地 page 让提交后的消息
                // 立即到位（事件泵可能稍后才被调度），只写本地 page.hasMore，不写 serverHasMore。
                val localPage = if (outcome.fetched > 0 || outcome.applied > 0) {
                    try {
                        client.messagesBefore(conversationId, beforeSeq, PodCoreLimits.MESSAGE_PAGE_SIZE)
                    } catch (_: CoreException) {
                        null
                    }
                } else {
                    null
                }
                if (epoch != clearEpoch) return@launch
                // 空页/重复页（applied=0）不能再次用同一锚点死循环；视为远端已用尽。
                val progressed = outcome.fetched > 0 && outcome.applied > 0
                _state.update { current ->
                    val merged = if (localPage != null) {
                        ChatMessageLogic.mergePage(current.messages, localPage)
                    } else {
                        current.messages
                    }
                    current.copy(
                        messages = merged,
                        hasMore = localPage?.hasMore ?: current.hasMore,
                        loadingOlder = false,
                        lastSeq = maxOf(current.lastSeq, localPage?.lastSeq ?: 0L),
                        remoteOlderState = if (outcome.serverHasMore && progressed) {
                            RemoteOlderState.IDLE
                        } else {
                            RemoteOlderState.COMPLETED
                        },
                        remoteOlderError = null,
                        remoteHasMore = outcome.serverHasMore,
                    )
                }
            } catch (e: CoreException) {
                if (epoch != clearEpoch) return@launch
                _state.update { current ->
                    current.copy(
                        loadingOlder = false,
                        remoteOlderState = if (e.failure is CoreFailure.Cancelled) {
                            RemoteOlderState.IDLE
                        } else {
                            RemoteOlderState.FAILED
                        },
                        remoteOlderError = e.failure.toUiError(),
                    )
                }
                onNonFatal(e.failure)
            }
        }
    }

    /** 失败/完成后由显式重试按钮调用；仍是用户触发，不自动回源。 */
    fun retryRemoteOlder() {
        loadOlder(userInitiated = true)
    }

    // -----------------------------------------------------------------
    // 发送 / 重试 / 输入
    // -----------------------------------------------------------------

    /**
     * 发送文本。
     *
     * 空文本直接忽略；本地先生成 `clientMsgId` 并插入 `PENDING` 行（即时回显），
     * 随后 `sendText` 结算；失败行保留并可在气泡上重试。
     *
     * @return 本次发送的 `clientMsgId`（空文本返回 null；便于 UI/测试定位该行）。
     */
    fun send(text: String): String? {
        val body = text.trim()
        if (_state.value.readOnly) return null
        // transient jump 只读：不提供发送（composer 也隐藏）。
        if (_state.value.quoteJump != null || _state.value.quoteJumpLoading) return null
        val pending = _state.value.pendingAttachments
        val gate = AttachmentSendLogic.gate(pending, now())
        if (!gate.isOpen) return null
        val readyItems = if (pending.isEmpty()) {
            emptyList()
        } else {
            pending.filter { it.state == PendingAttachmentState.READY }
        }
        val attachments = AttachmentSendLogic.readyAttachments(pending, now())
        if (body.isEmpty() && attachments.isEmpty()) return null
        if (attachments.size != readyItems.size) return null
        val quote = _state.value.quoteTarget
        onDraftCleared()
        val clientMsgId = ClientMsgIds.newId()
        val consumedLocalIds = readyItems.map { it.localId }
        val consumedUploadIds = readyItems.mapNotNull { it.uploadId }
        _state.update { current ->
            current.copy(
                messages = ChatMessageLogic.mergeMessage(
                    current.messages,
                    optimisticMessage(
                        text = body,
                        clientMsgId = clientMsgId,
                        attachments = attachments,
                        replyToId = quote?.messageId,
                        replyToSeq = quote?.seq,
                    ),
                ),
                // Q-ENH-08：提交后清 composer 引用预览（失败行仍保有自己的引用块，不自动恢复预览）。
                quoteTarget = null,
                // 入队时即清空待发区（契约 §3.3：失败不再回填，重试走气泡/同 clientMsgId 的 retrySend）。
                pendingAttachments = if (attachments.isEmpty()) current.pendingAttachments else emptyList(),
                attachmentGate = if (attachments.isEmpty()) {
                    current.attachmentGate
                } else {
                    AttachmentSendLogic.gate(emptyList(), now())
                },
                attachmentNotice = if (attachments.isEmpty()) current.attachmentNotice else null,
                phase = ChatPhase.CONTENT,
                error = null,
            )
        }
        if (attachments.isNotEmpty()) {
            attachmentStore?.consumeForSend(conversationId, consumedLocalIds)
        }
        scope.launch {
            // 本地乐观行/outbox 已建 → 立即释放 FFI UploadManager 的 per-conv ≤10 草稿名额。
            // 不 DELETE server pending；发送失败仍可用本地 row refs 重试（send_text_with_attachments existing）。
            // 必须先于 send 调用：否则发送失败/慢时新 add 会被旧 draft 占名额挡掉。
            if (consumedUploadIds.isNotEmpty()) {
                try {
                    client.releaseAttachmentUploadDrafts(conversationId, consumedUploadIds)
                } catch (_: CoreException) {
                    // 草稿计数 best-effort：即使释放失败，send 的 prepare 成功会 mark_bound；不阻断发送。
                }
            }
            try {
                val sent = if (attachments.isEmpty()) {
                    client.sendText(
                        conversationId = conversationId,
                        text = body,
                        clientMsgId = clientMsgId,
                        replyToMessageId = quote?.messageId,
                    )
                } else {
                    client.sendTextWithAttachments(
                        conversationId = conversationId,
                        text = body,
                        clientMsgId = clientMsgId,
                        replyToMessageId = quote?.messageId,
                        attachments = attachments,
                    )
                }
                settleRow(sent)
            } catch (e: CoreException) {
                val override = if (attachments.isNotEmpty()) {
                    attachmentRetryNotice(e.failure)
                } else {
                    null
                }
                failRowIfUnsettled(clientMsgId, e.failure, override)
            }
        }
        return clientMsgId
    }

    /** SAF 选择器返回的 content URI（仅字符串化 locator；由 staging 在 IO 流式复制；不进 FFI）。 */
    fun addAttachments(locators: List<String>) {
        attachmentStore?.addAttachments(conversationId, locators)
    }

    /** 取消/移除待发附件（queued/uploading 取消；Ready 由 core best-effort DELETE）。 */
    fun removeOrCancelAttachment(localId: String) {
        attachmentStore?.removeAttachment(conversationId, localId)
    }

    fun retryAttachment(localId: String) {
        attachmentStore?.retryAttachment(conversationId, localId)
    }

    fun dismissAttachmentNotice() {
        attachmentStore?.dismissNotice(conversationId)
    }

    /**
     * 重试失败发送：**复用同 `clientMsgId`**，不新增行、不重新上传。
     *
     * 带附件消息必须走 `sendTextWithAttachments`：FFI 该入口成功（含幂等 duplicate）后会
     * `mark_bound`，把 Ready 上传项移出上传管理器的待发计数；旧 `retrySend` 不 mark_bound，
     * 会让已绑定附件继续占 ≤10 名额。text-only 保持旧 `retrySend` 不变。
     * 只有 `FAILED` 行可重试（`SYNCED` 已发出、`PENDING` 在途）。
     */
    fun retry(clientMsgId: String) {
        if (_state.value.readOnly) return
        if (_state.value.quoteJump != null) return
        val current = _state.value.messages.firstOrNull { it.clientMsgId == clientMsgId } ?: return
        if (current.state != MessageState.FAILED) return
        _state.update { state ->
            state.copy(
                messages = ChatMessageLogic.mergeMessage(
                    state.messages,
                    current.copy(state = MessageState.PENDING),
                ),
                notice = null,
            )
        }
        scope.launch {
            try {
                val sent = if (current.attachments.isNotEmpty()) {
                    client.sendTextWithAttachments(
                        conversationId = conversationId,
                        text = current.text,
                        clientMsgId = clientMsgId,
                        replyToMessageId = current.replyToId,
                        attachments = current.attachments,
                    )
                } else {
                    client.retrySend(clientMsgId)
                }
                settleRow(sent)
            } catch (e: CoreException) {
                val override = if (current.attachments.isNotEmpty()) {
                    attachmentRetryNotice(e.failure)
                } else {
                    null
                }
                failRowIfUnsettled(clientMsgId, e.failure, override)
            }
        }
    }

    /** 输入变化：按窗口节流上报 `setTyping(true)`，并安排空闲超时后 `typing=false`。 */
    fun onDraftChanged(text: String) {
        val hasText = text.isNotBlank()
        typingThrottle.onInput(hasText)?.let(::reportTyping)
        if (hasText) {
            scheduleTypingIdle()
        } else {
            typingIdleJob?.cancel()
        }
    }

    /** 发送完成/输入框清空：立即结束 typing（不等空闲窗口）。 */
    fun onDraftCleared() {
        typingIdleJob?.cancel()
        if (typingThrottle.onIdle()) reportTyping(false)
    }

    // -----------------------------------------------------------------
    // 生命周期回调（Compose 用 LifecycleResumeEffect/USAGE 通知）
    // -----------------------------------------------------------------

    /** 页面进入 RESUMED：进入会话即已读。 */
    fun onScreenResumed() {
        screenActive = true
        markReadLatest()
    }

    /** 页面离开 RESUMED：不再自动已读，并结束 typing（否则对端会看到「正在输入」直到过期）。 */
    fun onScreenPaused() {
        screenActive = false
        typingIdleJob?.cancel()
        if (typingThrottle.onIdle()) reportTyping(false)
    }

    /** 关闭非阻塞提示横幅。 */
    fun dismissNotice() {
        _state.update { it.copy(notice = null) }
    }

    // -----------------------------------------------------------------
    // 引用（FFI19：长按气泡→quoteTarget→send pointer；quote block→jump）
    // -----------------------------------------------------------------

    /** 长按整个气泡「引用」：仅当前主窗口的 synced/seq>0/非 SYSTEM 消息；只读/transient 无入口。 */
    fun onQuote(message: Message) {
        val current = _state.value
        if (current.readOnly || current.quoteJump != null || current.quoteJumpLoading) return
        if (current.messages.none { it.rowId == message.rowId && it.listKey == message.listKey }) return
        val target = QuoteLogic.targetOf(message) ?: return
        val id = target.messageId
        _state.update {
            it.copy(
                quoteTarget = target,
                quoteSources = it.quoteSources + (id to message),
                notice = null,
            )
        }
    }

    /** 取消 composer 引用预览（不改变消息/不联网）。 */
    fun cancelQuote() {
        _state.update { it.copy(quoteTarget = null) }
    }

    /**
     * 点击引用块 → 跳转原文：
     * - 当前主窗口 messageId（seq 必须一致）命中 → 0 网络，滚动+短时高亮；
     * - 否则若 replyToSeq 有效 → readMessageContext（无门 IO，≤2 GET）→ transient 只读窗口；
     * - 缺 seq/目标 SYSTEM/非 synced/无原文 → 原文不可用，不联网。
     */
    fun jumpToQuote(message: Message) {
        val current = _state.value
        if (current.quoteJump != null || current.quoteJumpLoading) return
        val replyId = message.replyToId?.takeIf { it.isNotBlank() }
        val replySeq = message.replyToSeq
        if (replyId == null) {
            _state.update { it.copy(notice = quoteNotice(R.string.chat_quote_jump_unavailable, "quote_unavailable")) }
            return
        }
        val mainCandidate = current.messages.firstOrNull { it.messageId == replyId }
        if (mainCandidate != null && (replySeq == null || mainCandidate.seq == replySeq)) {
            if (QuoteLogic.previewOf(mainCandidate) != null) {
                markHighlight(replyId)
            } else {
                // SYSTEM/非 synced/空内容：不采用摘要、不发起 jump。
                _state.update { it.copy(notice = quoteNotice(R.string.chat_quote_jump_unavailable, "quote_unavailable")) }
            }
            return
        }
        if (replySeq == null || replySeq <= 0L) {
            _state.update { it.copy(notice = quoteNotice(R.string.chat_quote_jump_unavailable, "quote_unavailable")) }
            return
        }
        loadQuoteJump(replyId, replySeq)
    }

    /** after 失败 banner 的显式重试：重做同一 before/after（不自动链式翻页）。 */
    fun retryQuoteJump() {
        val jump = _state.value.quoteJump ?: return
        if (_state.value.quoteJumpLoading) return
        loadQuoteJump(jump.targetMessageId, jump.targetSeq)
    }

    /** 回最新：丢 transient 窗口，调用既有主窗口最新页加载（不合并 transient、不清 DB/不调 H1）。 */
    fun returnFromQuoteJump() {
        if (_state.value.quoteJump == null && !_state.value.quoteJumpLoading) return
        quoteJumpEpoch += 1L
        quoteJumpJob?.cancel()
        quoteJumpJob = null
        highlightJob?.cancel()
        highlightJob = null
        _state.update {
            it.copy(
                quoteJump = null,
                quoteJumpLoading = false,
                highlightMessageKey = null,
                notice = null,
            )
        }
        loadInitial()
    }

    private fun loadQuoteJump(targetMessageId: String, targetSeq: Long) {
        quoteJumpJob?.cancel()
        quoteJumpEpoch += 1L
        val epoch = quoteJumpEpoch
        _state.update { it.copy(quoteJumpLoading = true, notice = null) }
        quoteJumpJob = scope.launch {
            try {
                val window = client.readMessageContext(
                    conversationId = conversationId,
                    targetMessageId = targetMessageId,
                    targetSeq = targetSeq,
                    limit = PodCoreLimits.MESSAGE_PAGE_SIZE,
                )
                if (epoch != quoteJumpEpoch) return@launch
                val target = window.messages.firstOrNull {
                    it.messageId == targetMessageId && it.seq == targetSeq
                }
                // v0.1 §7.3 H-4 host 侧：remote 成功但 target 是 SYSTEM（或空内容等不可引用）时
                // 同样视为原文不可用，不打开 transient（incoming pointer 仍可存储但不可引用）。
                val targetDisplay = target?.let(QuoteLogic::toDisplayMessage)
                if (!window.targetFound || targetDisplay == null || QuoteLogic.previewOf(targetDisplay) == null) {
                    _state.update {
                        it.copy(
                            quoteJumpLoading = false,
                            notice = quoteNotice(R.string.chat_quote_jump_unavailable, "quote_unavailable"),
                        )
                    }
                    return@launch
                }
                val display = window.messages.map(QuoteLogic::toDisplayMessage)
                val cache = display.filter { it.messageId != null }.associateBy { it.messageId!! }
                _state.update {
                    it.copy(
                        quoteJumpLoading = false,
                        quoteJump = QuoteJumpState(
                            targetMessageId = targetMessageId,
                            targetSeq = targetSeq,
                            messages = display,
                            afterLoaded = window.afterLoaded,
                            afterErrorCode = window.afterErrorCode,
                        ),
                        quoteSources = it.quoteSources + cache,
                        highlightMessageKey = targetMessageId,
                        highlightNonce = it.highlightNonce + 1L,
                        notice = null,
                    )
                }
                scheduleHighlightClear(targetMessageId)
            } catch (e: CoreException) {
                if (epoch != quoteJumpEpoch) return@launch
                _state.update { it.copy(quoteJumpLoading = false) }
                when (val failure = e.failure) {
                    CoreFailure.Cancelled -> Unit
                    is CoreFailure.AuthRequired -> {
                        // 401：core 已 note_net_error 并发 AuthRequired 事件；host 不打开 jump/不 partial，
                        // 由现有 AuthRequired 会话流跳登录；这里只清 loading/notice。
                        _state.update { it.copy(notice = null) }
                    }
                    else -> _state.update {
                        it.copy(notice = quoteNotice(R.string.chat_quote_jump_failed, failure.code, failure.retryable))
                    }
                }
            }
        }
    }

    private fun quoteNotice(res: Int, code: String, retryable: Boolean = true): UiError = UiError(
        message = uiText(res),
        code = code,
        retryable = retryable,
    )

    private fun markHighlight(messageId: String) {
        highlightJob?.cancel()
        _state.update {
            it.copy(
                highlightMessageKey = messageId,
                highlightNonce = it.highlightNonce + 1L,
                notice = null,
            )
        }
        scheduleHighlightClear(messageId)
    }

    private fun scheduleHighlightClear(messageId: String) {
        highlightJob?.cancel()
        highlightJob = scope.launch {
            delay(HIGHLIGHT_DURATION_MS)
            if (_state.value.highlightMessageKey == messageId) {
                _state.update { it.copy(highlightMessageKey = null) }
            }
        }
    }

    /** 清空/登出：丢引用 target、原文缓存、transient jump、高亮（不触碰 core 偏好 DB）。 */
    private fun clearTransientQuoteState() {
        quoteJumpEpoch += 1L
        quoteJumpJob?.cancel()
        quoteJumpJob = null
        highlightJob?.cancel()
        highlightJob = null
        _state.update {
            it.copy(
                quoteTarget = null,
                quoteSources = emptyMap(),
                quoteJump = null,
                quoteJumpLoading = false,
                highlightMessageKey = null,
            )
        }
    }

    // -----------------------------------------------------------------
    // 顶栏 `…` 菜单：隐藏会话 / 清空聊天记录
    // -----------------------------------------------------------------

    /**
     * `…` 菜单动作统一入口：隐藏会话（仅本机，不联网）或打开清空聊天记录二次确认。
     * 隐藏/清空在途或确认弹窗打开时，其它菜单动作由 [ChatUiState.menuActionsEnabled] 拦截。
     */
    fun onMenuAction(action: ChatMenuAction) {
        when (action) {
            // 群聊信息是独立全屏覆盖页，由 ChatScreen 的宿主回调直接导航，不经过本状态机。
            ChatMenuAction.GROUP_INFO -> Unit
            ChatMenuAction.PIN -> togglePinned()
            ChatMenuAction.MUTE -> toggleMuted()
            ChatMenuAction.HIDE_CONVERSATION -> hideConversation()
            ChatMenuAction.CLEAR_MESSAGES -> requestClearMessages()
            ChatMenuAction.DISSOLVE_GROUP -> requestDissolveGroup()
        }
    }

    /**
     * 置顶/取消置顶（FFI19 本地 setter；不乐观改排序）：in-flight 禁用菜单；成功等 core 的
     * ConversationPreferenceChanged（菜单状态）+ ConversationsChanged（H4 canonical 快照重排）。
     */
    private fun togglePinned() {
        val snapshot = _state.value
        if (!snapshot.menuActionsEnabled || snapshot.isPodSystem) return
        val pinned = snapshot.pinnedAt == null
        _state.update { it.copy(preferenceInFlight = true) }
        scope.launch {
            try {
                client.setConversationPinned(conversationId, pinned, now())
                // 成功：不本地改 pinnedAt（等 pref 事件）；事件丢失时 applyConversation 也会收敛。
            } catch (e: CoreException) {
                _state.update { it.copy(preferenceInFlight = false) }
                onNonFatal(e.failure)
            }
        }
    }

    /** 免打扰/取消免打扰（FFI19 本地 setter）：成功 pref 事件更新状态；muted=true 的现有通知取消在 NotificationCoordinator。 */
    private fun toggleMuted() {
        val snapshot = _state.value
        if (!snapshot.menuActionsEnabled || snapshot.isPodSystem) return
        val muted = !snapshot.muted
        _state.update { it.copy(preferenceInFlight = true) }
        scope.launch {
            try {
                client.setConversationMuted(conversationId, muted)
            } catch (e: CoreException) {
                _state.update { it.copy(preferenceInFlight = false) }
                onNonFatal(e.failure)
            }
        }
    }

    /** 打开群聊「解散群聊」二次确认（仅 group owner；不调用 core）。 */
    private fun requestDissolveGroup() {
        val snapshot = _state.value
        if (!snapshot.isGroup || !snapshot.isGroupOwner || !snapshot.menuActionsEnabled) return
        _state.update { it.copy(groupDissolveDialog = ChatGroupDissolveDialogState.CONFIRM) }
    }

    /** 取消解散确认：不调用 core，群聊与消息保持不变。 */
    fun dismissGroupDissolveDialog() {
        if (_state.value.groupDissolveDialog != ChatGroupDissolveDialogState.CONFIRM) return
        _state.update { it.copy(groupDissolveDialog = ChatGroupDissolveDialogState.NONE) }
    }

    /**
     * 二次确认后调用 core `dissolveGroup`；成功置 [ChatUiState.groupDissolved] 一次性导航信号，
     * ChatScreen 收到后走既有 onHidden 关闭聊天并回到会话列表（core 已发 ConversationsChanged）。
     */
    fun confirmDissolveGroup() {
        val snapshot = _state.value
        if (snapshot.groupDissolveDialog != ChatGroupDissolveDialogState.CONFIRM) return
        if (!snapshot.isGroupOwner) return
        _state.update { it.copy(groupDissolveDialog = ChatGroupDissolveDialogState.DISSOLVING) }
        scope.launch {
            try {
                client.dissolveGroup(conversationId)
                _state.update {
                    it.copy(
                        groupDissolveDialog = ChatGroupDissolveDialogState.NONE,
                        groupDissolved = true,
                    )
                }
            } catch (e: CoreException) {
                _state.update { it.copy(groupDissolveDialog = ChatGroupDissolveDialogState.NONE) }
                onNonFatal(e.failure)
            }
        }
    }

    /**
     * 隐藏当前会话：调用 `hideConversation(conversationId, now())`（不联网），
     * 成功后置 [ChatUiState.hidden] 由 ChatScreen 回调宿主关闭聊天覆盖层并回到会话列表。
     * 失败走既有 notice 横幅，停留当前页。
     */
    private fun hideConversation() {
        val snapshot = _state.value
        if (!snapshot.menuActionsEnabled) return
        _state.update { it.copy(hideInFlight = true) }
        scope.launch {
            try {
                client.hideConversation(conversationId, now())
                _state.update { it.copy(hideInFlight = false, hidden = true) }
            } catch (e: CoreException) {
                _state.update { it.copy(hideInFlight = false) }
                onNonFatal(e.failure)
            }
        }
    }

    /** 打开「清空聊天记录？」二次确认；无本地消息或其它动作在途时忽略。 */
    private fun requestClearMessages() {
        if (!_state.value.canClearMessages) return
        _state.update { it.copy(clearDialog = ChatClearDialogState.CONFIRM) }
    }

    /** 取消二次确认：不调用 core，消息保持不变。 */
    fun dismissClearDialog() {
        if (_state.value.clearDialog != ChatClearDialogState.CONFIRM) return
        _state.update { it.copy(clearDialog = ChatClearDialogState.NONE) }
    }

    /**
     * 二次确认后清空本机该会话消息（服务端不动）：成功后留在当前页并立即显示空态，
     * 未读归零，`hasMore/loadingOlder` 等挂起标记一并复位；清空前在途的响应按代次丢弃。
     */
    fun confirmClearMessages() {
        val snapshot = _state.value
        if (snapshot.clearDialog != ChatClearDialogState.CONFIRM) return
        if (snapshot.messages.isEmpty()) {
            _state.update { it.copy(clearDialog = ChatClearDialogState.NONE) }
            return
        }
        _state.update { it.copy(clearDialog = ChatClearDialogState.CLEARING) }
        scope.launch {
            try {
                client.clearConversationMessages(conversationId)
                // 清空后 DB 通常已空；用只读 messagesLatest(1) 的 lastSeq 再取一次权威高水位，
                // 覆盖「清空前已入 core 事件队列，但 ViewModel 还没见到那条消息」的高 seq 旧事件。
                // 若此时已有新的真实消息（page 非空），不抬水位，避免把新消息事件也误滤掉。
                val clearedBoundary = try {
                    val page = client.messagesLatest(conversationId, 1)
                    if (page.messages.isEmpty()) page.lastSeq else null
                } catch (_: CoreException) {
                    null
                }
                applyCleared(snapshot, clearedBoundary)
            } catch (e: CoreException) {
                _state.update { it.copy(clearDialog = ChatClearDialogState.NONE) }
                onNonFatal(e.failure)
            }
        }
    }

    /**
     * 清空成功：立即空态（0 条），旧消息不再可见。
     * 旧分页请求靠 [clearEpoch] 失效；已经进入事件流、清空后才送达的旧消息/旧未读靠
     * [clearedThroughSeq] 高水位过滤（事件本身不带 epoch，核心也不会在 clear 时清事件队列）。
     */
    private fun applyCleared(cleared: ChatUiState, clearedBoundary: Long? = null) {
        clearEpoch += 1
        quoteJumpEpoch += 1L
        quoteJumpJob?.cancel()
        quoteJumpJob = null
        highlightJob?.cancel()
        highlightJob = null
        clearedThroughSeq = maxOf(
            clearedThroughSeq,
            cleared.readSeq,
            cleared.lastSeq,
            cleared.messages.maxOfOrNull { it.seq } ?: 0L,
            clearedBoundary ?: 0L,
        )
        clearedMessageKeys = cleared.messages.flatMap { message ->
            listOfNotNull(message.messageId, message.clientMsgId)
        }.toSet()
        _state.update { current ->
            current.copy(
                messages = emptyList(),
                phase = ChatPhase.EMPTY,
                hasMore = false,
                loadingOlder = false,
                error = null,
                unreadCount = 0,
                lastSeq = maxOf(current.lastSeq, clearedThroughSeq),
                clearDialog = ChatClearDialogState.NONE,
                clearRevision = current.clearRevision + 1,
                awaitingWarmStart = false,
                remoteOlderState = RemoteOlderState.IDLE,
                remoteOlderError = null,
                remoteHasMore = null,
                scrollFollow = ChatScrollFollowLogic.onMessagesCleared(current.scrollFollow),
                quoteTarget = null,
                quoteSources = emptyMap(),
                quoteJump = null,
                quoteJumpLoading = false,
                highlightMessageKey = null,
            )
        }
    }

    // -----------------------------------------------------------------
    // 事件
    // -----------------------------------------------------------------

    private fun observeEvents() {
        scope.launch {
            client.events.collect(::handleEvent)
        }
    }

    /** I-01：warm 成功后按会话重读本地最新窗口（replace，不是 merge）。 */
    private fun observeWarmStartResults() {
        scope.launch {
            client.warmStartResults.collect { outcome ->
                if (!outcome.stale && outcome.conversationId == conversationId) {
                    reloadWindowAfterWarm()
                }
            }
        }
    }

    /**
     * I-01 窗口替换：core 的 commit_warm_start 已在同一事务 DELETE 旧窗口 seq<h 并 emit 新窗口的
     * MessageAppended(replay=true) + ConversationsChanged。仅合并 replay 会把旧岛留在 state 里，
     * 因此这里纯本地重读 `messagesLatest` 并用整页结果**替换** state.messages/hasMore/lastSeq。
     *
     * clearEpoch 同时充当窗口代次：递增后旧首屏/旧更早页的迟到响应全部作废；旧的 in-flight older
     * 请求被取消；remote older 状态随新窗口重置。RESUMED 时在新窗口落定后按既有“进入即已读”
     * 语义补一次 markReadLatest（replay 事件本身不触发已读，见 I-07）。
     */
    private fun reloadWindowAfterWarm() {
        windowReloadJob?.cancel()
        clearEpoch += 1
        val epoch = clearEpoch
        olderJob?.cancel()
        olderJob = null
        windowReloadJob = scope.launch {
            launch { loadConversationMeta(epoch) }
            try {
                val page = client.messagesLatest(conversationId, PodCoreLimits.MESSAGE_PAGE_SIZE)
                if (epoch != clearEpoch) return@launch
                _state.update { current ->
                    current.copy(
                        messages = page.messages,
                        hasMore = page.hasMore,
                        phase = if (page.messages.isEmpty()) ChatPhase.EMPTY else ChatPhase.CONTENT,
                        error = null,
                        lastSeq = maxOf(current.lastSeq, page.lastSeq),
                        loadingOlder = false,
                        awaitingWarmStart = false,
                        remoteOlderState = RemoteOlderState.IDLE,
                        remoteOlderError = null,
                        remoteHasMore = null,
                        scrollFollow = ChatScrollFollowLogic.onWindowReplaced(current.scrollFollow),
                        // warm 替换窗口：清 host-only quote 原文缓存（DB pointer 原样保留）。
                        quoteSources = emptyMap(),
                    )
                }
                if (screenActive) markReadLatest()
            } catch (e: CoreException) {
                if (epoch != clearEpoch) return@launch
                _state.update { current ->
                    current.copy(
                        loadingOlder = false,
                        awaitingWarmStart = false,
                        phase = if (current.messages.isEmpty()) ChatPhase.EMPTY else current.phase,
                    )
                }
                onNonFatal(e.failure)
            }
        }
    }

    private fun handleEvent(event: CoreEvent) {
        when (event) {
            is CoreEvent.MessageAppended -> onMessage(event.message, replay = event.replay, appended = true)
            is CoreEvent.MessageUpdated -> onMessage(event.message, replay = event.replay, appended = false)
            is CoreEvent.ConversationChanged -> if (event.conversation.conversationId == conversationId) {
                applyConversation(event.conversation)
            }
            // FFI19：pin/mute 即时更新菜单状态；不刷新 messages，不 Reset/不清 dedupe。
            is CoreEvent.ConversationPreferenceChanged -> if (event.conversationId == conversationId) {
                _state.update {
                    it.copy(
                        pinnedAt = event.pinnedAt,
                        muted = event.muted,
                        preferenceInFlight = false,
                    )
                }
            }
            is CoreEvent.ReadUpdated -> if (event.conversationId == conversationId) applyRead(event)
            is CoreEvent.TypingChanged -> if (event.conversationId == conversationId) applyTyping(event)
            is CoreEvent.ConnectionChanged -> _state.update { it.copy(connectionPhase = event.phase) }
            is CoreEvent.AuthRequired -> _state.update {
                it.copy(notice = CoreFailure.AuthRequired(event.reason).toUiError())
            }
            CoreEvent.Shutdown -> _state.update {
                it.copy(connectionPhase = ConnectionPhase.TERMINAL)
            }
            // `net.send` 的失败已经由乐观消息行（FAILED + 重试）与命令异常表达；
            // `net.typing` 是尽力而为的瞬时状态（服务端会对连续 start/stop 限流 429），
            // 两者都不叠加“同步异常”横幅（真实 core 发送失败会同时发 MessageUpdated 与 Event::Error）。
            is CoreEvent.Error -> if (event.scope != "net.send" && event.scope != "net.typing") {
                _state.update {
                    it.copy(
                        notice = UiError(
                            message = uiText(R.string.chat_error_sync),
                            code = "event.${event.scope}",
                            retryable = true,
                        ),
                    )
                }
            }
            // core 启动可能晚于页面创建（启动期竞态）：首屏失败了就补加载一次。
            is CoreEvent.SessionStarted -> if (_state.value.phase == ChatPhase.ERROR) retryInitial()
            is CoreEvent.ConversationsChanged -> {
                refreshAwaitingWarmStart()
                // core 群管理操作只发 ConversationsChanged（不另发 ConversationChanged）：
                // 重查本地会话快照，更新 title/members/settings（群菜单 owner 权限也随之重算）。
                refreshConversationMeta()
            }
            is CoreEvent.SessionStateChanged -> if (event.state !is SessionState.Authenticated) {
                // 登出/待批：清引用/跳转/高亮等会话内临时 UI（不触碰 core 偏好 DB）。
                clearTransientQuoteState()
            }
            is CoreEvent.DeviceRequest,
            is CoreEvent.AttachmentUploadUpdated,
            is CoreEvent.MomentCreated,
            is CoreEvent.MomentUpdated,
            is CoreEvent.MomentDeleted,
            -> Unit // 聊天页不消费这些事件（根路由/列表页负责）
        }
    }

    /**
     * I-07：replay=true 是 warm / backfill / loadOlder 的历史回放，只合并窗口，不能按“新消息”
     * 自动已读（read/unread 由 core 的 /conversations 与显式 markRead 决定）；普通新消息仍按
     * RESUMED 自动已读。
     */
    private fun onMessage(message: Message, replay: Boolean = false, appended: Boolean = false) {
        if (message.conversationId != conversationId) return
        if (isStaleClearedMessage(message)) return
        _state.update { current ->
            val merged = ChatMessageLogic.mergeMessage(current.messages, message)
            val lastSeq = maxOf(current.lastSeq, message.seq)
            // 只有「非 replay 的 MessageAppended + seq 大于已有最大 seq + 非已存在行」才算新尾。
            // MessageUpdated / 乐观回显 / warm/backfill replay / 更早前插都不会计入 missed。
            val newTail = appended && !replay &&
                ChatScrollFollowLogic.isNewTailMessage(current.messages, message)
            val nextScrollFollow = ChatScrollFollowLogic.onNewTailMessage(current.scrollFollow, newTail)
            if (merged.isEmpty()) {
                current.copy(
                    messages = merged,
                    phase = ChatPhase.EMPTY,
                    lastSeq = lastSeq,
                    scrollFollow = nextScrollFollow,
                )
            } else {
                current.copy(
                    messages = merged,
                    phase = ChatPhase.CONTENT,
                    lastSeq = lastSeq,
                    scrollFollow = nextScrollFollow,
                )
            }
        }
        if (screenActive && !replay && !message.isMine && message.seq > 0L) markReadLatest()
    }

    /** 清空前已存在的消息事件可能在清空成功后才从 SharedFlow 送达，不能写回空窗口。 */
    private fun isStaleClearedMessage(message: Message): Boolean {
        if (message.seq > 0L) return message.seq <= clearedThroughSeq
        return clearedMessageKeys.any { key -> key == message.messageId || key == message.clientMsgId }
    }

    private fun applyConversation(summary: ConversationSummary) {
        _state.update { current ->
            // 已读游标只进不退：比本地已读更旧的会话快照不能把未读「复活」。
            val summaryIsNewer = summary.readSeq >= current.readSeq
            // 清空前已入队的旧 ConversationChanged 也可能在清空后才送达：它在清空水位内，
            // 不能把旧 unreadCount 写回来；清空后真正的新消息 lastSeq 高于水位，仍可更新。
            val staleAfterClear = clearedThroughSeq > 0L &&
                summary.lastSeq <= clearedThroughSeq &&
                summary.readSeq <= clearedThroughSeq
            // 真实 title 非空 → 覆盖 hint；真实 title 为空且当前仍只是 hint → 清回空（让顶栏
            // 走解析完成后的现状 fallback）；真实标题之后收到空 summary 仍沿用旧 title 不回退。
            val nextTitle = when {
                summary.title.isNotBlank() -> summary.title
                initialTitleHint.isNotEmpty() && current.title == initialTitleHint -> ""
                else -> current.title
            }
            current.copy(
                title = nextTitle,
                // core/ConversationChanged 给过真实元数据 → 空 title 才允许顶栏用现状兜底。
                titleResolved = true,
                pinnedAt = summary.pinnedAt,
                muted = summary.muted,
                // 权威 summary 也收敛 pin/mute in-flight（事件可能丢失时的兜底）。
                preferenceInFlight = false,
                readSeq = maxOf(current.readSeq, summary.readSeq),
                unreadCount = if (summaryIsNewer && !staleAfterClear) {
                    summary.unreadCount.coerceAtLeast(0)
                } else {
                    current.unreadCount
                },
                lastSeq = maxOf(current.lastSeq, summary.lastSeq),
                // 结构 DTO 单一来源：群成员/settings/type 都来自同一 ConversationSummary；
                // owner/myRole/memberCount 不存储，由 GroupChatLogic 从 members 推导。
                conversationType = summary.type,
                members = summary.members,
                settings = summary.settings,
            )
        }
    }

    private fun applyRead(event: CoreEvent.ReadUpdated) {
        if (event.peer) return // 1.0 不做「对方已读」UI；对端游标不覆盖本机未读
        // 清空前已入队的旧 ReadUpdated 可带旧 unread 在清空后送达：水位内的读事件不得复活未读。
        if (clearedThroughSeq > 0L && event.readSeq <= clearedThroughSeq) return
        _state.update {
            it.copy(
                readSeq = maxOf(it.readSeq, event.readSeq),
                unreadCount = event.unread.coerceAtLeast(0),
            )
        }
    }

    private fun applyTyping(event: CoreEvent.TypingChanged) {
        if (event.typing && isSelfMember(event.member)) return
        if (!event.typing) {
            peerTypingJob?.cancel()
            _state.update { it.copy(peerTyping = null) }
            return
        }
        // 缺失展示名时留空，由聊天页顶栏按资源文案兜底（`chat_sender_fallback_account`）。
        val label = event.member.displayName?.takeIf { it.isNotBlank() }.orEmpty()
        val remainingMs = (event.expiresAt - now()).coerceAtLeast(0L)
        peerTypingJob?.cancel()
        _state.update {
            it.copy(peerTyping = PeerTyping(event.member.id, label, event.expiresAt))
        }
        peerTypingJob = scope.launch {
            delay(remainingMs)
            _state.update { current ->
                if (current.peerTyping?.expiresAt == event.expiresAt) {
                    current.copy(peerTyping = null)
                } else {
                    current
                }
            }
        }
    }

    private fun isSelfMember(member: MemberRef): Boolean {
        if (member.kind != MemberKind.ACCOUNT) return false
        val me = (client.sessionState.value as? SessionState.Authenticated)?.account?.accountId
        return me != null && member.id == me
    }

    // -----------------------------------------------------------------
    // 首屏 / 已读 / 发送状态
    // -----------------------------------------------------------------

    private fun loadInitial() {
        loadJob?.cancel()
        val epoch = clearEpoch
        _state.update {
            it.copy(
                phase = ChatPhase.LOADING,
                error = null,
                scrollFollow = ChatScrollFollowLogic.onConversationSwitched(it.scrollFollow, conversationId),
            )
        }
        loadJob = scope.launch {
            // 标题/已读元数据与首屏消息并行：真实 core 下 conversations() 可能要走同步快照，
            // 不让它挡在 messagesLatest() 前面，首屏内容可以更早绘制。
            launch { loadConversationMeta(epoch) }
            try {
                val page = client.messagesLatest(conversationId, PodCoreLimits.MESSAGE_PAGE_SIZE)
                if (epoch != clearEpoch) return@launch
                // 本地首屏为空但 core 仍有 warm_pending：这是「正在取窗口」，不能展示「还没有消息」。
                val warmPending = if (page.messages.isEmpty()) hasPendingWarmStart() else false
                if (epoch != clearEpoch) return@launch
                _state.update { current ->
                    val merged = ChatMessageLogic.mergePage(current.messages, page)
                    val awaiting = warmPending && merged.isEmpty()
                    current.copy(
                        messages = merged,
                        hasMore = page.hasMore,
                        phase = when {
                            merged.isNotEmpty() -> ChatPhase.CONTENT
                            awaiting -> ChatPhase.LOADING
                            else -> ChatPhase.EMPTY
                        },
                        error = null,
                        lastSeq = maxOf(current.lastSeq, page.lastSeq),
                        awaitingWarmStart = awaiting,
                    )
                }
                // 首屏响应可能在退后台之后才回来：只有页面仍处于 RESUMED 才可自动已读。
                // （若响应早于 LifecycleResumeEffect：onScreenResumed 自己会补一次 markReadLatest。）
                if (screenActive) markReadLatest()
            } catch (e: CoreException) {
                if (epoch != clearEpoch) return@launch
                applyFatal(e.failure)
            }
        }
    }

    /** 只重读本地会话元数据（ConversationsChanged 后刷新群 title/members/settings；不联网）。 */
    private fun refreshConversationMeta() {
        val epoch = clearEpoch
        scope.launch { loadConversationMeta(epoch) }
    }

    private suspend fun hasPendingWarmStart(): Boolean = try {
        client.pendingWarmStarts().any { it.conversationId == conversationId }
    } catch (_: CoreException) {
        false
    }

    /**
     * 由 ConversationsChanged（core 新 pending/warm 成功后都会发）重查 pending；不轮询。
     * 空态会话也重查，避免「原来 pending 后来才被 core 标记」时一直误报没有消息。
     */
    private fun refreshAwaitingWarmStart() {
        val snapshot = _state.value
        if (warmCheckJob?.isActive == true) return
        if (!snapshot.awaitingWarmStart && snapshot.phase != ChatPhase.EMPTY) return
        val epoch = clearEpoch
        warmCheckJob = scope.launch {
            val pending = hasPendingWarmStart()
            if (epoch != clearEpoch) return@launch
            val wasAwaiting = _state.value.awaitingWarmStart
            _state.update { current ->
                when {
                    pending -> current.copy(
                        awaitingWarmStart = true,
                        phase = if (current.messages.isEmpty()) ChatPhase.LOADING else current.phase,
                    )
                    // pending 由 true→false = warm 已成功：不在旧/空 messages 上先落 EMPTY，
                    // 等下面的 messagesLatest 替换（I-01）完成后再定 CONTENT/EMPTY。
                    wasAwaiting -> current.copy(awaitingWarmStart = false)
                    else -> current.copy(
                        awaitingWarmStart = false,
                        phase = when {
                            current.messages.isNotEmpty() -> ChatPhase.CONTENT
                            current.phase == ChatPhase.LOADING -> ChatPhase.EMPTY
                            else -> current.phase
                        },
                    )
                }
            }
            if (!pending && wasAwaiting && windowReloadJob?.isActive != true) {
                reloadWindowAfterWarm()
            }
        }
    }

    private suspend fun loadConversationMeta(epoch: Long) {
        try {
            val summary = client.conversations().firstOrNull { it.conversationId == conversationId }
            if (epoch != clearEpoch) return
            if (summary == null) {
                // 查询已返回但本地没有该会话：真实 title 为空（加载已结束），可走现状兜底。
                _state.update { it.copy(titleResolved = true) }
                return
            }
            applyConversation(summary)
            // M4 联系人删除：服务端把已删 agent 的 DM 变为只读；客户端按「本地还有该会话，
            // 但联系人列表里已没有这个 agent」派生只读（历史保留、输入框隐藏）。失败时按可写处理，
            // 服务端仍会拒绝并返回 conversation_read_only（安全兜底在服务端）。
            val readOnly = if (summary.type == ConversationType.DM_AGENT) {
                try {
                    val ownedAgentIds = client.agents().map { it.agentId }.toSet()
                    summary.members.any { member ->
                        member.kind == MemberKind.AGENT && member.id !in ownedAgentIds
                    }
                } catch (_: CoreException) {
                    false
                }
            } else {
                false
            }
            if (epoch != clearEpoch) return
            _state.update { it.copy(readOnly = readOnly) }
        } catch (e: CoreException) {
            if (epoch != clearEpoch) return
            onNonFatal(e.failure)
        }
    }

    private fun applyFatal(failure: CoreFailure) {
        if (failure is CoreFailure.Cancelled) return
        val error = failure.toUiError()
        _state.update { current ->
            if (current.messages.isEmpty()) {
                current.copy(phase = ChatPhase.ERROR, error = error)
            } else {
                current.copy(phase = ChatPhase.CONTENT, notice = error)
            }
        }
    }

    /** 收/发消息后标记已读：本地先清未读，网络失败不回滚（`bridge-usage.md` §4.9）。 */
    private fun markReadLatest() {
        // transient 引用 jump 期间不调用 markRead/不改 unread/readSeq。
        if (_state.value.quoteJump != null) return
        val snapshot = _state.value
        val readSeq = ChatMessageLogic.maxConfirmedSeq(snapshot.messages)
        if (readSeq <= 0L || readSeq <= snapshot.readSeq) return
        _state.update { it.copy(readSeq = maxOf(it.readSeq, readSeq), unreadCount = 0) }
        scope.launch {
            try {
                client.markRead(conversationId, readSeq)
            } catch (e: CoreException) {
                onNonFatal(e.failure)
            }
        }
    }

    private fun settleRow(settled: Message) {
        _state.update { current ->
            current.copy(
                messages = ChatMessageLogic.mergeMessage(current.messages, settled),
                notice = null,
            )
        }
    }

    private fun failRowIfUnsettled(
        clientMsgId: String,
        failure: CoreFailure,
        noticeOverride: UiError? = null,
    ) {
        if (failure is CoreFailure.Cancelled) return
        _state.update { current ->
            val index = current.messages.indexOfFirst { it.clientMsgId == clientMsgId }
            val messages = if (index >= 0 && current.messages[index].state.isPending) {
                current.messages.toMutableList().apply {
                    this[index] = this[index].copy(state = MessageState.FAILED)
                }
            } else {
                current.messages
            }
            current.copy(messages = messages, notice = noticeOverride ?: failure.toUiError())
        }
    }

    /** 带附件发送重试的 404/409/400 用附件专属文案（契约 §3.4：过期/已用/非法）。 */
    private fun attachmentRetryNotice(failure: CoreFailure): UiError? {
        val protocol = failure as? CoreFailure.Protocol ?: return null
        val message = when (protocol.status) {
            404 -> uiText(R.string.attachment_upload_error_expired)
            409 -> uiText(R.string.attachment_upload_error_conflict)
            400 -> uiText(R.string.attachment_upload_error_invalid)
            else -> return null
        }
        return UiError(message = message, code = failure.code, retryable = failure.retryable)
    }

    private fun optimisticMessage(
        text: String,
        clientMsgId: String,
        attachments: List<com.pod.app.bridge.AttachmentInfo> = emptyList(),
        replyToId: String? = null,
        replyToSeq: Long? = null,
    ): Message {
        val me = (client.sessionState.value as? SessionState.Authenticated)?.account
        return Message(
            rowId = tempRowIdSeed++,
            conversationId = conversationId,
            messageId = null,
            clientMsgId = clientMsgId,
            seq = 0L,
            atMs = now(),
            sender = MessageSender(SenderKind.ACCOUNT, me?.accountId, me?.nickname),
            text = text,
            state = MessageState.PENDING,
            isMine = true,
            attachments = attachments,
            replyToId = replyToId,
            replyToSeq = replyToSeq,
        )
    }

    // -----------------------------------------------------------------
    // typing 上报
    // -----------------------------------------------------------------

    private fun scheduleTypingIdle() {
        typingIdleJob?.cancel()
        typingIdleJob = scope.launch {
            delay(TypingThrottle.DEFAULT_WINDOW_MS)
            if (typingThrottle.onIdle()) reportTyping(false)
        }
    }

    private fun reportTyping(typing: Boolean) {
        scope.launch {
            try {
                client.setTyping(conversationId, typing)
            } catch (e: CoreException) {
                // typing 是尽力而为的瞬时提示：429/网络抖动不弹横幅，也不影响收发；
                // 认证失效由 core 的 AuthRequired 事件与根路由处理。
            }
        }
    }

    /** 非阻塞错误：`Cancelled` 静默（主动取消不弹提示），其余进可关闭横幅。 */
    private fun onNonFatal(failure: CoreFailure) {
        when (failure) {
            CoreFailure.Cancelled -> Unit
            else -> _state.update { it.copy(notice = failure.toUiError()) }
        }
    }

    private companion object {
        /** 本地命中/jump 后高亮持续（约 2s）。 */
        const val HIGHLIGHT_DURATION_MS: Long = 2_000L
    }
}
