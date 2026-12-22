package com.pod.app.bridge

import com.pod.core.FfiEvent
import com.pod.core.FfiException
import com.pod.core.FfiLoginResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** 2026-12-17 耦合审计 P0 回归：L-02 活跃下载取消、L-04 logout 排空、L-05 epoch→FFI start 同锁。 */
class UniffiPodCoreClientLifecycleCouplingTest {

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

    private suspend fun failureOf(block: suspend () -> Long): CoreFailure {
        try {
            block()
        } catch (e: CoreException) {
            return e.failure
        }
        throw AssertionError("expected CoreException")
    }

    @Test
    fun logoutDrainsOwnLoggedOutAndImmediateReloginStaysAuthenticated() = runBlocking {
        // 大 pollIdle：旧实现 logout() 返回后还等泵排 LoggedOut；新实现必须在 withFfi 内排空。
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            pollIdleDelayMs = 5_000L,
            pollMaxIdleDelayMs = 5_000L,
        )
        try {
            h.start()
            awaitUntil(description = "pump entered idle") { h.handle.pollCalls.isNotEmpty() }
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
                authSession(account = ffiAccount(accountId = "acc1111111111"), deviceId = "d1"),
            )
            h.client.login("acc1111111111", "pw")
            h.log.clear()

            h.client.logout()
            assertEquals(
                SessionState.LoggedOut,
                h.client.sessionState.value,
                "logout 返回前必须已经排空/映射自己的 LoggedOut，而不能留给后面的 login",
            )
            assertTrue(h.log.ofType<CoreEvent.SessionStateChanged>().any { it.state is SessionState.LoggedOut })

