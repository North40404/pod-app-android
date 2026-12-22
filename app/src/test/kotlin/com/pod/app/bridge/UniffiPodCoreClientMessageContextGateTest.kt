package com.pod.app.bridge

import com.pod.core.FfiEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * FFI19 A-2：readMessageContext 无门 IO 两阶段。
 * - 阻塞的 sync FFI 在 contextDispatcher(IO) 上，ffiGate 只有短租约：期间 poll/通知/普通命令先完成；
 * - stop-in-flight 不等待网络、不立即 destroy 旧 core；active context 结束后 retired destroy，结果按 epoch 丢弃。
 */
class UniffiPodCoreClientMessageContextGateTest {

    @Test
    fun `blocked readMessageContext does not hold ffiGate so poll notification and commands proceed`() = runBlocking {
        val h = ClientHarness()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        h.handle.readMessageContextHandler = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            ffiMessageContextWindow(
                messages = listOf(ffiContextMessage(messageId = "m1", seq = 1L)),
                targetFound = true,
                afterLoaded = true,
            )
        }
        h.handle.conversationsResult = listOf(conversationSummary(conversationId = "c1"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            h.start()
            val result = CompletableDeferred<Result<MessageContextWindow>>()
            val reader = scope.launch {
                result.complete(runCatching { h.client.readMessageContext("c1", "m1", 1L, 50) })
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS), "context handler entered on IO dispatcher")
            assertFalse(result.isCompleted, "read is still blocked in network-equivalent")
            assertFalse(h.handle.destroyed)

            // 1) 普通 withFfi 命令在读取阻塞期间可完成（ffiGate 未被网络持有）。
            val conversations = withTimeout(2_000L) { h.client.conversations(200) }
            assertTrue(conversations.any { it.conversationId == "c1" })

            // 2) notificationDispatch（withFfi 同门）也可完成。
            val action = withTimeout(2_000L) {
                h.client.notificationDispatch(
                    NotificationGateInput.Reset,
                    NotificationGateHost(
                        authenticated = true,
                        notificationsEnabled = true,
                        systemEnabled = true,
                        appVisible = false,
                        activeConversationId = null,
                    ),
                    nowMs = 1L,
                )
            }
            assertEquals(NotificationGateAction.None, action)

            // 3) 事件泵照常 poll + 映射新事件（FfiEvent.ConversationPreferenceChanged）。
            h.handle.enqueue(FfiEvent.ConversationPreferenceChanged(conversationId = "c1", pinnedAt = null, muted = true))
            h.client.wakeEventPump()
            awaitUntil(description = "pump keeps running while context read blocked") {
                h.log.events.any { it is CoreEvent.ConversationPreferenceChanged }
            }
            assertFalse(result.isCompleted, "still blocked until release")

            release.countDown()
            val read = withTimeout(2_000L) { result.await() }.getOrThrow()
            assertTrue(read.targetFound)
            assertTrue(read.afterLoaded)
            assertEquals(listOf(1L), read.messages.map { it.seq })
            assertEquals(1, h.handle.readMessageContextCalls.size)
            assertEquals("m1", h.handle.readMessageContextCalls.single().targetMessageId)
            reader.cancel()
        } finally {
            release.countDown()
            scope.cancel()
            withTimeout(3_000L) { h.client.stop() }
            h.close()
        }
    }

    @Test
    fun `stop during in-flight context does not wait network or destroy old core until active read finishes`() = runBlocking {
        val h = ClientHarness()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        h.handle.readMessageContextHandler = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            ffiMessageContextWindow(targetFound = true, afterLoaded = true)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            h.start()
            val result = CompletableDeferred<Result<MessageContextWindow>>()
            val reader = scope.launch {
                result.complete(runCatching { h.client.readMessageContext("c1", "m1", 1L, 50) })
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            // stop 不得等待最多 2 次 GET：在 handler 仍阻塞时返回。
            withTimeout(2_000L) { h.client.stop() }
            assertFalse(h.handle.destroyed, "active context read → old core retired, not destroyed immediately")
            assertFalse(result.isCompleted, "old read still blocked; stop did not wait it")

            // 释放旧网络 → epoch 已变 → Cancelled；finally active=0 才 destroy 旧 core。
            release.countDown()
            val read = withTimeout(2_000L) { result.await() }
            assertTrue(read.isFailure)
            val failure = assertIs<CoreException>(read.exceptionOrNull()).failure
            assertEquals(CoreFailure.Cancelled, failure)
            awaitUntil(description = "retired context core destroyed after active reaches zero") { h.handle.destroyed }
            assertTrue(h.handle.destroyed)
            reader.cancel()
        } finally {
            release.countDown()
            scope.cancel()
            runCatching { h.client.stop() }
            h.close()
        }
    }

    @Test
    fun `messageContextGate serializes concurrent context reads`() = runBlocking {
        val h = ClientHarness()
        val entered1 = CountDownLatch(1)
        val release1 = CountDownLatch(1)
        val entered2 = CountDownLatch(1)
        var callCount = 0
        h.handle.readMessageContextHandler = {
            val n = ++callCount
            if (n == 1) {
                entered1.countDown()
                release1.await(5, TimeUnit.SECONDS)
            } else {
                entered2.countDown()
            }
            ffiMessageContextWindow(targetFound = true, afterLoaded = true)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            h.start()
            val r1 = CompletableDeferred<Boolean>()
            val r2 = CompletableDeferred<Boolean>()
            scope.launch { r1.complete(runCatching { h.client.readMessageContext("c1", "m1", 1L, 50) }.isSuccess) }
            assertTrue(entered1.await(2, TimeUnit.SECONDS))
            scope.launch { r2.complete(runCatching { h.client.readMessageContext("c1", "m2", 2L, 50) }.isSuccess) }
            // 第二个 context 在独立 messageContextGate 上排队：handler 尚未被第二次调用。
            assertFalse(entered2.await(200, TimeUnit.MILLISECONDS))
            assertEquals(1, h.handle.readMessageContextCalls.size)
            release1.countDown()
            withTimeout(2_000L) { r1.await(); r2.await() }
            assertTrue(entered2.await(2, TimeUnit.SECONDS))
            assertEquals(2, h.handle.readMessageContextCalls.size)
        } finally {
            release1.countDown()
            scope.cancel()
            withTimeout(3_000L) { h.client.stop() }
            h.close()
        }
    }

    @Test
    fun `cancelled context read still returns active lease under NonCancellable and lets stop destroy core`() = runBlocking {
        val h = ClientHarness()
        val contextEntered = CountDownLatch(1)
        val contextRelease = CountDownLatch(1)
        val gateEntered = CountDownLatch(1)
        val gateRelease = CountDownLatch(1)
        h.handle.readMessageContextHandler = {
            contextEntered.countDown()
            contextRelease.await(5, TimeUnit.SECONDS)
            ffiMessageContextWindow(targetFound = true, afterLoaded = true)
        }
        // 用普通 withFfi 命令占住 ffiGate，迫使 cancelled reader 的 finally 在等门时被取消（旧代码会跳过清理）。
        h.handle.notificationDispatchHandler = { _, _, _ ->
            gateEntered.countDown()
            gateRelease.await(5, TimeUnit.SECONDS)
            NotificationGateAction.None
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            h.start()
            val reader = scope.launch {
                runCatching { h.client.readMessageContext("c1", "m1", 1L, 50) }
            }
            assertTrue(contextEntered.await(2, TimeUnit.SECONDS))
            val gateHolder = scope.launch {
                h.client.notificationDispatch(
                    NotificationGateInput.Reset,
                    NotificationGateHost(
                        authenticated = true,
                        notificationsEnabled = true,
                        systemEnabled = true,
                        appVisible = false,
                        activeConversationId = null,
                    ),
                    nowMs = 1L,
                )
            }
            assertTrue(gateEntered.await(2, TimeUnit.SECONDS), "normal withFfi call now holds ffiGate")

            // 取消 reader → 释放阻塞的 sync FFI，使其进入 finally；此时 ffiGate 仍被 gateHolder 占着。
            reader.cancel()
            contextRelease.countDown()
            delay(300)
            assertFalse(
                reader.isCompleted,
                "NonCancellable cleanup 必须留在等门/decrement 阶段，不能因取消跳过 active-- 提前结束",
            )

            // 放门 → cancelled reader 的 cleanup 拿到门，active-- → 0（没有 retired core）。
            gateRelease.countDown()
            withTimeout(2_000L) { gateHolder.join() }
            withTimeout(2_000L) { reader.join() }
            assertTrue(reader.isCancelled)

            // 独立 gate 未被 cancelled reader 卡死：后续 context 读取可正常完成。
            h.handle.readMessageContextHandler = { ffiMessageContextWindow(targetFound = true, afterLoaded = true) }
            val after = withTimeout(2_000L) { h.client.readMessageContext("c1", "m1", 1L, 50) }
            assertTrue(after.targetFound)

            // 若 activeContextReads 泄漏为 1，stop 的 destroyCoreLocked 只会 retire 旧 core、不 destroy；
            // 清理成功则应立刻 destroy（h.handle.destroyed=true）。
            withTimeout(2_000L) { h.client.stop() }
            assertTrue(h.handle.destroyed, "activeContextReads 必须归零，stop 才能 destroy 旧 core")
        } finally {
            contextRelease.countDown()
            gateRelease.countDown()
            scope.cancel()
            runCatching { withTimeout(2_000L) { h.client.stop() } }
            h.close()
        }
    }

}
