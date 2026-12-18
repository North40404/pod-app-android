package com.pod.app.feature.notifications

import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.FakePodCoreConfig
import com.pod.app.bridge.PodCoreClient
import com.pod.app.feature.podsystem.InMemoryPodSystemStorage
import com.pod.app.feature.podsystem.PodSystemContract
import com.pod.app.feature.podsystem.PodSystemStore
import com.pod.app.platform.InMemoryAppPrefs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
 * Pod系统 设备请求通知（M4 §4.2，独立于消息 NotificationPolicy）集成单测：
 * created → 通知（标题「Pod系统」、固定正文、会话 id = pod_system）；前台正在看 Pod系统 /
 * 通知开关关 / 系统通知关 / 未认证 → 抑制；重复 created 去重；resolved 不刷屏；登出清去重；
 * 打开/阅读 Pod系统（store.markRead → unreadCount = 0）取消该会话通知。
 */
class PodSystemNotificationTest {

    private lateinit var core: FakePodCoreClient
    private lateinit var scope: CoroutineScope
    private lateinit var notifier: RecordingNotifier
    private lateinit var prefs: InMemoryAppPrefs
    private lateinit var store: PodSystemStore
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
        store.close()
        scope.cancel()
        core.stop()
    }

    /** 启动 Fake core → Pod系统 store（与生产一样订阅 sessionState/events）→ 通知协调器。 */
    private fun startWired(client: PodCoreClient = core) {
        store = PodSystemStore(core = core, storage = InMemoryPodSystemStorage(), scope = scope)
        val coordinator = NotificationCoordinator(
            core = client,
            prefs = prefs,
            notifier = notifier,
            copy = TestNotificationCopy,
            isAppVisible = { appVisible },
            activeConversationId = { activeConversation },
            isSystemNotificationEnabled = { systemEnabled },
            podSystem = store,
        )
        job = scope.launch { coordinator.run() }
    }

    @Test
    fun `created device request notifies with exact pod system title body and system conversation id`() = runBlocking {
        core.start()
        startWired()
        notifier.clear()

        val event = core.simulateDeviceRequest(
            event = "created",
            requestId = "dr-new",
            serverTime = 1_700_000_000_000L,
        )
        assertEquals(1, notifier.sent.size)
        val sent = notifier.sent.single()
        assertEquals(PodSystemContract.CONVERSATION_ID, sent.conversationId, "复用 system 会话 id 作为 tag/深链 extra")
        assertEquals("pod_system", sent.conversationId)
        assertEquals("Pod系统", sent.content.title)
        assertEquals("有新设备请求待批准，请核对指纹", sent.content.body)
        assertEquals(TestNotificationCopy.podSystemDeviceRequestBody(), sent.content.body)
        assertEquals(1_700_000_000_000L, sent.content.whenMs)
        assertEquals(store.unreadCount, sent.content.unreadCount, "未读数取自 Pod系统 store")
        assertTrue(sent.content.unreadCount >= 1)
        // 通知的 conversationId == system 会话 id：既有 PendingIntent extra 会把 pod_system 交给 MainShell 打开。
        assertEquals("dr-new", event.requestId)
    }

    @Test
    fun `duplicate created events notify only once`() = runBlocking {
        core.start()
        startWired()
        notifier.clear()

        core.simulateDeviceRequest(event = "created", requestId = "dr-new")
        assertEquals(1, notifier.sent.size)

        // 完全相同的 created 重复投递 → 去重。
        core.simulateDeviceRequest(event = "created", requestId = "dr-new")
        assertEquals(1, notifier.sent.size, "同一 requestId 的 created 重复事件不重复通知")

        // 同 requestId 但字段不同的第二次 created（例如重连后的重放）仍按 requestId 去重。
        core.simulateDeviceRequest(event = "created", requestId = "dr-new", roles = listOf("app", "harness"))
        assertEquals(1, notifier.sent.size)

        // 新 requestId 仍正常通知。
        core.simulateDeviceRequest(event = "created", requestId = "dr-other")
        assertEquals(2, notifier.sent.size)
        assertTrue(notifier.sent.all { it.conversationId == "pod_system" && it.content.title == "Pod系统" })
    }

    @Test
    fun `resolved events do not notify`() = runBlocking {
        core.start()
        startWired()
        notifier.clear()

        core.simulateDeviceRequest(event = "created", requestId = "dr-new")
        assertEquals(1, notifier.sent.size)

        core.simulateDeviceRequest(event = "resolved", requestId = "dr-new", state = "approved")
        assertEquals(1, notifier.sent.size, "resolved 不产生新通知（不刷屏）")

        // 未见过 created 的 resolved 同样不通知。
        core.simulateDeviceRequest(event = "resolved", requestId = "dr-never-seen", state = "rejected")
        assertEquals(1, notifier.sent.size)

        // 通过 approve 成功的 resolved（Fake 自动发）也不产生新通知。
        core.approvePendingRequest("dr1")
        assertEquals(1, notifier.sent.size)
    }

    @Test
    fun `suppressed while app visible and viewing pod system conversation but notifies elsewhere`() = runBlocking {
        core.start()
        startWired()
        notifier.clear()

        // 正在看 Pod系统（应用可见）：用户已看到卡片 → 不通知；重复 created 也不会在之后补发。
        appVisible = true
        activeConversation = PodSystemContract.CONVERSATION_ID
        core.simulateDeviceRequest(event = "created", requestId = "dr-suppressed")
        assertTrue(notifier.sent.isEmpty(), "应用可见且正在看 Pod系统：不通知")

        appVisible = false
        core.simulateDeviceRequest(event = "created", requestId = "dr-suppressed")
        assertTrue(notifier.sent.isEmpty(), "被抑制的 created 已记录去重，稍后重复事件不补发")

        // 可见但在其它 Tab / 其它会话 → 通知。
        appVisible = true
        activeConversation = "c1"
        core.simulateDeviceRequest(event = "created", requestId = "dr-other-tab")
        assertEquals(1, notifier.sent.size, "可见但没在查看 Pod系统：通知")
        assertEquals("pod_system", notifier.sent.single().conversationId)

        appVisible = true
        activeConversation = null
        core.simulateDeviceRequest(event = "created", requestId = "dr-visible-no-chat")
        assertEquals(2, notifier.sent.size)

        // 后台时即使 activeConversationId 还残留 pod_system → 仍通知。
        appVisible = false
        activeConversation = PodSystemContract.CONVERSATION_ID
        core.simulateDeviceRequest(event = "created", requestId = "dr-background")
        assertEquals(3, notifier.sent.size, "后台（appVisible=false）不抑制")
    }

    @Test
    fun `notifications switch off or system disabled suppresses and new request notifies after reenable`() = runBlocking {
        core.start()
        startWired()
        notifier.clear()

        prefs.setNotificationsEnabled(false)
        yield()
        core.simulateDeviceRequest(event = "created", requestId = "dr-prefs-off")
        assertTrue(notifier.sent.isEmpty(), "通知开关关闭：不通知")
        prefs.setNotificationsEnabled(true)
        yield()
        // 被抑制的 created 已记录去重；不补发。
        core.simulateDeviceRequest(event = "created", requestId = "dr-prefs-off")
        assertTrue(notifier.sent.isEmpty())
        core.simulateDeviceRequest(event = "created", requestId = "dr-after-prefs-on")
        assertEquals(1, notifier.sent.size, "重新开启后新请求正常通知")

        systemEnabled = false
        core.simulateDeviceRequest(event = "created", requestId = "dr-system-off")
        assertEquals(1, notifier.sent.size, "系统通知不可用：不通知")
        systemEnabled = true
        core.simulateDeviceRequest(event = "created", requestId = "dr-after-system-on")
        assertEquals(2, notifier.sent.size)
    }

    @Test
    fun `not authenticated suppresses and login enables device request notifications`() = runBlocking {
        core = FakePodCoreClient(
            FakePodCoreConfig(startAuthenticated = false, autoLoginSucceeds = false),
        )
        core.start()
        startWired()
        notifier.clear()
        assertTrue(core.sessionState.value is com.pod.app.bridge.SessionState.LoggedOut)

        core.simulateDeviceRequest(event = "created", requestId = "dr-before-login")
        assertTrue(notifier.sent.isEmpty(), "未认证时不通知")
        assertTrue(store.state.value.entries.isEmpty(), "未认证时 Pod系统 不保留旧/新记录")

        core.login(accountId = "acc0000000001", password = "password")
        yield()
        core.simulateDeviceRequest(event = "created", requestId = "dr-before-login")
        assertEquals(1, notifier.sent.size, "登录后同一 created 可正常通知（未认证时未记入去重）")
        assertEquals("Pod系统", notifier.sent.single().content.title)
    }

    @Test
    fun `logout clears dedupe and notifications then same request notifies again after reauth`() = runBlocking {
        core.start()
        startWired()
        notifier.clear()

        core.simulateDeviceRequest(event = "created", requestId = "dr-logout")
        assertEquals(1, notifier.sent.size)

        core.logout()
        yield()
        assertTrue(notifier.cancelAllCount >= 1, "登出取消全部通知")
        core.simulateDeviceRequest(event = "created", requestId = "dr-logout")
        assertEquals(1, notifier.sent.size, "登出后迟到事件不通知")

        core.login(accountId = "acc0000000001", password = "password")
        yield()
        core.simulateDeviceRequest(event = "created", requestId = "dr-logout")
        assertEquals(2, notifier.sent.size, "重新登录清去重：同一 requestId 可再次通知")
    }

    @Test
    fun `marking pod system read cancels its notification`() = runBlocking {
        core.start()
        startWired()
        notifier.clear()

        core.simulateDeviceRequest(event = "created", requestId = "dr-read")
        assertEquals(1, notifier.sent.size)
        assertTrue(notifier.cancelled.isEmpty())

        // 打开/停留 Pod系统 → markRead → unreadCount 归零 → 协调器取消 pod_system 的通知。
        store.markRead()
        yield()
        assertTrue(
            PodSystemContract.CONVERSATION_ID in notifier.cancelled,
            "markRead 后应取消系统会话通知：${notifier.cancelled}",
        )
    }
}

