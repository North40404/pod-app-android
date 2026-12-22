package com.pod.app.feature.notifications

import com.pod.app.bridge.BridgeLog
import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.EmptyNotificationGateConversation
import com.pod.app.bridge.NotificationGateAction
import com.pod.app.bridge.NotificationGateContent
import com.pod.app.bridge.NotificationGateConversation
import com.pod.app.bridge.NotificationGateHost
import com.pod.app.bridge.NotificationGateInput
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.bridge.toNotificationGateConversation
import com.pod.app.feature.podsystem.PodSystemContract
import com.pod.app.feature.podsystem.PodSystemStore
import com.pod.app.platform.AppPrefs
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 根级本地通知协调器（H2 / FFI18；1.0 仍仅进程存活时由 CoreEvent 触发，不接 FCM/无前台服务）。
 *
 * **薄适配器**：通知资格/去重/节流/标题正文/设备请求规则全部在 core `NotificationGate`；
 * host 只提供会话 meta / host flags / 单调 nowMs，并消费 `notificationDispatch` 返回的
 * None/Show/Cancel。这里不保留本地资格、去重或文案实现。
 *
 * **A1 顺序（硬约束）**：只订阅一条 `core.events` 流；`SessionStateChanged`（Authenticated/
 * LoggedOut/PendingApproval）、`AuthRequired`、`Shutdown` 在同一个有序 event worker 内**同步**先
 * dispatch Reset，再处理流中的后续 MessageAppended/DeviceRequest/ReadUpdated。绝不使用独立
 * `sessionState` collector 重置 gate（StateFlow 与事件流无联合全序，会漏掉迟到旧 seq 或跨账号泄漏）。
 *
 * **无门 collector**：core.events collector 只把事件放入无界 FIFO queue（trySend），绝不在该
 * collector 内调 notificationDispatch/withFfi 或 preload。真正 dispatch/preload 在独立 event worker：
 * pump 持 ffiGate 发 >128 条单批事件时 collector 可立即排空 SharedFlow，不会与 withFfi 互等；
 * worker 等 gate 释放后仍按原队列顺序逐条 dispatch，Reset→消息顺序不变。
 *
 * host 仍保留：会话 meta 缓存（title/unread/muted/is_group）、authenticated flag、prefs/系统权限/
 * AppVisibility/activeConversationId、PodSystemStore（unread 展示与归零 cancel）。
 *
 * @param isAppVisible 应用是否可见（生产 = AppVisibility.isVisible()）
 * @param activeConversationId 当前打开的会话 id（可见且相等时 gate 抑制）；空白按 null 传
 * @param isSystemNotificationEnabled 系统层是否允许通知（权限/总开关/渠道）
 * @param podSystem Pod系统 store：Show 时用其 unread 覆盖 gate 的 0；unreadCount 归零取消 pod_system 通知
 * @param nowMs host 单调毫秒（生产 SystemClock.elapsedRealtime；JVM 单测注入）；不按消息 at_ms 判断
 */
