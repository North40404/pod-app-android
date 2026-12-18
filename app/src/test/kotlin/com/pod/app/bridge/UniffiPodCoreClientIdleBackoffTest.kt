package com.pod.app.bridge

import com.pod.core.FfiEvent
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * FLOW-PERF-08：事件泵空闲退避 + 回前台即时唤醒回归。
 *
 * 旧实现：空批轮询固定 16ms→33ms（测试夹具 2→4ms），空闲 200ms 大约 poll 50 次且永久不休。
 * 新实现：空批按轮数指数退避到上限；有新事件/回前台唤醒后立刻恢复快轮询。
 *
 * 注：JVM 测试里 Dispatchers.Default 的定时器实际粒度约 10–15ms，所以这里用 20/50/400ms 的
 * 参数而不是 2ms，避免把调度噪声当成断言依据。
 */
class UniffiPodCoreClientIdleBackoffTest {

    @Test
    fun idlePumpBacksOffAndEventRestoresFastPolling() = runBlocking {
        val h = ClientHarness(
            pollIdleDelayMs = 20L,
            pollMaxIdleDelayMs = 50L,
            pollIdleBackoffMaxMs = 400L,
        )
        try {
            h.start()
            // 前 5 轮 20ms → 50/100/200/400 的稳态（定时器粒度下约 ≤1.5s 到达）。
            delay(1_600)
            val startCount = h.handle.pollCalls.size
            delay(500)
            val idlePolls = h.handle.pollCalls.size - startCount
            assertTrue(
                idlePolls <= 4,
                "空闲 500ms 应已退避到 ~400ms 上限（旧实现 50ms 恒速会 ~10 次；实际 $idlePolls 次）",
            )

            // 退避后仍有活性：新事件最迟在一个退避窗口内送达。
            h.handle.enqueue(FfiEvent.Error(scope = "idle.test", message = "wake"))
            awaitUntil(timeoutMs = 3_000L, description = "event after idle backoff") {
                h.log.events.any { it is CoreEvent.Error && it.scope == "idle.test" }
            }

            // 事件把 idleRounds 归零 → 后续空批回到快轮询（200ms 内突发多次 poll）。
            val afterEvent = h.handle.pollCalls.size
            delay(200)
            val burst = h.handle.pollCalls.size - afterEvent
            assertTrue(burst >= 3, "收到事件后应重置退避并快轮询（200ms 只 poll $burst 次）")
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun wakeEventPumpShortensIdleBackoffWaitAndResumesFastPolling() = runBlocking {
        val h = ClientHarness(
            pollIdleDelayMs = 20L,
            pollMaxIdleDelayMs = 50L,
            pollIdleBackoffMaxMs = 2_000L,
        )
        try {
            h.start()
            // 等到一次明显长的退避等待中（连续两个 100ms 观察窗没 poll → 当前等待 ≥200ms）。
            var stable = 0
            var guard = 0
            while (stable < 2 && guard < 80) {
                val before = h.handle.pollCalls.size
                delay(100)
                stable = if (h.handle.pollCalls.size == before) stable + 1 else 0
                guard += 1
            }

            val beforeWake = h.handle.pollCalls.size
            h.client.wakeEventPump()
            delay(80)
            assertTrue(
                h.handle.pollCalls.size > beforeWake,
                "回前台唤醒应打断退避等待并立即 poll（80ms 内无 poll）",
            )
        } finally {
            h.client.stop()
            h.close()
        }
    }
}
