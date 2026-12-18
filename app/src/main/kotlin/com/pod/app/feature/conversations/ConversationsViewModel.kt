package com.pod.app.feature.conversations

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.feature.podsystem.PodSystemContract
import com.pod.app.feature.podsystem.PodSystemConversation
import com.pod.app.feature.podsystem.PodSystemStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 会话列表状态持有者。
 *
 * - 首屏与下拉刷新都走**本地快照** `conversations()`（不联网，core 负责同步）；
 * - 先订阅 `events` 再做查询：`ConversationChanged` 做行内增量更新，
 *   `ConversationsChanged` 触发一次快照重查（结构变化，如新会话）；
 * - 刷新失败时保留已有内容（`phase = CONTENT` + 横幅），首屏失败才是整页错误态；
 * - **Pod系统**（M4 §4.2）：传入 [podSystem] 时，把本地合成的 `pod_system` 行按普通会话规则
 *   合并进列表（置顶普通会话在前，其余按 `lastMessageAt` 倒序；系统行时间 = 最近系统活动，
 *   无活动为 0）。已认证时始终存在（即使线程为空 → 正常空态「暂无系统通知」）；
 *   未认证/登出时移除。系统行的未读计入 `totalUnread`（页面标题角标）。
 *   该行不来自 core `conversations()`，也不走 `ConversationChanged/ReadUpdated`。
 *
 * @param externalScope 单测注入 `CoroutineScope(Dispatchers.Unconfined)`；生产传 `null` 用
 *   `viewModelScope`。
 * @param podSystem Pod系统 本地状态（生产由 `PodApp` 创建并传入；测试不传时保持旧行为——无系统行）。
 */
class ConversationsViewModel(
    private val client: PodCoreClient,
    private val externalScope: CoroutineScope? = null,
    private val podSystem: PodSystemStore? = null,
) : ViewModel() {

    private val scope: CoroutineScope get() = externalScope ?: viewModelScope

    private val _state = MutableStateFlow(ConversationsUiState())

    /** 会话列表唯一状态源。 */
    val state: StateFlow<ConversationsUiState> = _state.asStateFlow()

    private var loadJob: Job? = null

    init {
        observeEvents()
        observePodSystem()
        load(refreshing = false)
    }

    /** 下拉刷新 / 顶栏刷新按钮：重查本地快照。 */
    fun refresh() {
        load(refreshing = true)
    }

    /** 整页错误态的「重试」。 */
    fun retry() {
        load(refreshing = false)
    }

    /** 关闭刷新失败横幅。 */
    fun dismissError() {
        _state.update { it.copy(error = null) }
    }

    private fun load(refreshing: Boolean) {
        if (loadJob?.isActive == true) return
        _state.update { current ->
            current.copy(
                refreshing = refreshing,
                error = null,
                phase = if (current.conversations.isEmpty()) ConversationsPhase.LOADING else current.phase,
            )
        }
        loadJob = scope.launch {
            // 已订阅事件流（not replaying）：这里补的是「命令开始前的状态」；
            // 与事件之间可能重复，merge 逻辑按 conversationId 去重/覆盖，幂等。
            try {
                val snapshot = ConversationsLogic.applySnapshot(client.conversations())
                _state.update { current ->
                    val merged = ConversationsLogic.mergeSystem(snapshot, currentSystemSummary())
                    current.copy(
                        conversations = merged,
                        phase = if (merged.isEmpty()) ConversationsPhase.EMPTY else ConversationsPhase.CONTENT,
                        refreshing = false,
                        error = null,
                    )
                }
            } catch (e: CoreException) {
                if (e.failure is CoreFailure.Cancelled) {
                    _state.update { it.copy(refreshing = false) }
                    return@launch
                }
                val error = e.failure.toUiError()
                _state.update { current ->
                    current.copy(
                        refreshing = false,
                        phase = if (current.conversations.isEmpty()) {
                            ConversationsPhase.ERROR
                        } else {
                            ConversationsPhase.CONTENT
                        },
                        error = error,
                    )
                }
            }
        }
    }

    private fun observeEvents() {
        scope.launch {
            client.events.collect { event ->
                when (event) {
                    is CoreEvent.ConversationChanged -> {
                        // `pod_system` 是本地合成行，不接收 core 的会话增量（防止被真实会话覆盖/重复）。
                        if (PodSystemContract.isPodSystemConversation(event.conversation.conversationId)) {
                            return@collect
                        }
                        _state.update { current ->
                            current.copy(
                                conversations = withSystem(
                                    ConversationsLogic.upsert(current.conversations, event.conversation),
                                ),
                                phase = ConversationsPhase.CONTENT,
                            )
                        }
                    }
                    // 结构变化（新增/删除会话、清库）：重查本地快照；行内增删不在这里猜测。
                    is CoreEvent.ConversationsChanged -> load(refreshing = false)
                    // core 启动晚于页面创建（启动期竞态）：启动后补一次快照查询。
                    is CoreEvent.SessionStarted -> load(refreshing = false)
                    // 重新登录/切账号成功后重查列表（登出时保留现状，与旧行为一致；系统行由 store 清除）。
                    is CoreEvent.SessionStateChanged -> if (event.state is SessionState.Authenticated) {
                        load(refreshing = false)
                    }
                    is CoreEvent.ReadUpdated -> if (!event.peer && !PodSystemContract.isPodSystemConversation(event.conversationId)) {
                        _state.update { current ->
                            current.copy(
                                conversations = withSystem(
                                    ConversationsLogic.applyRead(
                                        current.conversations,
                                        event.conversationId,
                                        event.readSeq,
                                        event.unread,
                                    ),
                                ),
                            )
                        }
                    }
                    else -> Unit // 消息/typing/连接/DeviceRequest 等事件由聊天页/系统 store 消费
                }
            }
        }
    }

    /** 订阅 Pod系统 本地状态：已认证时始终把系统行按普通会话排序合并进列表。 */
    private fun observePodSystem() {
        val store = podSystem ?: return
        scope.launch {
            store.state.collect { podState ->
                val summary = PodSystemConversation.summary(podState, store.nowMs())
                _state.update { current ->
                    val merged = ConversationsLogic.mergeSystem(current.conversations, summary)
                    val phase = when {
                        merged.isNotEmpty() -> ConversationsPhase.CONTENT
                        current.phase == ConversationsPhase.LOADING -> ConversationsPhase.LOADING
                        current.phase == ConversationsPhase.ERROR -> ConversationsPhase.ERROR
                        else -> ConversationsPhase.EMPTY
                    }
                    current.copy(conversations = merged, phase = phase)
                }
            }
        }
    }

    /** 当前 Pod系统 会话行（未认证/未注入 store 时为 null）。 */
    private fun currentSystemSummary(): ConversationSummary? {
        val store = podSystem ?: return null
        return PodSystemConversation.summary(store.state.value, store.nowMs())
    }

    /** 有 store 时按普通会话规则重排（含系统行）；没有 store 时保持旧快照顺序语义。 */
    private fun withSystem(conversations: List<ConversationSummary>): List<ConversationSummary> =
        if (podSystem == null) {
            conversations
        } else {
            ConversationsLogic.mergeSystem(conversations, currentSystemSummary())
        }
}
