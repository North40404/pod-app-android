package com.pod.app.bridge

import com.pod.app.feature.notifications.NotificationCoordinator
import com.pod.app.feature.notifications.RecordingNotifier
import com.pod.app.platform.InMemoryAppPrefs
import com.pod.core.FfiEvent
import com.pod.core.FfiLoginResult
import com.pod.core.FfiMessageSender
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * H2 task-101 压力/交错回归：真实 UniffiPodCoreClient 的 ffiGate + 真实 MutableSharedFlow(128).
 * pump 单批 >128 事件；NotificationCoordinator 的 events collector 若调用 withFfi 的 notificationDispatch
 * 会与 pump 互等死锁。新实现 collector 只 trySend 无界 FIFO，event worker 按序在 gate 外排队。
 * 使用 FakeFfiGateway/FakeFfiCoreHandle 但走的是与生产相同的 pump/ffiGate/SharedFlow/UniffiPodCoreClient。
 */
class UniffiPodCoreClientNotificationPressureTest {

    @Test
    fun `single poll batch over 128 events does not deadlock notification dispatch through real ffiGate`() = runBlocking {
        val h = ClientHarness()
        val notifier = RecordingNotifier()
        val appPrefs = InMemoryAppPrefs()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var job: Job? = null
        var now = 0L
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
                authSession(account = ffiAccount(accountId = "acc1111111111"), deviceId = "d1"),
            )
            h.client.login("acc1111111111", "pw")
            awaitUntil(description = "login refresh") { h.handle.refreshSyncCalls.isNotEmpty() }
            awaitUntil(description = "pump consumed login event") { h.handle.pollCalls.isNotEmpty() }
            delay(60)

            val coordinator = NotificationCoordinator(
                core = h.client,
                prefs = appPrefs,
                notifier = notifier,
                isAppVisible = { false },
                activeConversationId = { null },
                isSystemNotificationEnabled = { true },
                nowMs = { now += 1; now },
            )
            job = scope.launch { coordinator.run() }
            awaitUntil(description = "notification bootstrap Reset dispatched") {
                h.handle.notificationDispatchCalls.any { it.input == NotificationGateInput.Reset }
            }
            delay(40)
            h.handle.clearEvents()
            assertEquals(0, h.handle.pendingEventCount())

            // 单次 poll 批次 200 messages + 中间 1 条 ReadUpdated (> extraBufferCapacity 128；MAX_POLL_EVENTS 256)。
            val batch = buildList {
                for (i in 1..200) {
                    add(
                        FfiEvent.MessageAppended(
                            message = ffiMessage(
                                rowId = i.toLong(),
                                conversationId = "c1",
                                messageId = "stress-$i",
                                seq = i.toLong(),
                                atMs = 1_000L + i,
                                sender = FfiMessageSender(kind = "agent", id = "a1", name = "小助手"),
                                text = "压力消息 $i",
                                state = "synced",
                                isMine = false,
                            ),
                            replay = false,
                        ),
                    )
                    if (i == 100) add(FfiEvent.ReadUpdated(conversationId = "c1", readSeq = 100L, unread = 0L, peer = false))
                }
            }
            h.handle.enqueue(batch)
            h.client.wakeEventPump()

            // 旧实现：pump 持 ffiGate emit 到第 129 条时挂起；coordinator collector 的 withFfi 等门 → 死锁。
            awaitUntil(timeoutMs = 10_000L, description = "all 200 messages dispatched in order (no gate deadlock)") {
                h.handle.notificationDispatchCalls.count { it.input is NotificationGateInput.MessageAppended } >= 200
            }
            val seen = h.handle.notificationDispatchCalls
                .mapNotNull { it.input as? NotificationGateInput.MessageAppended }
                .map { it.message.messageId }
            assertEquals((1..200).map { "stress-$it" }, seen, "event worker 必须按原 FIFO/事件顺序逐个 dispatch")
            val relevantInputs = h.handle.notificationDispatchCalls.map { it.input }.filter {
                it is NotificationGateInput.MessageAppended || it is NotificationGateInput.ReadUpdated
            }
            val readIndex = relevantInputs.indexOfFirst { it is NotificationGateInput.ReadUpdated }
            assertEquals(100, readIndex, "ReadUpdated 交错在 message#100 与 #101 之间，顺序不丢不改")
            assertTrue(
                h.handle.pollBatchSizes.any { it >= 200 },
                "必须确实发生单批 >128 poll（batchSizes=${h.handle.pollBatchSizes}）",
            )
            assertEquals(0, h.handle.pendingEventCount())
            assertEquals(1, h.handle.pollBatchSizes.count { it >= 200 }, "200 条应为一个单批（没有其它事件）")
        } finally {
            job?.cancel()
            scope.cancel()
            h.client.stop()
            h.close()
        }
    }
}
