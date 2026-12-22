package com.pod.app.bridge

import com.pod.core.FfiAttachmentProgress
import com.pod.core.FfiDownloadClass
import com.pod.core.FfiDownloadOrigin
import com.pod.core.FfiEvent
import com.pod.core.FfiException
import com.pod.core.FfiLoginResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * FFI interface 16（可读进度/可取消/class+origin/ack 的附件下载订阅）Kotlin bridge 测试：
 * 进度映射（0 → n、total null/有）、class+origin 转发、ackProcessed 前不销毁 handle、取消/旧代次、
 * 无 Kotlin downloadGate、401 收尾、旧 downloadAttachment 回归。
 */
class UniffiPodCoreClientDownloadProgressTest {

    private suspend fun failureOf(block: suspend () -> Unit): CoreFailure {
        try {
            block()
        } catch (e: CoreException) {
            return e.failure
        }
        throw AssertionError("expected CoreException")
    }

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

    @Test
    fun progressMapsZeroToNAndKnownTotalThenMatchesWaitResult() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val fileId = "a".repeat(32)
        val dest = "/tmp/new-progress-known"
        val fake = FakeFfiAttachmentDownloadHandle(fileId, dest)
        val release = CountDownLatch(1)
        fake.waitResultHandler = {
            if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("test latch not released")
            900u
        }
        h.handle.attachmentStartHandler = { _, _ -> fake }
        try {
            h.start()
            authenticate(h)
            val download = h.client.startAttachmentDownload(fileId, dest)
            assertTrue(fake.waitResultEntered.await(3, TimeUnit.SECONDS))
            assertEquals(AttachmentDownloadProgress(0L, null), download.progress())
            fake.progressValue = FfiAttachmentProgress(received = 120u, total = 900u)
            assertEquals(AttachmentDownloadProgress(120L, 900L), download.progress())
            assertTrue(kotlin.math.abs(download.progress().fraction!! - 120f / 900f) < 1e-5f)
            fake.progressValue = FfiAttachmentProgress(received = 900u, total = 900u)
            assertEquals(AttachmentDownloadProgress(900L, 900L), download.progress())
            release.countDown()
            assertEquals(900L, download.awaitResult())
            assertEquals(
                AttachmentDownloadProgress(900L, 900L),
                download.progress(),
                "成功后最终 received == waitResult 返回字节数",
            )
            // FFI16：成功订阅在宿主处理完成前不得 ack/destroy；drop 兜底存在，但必须显式 ack。
            assertEquals(0, fake.ackCalls.get(), "awaitResult 成功时不自动 ack（要等 decode/preview/fanout）")
            assertEquals(0, fake.destroyCalls.get(), "未 ack 前保留 native handle，permit 未释放")
            download.ackProcessed()
            assertEquals(1, fake.ackCalls.get())
            awaitUntil(description = "FFI handle destroyed after ack") { fake.destroyCalls.get() == 1 }
            download.ackProcessed() // 幂等：不重复 ack/destroy
            assertEquals(1, fake.ackCalls.get())
            assertEquals(1, fake.destroyCalls.get())
            assertEquals(1, fake.waitResultCalls.get())
            assertEquals(listOf(fileId to dest), h.handle.attachmentStartCalls)
            assertEquals(
                FfiDownloadClass.CHAT_ATTACH,
                h.handle.attachmentStartClassCalls.single().downloadClass,
                "默认 startAttachmentDownload 仍是 CHAT_ATTACH + EXPLICIT（旧调用兼容）",
            )
            assertEquals(FfiDownloadOrigin.EXPLICIT, h.handle.attachmentStartClassCalls.single().downloadOrigin)
            assertTrue(h.handle.attachmentDownloadCalls.isEmpty(), "新 API 不应走旧 downloadAttachmentToPath")
        } finally {
            release.countDown()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun progressWithUnknownTotalIsIndeterminateAndFinalizesToWaitResult() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val fileId = "b".repeat(32)
        val fake = FakeFfiAttachmentDownloadHandle(fileId, "/tmp/new-progress-unknown")
        val release = CountDownLatch(1)
        fake.waitResultHandler = {
            if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("test latch not released")
            48u
        }
        h.handle.attachmentStartHandler = { _, _ -> fake }
        try {
            h.start()
            authenticate(h)
            val download = h.client.startAttachmentDownload(fileId, "/tmp/new-progress-unknown")
            assertTrue(fake.waitResultEntered.await(3, TimeUnit.SECONDS))
            assertNull(download.progress().fraction, "total 未知 → 不确定进度（null fraction）")
            fake.progressValue = FfiAttachmentProgress(received = 12u, total = null)
            assertEquals(AttachmentDownloadProgress(12L, null), download.progress())
            assertNull(download.progress().fraction)
            release.countDown()
            assertEquals(48L, download.awaitResult())
            assertEquals(AttachmentDownloadProgress(48L, null), download.progress())
            assertNull(download.progress().fraction)
            download.ackProcessed()
            awaitUntil(description = "ack 后 destroy") { fake.destroyCalls.get() == 1 }
        } finally {
            release.countDown()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun cancelCallsFfiHandleAndAwaitResultThrowsCancelledThenNextDownloadWorks() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val fileId = "c".repeat(32)
        val dest = "/tmp/new-cancel"
        val release = CountDownLatch(1)
        val fake = FakeFfiAttachmentDownloadHandle(fileId, dest)
        fake.cancelHandler = { release.countDown() }
        fake.waitResultHandler = {
            if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("cancel 未转发到 FFI handle")
            throw FfiException.Cancelled()
        }
        h.handle.attachmentStartHandler = { _, _ -> fake }
        try {
            h.start()
            authenticate(h)
            val download = h.client.startAttachmentDownload(fileId, dest)
            assertTrue(fake.waitResultEntered.await(3, TimeUnit.SECONDS))
            download.cancel()
            assertEquals(1, fake.cancelCalls.get())
            download.cancel() // 幂等：FFI cancel 本身允许重复调用
            assertEquals(2, fake.cancelCalls.get())
            assertEquals(CoreFailure.Cancelled, failureOf { download.awaitResult() })
            awaitUntil(description = "FFI handle destroyed after cancel") { fake.destroyCalls.get() == 1 }
            assertEquals(0, fake.ackCalls.get(), "取消不 ack")
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertTrue(h.prefs.autoLoginAllowed)
            download.cancel() // 收口后再调无副作用
            assertEquals(2, fake.cancelCalls.get())
            // 无 Kotlin 全局 gate：下一个下载立即可开始；取消只移除本订阅。
            val second = FakeFfiAttachmentDownloadHandle("d".repeat(32), "/tmp/new-after-cancel")
            second.defaultResult = 7u
            h.handle.attachmentStartHandler = { _, _ -> second }
            val next = h.client.startAttachmentDownload("d".repeat(32), "/tmp/new-after-cancel")
            assertEquals(7L, next.awaitResult())
            next.ackProcessed()
            assertEquals(2, h.handle.attachmentStartCalls.size)
            assertEquals(1, second.ackCalls.get())
            awaitUntil(description = "next destroyed after ack") { second.destroyCalls.get() == 1 }
        } finally {
            release.countDown()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun noKotlinDownloadGateStartsBothSubscriptionsImmediatelyAndCancelCancelsOnlyItsHandle() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val fileA = "a".repeat(32)
        val fileB = "b".repeat(32)
        val first = FakeFfiAttachmentDownloadHandle(fileA, "/tmp/new-queue-a")
        val release = CountDownLatch(1)
        first.waitResultHandler = {
            if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("test latch not released")
            10u
        }
        val secondCancelled = CountDownLatch(1)
        val second = FakeFfiAttachmentDownloadHandle(fileB, "/tmp/new-queue-b")
        second.cancelHandler = { secondCancelled.countDown() }
        second.waitResultHandler = {
            if (!secondCancelled.await(8, TimeUnit.SECONDS)) throw AssertionError("second 未 cancel")
            throw FfiException.Cancelled()
        }
        val starts = java.util.concurrent.CopyOnWriteArrayList<FfiDownloadStartCall>()
        h.handle.attachmentStartWithClassHandler = { f, d, cls, org ->
            starts += FfiDownloadStartCall(f, d, cls, org)
            if (f == fileA) first else second
        }
        try {
            h.start()
            authenticate(h)
            val a = h.client.startAttachmentDownload(fileA, "/tmp/new-queue-a", AttachmentDownloadClass.CHAT_ATTACH, AttachmentDownloadOrigin.EXPLICIT)
            assertTrue(first.waitResultEntered.await(3, TimeUnit.SECONDS))
            // 删除 Kotlin downloadGate：第二个 start 立即进入 FFI scheduler（不等 a 完成）；
            // 排队/并发由 core 负责。
            val b = h.client.startAttachmentDownload(fileB, "/tmp/new-queue-b", AttachmentDownloadClass.CHAT_ATTACH, AttachmentDownloadOrigin.EXPLICIT)
            awaitUntil(description = "both subscriptions reached FFI start without Kotlin gate") { starts.size == 2 }
            assertEquals(2, starts.size, "两个订阅都必须立即交给 FFI scheduler，不再被 Kotlin gate 串行")
            assertEquals(2, h.handle.attachmentStartClassCalls.size)
            b.cancel()
            val bFailure = withTimeout(1_000L) { failureOf { b.awaitResult() } }
            assertEquals(CoreFailure.Cancelled, bFailure)
            assertEquals(1, second.cancelCalls.get(), "取消只转发到本订阅的 FFI handle")
            assertEquals(0, first.cancelCalls.get(), "另一个订阅仍存活")
            release.countDown()
            assertEquals(10L, a.awaitResult())
            a.ackProcessed()
            assertEquals(1, first.ackCalls.get())
            assertEquals(0, second.ackCalls.get(), "取消订阅不 ack")
        } finally {
            release.countDown()
            secondCancelled.countDown()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun startAttachmentDownloadForwardsInteractiveAutoPrefetchAndExplicitToFfi16() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val autoFile = "e".repeat(32)
        val autoHandle = FakeFfiAttachmentDownloadHandle(autoFile, "/tmp/new-auto-origin")
        autoHandle.defaultResult = 11u
        h.handle.attachmentStartWithClassHandler = { _, _, _, _ -> autoHandle }
        try {
            h.start()
            authenticate(h)
            val auto = h.client.startAttachmentDownload(
                autoFile,
                "/tmp/new-auto-origin",
                AttachmentDownloadClass.INTERACTIVE,
                AttachmentDownloadOrigin.AUTO_PREFETCH,
            )
            assertEquals(11L, auto.awaitResult())
            auto.ackProcessed()
            val explicitFile = "f".repeat(32)
            val explicitHandle = FakeFfiAttachmentDownloadHandle(explicitFile, "/tmp/new-explicit-origin")
            explicitHandle.defaultResult = 12u
            h.handle.attachmentStartWithClassHandler = { _, _, _, _ -> explicitHandle }
            val explicit = h.client.startAttachmentDownload(
                explicitFile,
                "/tmp/new-explicit-origin",
                AttachmentDownloadClass.INTERACTIVE,
                AttachmentDownloadOrigin.EXPLICIT,
            )
            assertEquals(12L, explicit.awaitResult())
            explicit.ackProcessed()
            assertEquals(2, h.handle.attachmentStartClassCalls.size)
            assertEquals(
                FfiDownloadStartCall(autoFile, "/tmp/new-auto-origin", FfiDownloadClass.INTERACTIVE, FfiDownloadOrigin.AUTO_PREFETCH),
                h.handle.attachmentStartClassCalls[0],
            )
            assertEquals(
                FfiDownloadStartCall(explicitFile, "/tmp/new-explicit-origin", FfiDownloadClass.INTERACTIVE, FfiDownloadOrigin.EXPLICIT),
                h.handle.attachmentStartClassCalls[1],
            )
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun hungWaitResultDoesNotHoldFfiGateSoOtherCommandsAndPumpContinue() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val fake = FakeFfiAttachmentDownloadHandle("9".repeat(32), "/tmp/new-hung")
        val release = CountDownLatch(1)
        fake.waitResultHandler = {
            if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("test latch not released")
            4321u
        }
        h.handle.attachmentStartHandler = { _, _ -> fake }
        try {
            h.start()
            authenticate(h)
            h.handle.conversationsResult = listOf(conversationSummary(conversationId = "c1", title = "会话一"))
            h.handle.sendTextResult = ffiMessage(
                rowId = 77L,
                conversationId = "c1",
                messageId = "m77",
                clientMsgId = "cmid-new-dl",
                seq = 77L,
                text = "下载期间的发送",
            )
            val pollsBefore = h.handle.pollCalls.size
            val download = h.client.startAttachmentDownload("9".repeat(32), "/tmp/new-hung")
            assertTrue(fake.waitResultEntered.await(3, TimeUnit.SECONDS))

            h.handle.enqueue(
                FfiEvent.MessageAppended(
                    message = ffiMessage(
                        rowId = 7L,
                        conversationId = "c1",
                        messageId = "m7",
                        seq = 7L,
                        text = "下载挂起时的新消息",
                    ),
                    replay = false,
                ),
            )
            awaitUntil(description = "MessageAppended mapped while waitResult is hung") {
                h.log.countOf<CoreEvent.MessageAppended>() == 1
            }
            assertEquals("c1", h.client.conversations().single().conversationId)
            assertEquals(
                "m77",
                h.client.sendText("c1", "下载期间的发送", clientMsgId = "cmid-new-dl").messageId,
            )
            awaitUntil(description = "pump keeps polling while waitResult is hung") {
                h.handle.pollCalls.size > pollsBefore
            }
            release.countDown()
            assertEquals(4321L, download.awaitResult())
            download.ackProcessed()
            awaitUntil(description = "hung handle destroyed after ack") { fake.destroyCalls.get() == 1 }
        } finally {
            release.countDown()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun staleHandleAfterLogoutAndReloginReturnsCancelledWithoutTouchingNewSession() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val fake = FakeFfiAttachmentDownloadHandle("c".repeat(32), "/tmp/new-stale")
        val release = CountDownLatch(1)
        fake.waitResultHandler = {
            if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("test latch not released")
            777u
        }
        h.handle.attachmentStartHandler = { _, _ -> fake }
        try {
            h.start()
            authenticate(h, accountId = "acc1111111111")
            val download = h.client.startAttachmentDownload("c".repeat(32), "/tmp/new-stale")
            assertTrue(fake.waitResultEntered.await(3, TimeUnit.SECONDS))
            h.client.logout()
            awaitUntil(description = "logged out") { h.client.sessionState.value is SessionState.LoggedOut }
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
                authSession(account = ffiAccount(accountId = "acc2222222222"), deviceId = "d2"),
            )
            h.client.login("acc2222222222", "pw")
            val newSession = SessionState.Authenticated(
                ffiAccount(accountId = "acc2222222222").toBridge(),
                "d2",
            )
            assertEquals(newSession, h.client.sessionState.value)
            assertTrue(h.prefs.autoLoginAllowed)
            val phaseAfterRelogin = h.client.connectionPhase.value
            delay(20)
            h.log.clear()

            release.countDown()
            assertEquals(CoreFailure.Cancelled, failureOf { download.awaitResult() })
            assertEquals(newSession, h.client.sessionState.value)
            assertEquals(phaseAfterRelogin, h.client.connectionPhase.value)
            assertTrue(h.prefs.autoLoginAllowed)
            delay(30)
            assertTrue(h.log.events.isEmpty(), "stale handle must not emit events: ${h.log.events}")
            awaitUntil(description = "stale handle destroyed") { fake.destroyCalls.get() == 1 }
        } finally {
            release.countDown()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun waitResultAuthRequiredAppliesExistingAuthStateAndEmitsLoggedOut() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val fake = FakeFfiAttachmentDownloadHandle("b".repeat(32), "/tmp/new-401")
        val release = CountDownLatch(1)
        fake.waitResultHandler = {
            if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("test latch not released")
            throw FfiException.AuthRequired("device_revoked")
        }
        h.handle.attachmentStartHandler = { _, _ -> fake }
        try {
            h.start()
            authenticate(h)
            val download = h.client.startAttachmentDownload("b".repeat(32), "/tmp/new-401")
            assertTrue(fake.waitResultEntered.await(3, TimeUnit.SECONDS))
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            delay(20)
            assertTrue(h.log.events.isEmpty())
            release.countDown()
            assertEquals(CoreFailure.AuthRequired("device_revoked"), failureOf { download.awaitResult() })
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertTrue(!h.prefs.autoLoginAllowed)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStateChanged>())
            assertEquals(1, h.log.countOf<CoreEvent.ConnectionChanged>())
        } finally {
            release.countDown()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun stale401AfterReloginIsCancelledAndDoesNotClearNewSession() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val fake = FakeFfiAttachmentDownloadHandle("d".repeat(32), "/tmp/new-stale-401")
        val release = CountDownLatch(1)
        fake.waitResultHandler = {
            if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("test latch not released")
            throw FfiException.AuthRequired("device_revoked")
        }
        h.handle.attachmentStartHandler = { _, _ -> fake }
        try {
            h.start()
            authenticate(h, accountId = "acc1111111111")
            val download = h.client.startAttachmentDownload("d".repeat(32), "/tmp/new-stale-401")
            assertTrue(fake.waitResultEntered.await(3, TimeUnit.SECONDS))
            h.client.logout()
            awaitUntil(description = "logged out") { h.client.sessionState.value is SessionState.LoggedOut }
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
                authSession(account = ffiAccount(accountId = "acc2222222222"), deviceId = "d2"),
            )
            h.client.login("acc2222222222", "pw")
            val newSession = SessionState.Authenticated(
                ffiAccount(accountId = "acc2222222222").toBridge(),
                "d2",
            )
            assertEquals(newSession, h.client.sessionState.value)
            assertTrue(h.prefs.autoLoginAllowed)
            delay(20)
            h.log.clear()
            release.countDown()
            assertEquals(CoreFailure.Cancelled, failureOf { download.awaitResult() })
            assertEquals(newSession, h.client.sessionState.value)
            assertTrue(h.prefs.autoLoginAllowed)
            delay(30)
            assertTrue(h.log.events.isEmpty(), "stale 401 must not emit events: ${h.log.events}")
        } finally {
            release.countDown()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun oldEpochSubscriptionsAreCancelledByLogoutAndDoNotAck() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val first = FakeFfiAttachmentDownloadHandle("a".repeat(32), "/tmp/new-queue-epoch-a")
        val release = CountDownLatch(1)
        first.waitResultHandler = {
            if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("test latch not released")
            55u
        }
        val starts = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        h.handle.attachmentStartHandler = { f, d ->
            starts += f to d
            first
        }
        try {
            h.start()
            authenticate(h)
            val a = h.client.startAttachmentDownload("a".repeat(32), "/tmp/new-queue-epoch-a")
            assertTrue(first.waitResultEntered.await(3, TimeUnit.SECONDS))
            val b = h.client.startAttachmentDownload("f".repeat(32), "/tmp/new-queue-epoch-b")
            awaitUntil(description = "both old-epoch subscriptions reached FFI start") { starts.size == 2 }
            assertEquals(2, starts.size, "无 Kotlin gate：两个订阅都已向旧 epoch FFI 登记")
            h.client.logout()
            awaitUntil(description = "logged out") { h.client.sessionState.value is SessionState.LoggedOut }
            release.countDown()
            assertEquals(CoreFailure.Cancelled, failureOf { a.awaitResult() })
            assertEquals(CoreFailure.Cancelled, failureOf { b.awaitResult() })
            assertEquals(2, starts.size, "两个旧代次订阅均被 logout/dispose 收口")
            assertTrue(first.ackCalls.get() == 0, "stale/cancel 不 ack")
        } finally {
            release.countDown()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun legacyDownloadAttachmentDelegatesToNewHandleAndNeitherPathUsesOldFfi() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.attachmentDownloadResult = 5L
            assertEquals(5L, h.client.downloadAttachment("f".repeat(32), "/tmp/legacy-via-handle"))
            assertEquals(
                listOf("f".repeat(32) to "/tmp/legacy-via-handle"),
                h.handle.attachmentStartCalls,
                "旧 downloadAttachment 现在也经 interface-9 handle，不再直接调旧 FFI 方法",
            )
            assertTrue(h.handle.attachmentDownloadCalls.isEmpty())
            val fake = FakeFfiAttachmentDownloadHandle("e".repeat(32), "/tmp/new-only")
            fake.defaultResult = 6u
            h.handle.attachmentStartHandler = { _, _ -> fake }
            val only = h.client.startAttachmentDownload("e".repeat(32), "/tmp/new-only")
            assertEquals(6L, only.awaitResult())
            only.ackProcessed()
            assertEquals(
                listOf("f".repeat(32) to "/tmp/legacy-via-handle", "e".repeat(32) to "/tmp/new-only"),
                h.handle.attachmentStartCalls,
            )
            assertTrue(h.handle.attachmentDownloadCalls.isEmpty(), "新 API 及旧包装都不应回落到旧 FFI 方法")
        } finally {
            h.client.stop()
            h.close()
        }
    }
}
