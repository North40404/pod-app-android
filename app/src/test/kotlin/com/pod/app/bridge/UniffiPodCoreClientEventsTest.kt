package com.pod.app.bridge

import com.pod.core.FfiEvent
import com.pod.core.FfiException
import com.pod.core.FfiLoginResult
import com.pod.core.FfiMomentAuthor
import com.pod.core.FfiSyncPhase
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class UniffiPodCoreClientEventsTest {

    private suspend fun failureOf(block: suspend () -> Unit): CoreFailure {
        try {
            block()
        } catch (e: CoreException) {
            return e.failure
        }
        throw AssertionError("expected CoreException")
    }

    /** 登录成功并等首次刷新/事件泵稳定，然后清空记录。 */
    private suspend fun authenticate(h: ClientHarness, accountId: String = "acc1111111111") {
        h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
            authSession(account = ffiAccount(accountId = accountId), deviceId = "d1"),
        )
        h.client.login(accountId, "pw")
        awaitUntil(description = "initial refresh") { h.handle.refreshSyncCalls.isNotEmpty() }
        awaitUntil(description = "pump consumed login event") { h.handle.pollCalls.isNotEmpty() }
        delay(20)
        h.log.clear()
    }

    // ------------------------------------------------------------------
    // 消息 / 已读 / typing / ConversationChanged 合成
    // ------------------------------------------------------------------

    @Test
    fun mapsFullBatchAndSynthesizesConversationChangedAfterBatch() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.conversationsResult = listOf(
                conversationSummary(conversationId = "c1", title = "会话一"),
                conversationSummary(conversationId = "c2", title = "会话二"),
            )

            h.handle.enqueue(
                FfiEvent.MessageAppended(
                    message = ffiMessage(
                        rowId = 1L,
                        conversationId = "c1",
                        messageId = "m1",
                        seq = 1L,
                        text = "第一行",
                        state = "pending",
                        isMine = true,
                    ),
                    replay = true,
                ),
                FfiEvent.MessageUpdated(
                    message = ffiMessage(
                        rowId = 1L,
                        conversationId = "c1",
                        messageId = "m1",
                        seq = 1L,
                        text = "第一行",
                        state = "synced",
                        isMine = true,
                    ),
                    replay = false,
                ),
                FfiEvent.ReadUpdated(conversationId = "c2", readSeq = 5L, unread = -3L, peer = false),
                FfiEvent.ReadUpdated(conversationId = "c1", readSeq = 4L, unread = 9L, peer = true),
                FfiEvent.TypingChanged(
                    conversationId = "c1",
                    member = ffiMemberRef(kind = "agent", id = "a1", name = "小助手"),
                    typing = true,
                    state = "start",
                    expiresAt = 999L,
                ),
                FfiEvent.MessageAppended(
                    message = ffiMessage(
                        rowId = 2L,
                        conversationId = "c1",
                        messageId = null,
                        clientMsgId = "cm-2",
                        seq = 0L,
                        text = "第二行",
                        state = "pending",
                        isMine = true,
                    ),
                    replay = false,
                ),
            )

            awaitUntil(description = "batch + synth") {
                h.log.countOf<CoreEvent.MessageAppended>() == 2 &&
                    h.log.countOf<CoreEvent.MessageUpdated>() == 1 &&
                    h.log.countOf<CoreEvent.ConversationChanged>() == 2 &&
                    h.log.countOf<CoreEvent.ConversationsChanged>() == 1
            }

            val appended = h.log.ofType<CoreEvent.MessageAppended>()
            assertTrue(appended[0].replay)
            assertEquals("第一行", appended[0].message.text)
            assertEquals(MessageState.PENDING, appended[0].message.state)
            assertTrue(appended[0].message.isMine)
            assertFalse(appended[1].replay)
            assertEquals("第二行", appended[1].message.text)
            assertEquals("cm-2", appended[1].message.clientMsgId)
            assertEquals(0L, appended[1].message.seq)

            val updated = h.log.ofType<CoreEvent.MessageUpdated>().single()
            assertEquals(MessageState.SYNCED, updated.message.state)
            assertEquals("第一行", updated.message.text)

            val reads = h.log.ofType<CoreEvent.ReadUpdated>()
            assertEquals(2, reads.size)
            assertEquals(0, reads[0].unread) // -3 → clamp 0
            assertEquals("c2", reads[0].conversationId)
            assertFalse(reads[0].peer)
            assertEquals(9, reads[1].unread)
            assertTrue(reads[1].peer)

            val typing = h.log.ofType<CoreEvent.TypingChanged>().single()
            assertEquals("c1", typing.conversationId)
            assertEquals(MemberKind.AGENT, typing.member.kind)
            assertEquals("a1", typing.member.id)
            assertEquals("小助手", typing.member.displayName)
            assertTrue(typing.typing)
            assertEquals(999L, typing.expiresAt)

            // 批末合成：同批只查一次 conversations(200)；顺序按 touched 首次出现（c1, c2）。
            assertEquals(listOf(200u), h.handle.conversationQueries)
            val changed = h.log.ofType<CoreEvent.ConversationChanged>()
            assertEquals(listOf("c1", "c2"), changed.map { it.conversation.conversationId })
            assertEquals("会话一", changed[0].conversation.title)
            assertEquals("会话二", changed[1].conversation.title)
            // H4：合成 ConversationChanged 之后追加一条 ConversationsChanged，强制完整快照重查。
            val snapshotRefresh = h.log.ofType<CoreEvent.ConversationsChanged>().single()
            assertEquals(2, snapshotRefresh.count)
            val tail = h.log.events.takeLast(3)
            assertTrue(tail[0] is CoreEvent.ConversationChanged && tail[1] is CoreEvent.ConversationChanged, "批末先按 touched 发 ConversationChanged")
            assertTrue(tail[2] is CoreEvent.ConversationsChanged, "ConversationsChanged 在批末最后")
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun slowCollectorBackpressuresReconnectBurstOver128WithoutLosingMessageEvents() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val slowScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            h.start()
            authenticate(h)
            h.handle.conversationsResult = listOf(conversationSummary(conversationId = "c1"))

            val total = 300
            val gate = CompletableDeferred<Unit>()
            val slowStarted = CompletableDeferred<Unit>()
            val slowReceived = CopyOnWriteArrayList<Long>()
            slowScope.launch(start = CoroutineStart.UNDISPATCHED) {
                h.client.events.collect { event ->
                    if (event is CoreEvent.MessageAppended) {
                        slowReceived += event.message.seq
                        if (slowReceived.size == 1) {
                            slowStarted.complete(Unit)
                            gate.await()
                        }
                    }
                }
            }

            // 模拟重连后的补发 burst：ONLINE 后单批 256 条 MessageAppended@replay，
            // 再持续输出，合计 300 条，超过旧 128 buffer。
            val reconnectBurst = mutableListOf<FfiEvent>(
                FfiEvent.ConnectionChanged(phase = FfiSyncPhase.ONLINE, reconnectAttempt = 2u),
            )
            reconnectBurst += (1..total).map { index ->
                FfiEvent.MessageAppended(
                    message = ffiMessage(
                        rowId = index.toLong(),
                        conversationId = "c1",
                        messageId = "m$index",
                        seq = index.toLong(),
                        text = "消息 $index",
                        state = "synced",
                        isMine = false,
                    ),
                    replay = true,
                )
            }
            h.handle.enqueue(reconnectBurst)
            awaitUntil(description = "slow collector got first event before gate") { slowStarted.isCompleted }

            // 旧实现 DROP_OLDEST 会立刻丢掉最旧缓冲并继续 poll；修复后 emit 必须在此背压。
            delay(100)
            assertTrue(
                h.log.countOf<CoreEvent.MessageAppended>() < total,
                "慢消费者未放行时，生产者必须被背压而不是把 300 条全部冲掉",
            )
            assertTrue(h.handle.pendingEventCount() > 0, "还有事件未被消费时 fake 队列应保留剩余事件")
            gate.complete(Unit)
            awaitUntil(timeoutMs = 6_000L, description = "all 300 messages reach slow collector") {
                slowReceived.size == total && h.log.countOf<CoreEvent.MessageAppended>() == total
            }
            assertEquals((1..total).map { it.toLong() }, slowReceived.toList())
            assertTrue(h.log.ofType<CoreEvent.ConnectionChanged>().any { it.phase == ConnectionPhase.ONLINE })
        } finally {
            slowScope.cancel()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun peerReadDoesNotTriggerConversationSynth() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.enqueue(FfiEvent.ReadUpdated(conversationId = "c1", readSeq = 8L, unread = 2L, peer = true))
            awaitUntil(description = "peer read event") { h.log.countOf<CoreEvent.ReadUpdated>() == 1 }
            delay(30)
            assertTrue(h.handle.conversationQueries.isEmpty())
            assertEquals(0, h.log.countOf<CoreEvent.ConversationChanged>())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun conversationSynthFailureIsSkippedAndPumpContinues() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.conversationsFailure = FfiException.Transport("connect", "down", true)
            h.handle.enqueue(
                FfiEvent.MessageAppended(message = ffiMessage(rowId = 1L, conversationId = "c1"), replay = false),
                FfiEvent.ConversationsChanged(count = 1L),
            )
            awaitUntil(description = "message + conversations changed") {
                h.log.countOf<CoreEvent.MessageAppended>() == 1 &&
                    h.log.countOf<CoreEvent.ConversationsChanged>() == 1
            }
            delay(20)
            assertEquals(0, h.log.countOf<CoreEvent.ConversationChanged>())

            // 恢复后下一批继续合成。
            h.handle.conversationsFailure = null
            h.handle.conversationsResult = listOf(conversationSummary(conversationId = "c2"))
            h.handle.enqueue(
                FfiEvent.MessageAppended(message = ffiMessage(rowId = 2L, conversationId = "c2"), replay = false),
            )
            awaitUntil(description = "synth recovered") { h.log.countOf<CoreEvent.ConversationChanged>() == 1 }
            assertEquals("c2", h.log.ofType<CoreEvent.ConversationChanged>().single().conversation.conversationId)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // AuthRequired / 连接 / 刷新
    // ------------------------------------------------------------------

    @Test
    fun authRequiredEventSynthesizesLoggedOutOfflineAndDisablesAutoLogin() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.enqueue(FfiEvent.AuthRequired(reason = "token_rejected"))

            awaitUntil(description = "auth required events") {
                h.log.countOf<CoreEvent.AuthRequired>() == 1 &&
                    h.log.countOf<CoreEvent.ConnectionChanged>() == 1
            }

            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            val events = h.log.events
            assertEquals(3, events.size)
            assertEquals(CoreEvent.AuthRequired("token_rejected"), events[0])
            assertTrue(events[1] is CoreEvent.SessionStateChanged && (events[1] as CoreEvent.SessionStateChanged).state is SessionState.LoggedOut)
            assertTrue(events[2] is CoreEvent.ConnectionChanged && (events[2] as CoreEvent.ConnectionChanged).phase == ConnectionPhase.OFFLINE)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun connectionChangedUpdatesPhaseAndRefreshesOnlyWhenAuthenticated() = runBlocking {
        // 未认证：只更新阶段，不触发刷新。
        val loggedOut = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            loggedOut.start()
            loggedOut.log.clear()
            loggedOut.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.ONLINE, reconnectAttempt = 2u))
            awaitUntil(description = "phase online") { loggedOut.client.connectionPhase.value == ConnectionPhase.ONLINE }
            delay(40)
            val event = loggedOut.log.ofType<CoreEvent.ConnectionChanged>().last()
            assertEquals(ConnectionPhase.ONLINE, event.phase)
            assertEquals(2, event.reconnectAttempt)
            assertTrue(loggedOut.handle.refreshSyncCalls.isEmpty())
        } finally {
            loggedOut.client.stop()
            loggedOut.close()
        }

        // 已认证：ONLINE 触发 1s 节流刷新（测试短节流 25ms）。
        val authed = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            authed.start()
            authenticate(authed)
            val baseline = authed.handle.refreshSyncCalls.size
            authed.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            awaitUntil(description = "online refresh") { authed.handle.refreshSyncCalls.size > baseline }
            assertEquals(ConnectionPhase.ONLINE, authed.client.connectionPhase.value)
            assertTrue(authed.log.ofType<CoreEvent.ConnectionChanged>().any { it.phase == ConnectionPhase.ONLINE })
        } finally {
            authed.client.stop()
            authed.close()
        }
    }

    @Test
    fun authenticatedEventWithMismatchedAccountIsIgnored() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h, accountId = "acc1111111111")
            h.handle.enqueue(
                FfiEvent.SessionStateChanged(
                    state = com.pod.core.FfiSessionState.AUTHENTICATED,
                    accountId = "acc2222222222",
                    deviceId = "d1",
                ),
            )
            delay(40)
            val state = h.client.sessionState.value as SessionState.Authenticated
            assertEquals("acc1111111111", state.account.accountId)
            assertTrue(h.log.events.isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun syncStateChangedTriggersRefreshWithoutCoreEvent() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            val baseline = h.handle.refreshSyncCalls.size
            h.handle.enqueue(FfiEvent.SyncStateChanged(rev = 3L, reason = "rev_changed"))
            awaitUntil(description = "sync refresh") { h.handle.refreshSyncCalls.size > baseline }
            delay(20)
            assertTrue(h.log.events.isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun refreshErrorIsThrottledAndDoesNotBreakAuthenticatedState() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            refreshErrorThrottleMs = 5_000L,
        )
        try {
            h.start()
            h.handle.refreshSyncFailure = FfiException.Transport("connect", "down", true)
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.log.clear()
            h.client.login("acc0000000000", "pw")

            // 认证后立即刷新失败 → 一条 Error("sync.refresh")。
            awaitUntil(description = "refresh error") {
                h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.refresh" }
            }
            // 多次在线/同步信号触发多次刷新，但错误节流窗口内只发一条。
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            awaitUntil(description = "refresh attempts") { h.handle.refreshSyncCalls.size >= 2 }
            h.handle.enqueue(FfiEvent.SyncStateChanged(rev = 5L, reason = "replay_complete"))
            awaitUntil(description = "more refresh attempts") { h.handle.refreshSyncCalls.size >= 3 }
            delay(40)
            assertEquals(1, h.log.ofType<CoreEvent.Error>().count { it.scope == "sync.refresh" })
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun refreshThrottleDelaysSecondRefresh() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            refreshThrottleMs = 5_000L,
        )
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            awaitUntil(description = "initial refresh") { h.handle.refreshSyncCalls.size == 1 }

            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            delay(150)
            assertEquals(1, h.handle.refreshSyncCalls.size)
            assertEquals(ConnectionPhase.ONLINE, h.client.connectionPhase.value)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // 动态事件 / 忽略事件 / Shutdown / 泵错误
    // ------------------------------------------------------------------

    @Test
    fun momentEventsCarryFullMoment() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            val author = FfiMomentAuthor(kind = "agent", id = "a1", name = "小助手", avatar = "https://x/a.png")
            h.handle.enqueue(
                FfiEvent.MomentCreated(moment = ffiMoment(momentId = "mo1", author = author, text = "新动态")),
                FfiEvent.MomentUpdated(moment = ffiMoment(momentId = "mo1", author = author, text = "改过的动态")),
                FfiEvent.MomentDeleted(momentId = "mo1"),
            )
            awaitUntil(description = "moment events") {
                h.log.countOf<CoreEvent.MomentCreated>() == 1 &&
                    h.log.countOf<CoreEvent.MomentUpdated>() == 1 &&
                    h.log.countOf<CoreEvent.MomentDeleted>() == 1
            }
            val created = h.log.ofType<CoreEvent.MomentCreated>().single().moment
            assertEquals("mo1", created.momentId)
            assertEquals(MomentAuthorKind.AGENT, created.author.kind)
            assertEquals("小助手", created.author.name)
            assertEquals("新动态", created.text)
            assertEquals("改过的动态", h.log.ofType<CoreEvent.MomentUpdated>().single().moment.text)
            assertEquals("mo1", h.log.ofType<CoreEvent.MomentDeleted>().single().momentId)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun ignoredInternalEventsDoNotProduceCoreEvents() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.log.clear()
            h.handle.enqueue(
                FfiEvent.SyncStateChanged(rev = 2L, reason = "rev_changed"),
                FfiEvent.BackfillNeeded(conversationId = "c1", afterSeq = 1L, untilSeq = 3L, reason = "gap_live"),
                FfiEvent.Closed(reason = "maintenance", retryAfterMs = 5_000L),
                FfiEvent.QueryResult(requestId = 1uL, kind = "sync_status"),
                FfiEvent.Error(scope = "sync.apply", message = "boom"),
                FfiEvent.ConversationsChanged(count = 3L),
            )
            awaitUntil(description = "passthrough events") { h.log.countOf<CoreEvent.ConversationsChanged>() == 1 }
            val events = h.log.events
            assertEquals(2, events.size)
            assertEquals(CoreEvent.Error("sync.apply", "boom"), events[0])
            assertEquals(CoreEvent.ConversationsChanged(3), events[1])
            assertTrue(h.handle.refreshSyncCalls.isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun unexpectedShutdownEventSynthesizesTerminalStateAndRequiresRestart() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.enqueue(FfiEvent.Shutdown)
            awaitUntil(description = "shutdown event") { h.log.countOf<CoreEvent.Shutdown>() == 1 }

            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertTrue(h.handle.destroyed)
            val events = h.log.events
            assertEquals(3, events.size)
            assertTrue(events[0] is CoreEvent.SessionStateChanged && (events[0] as CoreEvent.SessionStateChanged).state is SessionState.LoggedOut)
            assertTrue(events[1] is CoreEvent.ConnectionChanged && (events[1] as CoreEvent.ConnectionChanged).phase == ConnectionPhase.OFFLINE)
            assertEquals(CoreEvent.Shutdown, events[2])

            // 泵退出并清 ffi 引用：后续命令 NotReady，不触 FFI。
            val failure = failureOf { h.client.devices() }
            assertEquals(CoreFailure.NotReady("core 未启动"), failure)
            assertTrue(h.handle.deviceListsCalls.isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun pollFailureEmitsErrorAndRecovers() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            pollErrorDelayMs = 200L,
        )
        try {
            h.start()
            h.handle.pollEventsFailure = IllegalStateException("transient")
            awaitUntil(description = "poll error event") {
                h.log.ofType<CoreEvent.Error>().any { it.scope == "bridge.poll" }
            }
            h.handle.pollEventsFailure = null
            h.log.clear()
            h.handle.enqueue(FfiEvent.ConversationsChanged(count = 4L))
            awaitUntil(description = "pump recovered") { h.log.countOf<CoreEvent.ConversationsChanged>() == 1 }
            assertEquals(CoreEvent.ConversationsChanged(4), h.log.ofType<CoreEvent.ConversationsChanged>().single())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun pollFailureWhenCoreStoppedEmitsTerminalAndExits() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            pollErrorDelayMs = 10L,
        )
        try {
            h.start()
            h.handle.clearEvents()
            h.log.clear()
            h.handle.running = false
            h.handle.pollEventsFailure = IllegalStateException("dead core")
            awaitUntil(description = "terminal shutdown") { h.log.countOf<CoreEvent.Shutdown>() == 1 }

            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertTrue(h.handle.destroyed)
            assertTrue(h.log.ofType<CoreEvent.Error>().any { it.scope == "bridge.poll" })
            assertEquals(CoreEvent.Shutdown, h.log.events.last())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // M4：device_request 事件（字段 / 顺序 / 未知串 / 不触发会话刷新）
    // ------------------------------------------------------------------

    @Test
    fun deviceRequestEventsPreserveFieldsAndOrderWithoutConversationRefresh() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.log.clear()
            val baselineQueries = h.handle.conversationQueries.size
            val baselineRefresh = h.handle.refreshSyncCalls.size

            h.handle.enqueue(
                FfiEvent.ConversationsChanged(count = 2L),
                ffiDeviceRequest(
                    event = "created",
                    requestId = "dr1",
                    state = "pending",
                    deviceId = "d9",
                    newDevicePubkey = "pub-1",
                    fingerprint = "6cf8a643171b990c",
                    roles = listOf("app", "harness"),
                    expiresAt = 1_766_580_600_000L,
                    serverTime = 1_766_580_000_000L,
                ),
                ffiDeviceRequest(
                    event = "resolved",
                    requestId = "dr1",
                    state = "approved",
                    deviceId = "d9",
                    newDevicePubkey = "pub-1",
                    fingerprint = "6cf8a643171b990c",
                    roles = listOf("app"),
                    expiresAt = 1_766_580_600_000L,
                    serverTime = 1_766_580_000_001L,
                ),
                // 未知 event/state 串原样透传（容错、不丢事件）。
                ffiDeviceRequest(
                    event = "expired",
                    requestId = "dr2",
                    state = "cancelled",
                    deviceId = "d10",
                    newDevicePubkey = "pub-2",
                    fingerprint = "0011223344556677",
                    roles = emptyList(),
                    expiresAt = 1L,
                    serverTime = 2L,
                ),
            )

            awaitUntil(description = "device request events") { h.log.countOf<CoreEvent.DeviceRequest>() == 3 }
            val events = h.log.events
            assertEquals(4, events.size, "order/events=$events")
            assertEquals(CoreEvent.ConversationsChanged(2), events[0])
            assertEquals(
                CoreEvent.DeviceRequest(
                    event = "created",
                    requestId = "dr1",
                    state = "pending",
                    deviceId = "d9",
                    newDevicePubkey = "pub-1",
                    fingerprint = "6cf8a643171b990c",
                    roles = listOf("app", "harness"),
                    expiresAt = 1_766_580_600_000L,
                    serverTime = 1_766_580_000_000L,
                ),
                events[1],
            )
            assertEquals(
                CoreEvent.DeviceRequest(
                    event = "resolved",
                    requestId = "dr1",
                    state = "approved",
                    deviceId = "d9",
                    newDevicePubkey = "pub-1",
                    fingerprint = "6cf8a643171b990c",
                    roles = listOf("app"),
                    expiresAt = 1_766_580_600_000L,
                    serverTime = 1_766_580_000_001L,
                ),
                events[2],
            )
            assertEquals(
                CoreEvent.DeviceRequest(
                    event = "expired",
                    requestId = "dr2",
                    state = "cancelled",
                    deviceId = "d10",
                    newDevicePubkey = "pub-2",
                    fingerprint = "0011223344556677",
                    roles = emptyList(),
                    expiresAt = 1L,
                    serverTime = 2L,
                ),
                events[3],
            )

            // device_request 不触发会话刷新/ConversationChanged 合成；会话保持登录态。
            delay(30)
            assertEquals(baselineQueries, h.handle.conversationQueries.size, "no conversation synth query")
            assertEquals(baselineRefresh, h.handle.refreshSyncCalls.size, "no refresh")
            assertEquals(4, h.log.events.size)
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertTrue(h.log.ofType<CoreEvent.AuthRequired>().isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }
}
