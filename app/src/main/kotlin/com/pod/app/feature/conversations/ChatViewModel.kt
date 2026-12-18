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
 */
class ChatViewModel(
    private val conversationId: String,
    private val client: PodCoreClient,
    private val externalScope: CoroutineScope? = null,
    private val now: () -> Long = { System.currentTimeMillis() },
) : ViewModel() {

    private val scope: CoroutineScope get() = externalScope ?: viewModelScope
    private val typingThrottle = TypingThrottle(now = now)

    private val _state = MutableStateFlow(
        ChatUiState(
            conversationId = conversationId,
            connectionPhase = client.connectionPhase.value,
        ),
    )

    /** 聊天页唯一状态源（Compose 用 `collectAsStateWithLifecycle` 订阅）。 */
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var olderJob: Job? = null
    private var typingIdleJob: Job? = null
    private var peerTypingJob: Job? = null

    /** 页面是否处于 RESUMED：决定收到新消息时是否自动已读。 */
    private var screenActive = false

    /** 本地乐观行的临时 rowId（Long.MIN_VALUE 起递增，保证排在所有已确认行之后且保持发送顺序）。 */
    private var tempRowIdSeed: Long = Long.MIN_VALUE

    /**
     * 清空代次：每次清空成功 +1。清空前发出的首屏/历史分页/会话元数据响应返回时代次已变，
     * 直接丢弃，避免把旧消息（或旧未读）重新写回刚清空的状态。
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
        loadInitial()
    }

    // -----------------------------------------------------------------
    // 查询 / 分页
    // -----------------------------------------------------------------

    /** 首屏错误页的「重试」。 */
    fun retryInitial() {
        loadInitial()
    }

    /**
     * 上滑加载更早：`messagesBefore(beforeSeq = 当前窗口 headSeq)`；
     * `hasMore == false` 或 `headSeq <= 1` 时停止（[ChatMessageLogic.canLoadOlder]）。
     *
     * 前插不会导致滚动跳动：Compose 侧 `LazyColumn` 用稳定 `message.listKey` 作为 key，
     * 更早消息追加在列表尾部（`reverseLayout` 下的「上方」），既有可见项的 key/offset 不变。
     */
    fun loadOlder() {
        val snapshot = _state.value
        if (snapshot.loadingOlder || !snapshot.canLoadOlder) return
        if (olderJob?.isActive == true) return
        val beforeSeq = snapshot.headSeq ?: return
        val epoch = clearEpoch
        _state.update { it.copy(loadingOlder = true) }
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
        if (body.isEmpty()) return null
        if (_state.value.readOnly) return null
        onDraftCleared()
        val clientMsgId = ClientMsgIds.newId()
        _state.update { current ->
            current.copy(
                messages = ChatMessageLogic.mergeMessage(current.messages, optimisticMessage(body, clientMsgId)),
                phase = ChatPhase.CONTENT,
                error = null,
            )
        }
        scope.launch {
            try {
                settleRow(client.sendText(conversationId, body, clientMsgId))
            } catch (e: CoreException) {
                failRowIfUnsettled(clientMsgId, e.failure)
            }
        }
        return clientMsgId
    }

    /**
     * 重试失败发送：**复用同 `clientMsgId`**（[PodCoreClient.retrySend]），不新增行。
     * 只有 `FAILED` 行可重试（`SYNCED` 已发出、`PENDING` 在途）。
     */
    fun retry(clientMsgId: String) {
        if (_state.value.readOnly) return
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
                settleRow(client.retrySend(clientMsgId))
            } catch (e: CoreException) {
                failRowIfUnsettled(clientMsgId, e.failure)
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
    // 顶栏 `…` 菜单：隐藏会话 / 清空聊天记录
    // -----------------------------------------------------------------

    /**
     * `…` 菜单动作统一入口：隐藏会话（仅本机，不联网）或打开清空聊天记录二次确认。
     * 隐藏/清空在途或确认弹窗打开时，其它菜单动作由 [ChatUiState.menuActionsEnabled] 拦截。
     */
    fun onMenuAction(action: ChatMenuAction) {
        when (action) {
            ChatMenuAction.HIDE_CONVERSATION -> hideConversation()
            ChatMenuAction.CLEAR_MESSAGES -> requestClearMessages()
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

    private fun handleEvent(event: CoreEvent) {
        when (event) {
            is CoreEvent.MessageAppended -> onMessage(event.message)
            is CoreEvent.MessageUpdated -> onMessage(event.message)
            is CoreEvent.ConversationChanged -> if (event.conversation.conversationId == conversationId) {
                applyConversation(event.conversation)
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
            is CoreEvent.SessionStateChanged,
            is CoreEvent.ConversationsChanged,
            is CoreEvent.DeviceRequest,
            is CoreEvent.MomentCreated,
            is CoreEvent.MomentUpdated,
            is CoreEvent.MomentDeleted,
            -> Unit // 聊天页不消费这些事件（根路由/列表页负责）
        }
    }

    private fun onMessage(message: Message) {
        if (message.conversationId != conversationId) return
        if (isStaleClearedMessage(message)) return
        _state.update { current ->
            val merged = ChatMessageLogic.mergeMessage(current.messages, message)
            val lastSeq = maxOf(current.lastSeq, message.seq)
            if (merged.isEmpty()) {
                current.copy(messages = merged, phase = ChatPhase.EMPTY, lastSeq = lastSeq)
            } else {
                current.copy(messages = merged, phase = ChatPhase.CONTENT, lastSeq = lastSeq)
            }
        }
        if (screenActive && !message.isMine && message.seq > 0L) markReadLatest()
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
            current.copy(
                title = summary.title.ifBlank { current.title },
                readSeq = maxOf(current.readSeq, summary.readSeq),
                unreadCount = if (summaryIsNewer && !staleAfterClear) {
                    summary.unreadCount.coerceAtLeast(0)
                } else {
                    current.unreadCount
                },
                lastSeq = maxOf(current.lastSeq, summary.lastSeq),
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
        _state.update { it.copy(phase = ChatPhase.LOADING, error = null) }
        loadJob = scope.launch {
            // 标题/已读元数据与首屏消息并行：真实 core 下 conversations() 可能要走同步快照，
            // 不让它挡在 messagesLatest() 前面，首屏内容可以更早绘制。
            launch { loadConversationMeta(epoch) }
            try {
                val page = client.messagesLatest(conversationId, PodCoreLimits.MESSAGE_PAGE_SIZE)
                if (epoch != clearEpoch) return@launch
                _state.update { current ->
                    val merged = ChatMessageLogic.mergePage(current.messages, page)
                    current.copy(
                        messages = merged,
                        hasMore = page.hasMore,
                        phase = if (merged.isEmpty()) ChatPhase.EMPTY else ChatPhase.CONTENT,
                        error = null,
                        lastSeq = maxOf(current.lastSeq, page.lastSeq),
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

    private suspend fun loadConversationMeta(epoch: Long) {
        try {
            val summary = client.conversations().firstOrNull { it.conversationId == conversationId }
                ?: return
            if (epoch != clearEpoch) return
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

    private fun failRowIfUnsettled(clientMsgId: String, failure: CoreFailure) {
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
            current.copy(messages = messages, notice = failure.toUiError())
        }
    }

    private fun optimisticMessage(text: String, clientMsgId: String): Message {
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
}
