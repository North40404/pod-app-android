package com.pod.app.bridge

import com.pod.core.FfiEvent
import com.pod.core.FfiException
import com.pod.core.FfiLoginResult
import com.pod.core.FfiSyncPhase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** FFI interface 12：warm-start 调度（host 侧）与显式远端更早历史。 */
class UniffiPodCoreClientSyncWindowTest {

    private suspend fun failureOf(block: suspend () -> Unit): CoreFailure =
        try {
            block()
            error("expected CoreException")
        } catch (e: CoreException) {
            e.failure
        }

    private suspend fun login(h: ClientHarness, accountId: String = "acc1111111111") {
        h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
            authSession(account = ffiAccount(accountId = accountId), deviceId = "d1"),
        )
        val result = h.client.login(accountId, "pw")
        check(result is LoginResult.Authenticated)
    }

    private suspend fun authenticateAndSettle(h: ClientHarness) {
        login(h)
        awaitUntil(description = "initial refresh") { h.handle.refreshSyncCalls.isNotEmpty() }
        awaitUntil(description = "pump consumed login event") { h.handle.pollCalls.isNotEmpty() }
        delay(30)
    }

    /**
     * 慢空轮询：显式 trigger 测试不被 I-02 的「空批自动 scan」抢占；
     * 生产默认 idle 上限 500ms，这里只放大测试等待，不改被测逻辑。
     */
    private fun quietHarness(): ClientHarness = ClientHarness(
        pollIdleDelayMs = 10_000L,
        pollMaxIdleDelayMs = 10_000L,
        pollIdleBackoffMaxMs = 10_000L,
        pollErrorDelayMs = 10_000L,
    )

    /** 每次 warm 成功后清空测试 pending（模拟 core 成功清 pending；我们的用例每次只编排一轮）。 */
    private fun installRemovingWarmHandler(h: ClientHarness) {
        h.handle.warmStartHandler = { id ->
            h.handle.pendingWarmStartsResult = emptyList()
            ffiWarmStartOutcome(conversationId = id)
        }
    }

    @Test
    fun mapsInterface12ValuesAndForwardsArguments() = runBlocking {
        val h = ClientHarness()
        try {
            h.start()
            h.handle.pendingWarmStartsResult = listOf(
                ffiPendingWarm(
                    conversationId = "c1",
                    targetSeq = 45L,
                    generation = 7L,
                    serverRetainedFromSeq = 10L,
                    remoteHasMore = true,
                    updatedAt = 1234L,
                ),
                ffiPendingWarm(conversationId = "c2", targetSeq = 8L, generation = 2L),
            )

            val pending = h.client.pendingWarmStarts()

            assertEquals(2, pending.size)
            assertEquals(PendingWarm("c1", 45L, 7L, 10L, true, 1234L), pending[0])
            assertEquals(8L, pending[1].targetSeq)
            assertNull(pending[1].remoteHasMore)
            assertNull(pending[1].serverRetainedFromSeq)

            h.handle.warmStartResult = ffiWarmStartOutcome(
                conversationId = "c1",
                fetched = 11u,
                applied = 7u,
                headSeq = 5L,
                lastSeq = 55L,
                recvSeq = 54L,
                syncedSeq = 53L,
                localFloorSeq = 4L,
                stale = false,
            )
            val warm = h.client.warmStartConversation("c1")
            assertEquals(
                WarmStartOutcome("c1", 11, 7, 5L, 55L, 54L, 53L, 4L, stale = false),
                warm,
            )
            assertEquals(listOf("c1"), h.handle.warmStartCalls)

            h.handle.loadOlderResult = ffiOlderHistoryOutcome(
                conversationId = "c1",
                fetched = 10u,
                applied = 8u,
                headSeq = 12L,
                tailSeq = 21L,
                localFloorSeq = 11L,
                serverHasMore = true,
                retainedFromSeq = 3L,
            )
            val older = h.client.loadOlderMessages("c1", beforeSeq = 30L, limit = 50)
            assertEquals(OlderHistoryOutcome("c1", 10, 8, 12L, 21L, 11L, true, 3L), older)
            assertEquals(Triple("c1", 30L, 50u), h.handle.loadOlderCalls.single())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun warmStartResultsEmitsOnlyNonStaleSuccess() = runBlocking {
        val h = ClientHarness()
        try {
            h.start()
            val results = mutableListOf<WarmStartOutcome>()
            val collector = launch(Dispatchers.Unconfined) {
                h.client.warmStartResults.collect { results += it }
            }
            try {
                h.handle.warmStartResult = ffiWarmStartOutcome(
                    conversationId = "c1", fetched = 1u, applied = 1u, headSeq = 1L, stale = false,
                )
                val success = h.client.warmStartConversation("c1")
                assertEquals(listOf(success), results, "非 stale 成功必须向已打开聊天页发 reload 信号")

                h.handle.warmStartResult = ffiWarmStartOutcome(conversationId = "c1", stale = true)
                val stale = h.client.warmStartConversation("c1")
                assertTrue(stale.stale)
                assertEquals(1, results.size, "stale 回包未替换窗口，不得发 reload 信号")
            } finally {
                collector.cancel()
            }
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun interface12ErrorsMapThroughExistingCoreFailure() = runBlocking {
        val h = ClientHarness()
        try {
            h.start()
            h.handle.loadOlderFailure = FfiException.Protocol(
                "invalid_request", 400, "beforeSeq must be >= 1", false, null,
            )
            val olderFailure = failureOf { h.client.loadOlderMessages("c1", beforeSeq = 0L, limit = 50) }
            assertTrue(olderFailure is CoreFailure.Protocol)
            assertEquals("invalid_request", olderFailure.code)
            assertEquals(400, olderFailure.status)

            h.handle.warmStartFailure = FfiException.Transport("timeout", "slow", true)
            val warmFailure = failureOf { h.client.warmStartConversation("c1") }
            assertTrue(warmFailure is CoreFailure.Transport)
            assertEquals("transport.timeout", warmFailure.code)
            assertTrue(warmFailure.retryable)
            assertFalse(h.client.sessionState.value is SessionState.Authenticated)
        } finally {
            h.client.stop()
            h.close()
        }
    }
}
