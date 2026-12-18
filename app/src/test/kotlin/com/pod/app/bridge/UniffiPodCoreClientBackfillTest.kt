package com.pod.app.bridge

import com.pod.core.FfiEvent
import com.pod.core.FfiException
import com.pod.core.FfiLoginResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Backfill host 侧测试（10-Backfill 契约 §5）。
 *
 * 覆盖：BackfillNeeded → 入队/合并/去重 → 串行调用（limit=100）；complete=false 续调；
 * 可重试错误 3 次尝试 + 0.5s/1s 退避（测试用短退避）；最终失败 Error + deferred；
 * online/SyncStateChanged/refresh/新缺口重试；404/400 丢弃；AuthRequired/401 走既有状态路径；
 * 补回消息进入既有 MessageAppended/Updated + ConversationChanged 合成；pump 不在退避时被阻塞；
 * start/stop 排空忽略 BackfillNeeded；stop/wipe 清队列；在途续调被 wipe 的 epoch 中止。
 */
class UniffiPodCoreClientBackfillTest {

    private suspend fun authenticate(h: ClientHarness, accountId: String = "acc1111111111") {
        h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
            authSession(account = ffiAccount(accountId = accountId), deviceId = "d1"),
        )
        h.client.login(accountId, "pw")
        awaitUntil(description = "initial refresh") { h.handle.refreshSyncCalls.isNotEmpty() }
        awaitUntil(description = "pump consumed login event") { h.handle.pollCalls.isNotEmpty() }
        delay(25)
        h.log.clear()
    }

    private fun gap(
        conversationId: String,
        afterSeq: Long,
        untilSeq: Long,
        reason: String = "gap_live",
    ): FfiEvent.BackfillNeeded = FfiEvent.BackfillNeeded(
        conversationId = conversationId,
        afterSeq = afterSeq,
        untilSeq = untilSeq,
        reason = reason,
    )

    // ------------------------------------------------------------------
    // 入队 / 去重 / 合并 / 顺序
    // ------------------------------------------------------------------

    @Test
    fun backfillNeededEnqueuesWithLimit100AndDedupesSameGap() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.backfillResult = BackfillResult(fetched = 0, applied = 0, lastSeq = 3L, complete = true)

            // 同一批里两个完全相同的缺口 → 合并为一次调用；不产生任何 UI 事件。
            h.handle.enqueue(
                gap("c1", 1L, 3L),
                gap("c1", 1L, 3L),
            )
            awaitUntil(description = "one merged backfill call") { h.handle.backfillCalls.size == 1 }
            delay(40)
            assertEquals(1, h.handle.backfillCalls.size)
            assertEquals(BackfillCall("c1", 1L, 3L, 100u), h.handle.backfillCalls.single())
            assertTrue(h.log.events.isEmpty(), "BackfillNeeded must not be mapped to a UI event")
            assertTrue(h.log.ofType<CoreEvent.Error>().isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun overlappingGapsForSameConversationAreMergedToWidestRange() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.backfillResult = BackfillResult(fetched = 0, applied = 0, lastSeq = 8L, complete = true)

            h.handle.enqueue(
                gap("c1", 1L, 3L),
                gap("c1", 5L, 8L),
            )
            awaitUntil(description = "merged call") { h.handle.backfillCalls.size == 1 }
            delay(40)
            assertEquals(1, h.handle.backfillCalls.size)
            assertEquals(BackfillCall("c1", 1L, 8L, 100u), h.handle.backfillCalls.single())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun differentConversationsAreProcessedSequentially() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            val active = AtomicInteger(0)
            val maxActive = AtomicInteger(0)
            h.handle.backfillHandler = { call ->
                val now = active.incrementAndGet()
                maxActive.updateAndGet { maxOf(it, now) }
                Thread.sleep(15L)
                active.decrementAndGet()
                BackfillResult(0, 0, call.untilSeq, true)
            }
            h.handle.enqueue(
                gap("c1", 1L, 2L),
                gap("c2", 1L, 2L),
            )
            awaitUntil(description = "two sequential calls") { h.handle.backfillCalls.size == 2 }
            assertEquals(1, maxActive.get(), "only one backfill at a time")
            assertEquals(listOf("c1", "c2"), h.handle.backfillCalls.map { it.conversationId })
            assertEquals(listOf(100u, 100u), h.handle.backfillCalls.map { it.limit })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun gapCoveredByActiveRequestIsDeduped() = runBlocking {
        // 利用重试退避窗口（ffiGate 已释放、active 仍为 (1,5]）让事件泵映射第二个缺口；
        // (2,4] 被 active 覆盖 → 去重，不产生额外调用。
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            backfillRetryDelaysMs = listOf(250L, 250L),
        )
        try {
            h.start()
            authenticate(h)
            h.handle.backfillHandler = { call ->
                if (h.handle.backfillCalls.size == 1) {
                    throw FfiException.Transport("connect", "temporary", true)
                }
                BackfillResult(1, 1, call.untilSeq, true)
            }
            h.handle.enqueue(gap("c1", 1L, 5L))
            awaitUntil(description = "first attempt failed; in backoff") { h.handle.backfillCalls.size == 1 }

            val pollsBefore = h.handle.pollCalls.size
            h.handle.enqueue(gap("c1", 2L, 4L))
            awaitUntil(description = "pump mapped covered gap during backoff") {
                h.handle.pollCalls.size > pollsBefore
            }
            delay(20)

            awaitUntil(description = "retry succeeded") { h.handle.backfillCalls.size == 2 }
            delay(60)
            // 两次尝试都是原缺口 (1,5]；(2,4] 不产生第三次调用。
            assertEquals(List(2) { BackfillCall("c1", 1L, 5L, 100u) }, h.handle.backfillCalls)
            assertTrue(h.log.ofType<CoreEvent.Error>().isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun widerGapArrivingDuringActiveIsQueuedAndProcessedAfter() = runBlocking {
        // active=(1,3]，退避窗口内收到更宽缺口 (1,5]（不被 active 覆盖）→ 入队；
        // active 重试成功后继续处理 (1,5]，不丢范围。
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            backfillRetryDelaysMs = listOf(250L, 250L),
        )
        try {
            h.start()
            authenticate(h)
            h.handle.backfillHandler = { call ->
                if (h.handle.backfillCalls.size == 1) {
                    throw FfiException.Transport("connect", "temporary", true)
                }
                BackfillResult(1, 1, call.untilSeq, true)
            }
            h.handle.enqueue(gap("c1", 1L, 3L))
            awaitUntil(description = "first attempt failed; in backoff") { h.handle.backfillCalls.size == 1 }

            val pollsBefore = h.handle.pollCalls.size
            h.handle.enqueue(gap("c1", 1L, 5L))
            awaitUntil(description = "pump mapped wider gap during backoff") {
                h.handle.pollCalls.size > pollsBefore
            }
            delay(20)

            awaitUntil(description = "retry + queued wider gap") { h.handle.backfillCalls.size == 3 }
            assertEquals(
                listOf(
                    BackfillCall("c1", 1L, 3L, 100u),
                    BackfillCall("c1", 1L, 3L, 100u),
                    BackfillCall("c1", 1L, 5L, 100u),
                ),
                h.handle.backfillCalls,
            )
            delay(50)
            assertEquals(3, h.handle.backfillCalls.size)
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // 成功：消息进入既有事件映射 + ConversationChanged 合成
    // ------------------------------------------------------------------

    @Test
    fun backfillSuccessMessagesEnterExistingPipelineAndSynthConversationChanged() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.conversationsResult = listOf(
                conversationSummary(conversationId = "c1", title = "会话一", readSeq = 1L, lastSeq = 3L),
            )
            h.handle.backfillHandler = {
                h.handle.enqueue(
                    FfiEvent.MessageAppended(
                        message = ffiMessage(
                            rowId = 11L,
                            conversationId = "c1",
                            messageId = "m2",
                            seq = 2L,
                            text = "补回2",
                        ),
                        replay = true,
                    ),
                    FfiEvent.MessageUpdated(
                        message = ffiMessage(
                            rowId = 12L,
                            conversationId = "c1",
                            messageId = "m3",
                            seq = 3L,
                            text = "补回3",
                        ),
                        replay = true,
                    ),
                )
                BackfillResult(fetched = 2, applied = 2, lastSeq = 3L, complete = true)
            }
            h.handle.enqueue(gap("c1", 1L, 3L))

            awaitUntil(description = "backfilled messages mapped") {
                h.log.countOf<CoreEvent.MessageAppended>() == 1 &&
                    h.log.countOf<CoreEvent.MessageUpdated>() == 1 &&
                    h.log.countOf<CoreEvent.ConversationChanged>() == 1
            }
            assertEquals(BackfillCall("c1", 1L, 3L, 100u), h.handle.backfillCalls.single())
            val appended = h.log.ofType<CoreEvent.MessageAppended>().single()
            assertTrue(appended.replay)
            assertEquals("补回2", appended.message.text)
            assertEquals(2L, appended.message.seq)
            val updated = h.log.ofType<CoreEvent.MessageUpdated>().single()
            assertTrue(updated.replay)
            assertEquals("补回3", updated.message.text)
            assertEquals(3L, updated.message.seq)
            // touched → 批末 ConversationChanged（既有 mapEventsLocked 路径）。
            assertEquals("c1", h.log.ofType<CoreEvent.ConversationChanged>().single().conversation.conversationId)
            assertEquals(listOf(200u), h.handle.conversationQueries)
            assertTrue(h.log.ofType<CoreEvent.Error>().isEmpty())
            assertEquals(0, h.log.ofType<CoreEvent.AuthRequired>().size)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun completeFalseContinuesFromLastSeqUntilComplete() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.conversationsResult = listOf(
                conversationSummary(conversationId = "c1", title = "会话一", readSeq = 1L, lastSeq = 5L),
            )
            h.handle.backfillHandler = { call ->
                when (call.afterSeq) {
                    1L -> {
                        h.handle.enqueue(
                            FfiEvent.MessageAppended(
                                message = ffiMessage(rowId = 21L, conversationId = "c1", messageId = "m2", seq = 2L, text = "2"),
                                replay = true,
                            ),
                            FfiEvent.MessageAppended(
                                message = ffiMessage(rowId = 22L, conversationId = "c1", messageId = "m3", seq = 3L, text = "3"),
                                replay = true,
                            ),
                        )
                        BackfillResult(fetched = 2, applied = 2, lastSeq = 3L, complete = false)
                    }
                    3L -> {
                        h.handle.enqueue(
                            FfiEvent.MessageAppended(
                                message = ffiMessage(rowId = 23L, conversationId = "c1", messageId = "m4", seq = 4L, text = "4"),
                                replay = true,
                            ),
                            FfiEvent.MessageAppended(
                                message = ffiMessage(rowId = 24L, conversationId = "c1", messageId = "m5", seq = 5L, text = "5"),
                                replay = true,
                            ),
                        )
                        BackfillResult(fetched = 2, applied = 2, lastSeq = 5L, complete = true)
                    }
                    else -> throw AssertionError("unexpected afterSeq=${call.afterSeq}")
                }
            }
            h.handle.enqueue(gap("c1", 1L, 5L))

            awaitUntil(description = "continuation + messages") {
                h.handle.backfillCalls.size == 2 && h.log.countOf<CoreEvent.MessageAppended>() == 4
            }
            assertEquals(
                listOf(
                    BackfillCall("c1", 1L, 5L, 100u),
                    BackfillCall("c1", 3L, 5L, 100u),
                ),
                h.handle.backfillCalls,
            )
            assertEquals(listOf(2L, 3L, 4L, 5L), h.log.ofType<CoreEvent.MessageAppended>().map { it.message.seq })
            awaitUntil(description = "conversation synth") {
                h.log.countOf<CoreEvent.ConversationChanged>() >= 1
            }
            assertTrue(h.log.ofType<CoreEvent.Error>().isEmpty())
            delay(40)
            assertEquals(2, h.handle.backfillCalls.size)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun incompleteAfterTenRoundsFailsWithErrorAndDefersUntilOnlineRetrigger() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.backfillHandler = { call ->
                // 每轮只前进 1；complete 恒 false → 10 轮后仍覆盖不到 untilSeq=100。
                BackfillResult(fetched = 1, applied = 1, lastSeq = call.afterSeq + 1, complete = false)
            }
            h.handle.enqueue(gap("c1", 1L, 100L))

            awaitUntil(description = "10 rounds + error") {
                h.handle.backfillCalls.size == 10 &&
                    h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.backfill" }
            }
            assertEquals(
                (1L..10L).toList(),
                h.handle.backfillCalls.map { it.afterSeq },
            )
            assertTrue(h.handle.backfillCalls.all { it.untilSeq == 100L && it.limit == 100u })
            val error = h.log.ofType<CoreEvent.Error>().single { it.scope == "sync.backfill" }
            assertEquals("incomplete", error.debugMessage)
            delay(50)
            assertEquals(10, h.handle.backfillCalls.size)

            // 保留剩余缺口 (11,100]；online 触发重试。
            h.handle.backfillHandler = { call ->
                BackfillResult(fetched = 1, applied = 1, lastSeq = call.untilSeq, complete = true)
            }
            h.log.clear()
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = com.pod.core.FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            awaitUntil(description = "deferred retried on online") { h.handle.backfillCalls.size == 11 }
            assertEquals(BackfillCall("c1", 11L, 100L, 100u), h.handle.backfillCalls.last())
            awaitUntil(description = "retry completed") {
                h.client.connectionPhase.value == ConnectionPhase.ONLINE
            }
            delay(60)
            assertEquals(11, h.handle.backfillCalls.size)
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun noProgressCompleteFalseFailsAndNewGapRetriesDeferred() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.backfillHandler = { call ->
                if (h.handle.backfillCalls.size == 1) {
                    // 无进展：lastSeq == afterSeq 且 complete=false → 不能续调死循环。
                    BackfillResult(fetched = 1, applied = 0, lastSeq = call.afterSeq, complete = false)
                } else {
                    BackfillResult(fetched = 2, applied = 2, lastSeq = call.untilSeq, complete = true)
                }
            }
            h.handle.enqueue(gap("c1", 1L, 3L))
            awaitUntil(description = "no-progress failure") {
                h.handle.backfillCalls.size == 1 &&
                    h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.backfill" }
            }
            assertEquals("incomplete", h.log.ofType<CoreEvent.Error>().single().debugMessage)
            delay(40)
            assertEquals(1, h.handle.backfillCalls.size)

            // 新缺口（同会话）合并 deferred 并提升 → 重试成功。
            h.log.clear()
            h.handle.enqueue(gap("c1", 1L, 3L))
            awaitUntil(description = "new gap retried deferred") { h.handle.backfillCalls.size == 2 }
            assertEquals(
                listOf(
                    BackfillCall("c1", 1L, 3L, 100u),
                    BackfillCall("c1", 1L, 3L, 100u),
                ),
                h.handle.backfillCalls,
            )
            delay(50)
            assertEquals(2, h.handle.backfillCalls.size)
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // 重试 / 退避 / 最终失败 / deferred 重试触发
    // ------------------------------------------------------------------

    @Test
    fun retryableErrorsRetriedUpToThreeAttemptsWithBackoffThenSucceed() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            backfillRetryDelaysMs = listOf(40L, 80L),
        )
        try {
            h.start()
            authenticate(h)
            val timestamps = mutableListOf<Long>()
            h.handle.backfillHandler = { call ->
                timestamps += System.nanoTime()
                when (h.handle.backfillCalls.size) {
                    1 -> throw FfiException.Protocol("unavailable", 503, "busy", true, null)
                    2 -> throw FfiException.Protocol("too_many_attempts", 429, "slow", true, null)
                    3 -> BackfillResult(fetched = 1, applied = 1, lastSeq = call.untilSeq, complete = true)
                    else -> throw AssertionError("unexpected call #${h.handle.backfillCalls.size}")
                }
            }
            h.handle.enqueue(gap("c1", 1L, 3L))

            awaitUntil(description = "3 attempts") { h.handle.backfillCalls.size == 3 }
            // 3 次尝试同参数；0.5s/1s 退避（测试用 40/80ms）。
            assertEquals(List(3) { BackfillCall("c1", 1L, 3L, 100u) }, h.handle.backfillCalls)
            assertTrue(timestamps[1] - timestamps[0] >= 25_000_000L, "first backoff ~40ms")
            assertTrue(timestamps[2] - timestamps[1] >= 50_000_000L, "second backoff ~80ms")
            delay(50)
            assertEquals(3, h.handle.backfillCalls.size)
            assertTrue(h.log.ofType<CoreEvent.Error>().isEmpty(), "transient retries must not emit sync.backfill Error")
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun retryExhaustionEmitsErrorAndDefersUntilBackOnline() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.backfillFailure = FfiException.Transport("connect", "offline", true)
            h.handle.enqueue(gap("c1", 1L, 3L))

            awaitUntil(description = "3 failed attempts + error") {
                h.handle.backfillCalls.size == 3 &&
                    h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.backfill" }
            }
            assertEquals(List(3) { BackfillCall("c1", 1L, 3L, 100u) }, h.handle.backfillCalls)
            val error = h.log.ofType<CoreEvent.Error>().single { it.scope == "sync.backfill" }
            assertEquals("retry_exhausted:transport.connect", error.debugMessage)
            delay(50)
            assertEquals(3, h.handle.backfillCalls.size, "must not busy-retry after exhaustion")

            // 后续 online 触发：保留的缺口重试成功，不重复 Error。
            h.handle.backfillFailure = null
            h.handle.backfillResult = BackfillResult(fetched = 1, applied = 1, lastSeq = 3L, complete = true)
            h.log.clear()
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = com.pod.core.FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            awaitUntil(description = "deferred retried") { h.handle.backfillCalls.size == 4 }
            assertEquals(BackfillCall("c1", 1L, 3L, 100u), h.handle.backfillCalls.last())
            delay(60)
            assertEquals(4, h.handle.backfillCalls.size)
            assertTrue(h.log.ofType<CoreEvent.Error>().isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun syncStateChangedAlsoRetriesDeferredGap() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.backfillFailure = FfiException.Transport("connect", "offline", true)
            h.handle.enqueue(gap("c1", 1L, 2L))
            awaitUntil(description = "exhausted") {
                h.handle.backfillCalls.size == 3 &&
                    h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.backfill" }
            }
            h.handle.backfillFailure = null
            h.handle.backfillResult = BackfillResult(1, 1, 2L, true)
            h.log.clear()
            h.handle.enqueue(FfiEvent.SyncStateChanged(rev = 3L, reason = "replay_complete"))
            awaitUntil(description = "deferred retried on sync state") { h.handle.backfillCalls.size == 4 }
            delay(40)
            assertEquals(4, h.handle.backfillCalls.size)
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // 404/400 丢弃；401/AuthRequired
    // ------------------------------------------------------------------

    @Test
    fun notFound404IsDiscardedWhile400IsFatalErrorAndQueueContinues() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.backfillHandler = { call ->
                when (call.conversationId) {
                    "gone" -> throw FfiException.Protocol("not_found", 404, "not found", false, null)
                    "bad" -> throw FfiException.Protocol("invalid_request", 400, "bad", false, null)
                    else -> BackfillResult(1, 1, call.untilSeq, true)
                }
            }
            h.handle.enqueue(
                gap("gone", 1L, 2L),
                gap("bad", 1L, 2L),
            )
            awaitUntil(description = "404 + 400 calls") {
                h.handle.backfillCalls.size == 2 &&
                    h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.backfill" }
            }
            delay(50)
            assertEquals(2, h.handle.backfillCalls.size, "404/400 are not retried")
            // 404：丢弃 + 日志，不产生 Error；400：非重试 Fatal → 一次 Error + 丢弃（不保留重试）。
            val errors = h.log.ofType<CoreEvent.Error>().filter { it.scope == "sync.backfill" }
            assertEquals(1, errors.size)
            assertEquals("failed:invalid_request", errors.single().debugMessage)

            // 400 是非重试 Fatal：不因 online 触发重试；404 也不保留。
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = com.pod.core.FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            delay(80)
            assertEquals(2, h.handle.backfillCalls.size)

            // 丢弃后队列继续处理新缺口（activeBackfill 不残留）。
            h.log.clear()
            h.handle.enqueue(gap("ok", 1L, 2L))
            awaitUntil(description = "queue continues") { h.handle.backfillCalls.size == 3 }
            assertEquals("ok", h.handle.backfillCalls.last().conversationId)
            delay(40)
            assertTrue(h.log.ofType<CoreEvent.Error>().isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun authRequiredClearsBackfillQueueAndUsesExistingStatePath() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.log.clear()
            h.handle.backfillFailure = FfiException.AuthRequired("token_rejected")
            h.handle.enqueue(
                gap("c1", 1L, 2L),
                gap("c2", 1L, 2L),
            )

            awaitUntil(description = "auth required state") {
                h.client.sessionState.value is SessionState.LoggedOut
            }
            assertEquals(1, h.handle.backfillCalls.size, "remaining queued gaps cleared on auth failure")
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
            assertTrue(h.log.ofType<CoreEvent.SessionStateChanged>().any { it.state is SessionState.LoggedOut })
            assertTrue(h.log.ofType<CoreEvent.ConnectionChanged>().any { it.phase == ConnectionPhase.OFFLINE })

            // 之后即使 online 也不重试（队列已清）。
            h.handle.backfillFailure = null
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = com.pod.core.FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            delay(60)
            assertEquals(1, h.handle.backfillCalls.size)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun authRequiredWithCoreEventDoesNotDuplicateStateOrEmitBackfillError() = runBlocking {
        // 真实 401 双路径：core 同时发 FfiEvent.AuthRequired + 方法抛 AuthRequired。
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.log.clear()
            h.handle.backfillHandler = {
                h.handle.enqueue(FfiEvent.AuthRequired(reason = "token_rejected"))
                throw FfiException.AuthRequired("token_rejected")
            }
            h.handle.enqueue(gap("c1", 1L, 2L))

            awaitUntil(description = "auth state + core AuthRequired event") {
                h.client.sessionState.value is SessionState.LoggedOut &&
                    h.log.ofType<CoreEvent.AuthRequired>().isNotEmpty()
            }
            delay(50)
            assertEquals(1, h.handle.backfillCalls.size, "401 is not retried")
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
            // 状态事件由命令异常路径合成一次；泵收到 AuthRequired 事件时已 LoggedOut → 不重复状态事件。
            assertEquals(1, h.log.ofType<CoreEvent.SessionStateChanged>().count { it.state is SessionState.LoggedOut })
            assertEquals(1, h.log.ofType<CoreEvent.ConnectionChanged>().count { it.phase == ConnectionPhase.OFFLINE })
            assertEquals(1, h.log.ofType<CoreEvent.AuthRequired>().size)
            assertFalse(h.prefs.autoLoginAllowed)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun protocol401IsDefensivelyTreatedAsAuthRequired() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.log.clear()
            h.handle.backfillFailure = FfiException.Protocol(
                code = "invalid_token",
                status = 401,
                serverMessage = "token",
                retryable = false,
                details = null,
            )
            h.handle.enqueue(gap("c1", 1L, 2L))
            awaitUntil(description = "401 -> logged out") {
                h.client.sessionState.value is SessionState.LoggedOut
            }
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertEquals(1, h.handle.backfillCalls.size)
            delay(40)
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // pump 不被阻塞 / start-stop 排空 / stop-wipe 清队列
    // ------------------------------------------------------------------

    @Test
    fun pumpKeepsMappingEventsWhileBackfillWaitsForRetryBackoff() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            backfillRetryDelaysMs = listOf(300L, 300L),
        )
        try {
            h.start()
            authenticate(h)
            h.handle.backfillHandler = { call ->
                if (h.handle.backfillCalls.size == 1) {
                    throw FfiException.Transport("connect", "temporary", true)
                }
                BackfillResult(1, 1, call.untilSeq, true)
            }
            h.handle.enqueue(gap("c1", 1L, 2L))
            awaitUntil(description = "first attempt failed") { h.handle.backfillCalls.size == 1 }

            // 退避期间（300ms）pump 仍能 poll 并映射其它事件。
            h.handle.enqueue(FfiEvent.ConversationsChanged(count = 7L))
            awaitUntil(description = "pump mapped event during backoff") {
                h.log.ofType<CoreEvent.ConversationsChanged>().any { it.count == 7 }
            }
            assertEquals(1, h.handle.backfillCalls.size, "second attempt only after backoff")
            awaitUntil(description = "retry succeeded") { h.handle.backfillCalls.size == 2 }
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun startDrainIgnoresBackfillNeeded() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.gateway.extraStartEvents = listOf(gap("c1", 1L, 2L))
            h.start()
            delay(40)
            assertTrue(h.handle.backfillCalls.isEmpty(), "start drain must not start backfill")
            assertEquals(1, h.log.countOf<CoreEvent.SessionStarted>())
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            // 排空未被破坏，pump 正常继续。
            h.log.clear()
            h.handle.enqueue(FfiEvent.ConversationsChanged(count = 2L))
            awaitUntil(description = "pump alive after start drain") {
                h.log.countOf<CoreEvent.ConversationsChanged>() == 1
            }
            assertTrue(h.handle.backfillCalls.isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun stopDrainIgnoresBackfillNeeded() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            pollIdleDelayMs = 500L,
            pollMaxIdleDelayMs = 500L,
        )
        try {
            h.start()
            authenticate(h)
            // 进入 500ms 空闲延迟后塞入 BackfillNeeded + 普通事件，再立即 stop：
            // 这些事件由 stop 的排空路径处理（BackfillNeeded 忽略；普通事件仍投递）。
            delay(30)
            h.log.clear()
            h.handle.enqueue(
                gap("c1", 1L, 2L),
                FfiEvent.ConversationsChanged(count = 9L),
            )
            h.client.stop()

            assertTrue(h.handle.backfillCalls.isEmpty(), "stop drain must not start backfill")
            assertTrue(
                h.log.ofType<CoreEvent.ConversationsChanged>().any { it.count == 9 },
                "ordinary queued events still delivered during stop drain",
            )
            assertEquals(CoreEvent.Shutdown, h.log.events.last())
        } finally {
            h.close()
        }
    }

    @Test
    fun wipeClearsDeferredBackfillAndDoesNotRetryAfterReauth() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.backfillFailure = FfiException.Transport("connect", "offline", true)
            h.handle.enqueue(gap("c1", 1L, 2L))
            awaitUntil(description = "deferred failure") {
                h.handle.backfillCalls.size == 3 &&
                    h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.backfill" }
            }

            h.client.wipe()
            h.handle.backfillFailure = null
            h.handle.backfillResult = BackfillResult(1, 1, 2L, true)
            h.log.clear()
            // wipe 后 online 不应触发旧缺口。
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = com.pod.core.FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            delay(60)
            assertEquals(3, h.handle.backfillCalls.size)

            // 重新登录后 online 也不应复活旧缺口（wipe 已清 deferred；登录也会清）。
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            awaitUntil(description = "reauthed") { h.client.sessionState.value is SessionState.Authenticated }
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = com.pod.core.FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            delay(80)
            assertEquals(3, h.handle.backfillCalls.size)
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun stopAndRestartDoNotResumeDeferredBackfill() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.backfillFailure = FfiException.Transport("connect", "offline", true)
            h.handle.enqueue(gap("c1", 1L, 2L))
            awaitUntil(description = "deferred failure") {
                h.handle.backfillCalls.size == 3 &&
                    h.log.ofType<CoreEvent.Error>().any { it.scope == "sync.backfill" }
            }

            h.client.stop()
            h.handle.backfillFailure = null
            h.handle.backfillResult = BackfillResult(1, 1, 2L, true)
            h.log.clear()
            h.client.start()
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = com.pod.core.FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            delay(80)
            assertEquals(3, h.handle.backfillCalls.size, "stop/start must clear deferred backfill")
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun wipeAbortsInFlightContinuationViaEpoch() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.handle.backfillHandler = { call ->
                if (call.afterSeq == 1L) {
                    started.countDown()
                    release.await(2, TimeUnit.SECONDS)
                    BackfillResult(1, 1, 2L, complete = false)
                } else {
                    BackfillResult(1, 1, call.untilSeq, complete = true)
                }
            }
            h.handle.enqueue(gap("c1", 1L, 5L))
            assertTrue(started.await(2, TimeUnit.SECONDS))

            // 第一轮在 FFI 调用中；wipe 在 ffiGate 上排队；放行后 wipe 先清 epoch，
            // 续调必须被中止（不能对已清空的会话继续补拉）。
            val wipeJob = launch(Dispatchers.Default) { h.client.wipe() }
            delay(100)
            release.countDown()
            wipeJob.join()
            delay(150)

            assertEquals(1, h.handle.backfillCalls.size, "continuation aborted after wipe")
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertTrue(h.log.ofType<CoreEvent.Error>().none { it.scope == "sync.backfill" })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun backfillNeededWhileLoggedOutIsIgnored() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.log.clear()
            h.handle.enqueue(gap("c1", 1L, 2L))
            delay(60)
            assertTrue(h.handle.backfillCalls.isEmpty())
            assertTrue(h.log.events.isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }
}