/** 纯逻辑：DeviceRequest 通知资格/前台抑制 + 去重器（不依赖协程/Fake）。 */
class PodSystemNotificationPolicyTest {

    private fun event(
        requestId: String = "dr1",
        event: String = "created",
        state: String = "pending",
    ): CoreEvent.DeviceRequest = CoreEvent.DeviceRequest(
        event = event,
        requestId = requestId,
        state = state,
        deviceId = "d3",
        newDevicePubkey = "",
        fingerprint = "",
        roles = listOf("app"),
        expiresAt = 0L,
        serverTime = 0L,
    )

    @Test
    fun `only created events with request id are eligible`() {
        assertTrue(NotificationPolicy.isDeviceRequestCreated(event()))
        assertTrue(NotificationPolicy.isDeviceRequestCreated(event(event = " CREATED ")))
        assertFalse(NotificationPolicy.isDeviceRequestCreated(event(event = "resolved")))
        assertFalse(NotificationPolicy.isDeviceRequestCreated(event(event = "unknown")))
        assertFalse(NotificationPolicy.isDeviceRequestCreated(event(requestId = "  ")))
    }

    @Test
    fun `device request notification is suppressed only for foreground system conversation or disabled switches`() {
        // 默认后台：通知。
        assertTrue(
            NotificationPolicy.shouldNotifyDeviceRequest(
                appVisible = false,
                activeConversationId = null,
                notificationsEnabled = true,
                systemEnabled = true,
            ),
        )
        // 可见但在其它会话/其它 Tab：通知。
        assertTrue(
            NotificationPolicy.shouldNotifyDeviceRequest(
                appVisible = true,
                activeConversationId = "c1",
                notificationsEnabled = true,
                systemEnabled = true,
            ),
        )
        assertTrue(
            NotificationPolicy.shouldNotifyDeviceRequest(
                appVisible = true,
                activeConversationId = null,
                notificationsEnabled = true,
                systemEnabled = true,
            ),
        )
        // 可见且正在看 Pod系统：抑制（与消息通知的 isSuppressedByForeground 同口径）。
        assertFalse(
            NotificationPolicy.shouldNotifyDeviceRequest(
                appVisible = true,
                activeConversationId = PodSystemContract.CONVERSATION_ID,
                notificationsEnabled = true,
                systemEnabled = true,
            ),
        )
        // 后台即使还挂着 system id：不抑制。
        assertTrue(
            NotificationPolicy.shouldNotifyDeviceRequest(
                appVisible = false,
                activeConversationId = PodSystemContract.CONVERSATION_ID,
                notificationsEnabled = true,
                systemEnabled = true,
            ),
        )
        // 开关关闭 / 系统不可用：抑制。
        assertFalse(
            NotificationPolicy.shouldNotifyDeviceRequest(
                appVisible = false,
                activeConversationId = null,
                notificationsEnabled = false,
                systemEnabled = true,
            ),
        )
        assertFalse(
            NotificationPolicy.shouldNotifyDeviceRequest(
                appVisible = false,
                activeConversationId = null,
                notificationsEnabled = true,
                systemEnabled = false,
            ),
        )
    }

