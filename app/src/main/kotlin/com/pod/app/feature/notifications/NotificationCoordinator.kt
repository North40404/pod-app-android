package com.pod.app.feature.notifications

import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.BridgeLog
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.feature.podsystem.PodSystemContract
import com.pod.app.feature.podsystem.PodSystemStore
import com.pod.app.platform.AppPrefs
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 根级本地通知协调器（1.0：不接 FCM、无前台服务、仅进程存活时可靠）。
 *
 * 生命周期：由 `PodApp` 在根 composition 里 `LaunchedEffect` 持有（进程/界面存活期间持续收集，
 * 退后台仍可收到 SSE 事件）；离开 composition / 进程结束即停止。**只订阅事件**，不改 core/bridge。
 *
 * 数据流：
 * - `core.sessionState`：Authenticated → 清去重/缓存并 `conversations()` 预载标题；非认证 →
 *   `cancelAll()` + 清去重/标题缓存；
 * - `core.events`：
 *   - `MessageAppended`：按 [NotificationPolicy] 判定 + [NotificationDedupe] 去重 → 通知；
 *   - `ConversationChanged`：更新标题/未读/muted 缓存（不单独触发通知）；
 *   - `ReadUpdated(peer=false)`：`readSeq >= lastNotifiedSeq` → 取消该会话通知；
 *   - `DeviceRequest(event=created)`（M4 §4.2）：独立于消息 NotificationPolicy → 标题固定
 *     「Pod系统」、正文走 [NotificationCopy.podSystemDeviceRequestBody]，复用既有渠道/tag/深链
 *     extra（`conversationId = pod_system`），点击打开 Pod系统 会话；`resolved` 不通知；重复
 *     created 由 [NotificationDedupe] 去重；应用可见且正在看 `pod_system` / 开关关闭 / 系统
 *     权限关闭 / 未认证 → 抑制；
 *   - `AuthRequired` / `Shutdown`：`cancelAll()` + 清状态；
 *   - 其余（`MessageUpdated` 等）忽略；
 * - `prefs.notificationsEnabled`：关闭 → `cancelAll()`（不再发新通知，直到重新开启）。
 *
 * 判定参数均为注入的 lambda/端口，JVM 单测可直接驱动，不依赖 Android。
 *
 * @param isAppVisible 应用是否可见（生产 = `AppVisibility.isVisible()`；后台为 false）；
 * @param activeConversationId 当前打开的会话 id（应用可见时用于抑制当前会话通知；其它 Tab 通知）；
 * @param isSystemNotificationEnabled 系统层是否允许通知（权限/总开关/渠道）；
 * @param podSystem Pod系统 本地 store（可选）：用于通知未读数，并在 `unreadCount` 归零（打开/
 *   阅读 Pod系统）时取消 `pod_system` 通知；不传时仅做 created 通知/抑制/去重。
 * @param dedupe 去重器（可注入便于单测；默认新建）。
 */