class NotificationCoordinator(
    private val core: PodCoreClient,
    private val prefs: AppPrefs,
    private val notifier: MessageNotifier,
    private val isAppVisible: () -> Boolean,
    private val activeConversationId: () -> String?,
    private val isSystemNotificationEnabled: () -> Boolean,
    private val podSystem: PodSystemStore? = null,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val conversations = LinkedHashMap<String, NotificationGateConversation>()
    private var authenticated = false

    /** 运行直到协程被取消（`PodApp` 的 LaunchedEffect 持有）。 */
    suspend fun run() {
        coroutineScope {
            val eventQueue = Channel<CoreEvent>(Channel.UNLIMITED)
            // 1) 先订阅：events collector 只 trySend 到无界 FIFO，不做任何 ffiGate/withFfi 调用。
            //    先订阅再 bootstrap → replay=0 的窗口内事件也进 queue，不丢失。
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    core.events.collect { event -> eventQueue.trySend(event) }
                } finally {
                    eventQueue.close()
                }
            }
            // 2) A1：唯一有序 consumer；bootstrap 与所有事件都在此串行（Reset 在后续消息前）。
            launch { eventWorker(eventQueue) }
            launch {
                prefs.notificationsEnabled.collect { enabled ->
                    // 关闭开关只 cancelAll；不 Reset（重开只对新事件通知，旧去重保留）。
                    if (!enabled) notifier.cancelAll()
                }
            }
            launch {
                val store = podSystem ?: return@launch
                // 打开 Pod系统/停留阅读 → unreadCount 归零 → 取消该会话通知（host 逻辑，不属 gate）。
                store.state.map { it.unreadCount }.distinctUntilChanged().collect { unread ->
                    if (unread == 0) notifier.cancel(PodSystemContract.CONVERSATION_ID)
                }
            }
        }
    }

    /**
     * coordinator 可能在已登录时重建（旋转/组合重建）：从 StateFlow 只读一次初始快照用于 bootstrap。
     * 必须在 collector 已订阅之后调用（queue 已接力），因此 bootstrap 期间到达的事件不会丢。
     * 该快照不用于后续事件间排序；后续 auth 变化只在 core.events 的 SessionStateChanged 上处理。
     */
    private suspend fun bootstrapFromSnapshot() {
        when (val initial = core.sessionState.value) {
            is SessionState.Authenticated -> {
                authenticated = true
                conversations.clear()
                dispatch(NotificationGateInput.Reset)
                preloadConversationMeta()
            }
            is SessionState.LoggedOut, is SessionState.PendingApproval -> {
                authenticated = false
                conversations.clear()
                notifier.cancelAll()
            }
        }
    }

    /** 单 worker 串行：bootstrap 后按 FIFO 消费所有已订阅事件（绝不与 events collector 抢 gate）。 */
    private suspend fun eventWorker(eventQueue: Channel<CoreEvent>) {
        bootstrapFromSnapshot()
        for (event in eventQueue) {
            onEvent(event)
        }
    }

    /** 预载会话标题/未读/muted/isGroup；失败不致命（后续 ConversationChanged 补齐）。 */
    private suspend fun preloadConversationMeta() {
        try {
            for (summary in core.conversations()) {
                conversations[summary.conversationId] = summary.toNotificationGateConversation()
            }
        } catch (failure: CoreException) {
            BridgeLog.warn("notifications", "preload conversations failed: ${failure.failure.code}")
        }
    }

    /** 单一有序 event collector 的全部入口；不许在此之外用 sessionState 去 Reset gate。 */
    private suspend fun onEvent(event: CoreEvent) {
        when (event) {
            is CoreEvent.SessionStateChanged -> onSessionStateChanged(event.state)
            is CoreEvent.ConversationChanged -> {
                conversations[event.conversation.conversationId] =
                    event.conversation.toNotificationGateConversation()
            }
            // FFI19：同一 A1 worker 内应用偏好增量（不 Reset/不清 dedupe/throttle）；muted=true 取消当前通知。
            is CoreEvent.ConversationPreferenceChanged -> onConversationPreferenceChanged(event)
            is CoreEvent.MessageAppended -> {
                val conversation = conversations[event.message.conversationId]
                    ?: EmptyNotificationGateConversation
                val action = dispatch(
                    NotificationGateInput.MessageAppended(
                        message = event.message,
                        replay = event.replay,
                        conversation = conversation,
                    ),
                )
                handleAction(action)
            }
            is CoreEvent.ReadUpdated -> {
                val action = dispatch(
                    NotificationGateInput.ReadUpdated(
                        conversationId = event.conversationId,
                        readSeq = event.readSeq,
                        peer = event.peer,
                    ),
                )
                handleAction(action)
            }
            is CoreEvent.DeviceRequest -> {
                val action = dispatch(
                    NotificationGateInput.DeviceRequest(
                        event = event.event,
                        requestId = event.requestId,
                        serverTimeMs = event.serverTime,
                    ),
                )
                handleAction(action)
            }
            is CoreEvent.AuthRequired, CoreEvent.Shutdown -> resetAfterAuthEnd()
            // 明确不触发通知的事件：结算/更新、typing、连接阶段、结构刷新、动态、非致命错误等。
            is CoreEvent.MessageUpdated,
            is CoreEvent.TypingChanged,
            is CoreEvent.ConnectionChanged,
            is CoreEvent.ConversationsChanged,
            is CoreEvent.AttachmentUploadUpdated,
            is CoreEvent.SessionStarted,
            is CoreEvent.MomentCreated,
            is CoreEvent.MomentUpdated,
            is CoreEvent.MomentDeleted,
            is CoreEvent.Error,
            -> Unit
        }
    }

    /**
     * 会话偏好事件（pin/mute setter 成功；在同一有序 worker 内）：
     * - 更新 meta.muted（cache miss 写 placeholder：isGroup=false/title=""/unread=0）；pin 不影响 gate；
     * - muted=true → 取消该会话当前已显示通知（Android 保留；不补发旧通知、不改 unread）；
     * - 不 Reset、不清 last/seen/throttle；unmute 后新消息重新可 Show。
     */
    private fun onConversationPreferenceChanged(event: CoreEvent.ConversationPreferenceChanged) {
        val existing = conversations[event.conversationId]
        conversations[event.conversationId] = if (existing != null) {
            existing.copy(muted = event.muted)
        } else {
            NotificationGateConversation(
                isGroup = false,
                title = "",
                unreadCount = 0L,
                muted = event.muted,
            )
        }
        if (event.muted) notifier.cancel(event.conversationId)
    }

    private suspend fun onSessionStateChanged(state: SessionState) {
        when (state) {
            is SessionState.Authenticated -> {
                // A1：Reset 先于同流后续 MessageAppended；重置后 fresh 预载 meta。
                authenticated = true
                conversations.clear()
                dispatch(NotificationGateInput.Reset)
                preloadConversationMeta()
            }
            is SessionState.LoggedOut, is SessionState.PendingApproval -> {
                authenticated = false
                conversations.clear()
                dispatch(NotificationGateInput.Reset)
                notifier.cancelAll()
            }
        }
    }

    private suspend fun resetAfterAuthEnd() {
        authenticated = false
        conversations.clear()
        dispatch(NotificationGateInput.Reset)
        notifier.cancelAll()
    }

    private suspend fun dispatch(input: NotificationGateInput): NotificationGateAction {
        val active = activeConversationId()?.takeIf { it.isNotBlank() }
        val host = NotificationGateHost(
            authenticated = authenticated,
            notificationsEnabled = prefs.notificationsEnabled.value,
            systemEnabled = isSystemNotificationEnabled(),
            appVisible = isAppVisible(),
            activeConversationId = active,
        )
        return try {
            core.notificationDispatch(input, host, nowMs())
        } catch (failure: CoreException) {
            // FFI 失败不崩通知 collector；下发事件已消费，不能本地重算规则。
            BridgeLog.warn("notifications", "notification dispatch failed: ${failure.failure.code}")
            NotificationGateAction.None
        }
    }

    private fun handleAction(action: NotificationGateAction) {
        when (action) {
            NotificationGateAction.None -> Unit
            is NotificationGateAction.Cancel -> notifier.cancel(action.conversationId)
            is NotificationGateAction.Show -> notifyContent(action.content)
        }
    }

    private fun notifyContent(content: NotificationGateContent) {
        val unread = if (content.conversationId == PodSystemContract.CONVERSATION_ID) {
            // gate 对 DeviceRequest 返回 unread_count=0；展示仍用 PodSystemStore 的本机未读。
            (podSystem?.unreadCount ?: 1).coerceAtLeast(1)
        } else {
            content.unreadCount.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        }
        notifier.notify(
            content.conversationId,
            NotificationContent(
                title = content.title,
                body = content.body,
                unreadCount = unread,
                whenMs = content.whenMs,
            ),
        )
    }
}
