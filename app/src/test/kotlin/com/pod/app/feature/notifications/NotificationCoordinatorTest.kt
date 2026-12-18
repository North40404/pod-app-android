package com.pod.app.feature.notifications

import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SenderKind
import com.pod.app.platform.InMemoryAppPrefs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/**
 * 通知协调器集成单测（FakePodCoreClient + 注入 Unconfined Scope + 记录型 Notifier）。
 *
 * 覆盖：实时 incoming 通知、前台当前会话抑制/其它 Tab 与后台通知、已读按 readSeq 取消、
 * 开关/系统权限、登出/AuthRequired/Shutdown 清理、去重与边界事件、标题缓存/muted。
 */
class NotificationCoordinatorTest {

    private lateinit var core: FakePodCoreClient
    private lateinit var scope: CoroutineScope
    private lateinit var notifier: RecordingNotifier
    private lateinit var prefs: InMemoryAppPrefs
    private var appVisible: Boolean = false
    private var activeConversation: String? = null
    private var systemEnabled: Boolean = true
    private var job: Job? = null

    @BeforeTest
    fun setUp() {
        core = FakePodCoreClient()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        notifier = RecordingNotifier()
        prefs = InMemoryAppPrefs()
        appVisible = false
        activeConversation = null
        systemEnabled = true
    }

    @AfterTest
    fun tearDown() = runBlocking {
        job?.cancel()
        scope.cancel()
        core.stop()
    }

    private fun startCoordinator(client: PodCoreClient = core) {
        val coordinator = NotificationCoordinator(
            core = client,
            prefs = prefs,
            notifier = notifier,
            copy = TestNotificationCopy,
            isAppVisible = { appVisible },
            activeConversationId = { activeConversation },
            isSystemNotificationEnabled = { systemEnabled },
        )
        job = scope.launch { coordinator.run() }
    }

    @Test
    fun `live incoming message notifies with conversation title body and unread`() = runBlocking {
        core.start()
        startCoordinator()
        notifier.clear() // 忽略启动阶段（初始 LoggedOut/Authenticated 切换）的 cancelAll

        val message = core.simulateIncomingMessage("c1", "你好，Pod")
        assertEquals(1, notifier.sent.size)
        val sent = notifier.sent.single()
        assertEquals("c1", sent.conversationId)
        assertEquals("小助手", sent.content.title, "标题来自首次 conversations() 预载的会话标题")
        assertEquals("你好，Pod", sent.content.body)
        assertEquals(3, sent.content.unreadCount, "种子未读 2 + 本条 1")
        assertEquals(message.atMs, sent.content.whenMs)
    }

    @Test
    fun `foreground current conversation suppressed but other tab and background notify`() = runBlocking {
        core.start()
        startCoordinator()
        notifier.clear()

        appVisible = true
        activeConversation = "c1"
        core.simulateIncomingMessage("c1", "正在查看当前会话")
        assertTrue(notifier.sent.isEmpty(), "应用可见且正在查看该会话：不通知")

        appVisible = true
        activeConversation = null
        core.simulateIncomingMessage("c1", "可见但在其它 Tab")
        assertEquals(1, notifier.sent.size, "可见但没在查看该会话：通知")

        appVisible = false
        activeConversation = "c1"
        core.simulateIncomingMessage("c1", "退后台")
        assertEquals(2, notifier.sent.size, "后台即使 openChatId 还在也通知")

        appVisible = false
        activeConversation = null
        core.simulateIncomingMessage("c1", "后台无打开会话")
        assertEquals(3, notifier.sent.size)
        assertTrue(notifier.sent.all { it.conversationId == "c1" })
    }

    @Test
    fun `read update cancels only when readSeq covers last notified seq`() = runBlocking {
        core.start()
        val client = EventInjectingClient(core)
        startCoordinator(client)
        notifier.clear()

        core.simulateIncomingMessage("c1", "新消息")
        assertEquals(1, notifier.sent.size)
        val notifiedSeq = core.messagesLatest("c1", 1).messages.last().seq

        // readSeq 落后于已通知 seq：不清最新通知。
        client.emit(CoreEvent.ReadUpdated(conversationId = "c1", readSeq = 1L, unread = 2, peer = false))
        assertTrue(notifier.cancelled.isEmpty(), "readSeq < lastNotifiedSeq 不应取消最新通知")

        // 对端已读（peer=true）：不影响本机通知。
        client.emit(
            CoreEvent.ReadUpdated(
                conversationId = "c1",
                readSeq = notifiedSeq,
                unread = 0,
                peer = true,
            ),
        )
        assertTrue(notifier.cancelled.isEmpty(), "peer=true 不取消本机通知")

        // 本机已读到最新：取消该会话通知。
        client.emit(
            CoreEvent.ReadUpdated(
                conversationId = "c1",
                readSeq = notifiedSeq,
                unread = 0,
                peer = false,
            ),
        )
        assertEquals(listOf("c1"), notifier.cancelled)
    }

    @Test
    fun `switch off cancels and stops notifying`() = runBlocking {
        prefs = InMemoryAppPrefs(notificationsEnabled = false)
        core.start()
        startCoordinator()
        notifier.clear()

        core.simulateIncomingMessage("c1", "开关关闭时")
        assertTrue(notifier.sent.isEmpty())

        prefs.setNotificationsEnabled(true)
        yield()
        core.simulateIncomingMessage("c1", "开关开启后")
        assertEquals(1, notifier.sent.size, "开关开启后恢复通知")

        prefs.setNotificationsEnabled(false)
        yield()
        assertTrue(notifier.cancelAllCount >= 1, "关闭开关应立即取消已有通知")
        core.simulateIncomingMessage("c1", "再次关闭后")
        assertEquals(1, notifier.sent.size, "关闭后不再发新通知")
    }

