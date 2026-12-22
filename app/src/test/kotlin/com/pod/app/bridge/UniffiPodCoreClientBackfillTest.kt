package com.pod.app.bridge

import com.pod.core.FfiEvent
import com.pod.core.FfiException
import com.pod.core.FfiLoginResult
import com.pod.core.FfiSyncPhase
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * H1 / FFI17 Android adapter tests（task-83）。
 *
 * 队列/合并/轮次/重试/退避/defer/优先级/warm terminal 等策略已由 core S0 状态机单测覆盖；
 * 这里验证 host 只有一个 maintenance worker、每步 next→action→report、trigger 映射、
 * login reset 顺序、online gate、wake timer、effects→CoreEvent/warmStartResults、失败 facts 与取消收尾。
 * 旧 host 队列策略测试（task-83 前）已迁移到 core S0；本文件不再重测 core 策略。
 */
class UniffiPodCoreClientBackfillTest {

    private suspend fun loginOnly(h: ClientHarness, accountId: String = "acc1111111111") {
        h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
            authSession(account = ffiAccount(accountId = accountId), deviceId = "d1"),
        )
        h.client.login(accountId, "pw")
        awaitUntil(description = "initial refresh") { h.handle.refreshSyncCalls.isNotEmpty() }
        delay(20)
        h.log.clear()
    }

    /** 登录 + 发 ConnectionChanged(ONLINE) 打开 scheduler online gate；等 trigger 落定。 */
    private suspend fun authenticate(h: ClientHarness, accountId: String = "acc1111111111") {
        loginOnly(h, accountId)
        h.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
        h.client.wakeEventPump()
        awaitUntil(description = "ONLINE scheduler trigger") {
            h.handle.syncSchedulerTriggerCalls.contains(SyncSchedulerTrigger.ONLINE)
        }
        delay(30)
        h.log.clear()
    }

    private suspend fun wakeSync(h: ClientHarness) {
        h.client.wakeEventPump()
    }

    private fun errorDetails(h: ClientHarness): List<String> =
        h.log.ofType<CoreEvent.Error>().filter { it.scope == "sync.backfill" }.map { it.debugMessage }

    // ------------------------------------------------------------------
    // 单一 worker：BackfillNeeded → enqueue → next/action → report(nowMs)
    // ------------------------------------------------------------------

    @Test
    fun backfillNeededEnqueuesIntoFfiSchedulerThenActionExecutesAndReportsMonotonicNow() = runBlocking {
        val h = ClientHarness(monotonicMs = { 1_234L })
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            val candidatesAtAction = AtomicInteger(-1)
            h.handle.backfillHandler = {
                candidatesAtAction.set(h.handle.syncSchedulerWarmCandidateCalls.size)
                BackfillResult(fetched = 2, applied = 1, lastSeq = 7L, complete = false)
            }
            s.backfillAction(jobId = 41L, afterSeq = 1L, untilSeq = 7L, round = 2, attempt = 1)

            h.handle.enqueue(FfiEvent.BackfillNeeded(conversationId = "c1", afterSeq = 1L, untilSeq = 7L, reason = "gap_live"))
            s.arm()
            wakeSync(h)

            awaitUntil(description = "action executed and reported") {
                h.handle.backfillCalls.size == 1 && h.handle.syncSchedulerReportBackfillCalls.size == 1
            }
            assertEquals(Triple("c1", 1L, 7L), h.handle.syncSchedulerEnqueueCalls.last())
            assertEquals(BackfillCall("c1", 1L, 7L, 100u), h.handle.backfillCalls.single())
            val report = h.handle.syncSchedulerReportBackfillCalls.single()
            assertEquals(41L, report.jobId)
            assertEquals(1_234L, report.nowMs)
            assertEquals(BackfillResult(2, 1, 7L, false), report.result)
            assertTrue(errorDetails(h).isEmpty(), "BackfillCompleted/default has no UI error")
            // R7/§4.6.3：每次 backfill report 后必须 fresh 读 pendingWarmStarts 并 update candidates。
            awaitUntil(description = "candidate refresh after backfill report") {
                candidatesAtAction.get() >= 0 &&
                    h.handle.syncSchedulerWarmCandidateCalls.size > candidatesAtAction.get()
            }
            delay(40)
            assertEquals(1, h.handle.backfillCalls.size, "host has no queue: empty next means no rerun")
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun completeFalseContinuationIsDrivenByNextActionNotHostPolicy() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            s.backfillAction(jobId = 1L, afterSeq = 1L, untilSeq = 5L, round = 1, attempt = 1)
            s.backfillAction(jobId = 2L, afterSeq = 5L, untilSeq = 5L, round = 2, attempt = 1)
            h.handle.backfillHandler = { call ->
                if (call.afterSeq == 1L) {
                    BackfillResult(fetched = 2, applied = 2, lastSeq = 5L, complete = false)
                } else {
                    BackfillResult(fetched = 1, applied = 1, lastSeq = 5L, complete = true)
                }
            }
            h.handle.enqueue(FfiEvent.BackfillNeeded("c1", 1L, 5L, "gap_live"))
            s.arm()
            wakeSync(h)
            awaitUntil(description = "two scheduler actions reported") {
                h.handle.syncSchedulerReportBackfillCalls.size == 2
            }
            assertEquals(
                listOf(BackfillCall("c1", 1L, 5L, 100u), BackfillCall("c1", 5L, 5L, 100u)),
                h.handle.backfillCalls.toList(),
            )
            assertEquals(listOf(1L, 2L), h.handle.syncSchedulerReportBackfillCalls.map { it.jobId })
            assertTrue(h.log.ofType<CoreEvent.Error>().isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun transportFailureReportsFactsAndNextActionStillRuns() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            s.backfillAction(jobId = 10L, afterSeq = 1L, untilSeq = 2L)
            s.backfillAction(jobId = 11L, afterSeq = 3L, untilSeq = 4L)
            val calls = AtomicInteger(0)
            h.handle.backfillHandler = { call ->
                if (calls.getAndIncrement() == 0) throw FfiException.Transport("timeout", "slow", true)
                BackfillResult(fetched = 1, applied = 1, lastSeq = call.untilSeq, complete = true)
            }
            h.handle.enqueue(FfiEvent.BackfillNeeded("c1", 1L, 2L, "gap_live"))
            s.arm()
            wakeSync(h)
            awaitUntil(description = "transport reported then next action runs") {
                h.handle.syncSchedulerReportBackfillErrorCalls.size == 1 &&
                    h.handle.syncSchedulerReportBackfillCalls.size == 1
            }
            val error = h.handle.syncSchedulerReportBackfillErrorCalls.single()
            assertEquals(10L, error.jobId)
            assertEquals(SyncFailureKind.TRANSPORT, error.failure.kind)
            assertTrue(error.failure.retryable == true)
            assertEquals(11L, h.handle.syncSchedulerReportBackfillCalls.single().jobId)
            assertEquals(2, h.handle.backfillCalls.size)
            assertFalse(h.client.sessionState.value is SessionState.LoggedOut)
            assertTrue(errorDetails(h).isEmpty(), "default transport report effects stay silent")
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun explicitAuthRequiredErrorReportsFactsBeforeLogoutAndNeverEmitsBackfillError() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            s.backfillAction(jobId = 20L, afterSeq = 1L, untilSeq = 2L)
            s.backfillErrorEffects += listOf(SyncSchedulerEffect.AuthRequired("c1"))
            h.handle.backfillFailure = FfiException.AuthRequired("token_rejected")
            h.handle.enqueue(FfiEvent.BackfillNeeded("c1", 1L, 2L, "gap_live"))
            s.arm()
            wakeSync(h)
            awaitUntil(description = "logged out by scheduler AuthRequired effect") {
                h.client.sessionState.value is SessionState.LoggedOut &&
                    h.handle.syncSchedulerReportBackfillErrorCalls.isNotEmpty()
            }
            val reported = h.handle.syncSchedulerReportBackfillErrorCalls.single()
            assertEquals(20L, reported.jobId)
            assertEquals(SyncFailureKind.AUTH_REQUIRED, reported.failure.kind)
            assertTrue(h.handle.syncSchedulerReportBackfillCalls.isEmpty())
            assertTrue(h.handle.syncSchedulerResetCalls.get() >= 2, "login reset + AuthRequired clear")
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
            assertTrue(h.log.ofType<CoreEvent.SessionStateChanged>().any { it.state is SessionState.LoggedOut })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun protocol401MapsToProtocolFactsAndAuthRequiredEffect() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            s.backfillAction(jobId = 21L, afterSeq = 1L, untilSeq = 2L)
            s.backfillErrorEffects += listOf(SyncSchedulerEffect.AuthRequired("c1"))
            h.handle.backfillFailure = FfiException.Protocol(
                code = "invalid_token",
                status = 401,
                serverMessage = "token",
                retryable = false,
                details = null,
            )
            h.handle.enqueue(FfiEvent.BackfillNeeded("c1", 1L, 2L, "gap_live"))
            s.arm()
            wakeSync(h)
            awaitUntil(description = "401 scheduler effect logs out") {
                h.client.sessionState.value is SessionState.LoggedOut
            }
            val facts = h.handle.syncSchedulerReportBackfillErrorCalls.single().failure
            assertEquals(SyncFailureKind.PROTOCOL, facts.kind)
            assertEquals(401, facts.httpStatus)
            assertEquals(false, facts.retryable)
            assertEquals("invalid_token", facts.code)
            assertTrue(errorDetails(h).isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun cancelledActionReportsCancelledFactsThroughFinally() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            s.backfillAction(jobId = 30L, afterSeq = 1L, untilSeq = 2L)
            h.handle.backfillHandler = { throw CancellationException("action cancelled") }
            h.handle.enqueue(FfiEvent.BackfillNeeded("c1", 1L, 2L, "gap_live"))
            s.arm()
            wakeSync(h)
            awaitUntil(description = "cancelled action reported") {
                h.handle.syncSchedulerReportBackfillErrorCalls.isNotEmpty()
            }
            val report = h.handle.syncSchedulerReportBackfillErrorCalls.single()
            assertEquals(30L, report.jobId)
            assertEquals(SyncFailureKind.CANCELLED, report.failure.kind)
            assertTrue(errorDetails(h).isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun unexpectedActionExceptionStillReportsOtherFacts() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            s.backfillAction(jobId = 31L, afterSeq = 1L, untilSeq = 2L)
            h.handle.backfillHandler = { error("boom from test handler") }
            h.handle.enqueue(FfiEvent.BackfillNeeded("c1", 1L, 2L, "gap_live"))
            s.arm()
            wakeSync(h)
            awaitUntil(description = "unexpected exception reported") {
                h.handle.syncSchedulerReportBackfillErrorCalls.isNotEmpty()
            }
            val report = h.handle.syncSchedulerReportBackfillErrorCalls.single()
            assertEquals(31L, report.jobId)
            assertEquals(SyncFailureKind.OTHER, report.failure.kind)
            assertTrue(errorDetails(h).isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // effects → UI mapping
    // ------------------------------------------------------------------

    @Test
    fun retryExhaustedDeferredEmitsStableErrorDetail() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            h.handle.backfillResult = BackfillResult(0, 0, 3L, true)
            s.backfillAction(jobId = 40L)
            s.backfillEffects += listOf(
                SyncSchedulerEffect.BackfillDeferred("c1", SyncBackfillDeferReason.RETRY_EXHAUSTED, "transport.timeout"),
            )
            h.handle.enqueue(FfiEvent.BackfillNeeded("c1", 1L, 3L, "gap_live"))
            s.arm()
            wakeSync(h)
            awaitUntil(description = "retry exhausted error") { errorDetails(h).isNotEmpty() }
            assertEquals(listOf("retry_exhausted:transport.timeout"), errorDetails(h))
            delay(30)
            assertEquals(1, errorDetails(h).size, "one terminal effect emits once")
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun incompleteNoProgressAndTerminalFailuresMapToStableErrors() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            h.handle.backfillResult = BackfillResult(0, 0, 5L, true)
            repeat(4) { s.backfillAction(jobId = 50L + it, conversationId = "c$it") }
            s.backfillEffects += listOf(SyncSchedulerEffect.BackfillDeferred("c0", SyncBackfillDeferReason.INCOMPLETE, null))
            s.backfillEffects += listOf(SyncSchedulerEffect.BackfillDeferred("c1", SyncBackfillDeferReason.NO_PROGRESS, "no_progress"))
            s.backfillEffects += listOf(SyncSchedulerEffect.BackfillFailed("c2", SyncBackfillFailReason.NOT_FOUND, "not_found"))
            s.backfillEffects += listOf(SyncSchedulerEffect.BackfillFailed("c3", SyncBackfillFailReason.FATAL, "invalid_request"))
            h.handle.enqueue(FfiEvent.BackfillNeeded("c0", 1L, 5L, "gap_live"))
            s.arm()
            wakeSync(h)
            awaitUntil(description = "four error details") { errorDetails(h).size == 4 }
            assertEquals(
                listOf("incomplete", "incomplete", "failed:not_found", "failed:invalid_request"),
                errorDetails(h),
            )
            assertEquals(4, h.handle.backfillCalls.size)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun notReadyAndCancelledDeferredAreSilent() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            h.handle.backfillResult = BackfillResult(0, 0, 2L, true)
            s.backfillAction(jobId = 60L)
            s.backfillAction(jobId = 61L)
            s.backfillEffects += listOf(SyncSchedulerEffect.BackfillDeferred("c1", SyncBackfillDeferReason.NOT_READY, null))
            s.backfillEffects += listOf(SyncSchedulerEffect.BackfillDeferred("c1", SyncBackfillDeferReason.CANCELLED, null))
            h.handle.enqueue(FfiEvent.BackfillNeeded("c1", 1L, 2L, "gap_live"))
            s.arm()
            wakeSync(h)
            awaitUntil(description = "both silent effects processed") {
                h.handle.syncSchedulerReportBackfillCalls.size == 2
            }
            delay(40)
            assertTrue(errorDetails(h).isEmpty(), "NotReady/Cancelled backfill defer must stay silent")
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // warm effects / warmStartResults / no Error
    // ------------------------------------------------------------------

    @Test
    fun warmCompletedEffectEmitsWarmStartResultAndRefreshesCandidates() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        val results = mutableListOf<WarmStartOutcome>()
        try {
            h.start()
            h.handle.pendingWarmStartsResult = listOf(ffiPendingWarm("c1", generation = 7L))
            authenticate(h)
            val collector = launch(Dispatchers.Unconfined) {
                h.client.warmStartResults.collect { results += it }
            }
            try {
                h.handle.warmStartHandler = { id ->
                    h.handle.pendingWarmStartsResult = emptyList()
                    ffiWarmStartOutcome(
                        conversationId = id,
                        fetched = 11u,
                        applied = 7u,
                        headSeq = 5L,
                        lastSeq = 55L,
                        recvSeq = 54L,
                        syncedSeq = 53L,
                        localFloorSeq = 4L,
                        stale = false,
                    )
                }
                s.warmAction(jobId = 70L, conversationId = "c1", generation = 7L)
                s.warmEffects += listOf(SyncSchedulerEffect.WarmCompleted("c1", 11, 7, 55L))
                s.arm()
            wakeSync(h)
                awaitUntil(description = "warm action executed and result emitted") {
                    h.handle.syncSchedulerReportWarmCalls.isNotEmpty() && results.isNotEmpty()
                }
                assertEquals(listOf("c1"), h.handle.warmStartCalls.toList())
                val report = h.handle.syncSchedulerReportWarmCalls.single()
                assertEquals(70L, report.jobId)
                assertEquals(
                    WarmStartOutcome("c1", 11, 7, 5L, 55L, 54L, 53L, 4L, stale = false),
                    report.result,
                )
                assertEquals(report.result, results.single())
                awaitUntil(description = "post-report candidate refresh sees empty pending") {
                    h.handle.syncSchedulerWarmCandidateCalls.isNotEmpty() &&
                        h.handle.syncSchedulerWarmCandidateCalls.last().isEmpty()
                }
                assertTrue(errorDetails(h).isEmpty())
                assertTrue(h.log.ofType<CoreEvent.Error>().isEmpty())
            } finally {
                collector.cancel()
            }
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun warmStaleFailedAndTerminalEffectsOnlyLogNeverEmitErrorOrReload() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        val results = mutableListOf<WarmStartOutcome>()
        try {
            h.start()
            authenticate(h)
            val collector = launch(Dispatchers.Unconfined) {
                h.client.warmStartResults.collect { results += it }
            }
            try {
                h.handle.warmStartResult = ffiWarmStartOutcome(conversationId = "c1", stale = true)
                repeat(3) { s.warmAction(jobId = 80L + it, generation = 7L) }
                s.warmEffects += listOf(SyncSchedulerEffect.WarmStale("c1", 7L))
                s.warmEffects += listOf(SyncSchedulerEffect.WarmFailed("c1", 7L, 2, 1_000L, "transport.timeout"))
                s.warmEffects += listOf(SyncSchedulerEffect.WarmTerminal("c1", 7L, "invalid_request"))
                s.arm()
            wakeSync(h)
                awaitUntil(description = "three warm reports") {
                    h.handle.syncSchedulerReportWarmCalls.size == 3
                }
                delay(50)
                assertTrue(h.log.ofType<CoreEvent.Error>().isEmpty(), "warm stale/transient/terminal never Error")
                assertTrue(results.isEmpty(), "no WarmCompleted effect means no warmStartResults reload")
                assertEquals(3, h.handle.warmStartCalls.size)
            } finally {
                collector.cancel()
            }
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun warmActionErrorReportsFailureFactsAndWarmFailedEffectStaysSilent() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            s.warmAction(jobId = 90L, generation = 7L)
            s.warmErrorEffects += listOf(SyncSchedulerEffect.WarmFailed("c1", 7L, 1, 500L, "transport.timeout"))
            h.handle.warmStartFailure = FfiException.Transport("timeout", "slow", true)
            s.arm()
            wakeSync(h)
            awaitUntil(description = "warm error reported") {
                h.handle.syncSchedulerReportWarmErrorCalls.isNotEmpty()
            }
            val report = h.handle.syncSchedulerReportWarmErrorCalls.single()
            assertEquals(90L, report.jobId)
            assertEquals(SyncFailureKind.TRANSPORT, report.failure.kind)
            assertTrue(h.handle.syncSchedulerReportWarmCalls.isEmpty())
            assertTrue(h.log.ofType<CoreEvent.Error>().isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // online gate / timer / hint
    // ------------------------------------------------------------------

    @Test
    fun offlineGateBlocksNextAndActionUntilOnlineTriggerArrives() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            loginOnly(h)
            s.backfillAction(jobId = 100L, afterSeq = 1L, untilSeq = 2L)
            h.handle.backfillResult = BackfillResult(1, 1, 2L, true)
            h.handle.enqueue(FfiEvent.BackfillNeeded("c1", 1L, 2L, "gap_live"))
            s.arm()
            wakeSync(h)
            delay(50)
            assertTrue(h.handle.syncSchedulerNextCalls.isEmpty(), "offline host must not call next")
            assertTrue(h.handle.backfillCalls.isEmpty())
            assertTrue(h.handle.syncSchedulerTriggerCalls.contains(SyncSchedulerTrigger.AUTH_SUCCEEDED))

            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            s.arm()
            wakeSync(h)
            awaitUntil(description = "online trigger unblocks action") {
                h.handle.backfillCalls.size == 1 && h.handle.syncSchedulerReportBackfillCalls.size == 1
            }
            assertTrue(h.handle.syncSchedulerTriggerCalls.contains(SyncSchedulerTrigger.ONLINE))
        } finally {
            h.client.stop()
            h.close()
        }
    }

    /** 慢空 poll：timer-only 测试不被持续空批 wake 掩盖（每 10s 才会再空 poll）。 */
    private fun timerOnlyHarness(): ClientHarness = ClientHarness(
        pollIdleDelayMs = 10_000L,
        pollMaxIdleDelayMs = 10_000L,
        pollIdleBackoffMaxMs = 10_000L,
        pollErrorDelayMs = 10_000L,
    )

    @Test
    fun timerAfterReportFiresWithoutAnotherTriggerEvenWithPendingSelfWake() = runBlocking {
        val h = timerOnlyHarness()
        try {
            h.start()
            authenticate(h)
            delay(80)
            val wakeAt = h.monotonicMs() + 80L
            val actionServed = AtomicBoolean(false)
            val nextNows = ConcurrentLinkedQueue<Long>()
            h.handle.syncSchedulerNextHandler = { now ->
                nextNows += now
                if (actionServed.compareAndSet(false, true)) {
                    SyncSchedulerPoll(
                        action = SyncSchedulerAction(
                            jobId = 401L,
                            kind = SyncSchedulerKind.BACKFILL,
                            conversationId = "c1",
                            afterSeq = 1L,
                            untilSeq = 3L,
                            limit = 100,
                            round = 1,
                            attempt = 1,
                        ),
                    )
                } else if (now >= wakeAt) {
                    SyncSchedulerPoll()
                } else {
                    SyncSchedulerPoll(action = null, wakeAtMs = wakeAt)
                }
            }
            h.handle.backfillResult = BackfillResult(fetched = 1, applied = 1, lastSeq = 3L, complete = true)
            h.client.wakeEventPump()
            awaitUntil(description = "action ran before timer") { h.handle.backfillCalls.size == 1 }
            assertTrue(h.handle.syncSchedulerNextCalls.size >= 2, "report 后 next 应至少再被调用一次")
            // 旧 bug：select 消费 report 的 self-wake 后仍等下一个信号 → timer 永不触发（本测试超时）。
            awaitUntil(timeoutMs = 3_000L, description = "timer-only next after wake_at (no extra trigger)") {
                nextNows.any { it >= wakeAt }
            }
            assertEquals(1, h.handle.backfillCalls.size)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun actionPolledBeforeLogoutResetNeverCallsCoreBackfill() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            s.backfillAction(jobId = 201L, afterSeq = 1L, untilSeq = 2L)
            h.handle.backfillResult = BackfillResult(1, 1, 2L, true)
            val polled = CompletableDeferred<Unit>()
            h.client.syncActionPolledForTest = {
                polled.complete(Unit)
                // poll 已返回 action；此时同 worker 内 logout reset scheduler/lifecycleEpoch。
                h.client.logout()
            }
            s.arm()
            h.handle.enqueue(FfiEvent.BackfillNeeded("c1", 1L, 2L, "gap_live"))
            wakeSync(h)
            withTimeout(3_000L) { polled.await() }
            awaitUntil(description = "logout processed in poll→execute window") {
                h.client.sessionState.value is SessionState.LoggedOut
            }
            delay(120)
            assertTrue(h.handle.backfillCalls.isEmpty(), "reset 后的旧 action 不得再调 core backfill")
            assertTrue(h.handle.syncSchedulerReportBackfillCalls.isEmpty())
            assertTrue(h.handle.syncSchedulerReportBackfillErrorCalls.isEmpty())
        } finally {
            h.client.syncActionPolledForTest = null
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun actionPolledBeforeLoginResetNeverCallsCoreBackfill() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            s.backfillAction(jobId = 202L, afterSeq = 1L, untilSeq = 2L)
            h.handle.backfillResult = BackfillResult(1, 1, 2L, true)
            val polled = CompletableDeferred<Unit>()
            h.client.syncActionPolledForTest = {
                polled.complete(Unit)
                // 同账号再次 login：成功入口先 reset（lifecycleEpoch++）再 AuthSucceeded。
                h.client.login("acc1111111111", "pw")
            }
            s.arm()
            h.handle.enqueue(FfiEvent.BackfillNeeded("c1", 1L, 2L, "gap_live"))
            wakeSync(h)
            withTimeout(3_000L) { polled.await() }
            delay(120)
            assertTrue(h.handle.backfillCalls.isEmpty(), "login reset 后的旧 action 不得再调 core backfill")
            assertTrue(h.handle.syncSchedulerReportBackfillCalls.isEmpty())
            assertTrue(h.handle.syncSchedulerReportBackfillErrorCalls.isEmpty())
        } finally {
            h.client.syncActionPolledForTest = null
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun stopWhileReportWaitsForGateReturnsWithoutDeadlock() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        var stopped = false
        try {
            h.start()
            authenticate(h)
            s.backfillAction(jobId = 301L, afterSeq = 1L, untilSeq = 2L)
            h.handle.backfillResult = BackfillResult(1, 1, 2L, true)
            val inReport = CompletableDeferred<Unit>()
            h.client.syncReportBeforeGateForTest = {
                inReport.complete(Unit)
                // NonCancellable 段内停留：旧 stop 已持 ffiGate 等 join → worker 等门 → 永久死锁。
                delay(300L)
            }
            s.arm()
            h.handle.enqueue(FfiEvent.BackfillNeeded("c1", 1L, 2L, "gap_live"))
            wakeSync(h)
            withTimeout(3_000L) { inReport.await() }
            withTimeout(4_000L) { h.client.stop() }
            stopped = true
            assertTrue(h.client.sessionState.value is SessionState.LoggedOut)
            assertEquals(1, h.handle.backfillCalls.size)
        } finally {
            h.client.syncReportBeforeGateForTest = null
            if (!stopped) runCatching { withTimeout(4_000L) { h.client.stop() } }
            h.close()
        }
    }

    @Test
    fun hintForwardsToFfiSchedulerInsteadOfHostPriorityMap() = runBlocking {
        val h = ClientHarness()
        try {
            h.start()
            authenticate(h)
            h.client.hintWarmStartConversation("c4", foreground = true)
            h.client.hintWarmStartConversation("c5", foreground = false)
            h.client.hintWarmStartConversation("", foreground = true)
            awaitUntil(description = "hints forwarded to FFI17 in FIFO order") {
                h.handle.syncSchedulerHintCalls.size >= 3
            }
            assertEquals(
                listOf("c4" to true, "c5" to false, "" to true),
                h.handle.syncSchedulerHintCalls.takeLast(3),
            )
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun syncStateAndConversationsEventsForwardTriggersAndCandidateRefresh() = runBlocking {
        val h = ClientHarness()
        try {
            h.start()
            authenticate(h)
            val triggersBefore = h.handle.syncSchedulerTriggerCalls.size
            val candidatesBefore = h.handle.syncSchedulerWarmCandidateCalls.size
            val refreshBefore = h.handle.syncSchedulerTriggerCalls.count { it == SyncSchedulerTrigger.REFRESH_SUCCEEDED }
            h.handle.enqueue(FfiEvent.SyncStateChanged(rev = 2L, reason = "replay_complete"))
            wakeSync(h)
            awaitUntil(description = "SyncStateChanged + RefreshSucceeded triggers") {
                h.handle.syncSchedulerTriggerCalls.drop(triggersBefore).contains(SyncSchedulerTrigger.SYNC_STATE_CHANGED) &&
                    h.handle.syncSchedulerTriggerCalls.count { it == SyncSchedulerTrigger.REFRESH_SUCCEEDED } > refreshBefore
            }
            awaitUntil(description = "candidate refresh after SyncStateChanged") {
                h.handle.syncSchedulerWarmCandidateCalls.size > candidatesBefore
            }
            val candidatesAfterSync = h.handle.syncSchedulerWarmCandidateCalls.size
            h.handle.enqueue(FfiEvent.ConversationsChanged(count = 2L))
            wakeSync(h)
            awaitUntil(description = "ConversationsChanged refreshes candidates") {
                h.handle.syncSchedulerWarmCandidateCalls.size > candidatesAfterSync
            }
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun offlineEventClosesGateAndOnlineReopensIt() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            delay(50)
            val baseline = h.handle.syncSchedulerNextCalls.size
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.OFFLINE, reconnectAttempt = 1u))
            wakeSync(h)
            awaitUntil(description = "OFFLINE trigger mapped") {
                h.handle.syncSchedulerTriggerCalls.contains(SyncSchedulerTrigger.OFFLINE)
            }
            s.backfillAction(jobId = 120L, afterSeq = 1L, untilSeq = 2L)
            s.arm()
            h.handle.backfillResult = BackfillResult(1, 1, 2L, true)
            h.handle.enqueue(FfiEvent.BackfillNeeded("c1", 1L, 2L, "gap_live"))
            wakeSync(h)
            delay(50)
            assertEquals(baseline, h.handle.syncSchedulerNextCalls.size, "offline event must not consume next")
            assertTrue(h.handle.backfillCalls.isEmpty())

            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            wakeSync(h)
            awaitUntil(description = "online reopens gate and executes pending action") {
                h.handle.backfillCalls.size == 1 && h.handle.syncSchedulerReportBackfillCalls.size == 1
            }
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // login reset order (R6) / logout / manual bypass
    // ------------------------------------------------------------------

    @Test
    fun allFiveLoginEntriesResetOnceThenAuthSucceededAndNeverResetAfter() = runBlocking {
        data class Case(val name: String, val run: suspend (ClientHarness) -> Unit)
        val cases = listOf(
            Case("loginPassword") { h ->
                h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession(deviceId = "d1"))
                h.client.login("acc1111111111", "pw")
            },
            Case("autoLogin") { h ->
                h.prefs.autoLoginAllowed = true
                h.handle.autoLoginResult = FfiLoginResult.Authenticated(authSession(deviceId = "d1"))
                h.client.autoLogin()
            },
            Case("register") { h -> h.client.register("pw", null, null) },
            Case("recover") { h -> h.client.recover("seed", "pw") },
            Case("completeDeviceEnrollment") { h -> h.client.completeNewDeviceEnrollment("req-1") },
        )
        for (case in cases) {
            val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
            try {
                h.start()
                h.handle.calls.clear()
                h.handle.syncSchedulerResetCalls.set(0)
                h.handle.syncSchedulerTriggerCalls.clear()
                h.handle.syncSchedulerWarmCandidateCalls.clear()
                case.run(h)
                awaitUntil(description = "${case.name} AuthSucceeded trigger") {
                    h.handle.syncSchedulerTriggerCalls.contains(SyncSchedulerTrigger.AUTH_SUCCEEDED)
                }
                delay(30)
                val calls = h.handle.calls.toList()
                val resets = calls.withIndex().filter { it.value == "syncSchedulerReset" }
                val firstTrigger = calls.indexOf("syncSchedulerOnTrigger")
                val update = calls.indexOf("syncSchedulerUpdateWarmCandidates")
                assertEquals(1, resets.size, "${case.name}: reset exactly once")
                assertTrue(resets.single().index < firstTrigger, "${case.name}: reset before AuthSucceeded")
                assertTrue(update in (resets.single().index + 1) until firstTrigger, "${case.name}: fresh candidates before AuthSucceeded")
                assertTrue(
                    calls.drop(firstTrigger + 1).none { it == "syncSchedulerReset" },
                    "${case.name}: no reset after AuthSucceeded",
                )
                assertEquals(SyncSchedulerTrigger.AUTH_SUCCEEDED, h.handle.syncSchedulerTriggerCalls.first())
                assertEquals(1, h.handle.syncSchedulerResetCalls.get())
            } finally {
                h.client.stop()
                h.close()
            }
        }
    }

    @Test
    fun loginWhileAlreadyOnlineSendsAuthSucceededThenOnlineWithoutPostReset() = runBlocking {
        val h = ClientHarness()
        try {
            h.start()
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            h.client.wakeEventPump()
            awaitUntil(description = "phase online before login") {
                h.client.connectionPhase.value == ConnectionPhase.ONLINE
            }
            h.handle.calls.clear()
            h.handle.syncSchedulerResetCalls.set(0)
            h.handle.syncSchedulerTriggerCalls.clear()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession(deviceId = "d1"))
            h.client.login("acc1111111111", "pw")
            awaitUntil(description = "already-online login triggers Online after AuthSucceeded") {
                h.handle.syncSchedulerTriggerCalls.contains(SyncSchedulerTrigger.ONLINE)
            }
            delay(30)
            val relevant = h.handle.syncSchedulerTriggerCalls.filter {
                it == SyncSchedulerTrigger.AUTH_SUCCEEDED || it == SyncSchedulerTrigger.ONLINE
            }
            assertTrue(relevant.size >= 2 && relevant[0] == SyncSchedulerTrigger.AUTH_SUCCEEDED && relevant[1] == SyncSchedulerTrigger.ONLINE)
            assertEquals(1, h.handle.syncSchedulerResetCalls.get())
            val calls = h.handle.calls.toList()
            val triggerIndex = calls.indexOf("syncSchedulerOnTrigger")
            assertTrue(calls.drop(triggerIndex + 1).none { it == "syncSchedulerReset" })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun logoutResetsSchedulerAndDropsQueuedActionBeforeItRuns() = runBlocking {
        val h = ClientHarness()
        val s = SyncSchedulerScript(h)
        try {
            h.start()
            authenticate(h)
            s.backfillAction(jobId = 110L, afterSeq = 1L, untilSeq = 2L)
            val resetsBefore = h.handle.syncSchedulerResetCalls.get()
            h.client.logout()
            awaitUntil(description = "logout resets scheduler") {
                h.handle.syncSchedulerResetCalls.get() > resetsBefore
            }
            assertTrue(h.client.sessionState.value is SessionState.LoggedOut)
            h.client.wakeEventPump()
            delay(50)
            assertTrue(h.handle.backfillCalls.isEmpty(), "queued action must not run after reset/logout")
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun manualWarmStartEscapeHatchDoesNotReportToSchedulerState() = runBlocking {
        val h = ClientHarness()
        try {
            h.start()
            authenticate(h)
            h.handle.warmStartResult = ffiWarmStartOutcome(conversationId = "c-manual", stale = false)
            val before = h.handle.syncSchedulerReportWarmCalls.size
            h.client.warmStartConversation("c-manual")
            delay(30)
            assertEquals(listOf("c-manual"), h.handle.warmStartCalls.toList())
            assertEquals(before, h.handle.syncSchedulerReportWarmCalls.size, "manual bypass never notifies scheduler")
            assertTrue(h.handle.syncSchedulerReportWarmErrorCalls.isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // facts projection
    // ------------------------------------------------------------------

    @Test
    fun coreFailureToSyncFailureFactsCoversAllKinds() {
        val transport = CoreFailure.Transport(TransportKind.TIMEOUT, "slow", true).toSyncFailureFacts()
        assertEquals(SyncFailureKind.TRANSPORT, transport.kind)
        assertEquals(true, transport.retryable)
        assertEquals(null, transport.httpStatus)

        val protocol = CoreFailure.Protocol("rate_limit", 429, "slow", true, null).toSyncFailureFacts()
        assertEquals(SyncFailureKind.PROTOCOL, protocol.kind)
        assertEquals(429, protocol.httpStatus)
        assertEquals("rate_limit", protocol.code)
        assertEquals(true, protocol.retryable)

        assertEquals(SyncFailureKind.BACKPRESSURE, CoreFailure.Backpressure("full").toSyncFailureFacts().kind)
        assertEquals(SyncFailureKind.AUTH_REQUIRED, CoreFailure.AuthRequired("token").toSyncFailureFacts().kind)
        assertEquals(SyncFailureKind.NOT_READY, CoreFailure.NotReady("starting").toSyncFailureFacts().kind)
        assertEquals(SyncFailureKind.CANCELLED, CoreFailure.Cancelled.toSyncFailureFacts().kind)
        assertEquals(SyncFailureKind.OTHER, CoreFailure.Local(LocalFailureKind.STORAGE, "x").toSyncFailureFacts().kind)
        assertEquals(SyncFailureKind.OTHER, CoreFailure.VersionMismatch(17, 16).toSyncFailureFacts().kind)
    }
}