    @Test
    fun `device request dedupe is per request id bounded and cleared on reset`() {
        val dedupe = NotificationDedupe(maxSeen = 2)
        assertTrue(dedupe.shouldNotifyDeviceRequest("dr1"))
        dedupe.recordDeviceRequest("dr1")
        assertFalse(dedupe.shouldNotifyDeviceRequest("dr1"))
        assertTrue(dedupe.shouldNotifyDeviceRequest("dr2"))
        dedupe.recordDeviceRequest("dr2")
        dedupe.recordDeviceRequest("dr3")
        assertEquals(2, dedupe.seenDeviceRequestCount(), "设备请求去重有界（maxSeen）")
        assertTrue(dedupe.shouldNotifyDeviceRequest("dr1"), "最旧的 key 被淘汰")
        assertFalse(dedupe.shouldNotifyDeviceRequest("dr3"))

        dedupe.clear()
        assertEquals(0, dedupe.seenDeviceRequestCount())
        assertTrue(dedupe.shouldNotifyDeviceRequest("dr1"), "clear（登出/重新登录）后可再次通知")
        assertTrue(dedupe.shouldNotifyDeviceRequest("dr3"))
        // 消息去重不受设备请求去重影响。
        assertTrue(dedupe.shouldNotify("c1", testMessage(messageId = "m1", seq = 1L)))
    }
}