            h.log.clear()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
                authSession(account = ffiAccount(accountId = "acc2222222222"), deviceId = "d2"),
            )
            h.client.login("acc2222222222", "pw")
            val expected = SessionState.Authenticated(ffiAccount(accountId = "acc2222222222").toBridge(), "d2")
            assertEquals(expected, h.client.sessionState.value)
            delay(30)
            assertTrue(
                h.log.ofType<CoreEvent.SessionStateChanged>().none { it.state is SessionState.LoggedOut },
                "旧 LoggedOut 不得在紧随其后的新登录后补发",
            )
            assertEquals(expected, h.client.sessionState.value)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun logoutCancelsInFlightDownloadAndNewSessionCanDownload() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val cancel = CountDownLatch(1)
        val fake = FakeFfiAttachmentDownloadHandle("a".repeat(32), "/tmp/lifecycle-l2")
        fake.cancelHandler = { cancel.countDown() }
        fake.waitResultHandler = {
            if (!cancel.await(8, TimeUnit.SECONDS)) throw AssertionError("logout 未取消下载");
            throw FfiException.Cancelled()
        }
        h.handle.attachmentStartHandler = { _, _ -> fake }
        try {
            h.start()
            authenticate(h)
            val first = h.client.startAttachmentDownload("a".repeat(32), "/tmp/lifecycle-l2")
            assertTrue(fake.waitResultEntered.await(3, TimeUnit.SECONDS))
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)

            h.client.logout()
            awaitUntil(description = "logout cancels active download") { fake.cancelCalls.get() >= 1 }
            assertEquals(CoreFailure.Cancelled, failureOf { first.awaitResult() })
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)

            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
                authSession(account = ffiAccount(accountId = "acc2222222222"), deviceId = "d2"),
            )
            h.client.login("acc2222222222", "pw")
            val next = FakeFfiAttachmentDownloadHandle("b".repeat(32), "/tmp/lifecycle-l2-next")
            next.defaultResult = 7u
            h.handle.attachmentStartHandler = { _, _ -> next }
            val second = h.client.startAttachmentDownload("b".repeat(32), "/tmp/lifecycle-l2-next")
            assertEquals(7L, second.awaitResult())
            second.ackProcessed()
            awaitUntil(description = "next destroyed after ack") { next.destroyCalls.get() == 1 }
        } finally {
            cancel.countDown()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun epochCheckAndFfiStartAreInsideTheSameGate(): Unit = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val fake = FakeFfiAttachmentDownloadHandle("c".repeat(32), "/tmp/lifecycle-l5")
        fake.defaultResult = 9u
        h.handle.attachmentStartHandler = { _, _ ->
            entered.countDown()
            if (!proceed.await(8, TimeUnit.SECONDS)) throw AssertionError("test proceed not released")
            fake
        }
        try {
            h.start()
            authenticate(h)
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
                authSession(account = ffiAccount(accountId = "acc2222222222"), deviceId = "d2"),
            )
            // start handler 被调用 = download task 已进入 FFI start 路径；此时新实现仍持 ffiGate。
            val logoutAndRelogin = async(Dispatchers.Default) {
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                h.client.logout()
                h.client.login("acc2222222222", "pw")
            }
            val download = h.client.startAttachmentDownload("c".repeat(32), "/tmp/lifecycle-l5")
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val finishedWhileStartHeld = withTimeoutOrNull(300L) {
                logoutAndRelogin.join()
                true
            } ?: false
            assertFalse(
                finishedWhileStartHeld,
                "epoch 校验与 FFI start 必须同持 ffiGate：logout/login 不能插进其间",
            )
            proceed.countDown()
            logoutAndRelogin.await()
            try {
                download.awaitResult()
                download.ackProcessed()
            } catch (_: CoreException) {
                // 结果可能因并发登出/重登而 Cancelled；此测试只断言 start 临界区，不固定最终结果。
            }
        } finally {
            proceed.countDown()
            h.client.stop()
            h.close()
        }
    }
    @Test
    fun stopCancelsInFlightDownloadAndAwaitResultFinishes() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val cancel = CountDownLatch(1)
        val fake = FakeFfiAttachmentDownloadHandle("d".repeat(32), "/tmp/lifecycle-l1")
        fake.cancelHandler = { cancel.countDown() }
        fake.waitResultHandler = {
            if (!cancel.await(8, TimeUnit.SECONDS)) throw AssertionError("stop 未取消下载");
            throw FfiException.Cancelled()
        }
        h.handle.attachmentStartHandler = { _, _ -> fake }
        try {
            h.start()
            authenticate(h)
            val download = h.client.startAttachmentDownload("d".repeat(32), "/tmp/lifecycle-l1")
            assertTrue(fake.waitResultEntered.await(3, TimeUnit.SECONDS))
            h.client.stop()
            awaitUntil(description = "stop cancels active download") { fake.cancelCalls.get() >= 1 }
            assertEquals(CoreFailure.Cancelled, failureOf { download.awaitResult() })
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
        } finally {
            cancel.countDown()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun stopSurvivesCancellationDuringTeardownAndCanStartAgain() = runBlocking {
        // pollEventsFailure 会让 pump 或 stop 的 drain 抛 CancellationException；两者路径都会进入
        // 本次要回归的 stop teardown（pump 若先消费只是让 pumpJob 提前结束，异常仍留给 drain）。
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.pollEventsFailure = CancellationException("test-stop-cancelled")
            var cancelled = false
            try {
                h.client.stop()
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled, "fake poll 的 CancellationException 必须传到 stop 调用方")
            // FFI-02：异常/取消退出也必须完成结构化收尾，不能留 ffi 非 null + pumpJob null。
            assertTrue(h.handle.destroyed, "stop 异常退出前必须 destroy 旧 core")
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)

            // 清除注入失败与旧事件后，start 必须真正重建 core + 泵（旧缺陷下 ffi!=null 幂等短路）。
            h.handle.pollEventsFailure = null
            h.handle.clearEvents()
            h.client.start()
            assertTrue(h.handle.running, "被取消的 stop 之后 start 必须重建 core")
            assertFalse(h.handle.destroyed)
            h.handle.enqueue(FfiEvent.ConversationsChanged(count = 7L))
            awaitUntil(description = "restarted pump polls events") {
                h.log.countOf<CoreEvent.ConversationsChanged>() == 1
            }
        } finally {
            h.handle.pollEventsFailure = null
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun startImmediatelyAfterPumpSelfStopRebuildsPump() = runBlocking {
        // inline dispatcher：dispatch 直接在当前线程 run（不是 Unconfined 的 event-loop 排队）。
        // CoreEvent.Shutdown 的 emit 在旧泵仍持 ffiGate 时同步进入 collector；它调 start() 挂到
        // ffiGate，Mutex.unlock 恢复等待者时也走 inline dispatch，因而确定地在旧泵继续到
        // “if (outcome.exit) return@launch” 之前把新 core 设置好并调用 startPumpLocked。
        val inlineDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                block.run()
            }
        }
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"),
            dispatcher = inlineDispatcher,
        )
        val hookScope = CoroutineScope(SupervisorJob() + inlineDispatcher)
        val restarted = AtomicBoolean(false)
        val restartFinished = AtomicBoolean(false)
        try {
            h.start()
            val hook = hookScope.launch(start = CoroutineStart.UNDISPATCHED) {
                h.client.events.collect { event ->
                    if (event is CoreEvent.Shutdown && restarted.compareAndSet(false, true)) {
                        h.client.start()
                        restartFinished.set(true)
                    }
                }
            }
            h.handle.enqueue(FfiEvent.Shutdown)
            h.client.wakeEventPump()
            awaitUntil(description = "shutdown-triggered start returns") { restartFinished.get() }
            h.log.clear()
            h.handle.enqueue(FfiEvent.ConversationsChanged(count = 42L))
            awaitUntil(description = "new core has a working event pump") {
                h.log.countOf<CoreEvent.ConversationsChanged>() == 1
            }
            assertTrue(h.handle.running, "restarted core must be running")
            hook.cancel()
        } finally {
            hookScope.cancel()
            h.client.stop()
            h.close()
        }
    }
}
