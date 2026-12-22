package com.pod.app.bridge

import com.pod.core.FfiEvent
import com.pod.core.FfiException
import com.pod.core.FfiLocalErrorKind
import com.pod.core.FfiLoginResult
import com.pod.core.FfiSyncPhase
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * M2 收尾（11-M2收尾与M3契约 EX-1/EX-2/EX-3/EX-5 + ATT-1）的 bridge 测试。
 *
 * 全部经 `FakeFfiGateway` 驱动真实 [UniffiPodCoreClient]（无 native）：
 * - EX-1：命令/事件 AuthRequired 的 refresh 状态重置、refresh 401 不报 sync.refresh、
 *   TERMINAL 不覆盖未登录 OFFLINE、重复 OFFLINE 去重、命令 401 清 queued backfill；
 * - EX-2：`Local(CRYPTO)` 清 `auto_login_allowed`（autoLogin/login/backfill），Transport 不清；
 * - EX-3：同址已认证不踢会话且不重置 refresh；异址清 refresh/flag/backfill 并回 LoggedOut；
 * - EX-5：start 调 `setDevicePlatform("android")`，失败不阻断、重启仍调；
 * - ATT-1：`downloadAttachment` 参数/返回 Long、401→AuthRequired 状态+flag、404 Protocol、
 *   Local(STORAGE)/Local(CRYPTO)、失败不改会话。
 */
class UniffiPodCoreClientM2ClosingTest {

    private suspend fun failureOf(block: suspend () -> Unit): CoreFailure {
        try {
            block()
        } catch (e: CoreException) {
            return e.failure
        }
        throw AssertionError("expected CoreException")
    }