    @Test
    fun `system notification disabled suppresses`() = runBlocking {
        core.start()
        startCoordinator()
        notifier.clear()

        systemEnabled = false
        core.simulateIncomingMessage("c1", "无系统权限")
        assertTrue(notifier.sent.isEmpty())

        systemEnabled = true
        core.simulateIncomingMessage("c1", "有系统权限")
        assertEquals(1, notifier.sent.size)
    }

    @Test
    fun `logout cancels all and ignores late events`() = runBlocking {
        core.start()
        startCoordinator()
        notifier.clear()

        core.simulateIncomingMessage("c1", "登出前")
        assertEquals(1, notifier.sent.size)
        notifier.clear()

        core.logout()
        yield()
        assertTrue(notifier.cancelAllCount >= 1, "登出应取消全部通知")
        val notifierAfterLogout = notifier.sent.size

        // Fake 在登出后仍可注入事件（模拟迟到事件）：协调器已不处于认证态，不得再通知。
        core.simulateIncomingMessage("c1", "登出后迟到")
        assertEquals(notifierAfterLogout, notifier.sent.size, "登出后不再通知")
    }

    @Test
    fun `authRequired and shutdown cancel all and stop notifying`() = runBlocking {
        core.start()
        val client = EventInjectingClient(core)
        startCoordinator(client)
        notifier.clear()

        core.simulateIncomingMessage("c1", "失效前")
        assertEquals(1, notifier.sent.size)

        client.emit(CoreEvent.AuthRequired("device_revoked"))
        assertTrue(notifier.cancelAllCount >= 1, "AuthRequired 应取消全部通知")
        val sentAfterAuthRequired = notifier.sent.size
        client.emit(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-auth", seq = 99L),
                replay = false,
            ),
        )
        assertEquals(sentAfterAuthRequired, notifier.sent.size, "AuthRequired 后不再通知，直到重新认证")
        val cancelAllBeforeShutdown = notifier.cancelAllCount
        client.emit(CoreEvent.Shutdown)
        assertTrue(notifier.cancelAllCount > cancelAllBeforeShutdown, "Shutdown 应再次清理")
    }

    @Test
    fun `dedupe replay own pending system and messageUpdated are ignored`() = runBlocking {
        core.start()
        val client = EventInjectingClient(core)
        startCoordinator(client)
        notifier.clear()

        val first = testMessage(messageId = "m-1", seq = 50L, text = "边界一")
        client.emit(CoreEvent.MessageAppended(message = first, replay = false))
        assertEquals(1, notifier.sent.size)

        // 同一消息重复事件（如重放/重复投递）。
        client.emit(CoreEvent.MessageAppended(message = first, replay = false))
        assertEquals(1, notifier.sent.size, "同一消息重复事件不重复通知")

        // 回放/补拉（replay=true）。
        client.emit(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-2", seq = 51L),
                replay = true,
            ),
        )
        assertEquals(1, notifier.sent.size, "replay=true 不通知")
        // 自己发送（isMine）。
        client.emit(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-3", seq = 52L, isMine = true),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size, "isMine 不通知")
        // 未结算/失败。
        client.emit(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-4", seq = 53L, state = MessageState.PENDING),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size, "PENDING 不通知")
        client.emit(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-4b", seq = 54L, state = MessageState.FAILED),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size, "FAILED 不通知")
        // 系统消息。
        client.emit(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-5", seq = 55L, senderKind = SenderKind.SYSTEM),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size, "SYSTEM 不通知")
        // MessageUpdated 不触发通知（即使字段看似可通知）。
        client.emit(
            CoreEvent.MessageUpdated(
                message = testMessage(messageId = "m-6", seq = 56L),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size, "MessageUpdated 不通知")

        // 真正的新消息仍通知；已有 lastNotifiedSeq 不会被上面被忽略的事件推进。
        client.emit(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-7", seq = 57L, text = "边界二"),
                replay = false,
            ),
        )
        assertEquals(2, notifier.sent.size)
        assertEquals("边界一", notifier.sent[0].content.body)
        assertEquals("边界二", notifier.sent[1].content.body)

        // 旧 seq 不通知。
        client.emit(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-8", seq = 56L),
                replay = false,
            ),
        )
        assertEquals(2, notifier.sent.size, "seq <= lastNotifiedSeq 不通知")
    }

    @Test
    fun `conversationChanged updates title and muted suppresses`() = runBlocking {
        core.start()
        val client = EventInjectingClient(core)
        startCoordinator(client)
        notifier.clear()

        client.emit(
            CoreEvent.ConversationChanged(
                ConversationSummary(
                    conversationId = "c1",
                    type = ConversationType.DM_AGENT,
                    title = "改名会话",
                    muted = true,
                ),
            ),
        )
        client.emit(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-muted", seq = 60L),
                replay = false,
            ),
        )
        assertTrue(notifier.sent.isEmpty(), "muted 会话不通知")

        client.emit(
            CoreEvent.ConversationChanged(
                ConversationSummary(
                    conversationId = "c1",
                    type = ConversationType.DM_AGENT,
                    title = "改名会话",
                    muted = false,
                ),
            ),
        )
        client.emit(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-unmuted", seq = 61L),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size)
        assertEquals("改名会话", notifier.sent.single().content.title)
    }
}
