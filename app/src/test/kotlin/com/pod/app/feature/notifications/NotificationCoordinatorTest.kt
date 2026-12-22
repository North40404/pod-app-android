package com.pod.app.feature.notifications

import com.pod.app.bridge.AccountInfo
import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.FakePodCoreConfig
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.NotificationGateAction
import com.pod.app.bridge.NotificationGateContent
import com.pod.app.bridge.NotificationGateInput
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SenderKind
import com.pod.app.bridge.SessionState
import com.pod.app.bridge.awaitUntil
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
    private var autoClock: Long = 0L
    private var gate: TestNotificationGate? = null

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

    private fun startCoordinator(
        testGate: TestNotificationGate = TestNotificationGate(),
        now: () -> Long = { autoClock += 2_000L; autoClock },
    ) {
        gate = installNotificationGate(core, testGate)
        val coordinator = NotificationCoordinator(
            core = core,
            prefs = prefs,
            notifier = notifier,
            isAppVisible = { appVisible },
            activeConversationId = { activeConversation },
            isSystemNotificationEnabled = { systemEnabled },
            nowMs = now,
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
        startCoordinator()
        notifier.clear()

        core.simulateIncomingMessage("c1", "新消息")
        assertEquals(1, notifier.sent.size)
        val notifiedSeq = core.messagesLatest("c1", 1).messages.last().seq

        // readSeq 落后于已通知 seq：不清最新通知。
        core.emitCoreEventForTest(CoreEvent.ReadUpdated(conversationId = "c1", readSeq = 1L, unread = 2, peer = false))
        assertTrue(notifier.cancelled.isEmpty(), "readSeq < lastNotifiedSeq 不应取消最新通知")

        // 对端已读（peer=true）：不影响本机通知。
        core.emitCoreEventForTest(
            CoreEvent.ReadUpdated(
                conversationId = "c1",
                readSeq = notifiedSeq,
                unread = 0,
                peer = true,
            ),
        )
        assertTrue(notifier.cancelled.isEmpty(), "peer=true 不取消本机通知")

        // 本机已读到最新：取消该会话通知。
        core.emitCoreEventForTest(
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
        startCoordinator()
        notifier.clear()

        core.simulateIncomingMessage("c1", "失效前")
        assertEquals(1, notifier.sent.size)

        core.emitCoreEventForTest(CoreEvent.AuthRequired("device_revoked"))
        assertTrue(notifier.cancelAllCount >= 1, "AuthRequired 应取消全部通知")
        val sentAfterAuthRequired = notifier.sent.size
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-auth", seq = 99L),
                replay = false,
            ),
        )
        assertEquals(sentAfterAuthRequired, notifier.sent.size, "AuthRequired 后不再通知，直到重新认证")
        val cancelAllBeforeShutdown = notifier.cancelAllCount
        core.emitCoreEventForTest(CoreEvent.Shutdown)
        assertTrue(notifier.cancelAllCount > cancelAllBeforeShutdown, "Shutdown 应再次清理")
    }

    @Test
    fun `dedupe replay own pending system and messageUpdated are ignored`() = runBlocking {
        core.start()
        startCoordinator()
        notifier.clear()

        val first = testMessage(messageId = "m-1", seq = 50L, text = "边界一")
        core.emitCoreEventForTest(CoreEvent.MessageAppended(message = first, replay = false))
        assertEquals(1, notifier.sent.size)

        // 同一消息重复事件（如重放/重复投递）。
        core.emitCoreEventForTest(CoreEvent.MessageAppended(message = first, replay = false))
        assertEquals(1, notifier.sent.size, "同一消息重复事件不重复通知")

        // 回放/补拉（replay=true）。
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-2", seq = 51L),
                replay = true,
            ),
        )
        assertEquals(1, notifier.sent.size, "replay=true 不通知")
        // 自己发送（isMine）。
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-3", seq = 52L, isMine = true),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size, "isMine 不通知")
        // 未结算/失败。
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-4", seq = 53L, state = MessageState.PENDING),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size, "PENDING 不通知")
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-4b", seq = 54L, state = MessageState.FAILED),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size, "FAILED 不通知")
        // 系统消息。
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-5", seq = 55L, senderKind = SenderKind.SYSTEM),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size, "SYSTEM 不通知")
        // MessageUpdated 不触发通知（即使字段看似可通知）。
        core.emitCoreEventForTest(
            CoreEvent.MessageUpdated(
                message = testMessage(messageId = "m-6", seq = 56L),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size, "MessageUpdated 不通知")

        // 真正的新消息仍通知；已有 lastNotifiedSeq 不会被上面被忽略的事件推进。
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-7", seq = 57L, text = "边界二"),
                replay = false,
            ),
        )
        assertEquals(2, notifier.sent.size)
        assertEquals("边界一", notifier.sent[0].content.body)
        assertEquals("边界二", notifier.sent[1].content.body)

        // 旧 seq 不通知。
        core.emitCoreEventForTest(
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
        startCoordinator()
        notifier.clear()

        core.emitCoreEventForTest(
            CoreEvent.ConversationChanged(
                ConversationSummary(
                    conversationId = "c1",
                    type = ConversationType.DM_AGENT,
                    title = "改名会话",
                    muted = true,
                ),
            ),
        )
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-muted", seq = 60L),
                replay = false,
            ),
        )
        assertTrue(notifier.sent.isEmpty(), "muted 会话不通知")

        core.emitCoreEventForTest(
            CoreEvent.ConversationChanged(
                ConversationSummary(
                    conversationId = "c1",
                    type = ConversationType.DM_AGENT,
                    title = "改名会话",
                    muted = false,
                ),
            ),
        )
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-unmuted", seq = 61L),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size)
        assertEquals("改名会话", notifier.sent.single().content.title)
    }

    // ------------------------------------------------------------------
    // H2 / task-96：A1 同流 Reset 顺序、flags/meta/now 透传、Show/Cancel 映射
    // ------------------------------------------------------------------

    @Test
    fun `a1 logout reset precedes late message and login reset allows same seq for new account`() = runBlocking {
        core.start()
        startCoordinator()
        notifier.clear()
        val old = core.simulateIncomingMessage("c1", "旧账号消息")
        assertEquals(1, notifier.sent.size)
        val oldSeq = old.seq

        val logoutStart = core.notificationDispatchCalls.size
        core.logout()
        yield()
        // LoggedOut 事件先到同一条 core.events → coordinator 在该 collector 内先 dispatch Reset。
        val logoutCalls = core.notificationDispatchCalls.drop(logoutStart)
        assertTrue(logoutCalls.any { it.input == NotificationGateInput.Reset }, "Logout 必须先 Reset gate")
        assertTrue(notifier.cancelAllCount >= 1)

        // 旧账号迟到 MessageAppended 与 LoggedOut 同流且在其后：不得通知。
        val beforeLate = core.notificationDispatchCalls.size
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(conversationId = "c1", messageId = "late-old", seq = oldSeq + 1L, text = "迟到旧消息"),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size, "logout Reset 后迟到旧消息不得通知")
        val lateCall = core.notificationDispatchCalls.drop(beforeLate).single()
        assertTrue(lateCall.input is NotificationGateInput.MessageAppended)
        assertTrue(lateCall.host.authenticated.not(), "迟到消息的 host.authenticated 必须为 false")

        // 新账号登录：SessionStateChanged(Authenticated) 先 Reset，再同一 seq（旧 lastSeq 不得压制）。
        val loginStart = core.notificationDispatchCalls.size
        core.login(accountId = "acc0000000001", password = "password")
        yield()
        val loginCalls = core.notificationDispatchCalls.drop(loginStart)
        assertTrue(loginCalls.any { it.input == NotificationGateInput.Reset }, "login Authenticated 必须先 Reset gate")
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(conversationId = "c1", messageId = "new-account", seq = oldSeq, text = "新账号同 seq"),
                replay = false,
            ),
        )
        assertEquals(2, notifier.sent.size, "新账号同 seq 在 Reset 后必须可通知")
        assertEquals("新账号同 seq", notifier.sent.last().content.body)
    }

    @Test
    fun `a1 authenticated event alone resets and enables dispatch without sessionState collector`() = runBlocking {
        core = FakePodCoreClient(FakePodCoreConfig(startAuthenticated = false))
        core.start()
        startCoordinator()
        notifier.clear()
        assertTrue(core.sessionState.value is SessionState.LoggedOut)

        // 只通过 core.events 发 Authenticated 事件（不依赖 sessionState StateFlow 更新）。
        val start = core.notificationDispatchCalls.size
        core.emitCoreEventForTest(
            CoreEvent.SessionStateChanged(
                SessionState.Authenticated(AccountInfo(accountId = "acc0000000001", nickname = "新账号"), deviceId = "d1"),
            ),
        )
        val afterAuth = core.notificationDispatchCalls.drop(start)
        assertTrue(afterAuth.any { it.input == NotificationGateInput.Reset })
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-auth-event", seq = 10L, text = "事件流认证"),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size, "Authenticated 事件必须启用通知")
        assertEquals("事件流认证", notifier.sent.single().content.body)
    }

    @Test
    fun `message dispatch forwards conversation meta host flags and injected monotonic now`() = runBlocking {
        core.start()
        startCoordinator(now = { 4_242L })
        notifier.clear()
        appVisible = true
        activeConversation = "c1"
        systemEnabled = true
        core.simulateIncomingMessage("c1", "当前会话不应通知")
        assertTrue(notifier.sent.isEmpty())

        val call = core.notificationDispatchCalls.last()
        val input = call.input as NotificationGateInput.MessageAppended
        assertTrue(call.host.authenticated)
        assertTrue(call.host.notificationsEnabled)
        assertTrue(call.host.systemEnabled)
        assertTrue(call.host.appVisible)
        assertEquals("c1", call.host.activeConversationId)
        assertEquals(4_242L, call.nowMs, "coordinator 必须把注入的单调 nowMs 传给 gate")
        assertEquals("c1", input.message.conversationId)
        assertEquals("小助手", input.conversation.title)
        assertEquals(false, input.conversation.isGroup)
        assertEquals(2L, input.conversation.unreadCount, "preload meta 为消息前的未读 2；+1 由 core gate 计算")

        // 可见但在别的会话 → gate Show（content 字段完整映射到 notifier）。
        activeConversation = "c2"
        core.simulateIncomingMessage("c1", "其他 Tab 应通知")
        val sent = notifier.sent.single()
        assertEquals("c1", sent.conversationId)
        assertEquals("小助手", sent.content.title)
        assertEquals("其他 Tab 应通知", sent.content.body)
        val shownInput = core.notificationDispatchCalls.last().input as NotificationGateInput.MessageAppended
        assertEquals(
            (shownInput.conversation.unreadCount + 1L).toInt(),
            sent.content.unreadCount,
            "unread = 当前 meta 未读 + 本次 1；前一条被前台抑制不消费",
        )
        assertEquals(shownInput.message.atMs, sent.content.whenMs)
        val shownCall = core.notificationDispatchCalls.last()
        assertEquals("c2", shownCall.host.activeConversationId)
    }

    @Test
    fun `blank active conversation is forwarded as null and group meta drives core copy`() = runBlocking {
        core.start()
        startCoordinator()
        notifier.clear()
        appVisible = true
        activeConversation = "   "
        core.simulateIncomingMessage("c1", "空白 active 不抑制")
        assertEquals(1, notifier.sent.size)
        assertTrue(core.notificationDispatchCalls.last().host.activeConversationId == null)

        core.emitCoreEventForTest(
            CoreEvent.ConversationChanged(
                ConversationSummary(
                    conversationId = "g1",
                    type = ConversationType.GROUP,
                    title = "三人小组",
                    unreadCount = 0,
                ),
            ),
        )
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(
                    conversationId = "g1",
                    messageId = "gm-1",
                    seq = 5L,
                    text = "第一行\n第二行",
                    senderName = "Alice",
                ),
                replay = false,
            ),
        )
        val groupSent = notifier.sent.last()
        assertEquals("三人小组", groupSent.content.title)
        assertEquals("Alice：第一行 第二行", groupSent.content.body, "group meta 传入 gate 后由 core 生成前缀文案")

        // B6：senderName 空走 kind fallback；非空 fallback 时不得出现前导「：」。
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(
                    conversationId = "g1",
                    messageId = "gm-2",
                    seq = 6L,
                    text = "空发送者",
                    senderName = "",
                ),
                replay = false,
            ),
        )
        assertEquals("Agent：空发送者", notifier.sent.last().content.body)
    }

    @Test
    fun `host passes now and does not locally throttle a burst of ten image messages`() = runBlocking {
        core.start()
        startCoordinator(now = { 99_000L })
        notifier.clear()
        // 测试用脚本 gate：一律 Show（真实 core gate 负责 1s/3 节流与资格判定）。
        core.notificationDispatchHandler = { input, _, now ->
            if (input is NotificationGateInput.MessageAppended) {
                NotificationGateAction.Show(
                    NotificationGateContent(
                        conversationId = input.message.conversationId,
                        title = "图",
                        body = "body",
                        unreadCount = 1L,
                        whenMs = input.message.atMs,
                    ),
                )
            } else {
                NotificationGateAction.None
            }
        }
        val start = core.notificationDispatchCalls.size
        repeat(10) { i ->
            core.emitCoreEventForTest(
                CoreEvent.MessageAppended(
                    message = testMessage(
                        conversationId = "c1",
                        messageId = "img-$i",
                        seq = 100L + i,
                        text = "图$i",
                        attachments = listOf(AttachmentInfo(fileId = "f$i", kind = "chat", name = "p$i.jpg")),
                    ),
                    replay = false,
                ),
            )
        }
        val calls = core.notificationDispatchCalls.drop(start)
        assertEquals(10, calls.size)
        assertTrue(calls.all { it.nowMs == 99_000L }, "host 必须把同一注入 nowMs 传 gate，不做本地节流")
        assertEquals(10, notifier.sent.size, "host 不按 1s/3 或图片数自行丢消息：节流只由 core gate 决定")
    }

    @Test
    fun `readUpdated always reaches gate and only Cancel action cancels notification`() = runBlocking {
        core.start()
        startCoordinator()
        notifier.clear()
        val notifiedMessage = core.simulateIncomingMessage("c1", "新消息")
        val notifiedSeq = core.messagesLatest("c1", 1).messages.last().seq
        val readStart = core.notificationDispatchCalls.size
        core.emitCoreEventForTest(CoreEvent.ReadUpdated(conversationId = "c1", readSeq = notifiedSeq, unread = 0, peer = false))
        assertTrue(notifier.cancelled.contains("c1"))
        val readInput = core.notificationDispatchCalls.drop(readStart).last().input as NotificationGateInput.ReadUpdated
        assertEquals(notifiedSeq, readInput.readSeq)
        assertEquals(false, readInput.peer)

        val peerStart = core.notificationDispatchCalls.size
        core.emitCoreEventForTest(CoreEvent.ReadUpdated(conversationId = "c1", readSeq = notifiedSeq, unread = 0, peer = true))
        assertTrue(core.notificationDispatchCalls.drop(peerStart).any { (it.input as NotificationGateInput.ReadUpdated).peer })
        assertEquals(1, notifier.cancelled.size, "peer=true 也送 gate，但 gate 不 Cancel")

        // ReadUpdated 不清去重（设计 §4.4）：已读取消后同一消息重复事件仍不得再通知。
        core.emitCoreEventForTest(CoreEvent.MessageAppended(notifiedMessage, replay = false))
        assertEquals(1, notifier.sent.size, "ReadUpdated 只 Cancel，不清 lastSeq/seen")
    }


    @Test
    fun `gate Show content is passed through verbatim and unread clamps to Int`() = runBlocking {
        core.start()
        startCoordinator()
        notifier.clear()
        core.notificationDispatchHandler = { input, _, _ ->
            if (input is NotificationGateInput.MessageAppended) {
                NotificationGateAction.Show(
                    NotificationGateContent(
                        conversationId = "c1",
                        title = "CORE 标题",
                        body = "CORE 正文".repeat(40) + "…",
                        unreadCount = Long.MAX_VALUE,
                        whenMs = 777L,
                    ),
                )
            } else {
                NotificationGateAction.None
            }
        }
        core.simulateIncomingMessage("c1", "host 不重拼")
        val sent = notifier.sent.single().content
        assertEquals("CORE 标题", sent.title, "title 直接用 gate Show content")
        assertEquals("CORE 正文".repeat(40) + "…", sent.body, "body 原样透传，不在 host 截断/重拼")
        assertEquals(Int.MAX_VALUE, sent.unreadCount, "i64→Int clamp 防溢出")
        assertEquals(777L, sent.whenMs)
    }

    @Test
    fun `b7 known boundary read does not track read high water for a late in-between seq`() = runBlocking {
        core.start()
        startCoordinator()
        notifier.clear()
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m5", seq = 5L, text = "已显示5"),
                replay = false,
            ),
        )
        assertEquals(1, notifier.sent.size)
        core.emitCoreEventForTest(CoreEvent.ReadUpdated(conversationId = "c1", readSeq = 10L, unread = 0, peer = false))
        assertTrue(notifier.cancelled.contains("c1"))
        // 设计 v0 明确：ReadUpdated 只 Cancel，不保存 read_seq 高水位；迟到 seq 落在 (lastNotified, readSeq] 仍可能 Show。
        // 这是已接受的 B7 边界；要静默已读会话需后续新增 read high-water，本任务不引入。
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "late-8", seq = 8L, text = "迟到8"),
                replay = false,
            ),
        )
        assertEquals(2, notifier.sent.size, "B7 accepted boundary: only last_notified_seq=5 is tracked; seq8 仍 Show")
        assertEquals("迟到8", notifier.sent.last().content.body)
    }


    @Test
    fun `bootstrap subscribes before slow preload so window events are not lost`() = runBlocking {
        // commandDelayMs=80 makes bootstrap preload conversations() suspend after Reset; old implementation
        // (dispatch Reset + preload before core.events.collect) would lose an event emitted in this window.
        core = FakePodCoreClient(FakePodCoreConfig(commandDelayMs = 80L))
        core.start()
        startCoordinator()
        notifier.clear()
        // startCoordinator returns while worker bootstrap is suspended in slow preload; collector is already subscribed.
        core.emitCoreEventForTest(
            CoreEvent.MessageAppended(
                message = testMessage(messageId = "m-bootstrap-window", seq = 200L, text = "bootstrap 窗口消息"),
                replay = false,
            ),
        )
        awaitUntil(timeoutMs = 3_000L, description = "event emitted during slow bootstrap preload is preserved") {
            notifier.sent.any { it.content.body == "bootstrap 窗口消息" }
        }
        val inputs = core.notificationDispatchCalls.map { it.input }
        val messageIndex = inputs.indexOfLast { it is NotificationGateInput.MessageAppended }
        val resetIndex = inputs.indexOfFirst { it == NotificationGateInput.Reset }
        assertTrue(resetIndex >= 0 && resetIndex < messageIndex, "bootstrap Reset 先于窗口内消息 dispatch")
    }

}