    private suspend fun authenticate(
        h: ClientHarness,
        accountId: String = "acc0000000000",
    ) {
        h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
            authSession(account = ffiAccount(accountId = accountId)),
        )
        assertTrue(h.client.login(accountId, "pw") is LoginResult.Authenticated)
        awaitUntil(description = "poll consumed login event") { h.handle.pollCalls.isNotEmpty() }
        awaitUntil(description = "initial refresh") { h.handle.refreshSyncCalls.isNotEmpty() }
        delay(20)
        h.log.clear()
    }

    /** H1/FFI17：打开 online gate（backfill/warm scheduler 仅在已认证且在线时消费 next）。 */
    private suspend fun goOnline(h: ClientHarness) {
        h.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
        h.client.wakeEventPump()
        awaitUntil(description = "scheduler ONLINE trigger") {
            h.handle.syncSchedulerTriggerCalls.contains(SyncSchedulerTrigger.ONLINE)
        }
        delay(20)
        h.log.clear()
    }

    private fun gap(
        conversationId: String = "c1",
        afterSeq: Long = 1L,
        untilSeq: Long = 2L,
    ): FfiEvent.BackfillNeeded = FfiEvent.BackfillNeeded(
        conversationId = conversationId,
        afterSeq = afterSeq,
        untilSeq = untilSeq,
        reason = "gap_live",
    )

    // ==================================================================
    // EX-1 AuthRequired / refresh / connection
    // ==================================================================

    @Test
    fun commandAuthRequiredWithQueuedEventAndOfflineEmitsOneStateGroup() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.log.clear()
            h.handle.devicesFailure = FfiException.AuthRequired("device_revoked")

            val failure = failureOf { h.client.devices() }
            assertEquals(CoreFailure.AuthRequired("device_revoked"), failure)
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)

            // 真实 core 在 401 时：命令异常 + 入队 FfiEvent.AuthRequired；stop_sync 还可能发布 OFFLINE。
            h.handle.enqueue(
                FfiEvent.AuthRequired(reason = "device_revoked"),
                FfiEvent.ConnectionChanged(phase = FfiSyncPhase.OFFLINE, reconnectAttempt = 0u),
            )
            awaitUntil(description = "queued AuthRequired mapped") {
                h.log.countOf<CoreEvent.AuthRequired>() == 1
            }
            delay(50)

            // 命令路径合成 1 组 LoggedOut+OFFLINE；后续 AuthRequired 不再切状态；重复 OFFLINE 被去重。
            val states = h.log.ofType<CoreEvent.SessionStateChanged>()
            assertEquals(1, states.size, "one state transition group only")
            assertTrue(states.single().state is SessionState.LoggedOut)
            val connections = h.log.ofType<CoreEvent.ConnectionChanged>()
            assertEquals(1, connections.size, "duplicate OFFLINE from queued event must be ignored")
            assertEquals(ConnectionPhase.OFFLINE, connections.single().phase)
            assertEquals(1, h.log.ofType<CoreEvent.AuthRequired>().size)
            assertFalse(h.prefs.autoLoginAllowed)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun commandAuthRequiredClearsQueuedBackfillWork() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            goOnline(h)
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.handle.backfillHandler = { call ->
                if (h.handle.backfillCalls.size == 1) {
                    started.countDown()
                    release.await(2, TimeUnit.SECONDS)
                }
                BackfillResult(1, 1, call.untilSeq, complete = true)
            }
            // FFI17：scheduler 的 next 依次给 c1 active（阻塞中）与 c2；命令 401 reset 后 c2 不得再执行。
            val script = SyncSchedulerScript(h)
            script.backfillAction(jobId = 1L, conversationId = "c1", afterSeq = 1L, untilSeq = 2L)
            script.backfillAction(jobId = 2L, conversationId = "c2", afterSeq = 1L, untilSeq = 2L)
            script.arm()
            h.client.wakeEventPump()
            assertTrue(started.await(2, TimeUnit.SECONDS))
            h.handle.devicesFailure = FfiException.AuthRequired("device_revoked")
            val command = async(Dispatchers.Default) { failureOf { h.client.devices() } }
            delay(80) // 让命令在 ffiGate 上排队（早于 worker 后续取锁）
            release.countDown()
            assertEquals(CoreFailure.AuthRequired("device_revoked"), command.await())
            awaitUntil(description = "logged out") { h.client.sessionState.value is SessionState.LoggedOut }
            delay(150)

            assertEquals(1, h.handle.backfillCalls.size, "queued c2 and active continuation must be cleared")
            assertEquals("c1", h.handle.backfillCalls.single().conversationId)
            assertFalse(h.prefs.autoLoginAllowed)
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun authRequiredEventResetsRefreshThrottleAndStopsRefreshWhileLoggedOut() = runBlocking {
        var now = 1_000_000L
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            clock = { now },
            refreshThrottleMs = 5L,
            refreshErrorThrottleMs = 10_000L,
        )
        try {
            h.start()
            authenticate(h)
            assertEquals(1, h.handle.refreshSyncCalls.size)

            h.handle.refreshSyncFailure = FfiException.Transport("connect", "down", true)
            h.handle.enqueue(FfiEvent.SyncStateChanged(rev = 2L, reason = "replay_complete"))
            awaitUntil(description = "first refresh error") {
                h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.refresh" }
            }
            assertEquals(2, h.handle.refreshSyncCalls.size)
            h.log.clear()

            h.handle.enqueue(FfiEvent.AuthRequired(reason = "device_revoked"))
            awaitUntil(description = "auth required state") {
                h.client.sessionState.value is SessionState.LoggedOut
            }
            delay(40)
            assertEquals(2, h.handle.refreshSyncCalls.size, "no refresh while logged out")
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.refresh" })

            // 重新登录（时钟只 +1ms）：若 AuthRequired 没重置 lastRefreshErrorAt，第二条 sync.refresh 会被节流吞掉。
            now += 1
            h.log.clear()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            assertTrue(h.client.login("acc0000000000", "pw") is LoginResult.Authenticated)
            awaitUntil(description = "refresh error emitted again after re-login") {
                h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.refresh" }
            }
            assertEquals(3, h.handle.refreshSyncCalls.size)
            assertTrue(h.prefs.autoLoginAllowed)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun authRequiredEventDrainsPendingRefreshSignal() = runBlocking {
        var now = 1_000_000L
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            clock = { now },
            refreshThrottleMs = 150L,
            refreshErrorThrottleMs = 10_000L,
        )
        try {
            h.start()
            authenticate(h)
            assertEquals(1, h.handle.refreshSyncCalls.size)
            h.log.clear()

            // #1 让 refreshJob 进入 150ms 节流等待；#2 在其挂起期间进入 channel（待处理信号）。
            h.handle.enqueue(FfiEvent.SyncStateChanged(rev = 2L, reason = "replay_complete"))
            delay(35)
            h.handle.enqueue(FfiEvent.SyncStateChanged(rev = 3L, reason = "replay_complete"))
            delay(35)
            assertEquals(1, h.handle.refreshSyncCalls.size, "first refresh still throttled")

            // AuthRequired 必须 drain 待处理 #2，且不覆盖已写下的 pending signal。
            h.handle.enqueue(FfiEvent.AuthRequired(reason = "device_revoked"))
            awaitUntil(description = "logged out") { h.client.sessionState.value is SessionState.LoggedOut }
            delay(190) // #1 的节流等待结束：LoggedOut → skip，不刷新
            assertEquals(1, h.handle.refreshSyncCalls.size)

            // 重新登录后只应有 1 次刷新；若陈旧 #2 未清，会在 150ms 后多跑一次。
            now += 1
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            assertTrue(h.client.login("acc0000000000", "pw") is LoginResult.Authenticated)
            awaitUntil(description = "login refresh ran") { h.handle.refreshSyncCalls.size == 2 }
            delay(210)
            assertEquals(2, h.handle.refreshSyncCalls.size, "stale pending refresh signal must be drained")
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun authRequiredCommandResetsRefreshThrottle() = runBlocking {
        var now = 1_000_000L
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            clock = { now },
            refreshThrottleMs = 5L,
            refreshErrorThrottleMs = 10_000L,
        )
        try {
            h.start()
            authenticate(h)
            h.handle.refreshSyncFailure = FfiException.Transport("connect", "down", true)
            h.handle.enqueue(FfiEvent.SyncStateChanged(rev = 2L, reason = "replay_complete"))
            awaitUntil(description = "first refresh error") {
                h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.refresh" }
            }
            assertEquals(2, h.handle.refreshSyncCalls.size)
            h.log.clear()

            h.handle.devicesFailure = FfiException.AuthRequired("device_revoked")
            assertEquals(
                CoreFailure.AuthRequired("device_revoked"),
                failureOf { h.client.devices() },
            )
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertFalse(h.prefs.autoLoginAllowed)
            delay(40)
            assertEquals(2, h.handle.refreshSyncCalls.size)

            now += 1
            h.log.clear()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            assertTrue(h.client.login("acc0000000000", "pw") is LoginResult.Authenticated)
            awaitUntil(description = "refresh error emitted again after command auth reset") {
                h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.refresh" }
            }
            assertEquals(3, h.handle.refreshSyncCalls.size)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun refreshAuthRequiredDoesNotEmitSyncRefreshError() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            refreshThrottleMs = 1L,
            refreshErrorThrottleMs = 25L,
        )
        try {
            h.start()
            authenticate(h)
            h.log.clear()
            h.handle.refreshSyncFailure = FfiException.AuthRequired("token_rejected")

            h.handle.enqueue(FfiEvent.SyncStateChanged(rev = 2L, reason = "replay_complete"))
            awaitUntil(description = "refresh 401 applies auth state") {
                h.client.sessionState.value is SessionState.LoggedOut
            }
            delay(60)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertFalse(h.prefs.autoLoginAllowed)
            assertTrue(
                h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.refresh" },
                "refresh AuthRequired must not emit sync.refresh Error",
            )
            assertEquals(2, h.handle.refreshSyncCalls.size, "AuthRequired is not retried as refresh error")
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun terminalConnectionChangedWhileLoggedOutIsDowngradedOrIgnored() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.log.clear()

            // 已 OFFLINE：陈旧 TERMINAL 直接忽略（不 emit TERMINAL/不覆盖）。
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.TERMINAL, reconnectAttempt = 2u))
            delay(40)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertTrue(h.log.ofType<CoreEvent.ConnectionChanged>().isEmpty())

            // 非 OFFLINE（CONNECTING）但未登录：TERMINAL 必须降级为 OFFLINE。
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.CONNECTING, reconnectAttempt = 1u))
            awaitUntil(description = "connecting phase") {
                h.client.connectionPhase.value == ConnectionPhase.CONNECTING
            }
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.TERMINAL, reconnectAttempt = 2u))
            awaitUntil(description = "terminal downgraded to offline") {
                h.client.connectionPhase.value == ConnectionPhase.OFFLINE
            }
            val events = h.log.ofType<CoreEvent.ConnectionChanged>()
            assertTrue(events.none { it.phase == ConnectionPhase.TERMINAL })
            assertEquals(ConnectionPhase.OFFLINE, events.last().phase)

            // 已认证：TERMINAL 正常透传（不误伤真正的会话终态）。
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            assertTrue(h.client.login("acc0000000000", "pw") is LoginResult.Authenticated)
            awaitUntil(description = "authenticated") { h.client.sessionState.value is SessionState.Authenticated }
            h.log.clear()
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.TERMINAL, reconnectAttempt = 2u))
            awaitUntil(description = "authenticated terminal") {
                h.client.connectionPhase.value == ConnectionPhase.TERMINAL
            }
            val terminal = h.log.ofType<CoreEvent.ConnectionChanged>().single()
            assertEquals(ConnectionPhase.TERMINAL, terminal.phase)
            assertEquals(2, terminal.reconnectAttempt)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ==================================================================
    // EX-2 Local(CRYPTO) → auto_login_allowed=false
    // ==================================================================

    @Test
    fun autoLoginLocalCryptoDisablesAutoLoginAndNextCallIsGated() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com", autoLoginAllowed = true),
        )
        try {
            h.start()
            h.log.clear()
            h.handle.autoLoginFailure = FfiException.Local(FfiLocalErrorKind.CRYPTO, "keystore invalidated")

            val failure = failureOf { h.client.autoLogin() }
            assertEquals(CoreFailure.Local(LocalFailureKind.CRYPTO, "keystore invalidated"), failure)
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(1, h.handle.autoLoginCalls.size)
            assertTrue(h.log.ofType<CoreEvent.AuthRequired>().isEmpty())
            assertEquals(0, h.handle.wipeCalls)
            assertTrue(h.handle.calls.none { it == "wipe" || it == "shutdown" || it == "destroy" })

            // 下次 autoLogin 被 flag 门禁短路，不再调 FFI。
            assertEquals(LoginResult.DeviceNotRegistered, h.client.autoLogin())
            assertEquals(1, h.handle.autoLoginCalls.size)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun loginLocalCryptoDisablesAutoLoginWithoutAuthTransitionOrWipe() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com", autoLoginAllowed = true),
        )
        try {
            h.start()
            h.log.clear()
            h.handle.loginPasswordFailure = FfiException.Local(FfiLocalErrorKind.CRYPTO, "keystore corrupt")

            val failure = failureOf { h.client.login("acc0000000000", "pw") }
            assertEquals(CoreFailure.Local(LocalFailureKind.CRYPTO, "keystore corrupt"), failure)
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(0, h.log.countOf<CoreEvent.SessionStateChanged>())
            assertEquals(0, h.log.countOf<CoreEvent.AuthRequired>())
            assertEquals(0, h.handle.wipeCalls)
            assertEquals(1, h.handle.loginCalls.size)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun transportFailuresKeepAutoLoginAllowed() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com", autoLoginAllowed = true),
        )
        try {
            h.start()
            h.log.clear()
            h.handle.loginPasswordFailure = FfiException.Transport("connect", "offline", true)
            assertEquals(
                CoreFailure.Transport(TransportKind.CONNECT, "offline", true),
                failureOf { h.client.login("acc0000000000", "pw") },
            )
            assertTrue(h.prefs.autoLoginAllowed, "transient login failure must keep flag")

            h.handle.autoLoginFailure = FfiException.Transport("connect", "offline", true)
            failureOf { h.client.autoLogin() }
            assertTrue(h.prefs.autoLoginAllowed, "transient autoLogin failure must keep flag")
            assertTrue(h.log.ofType<CoreEvent.AuthRequired>().isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun backfillLocalCryptoDisablesAutoLoginWithoutSessionOrAuthRequired() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com", autoLoginAllowed = true),
        )
        try {
            h.start()
            authenticate(h)
            goOnline(h)
            assertTrue(h.prefs.autoLoginAllowed)
            h.log.clear()
            h.handle.backfillHandler = {
                throw FfiException.Local(FfiLocalErrorKind.CRYPTO, "keystore unavailable")
            }
            val script = SyncSchedulerScript(h)
            script.backfillAction(jobId = 1L, conversationId = "c1", afterSeq = 1L, untilSeq = 2L)
            script.arm()
            h.client.wakeEventPump()
            awaitUntil(description = "backfill local crypto disables flag") {
                !h.prefs.autoLoginAllowed && h.handle.backfillCalls.size == 1
            }
            delay(60)
            assertEquals(1, h.handle.backfillCalls.size, "Local(CRYPTO) is fatal, not retried")
            assertTrue(
                h.client.sessionState.value is SessionState.Authenticated,
                "Local(CRYPTO) must not silently log out the in-memory session",
            )
            assertTrue(h.log.ofType<CoreEvent.AuthRequired>().isEmpty())
            assertTrue(h.log.ofType<CoreEvent.SessionStateChanged>().none { it.state is SessionState.LoggedOut })
            assertEquals(0, h.handle.wipeCalls)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ==================================================================
    // EX-3 configureServer
    // ==================================================================

    @Test
    fun configureServerSameUrlWhileAuthenticatedKeepsSessionAndRefreshState() = runBlocking {
        var now = 1_000_000L
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            clock = { now },
            refreshThrottleMs = 5L,
            refreshErrorThrottleMs = 10_000L,
        )
        try {
            h.start()
            authenticate(h)
            h.handle.refreshSyncFailure = FfiException.Transport("connect", "down", true)
            h.handle.enqueue(FfiEvent.SyncStateChanged(rev = 2L, reason = "replay_complete"))
            awaitUntil(description = "first refresh error") {
                h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.refresh" }
            }
            assertEquals(2, h.handle.refreshSyncCalls.size)
            h.log.clear()
            now += 1

            h.client.configureServer("https://pod.example.com/")

            assertTrue(h.handle.configureCalls.isEmpty(), "same origin must not call FFI configureServer")
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertTrue(h.prefs.autoLoginAllowed)
            assertTrue(h.log.events.isEmpty())
            assertEquals("https://pod.example.com", h.client.serverBaseUrl)
            assertEquals("https://pod.example.com", h.prefs.serverBaseUrl)

            // 同址保存不应重置 refresh 错误节流：时钟只 +1ms，第二次失败仍被 10s 节流吞掉。
            h.handle.enqueue(FfiEvent.SyncStateChanged(rev = 3L, reason = "replay_complete"))
            delay(40)
            assertEquals(3, h.handle.refreshSyncCalls.size)
            assertTrue(
                h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.refresh" },
                "same URL save must not reset refresh error throttle",
            )
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun configureServerDifferentUrlResetsRefreshFlagAndLogsOut() = runBlocking {
        var now = 1_000_000L
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://old.example.com"),
            clock = { now },
            refreshThrottleMs = 5L,
            refreshErrorThrottleMs = 10_000L,
        )
        try {
            h.start()
            authenticate(h)
            h.handle.refreshSyncFailure = FfiException.Transport("connect", "down", true)
            h.handle.enqueue(FfiEvent.SyncStateChanged(rev = 2L, reason = "replay_complete"))
            awaitUntil(description = "first refresh error") {
                h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.refresh" }
            }
            assertEquals(2, h.handle.refreshSyncCalls.size)
            h.log.clear()
            now += 1

            h.client.configureServer("https://new.example.com/")

            assertEquals(listOf("https://new.example.com/"), h.handle.configureCalls)
            assertEquals("https://new.example.com", h.client.serverBaseUrl)
            assertEquals("https://new.example.com", h.prefs.serverBaseUrl)
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            val states = h.log.ofType<CoreEvent.SessionStateChanged>()
            assertEquals(1, states.size)
            assertTrue(states.single().state is SessionState.LoggedOut)
            assertEquals(1, h.log.ofType<CoreEvent.ConnectionChanged>().count { it.phase == ConnectionPhase.OFFLINE })
            delay(40)
            assertEquals(2, h.handle.refreshSyncCalls.size, "no refresh while logged out after switch")

            // 新址重新登录：refresh 错误节流已被 configureServer 重置 → 立即再报错。
            now += 1
            h.log.clear()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
                authSession(account = ffiAccount(accountId = "acc3333333333"), deviceId = "d3"),
            )
            assertTrue(h.client.login("acc3333333333", "pw") is LoginResult.Authenticated)
            awaitUntil(description = "refresh error re-emitted after switch") {
                h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.refresh" }
            }
            assertEquals(3, h.handle.refreshSyncCalls.size)
            assertTrue(h.prefs.autoLoginAllowed)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun configureServerDifferentUrlAbortsInFlightBackfill() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://old.example.com"))
        try {
            h.start()
            authenticate(h)
            goOnline(h)
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.handle.backfillHandler = { call ->
                if (h.handle.backfillCalls.size == 1) {
                    started.countDown()
                    release.await(2, TimeUnit.SECONDS)
                    BackfillResult(1, 1, 2L, complete = false)
                } else {
                    BackfillResult(1, 1, call.untilSeq, complete = true)
                }
            }
            // 两条 next action 模拟 active + 后续 continuation；configure 的 reset 必须让第二条不再执行。
            val script = SyncSchedulerScript(h)
            script.backfillAction(jobId = 1L, conversationId = "c1", afterSeq = 1L, untilSeq = 5L)
            script.backfillAction(jobId = 2L, conversationId = "c1", afterSeq = 2L, untilSeq = 5L)
            script.arm()
            h.client.wakeEventPump()
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val switch = async(Dispatchers.Default) {
                h.client.configureServer("https://new.example.com/")
            }
            delay(80)
            release.countDown()
            switch.await()
            awaitUntil(description = "logged out after switch") {
                h.client.sessionState.value is SessionState.LoggedOut
            }
            delay(120)

            assertEquals(1, h.handle.backfillCalls.size, "in-flight continuation must abort after switch")
            assertFalse(h.prefs.autoLoginAllowed)
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ==================================================================
    // EX-5 platform
    // ==================================================================

    @Test
    fun startCallsSetDevicePlatformAndroidOnEveryStart() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            assertEquals(listOf<String?>("android"), h.handle.setDevicePlatformCalls)
            h.client.stop()
            h.start()
            assertEquals(listOf<String?>("android", "android"), h.handle.setDevicePlatformCalls)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun setDevicePlatformFailureDoesNotAbortStart() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.handle.setDevicePlatformFailure = FfiException.NotReady("platform store unavailable")
            h.start()
            assertEquals(listOf<String?>("android"), h.handle.setDevicePlatformCalls)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStarted>())
            assertTrue(h.handle.setDevicePlatformCalls.isNotEmpty())

            // pump 仍正常：启动失败只记日志。
            h.handle.enqueue(FfiEvent.ConversationsChanged(count = 3L))
            awaitUntil(description = "pump alive after platform failure") {
                h.log.ofType<CoreEvent.ConversationsChanged>().any { it.count == 3 }
            }

            // 重启仍会再次调用（失败注入清掉后）。
            h.client.stop()
            h.handle.setDevicePlatformFailure = null
            h.start()
            assertEquals(listOf<String?>("android", "android"), h.handle.setDevicePlatformCalls)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ==================================================================
    // ATT-1 downloadAttachment
    // ==================================================================

    @Test
    fun downloadAttachmentForwardsArgumentsAndReturnsLong() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val dir = Files.createTempDirectory("pod-download-test").toFile()
        try {
            h.start()
            authenticate(h)
            val fileId = "a".repeat(32)
            val dest = java.io.File(dir, fileId).absolutePath
            h.handle.attachmentDownloadResult = 4321L

            val written = h.client.downloadAttachment(fileId, dest)

            assertEquals(4321L, written)
            assertEquals(listOf(fileId to dest), h.handle.attachmentStartCalls)
        } finally {
            h.client.stop()
            h.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloadAttachmentAuthRequiredAppliesExistingStatePath() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.log.clear()
            val fileId = "b".repeat(32)
            h.handle.attachmentDownloadFailure = FfiException.AuthRequired("device_revoked")

            val failure = failureOf { h.client.downloadAttachment(fileId, "/tmp/never-written") }

            assertEquals(CoreFailure.AuthRequired("device_revoked"), failure)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStateChanged>())
            assertEquals(1, h.log.countOf<CoreEvent.ConnectionChanged>())
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.refresh" })
            assertEquals(0, h.handle.wipeCalls)
            assertEquals(listOf(fileId to "/tmp/never-written"), h.handle.attachmentStartCalls)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun downloadAttachment404PreservesProtocolFieldsAndSession() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.log.clear()
            h.handle.attachmentDownloadFailure = FfiException.Protocol(
                code = "not_found",
                status = 404,
                serverMessage = "attachment missing",
                retryable = false,
                details = null,
            )

            val failure = failureOf { h.client.downloadAttachment("c".repeat(32), "/tmp/missing") }

            assertEquals(
                CoreFailure.Protocol("not_found", 404, "attachment missing", false, null),
                failure,
            )
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertTrue(h.prefs.autoLoginAllowed)
            assertTrue(h.log.events.isEmpty())
            assertEquals(1, h.handle.attachmentStartCalls.size)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun downloadAttachmentLocalStoragePreservesLocalFailureAndSession() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.log.clear()
            h.handle.attachmentDownloadFailure = FfiException.Local(
                FfiLocalErrorKind.STORAGE,
                "disk full",
            )

            val failure = failureOf { h.client.downloadAttachment("d".repeat(32), "/tmp/disk-full") }

            assertEquals(CoreFailure.Local(LocalFailureKind.STORAGE, "disk full"), failure)
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertTrue(h.prefs.autoLoginAllowed, "Local(STORAGE) must not disable auto login")
            assertTrue(h.log.events.isEmpty())
            assertEquals(0, h.handle.wipeCalls)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun downloadAttachmentLocalCryptoDisablesAutoLoginWithoutLogout() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com", autoLoginAllowed = true),
        )
        try {
            h.start()
            authenticate(h)
            h.log.clear()
            assertTrue(h.prefs.autoLoginAllowed)
            h.handle.attachmentDownloadFailure = FfiException.Local(
                FfiLocalErrorKind.CRYPTO,
                "keystore invalidated",
            )

            val failure = failureOf { h.client.downloadAttachment("e".repeat(32), "/tmp/crypto") }

            assertEquals(CoreFailure.Local(LocalFailureKind.CRYPTO, "keystore invalidated"), failure)
            assertFalse(h.prefs.autoLoginAllowed)
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertTrue(h.log.ofType<CoreEvent.AuthRequired>().isEmpty())
            assertTrue(h.log.ofType<CoreEvent.SessionStateChanged>().none { it.state is SessionState.LoggedOut })
            assertEquals(0, h.handle.wipeCalls)
        } finally {
            h.client.stop()
            h.close()
        }
    }
}