class NotificationCoordinator(
    private val core: PodCoreClient,
    private val prefs: AppPrefs,
    private val notifier: MessageNotifier,
    private val copy: NotificationCopy,
    private val isAppVisible: () -> Boolean,
    private val activeConversationId: () -> String?,
    private val isSystemNotificationEnabled: () -> Boolean,
    private val podSystem: PodSystemStore? = null,
    private val dedupe: NotificationDedupe = NotificationDedupe(),
) {
    private val conversations = LinkedHashMap<String, NotificationPolicy.ConversationMeta>()
    private var authenticated = false

    /** 运行直到协程被取消（`PodApp` 的 `LaunchedEffect` 持有）。 */
    suspend fun run() {
        coroutineScope {
            launch { core.sessionState.collect(::onSessionState) }
            launch { core.events.collect(::onEvent) }
            launch {
                prefs.notificationsEnabled.collect { enabled ->
                    if (!enabled) notifier.cancelAll()
                }
            }
            launch {
                val store = podSystem ?: return@launch
                // 打开 Pod系统 / 停留阅读 → unreadCount 归零 → 取消该会话通知（按 system 固定 tag/id）。
                store.state.map { it.unreadCount }.distinctUntilChanged().collect { unread ->
                    if (unread == 0) notifier.cancel(PodSystemContract.CONVERSATION_ID)
                }
            }
        }
    }

    private suspend fun onSessionState(state: SessionState) {
        when (state) {
            is SessionState.Authenticated -> {
                authenticated = true
                conversations.clear()
                dedupe.clear()
                preloadConversationMeta()
            }

            is SessionState.LoggedOut, is SessionState.PendingApproval -> {
                authenticated = false
                notifier.cancelAll()
                dedupe.clear()
                conversations.clear()
            }
        }
    }

    /**
     * 预载会话标题/未读/muted；失败不致命（标题回落到发送者/兜底，后续 `ConversationChanged` 补齐）。
     * 这是后台预热，不向用户展示错误，也不阻塞通知流程。
     */
    private suspend fun preloadConversationMeta() {
        try {
            for (summary in core.conversations()) {
                conversations[summary.conversationId] = summary.toMeta()
            }
        } catch (failure: CoreException) {
            // 预载失败：保留空缓存，走兜底标题；不弹错误、不重试（后续事件会更新）。
            // failure 只含机读 code/诊断字段，不展示、不记录正文。
            BridgeLog.warn("notifications", "preload conversations failed: ${failure.failure.code}")
        }
    }

    private fun onEvent(event: CoreEvent) {
        when (event) {
            is CoreEvent.ConversationChanged -> {
                conversations[event.conversation.conversationId] = event.conversation.toMeta()
            }

            is CoreEvent.ReadUpdated -> {
                if (!event.peer) {
                    // 本机已读：只有读到的位置覆盖了最近通知的消息才取消（避免清掉更新的未读）。
                    if (event.readSeq >= dedupe.lastNotifiedSeq(event.conversationId)) {
                        notifier.cancel(event.conversationId)
                    }
                }
            }

            is CoreEvent.MessageAppended -> onMessageAppended(event)

            is CoreEvent.DeviceRequest -> onDeviceRequest(event)

            is CoreEvent.AuthRequired, CoreEvent.Shutdown -> resetAfterAuthEnd()

            // 明确不触发通知的事件：结算/更新、typing、连接阶段、结构刷新、动态、非致命错误等。
            is CoreEvent.MessageUpdated,
            is CoreEvent.TypingChanged,
            is CoreEvent.ConnectionChanged,
            is CoreEvent.ConversationsChanged,
            is CoreEvent.SessionStarted,
            is CoreEvent.SessionStateChanged,
            is CoreEvent.MomentCreated,
            is CoreEvent.MomentUpdated,
            is CoreEvent.MomentDeleted,
            is CoreEvent.Error,
            -> Unit
        }
    }

    private fun onMessageAppended(event: CoreEvent.MessageAppended) {
        if (!authenticated) return
        if (!NotificationPolicy.isEligible(event)) return
        val message = event.message
        val conversationId = message.conversationId
        val meta = conversations[conversationId]
        if (!NotificationPolicy.shouldNotify(
                conversationId = conversationId,
                meta = meta,
                appVisible = isAppVisible(),
                activeConversationId = activeConversationId(),
                notificationsEnabled = prefs.notificationsEnabled.value,
                systemEnabled = isSystemNotificationEnabled(),
            )
        ) {
            return
        }
        if (!dedupe.shouldNotify(conversationId, message)) return
        val content = NotificationPolicy.buildContent(message, meta, copy)
        notifier.notify(conversationId, content)
        dedupe.record(conversationId, message)
    }

    /**
     * 新设备请求通知（M4 §4.2；与消息通知独立，不走 [NotificationPolicy.isEligible]）：
     *
     * - 仅 `event=created`；`resolved` 不产生新通知（不刷屏）；
     * - 去重：同一 `requestId` 的 created 只处理一次（即使本次因前台/开关被抑制也记录，
     *   重复 created 不会在之后补发）；登出/AuthRequired/Shutdown 时 `dedupe.clear()` 复位；
     * - 抑制：未认证 / 通知开关关 / 系统不可用 / 应用可见且当前正在看 `pod_system`；
     * - 点击：`notifier.notify(pod_system, ...)` → 既有 tag=`pod_system`、extra
     *   `EXTRA_OPEN_CONVERSATION_ID=pod_system` → `MainShell` 打开 Pod系统 详情页。
     */
    private fun onDeviceRequest(event: CoreEvent.DeviceRequest) {
        if (!authenticated) return
        if (!NotificationPolicy.isDeviceRequestCreated(event)) return
        val requestId = event.requestId.trim()
        if (requestId.isEmpty()) return
        if (!dedupe.shouldNotifyDeviceRequest(requestId)) return
        dedupe.recordDeviceRequest(requestId)
        if (!NotificationPolicy.shouldNotifyDeviceRequest(
                appVisible = isAppVisible(),
                activeConversationId = activeConversationId(),
                notificationsEnabled = prefs.notificationsEnabled.value,
                systemEnabled = isSystemNotificationEnabled(),
            )
        ) {
            return
        }
        val unread = (podSystem?.unreadCount ?: 1).coerceAtLeast(1)
        notifier.notify(
            PodSystemContract.CONVERSATION_ID,
            NotificationContent(
                title = copy.podSystemTitle(),
                body = copy.podSystemDeviceRequestBody(),
                unreadCount = unread,
                whenMs = event.serverTime.takeIf { it > 0L } ?: 0L,
            ),
        )
    }

    private fun resetAfterAuthEnd() {
        authenticated = false
        notifier.cancelAll()
        dedupe.clear()
        conversations.clear()
    }

    private fun ConversationSummary.toMeta(): NotificationPolicy.ConversationMeta =
        NotificationPolicy.ConversationMeta(
            conversationId = conversationId,
            title = title,
            unreadCount = unreadCount,
            muted = muted,
        )
}
