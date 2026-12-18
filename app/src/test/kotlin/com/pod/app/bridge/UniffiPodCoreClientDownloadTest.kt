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
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * M4 §2.2 附件下载异步化（Kotlin 侧）：下载不持 `ffiGate`，事件泵/读/发送/刷新并发进行；
 * 401 仅在会话代次未变时收尾；登出/重登后的旧结果（成功或 401）作废为 `Cancelled`，不污染新会话。
 *
 * 并发用真实 `Dispatchers.Default`（ClientHarness 默认）+ `CountDownLatch` 卡住 FakeFfiGateway 的
 * 同步下载 handler，验证其它命令在下载悬挂期间仍能拿 `ffiGate` 完成。
 */
class UniffiPodCoreClientDownloadTest {

    private suspend fun failureOf(block: suspend () -> Unit): CoreFailure {
        try {
            block()
        } catch (e: CoreException) {
            return e.failure
        }
        throw AssertionError("expected CoreException")
    }

    /** 登录并等首次刷新/事件泵稳定，然后清空事件记录（与 EventsTest 同口径）。 */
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

    // ==================================================================
    // 下载悬挂时其它命令/事件泵/刷新照常
    // ==================================================================

    @Test
    fun hungDownloadDoesNotBlockEventsReadsSendOrRefresh() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            h.start()
            authenticate(h)
            h.handle.conversationsResult = listOf(conversationSummary(conversationId = "c1", title = "会话一"))
            h.handle.sendTextResult = ffiMessage(
                rowId = 77L,
                conversationId = "c1",
                messageId = "m77",
                clientMsgId = "cmid-dl",
                seq = 77L,
                text = "下载期间的发送",
            )
            h.handle.attachmentStartHandler = { f, d ->
                FakeFfiAttachmentDownloadHandle(f, d).also { fake ->
                    fake.waitResultHandler = {
                        entered.countDown()
                        if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("test latch not released")
                        4321u
                    }
                }
            }
            val baselineRefresh = h.handle.refreshSyncCalls.size
            val download = async(Dispatchers.Default) {
                h.client.downloadAttachment("a".repeat(32), "/tmp/never-written-download-test")
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS), "download must enter blocking FFI handler")

            // 1) 事件泵继续：新消息在下载悬挂期间被映射，且批末合成 ConversationChanged。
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
            awaitUntil(description = "MessageAppended mapped while download is hung") {
                h.log.countOf<CoreEvent.MessageAppended>() == 1
            }
            assertEquals(
                "下载挂起时的新消息",
                h.log.ofType<CoreEvent.MessageAppended>().single().message.text,
            )
            assertTrue(h.log.countOf<CoreEvent.ConversationChanged>() >= 1, "批末合成应执行")
            assertFalse(download.isCompleted, "download should still be blocked")

            // 2) 读命令继续（不排在下载后面）。
            val conversations = h.client.conversations()
            assertEquals("c1", conversations.single().conversationId)

            // 3) 发送命令继续。
            val sent = h.client.sendText("c1", "下载期间的发送", clientMsgId = "cmid-dl")
            assertEquals("m77", sent.messageId)
            assertTrue(h.handle.sendTextCalls.any { it.b == "下载期间的发送" })

            // 4) 刷新继续（ONLINE 触发 refresh：refreshSync + refreshConversations）。
            h.handle.enqueue(FfiEvent.ConnectionChanged(phase = FfiSyncPhase.ONLINE, reconnectAttempt = 0u))
            awaitUntil(description = "refresh while download is hung") {
                h.handle.refreshSyncCalls.size > baselineRefresh
            }

            // 5) 事件泵 poll 继续增长，下载仍未完成。
            val pollsBefore = h.handle.pollCalls.size
            awaitUntil(description = "pump keeps polling while download is hung") {
                h.handle.pollCalls.size > pollsBefore
            }
            assertFalse(download.isCompleted, "download must remain blocked until latch released")

            release.countDown()
            assertEquals(4321L, download.await())
            assertEquals(1, h.handle.attachmentStartCalls.size)
            assertEquals(
                listOf("a".repeat(32) to "/tmp/never-written-download-test"),
                h.handle.attachmentStartCalls,
            )
        } finally {
            release.countDown()
            h.client.stop()
            h.close()
        }
    }

    // ==================================================================
    // 401：仅代次相同 → 既有 AuthRequired 收尾
    // ==================================================================

    @Test
    fun download401AfterHungAppliesAuthStateAndEmitsLoggedOutOffline() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            h.start()
            authenticate(h)
            h.handle.attachmentStartHandler = { f, d ->
                FakeFfiAttachmentDownloadHandle(f, d).also { fake ->
                    fake.waitResultHandler = {
                        entered.countDown()
                        if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("test latch not released")
                        throw FfiException.AuthRequired("device_revoked")
                    }
                }
            }
            val download = async(Dispatchers.Default) {
                failureOf { h.client.downloadAttachment("b".repeat(32), "/tmp/never-written-401") }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))

            // 下载悬挂期间仍是已登录；事件泵/读命令照常，且尚未按 401 清状态。
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            delay(20)
            assertTrue(h.log.events.isEmpty())
            h.client.conversations()

            release.countDown()
            val failure = download.await()

            assertEquals(CoreFailure.AuthRequired("device_revoked"), failure)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStateChanged>())
            assertTrue(
                h.log.ofType<CoreEvent.SessionStateChanged>().single().state is SessionState.LoggedOut,
            )
            assertEquals(1, h.log.countOf<CoreEvent.ConnectionChanged>())
            assertEquals(ConnectionPhase.OFFLINE, h.log.ofType<CoreEvent.ConnectionChanged>().single().phase)
            assertEquals(0, h.log.countOf<CoreEvent.AuthRequired>(), "命令路径不发 AuthRequired 事件")
        } finally {
            release.countDown()
            h.client.stop()
            h.close()
        }
    }

    // ==================================================================
    // 旧代次结果作废（登出/重登）：成功与 401 都 → Cancelled，不污染新会话
    // ==================================================================

    @Test
    fun staleDownloadSuccessAfterLogoutAndReloginIsCancelledAndNewSessionUntouched() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            h.start()
            authenticate(h, accountId = "acc1111111111")
            h.handle.attachmentStartHandler = { f, d ->
                FakeFfiAttachmentDownloadHandle(f, d).also { fake ->
                    fake.waitResultHandler = {
                        entered.countDown()
                        if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("test latch not released")
                        777u
                    }
                }
            }
            val download = async(Dispatchers.Default) {
                failureOf { h.client.downloadAttachment("c".repeat(32), "/tmp/stale-success") }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))

            // 下载悬挂期间登出并换账号重新登录（会话代次改变；ffiGate 未被下载占用）。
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
            val failure = download.await()

            assertEquals(
                CoreFailure.Cancelled,
                failure,
                "stale success must not be delivered to the old caller",
            )
            // 新会话完全不受旧下载影响（旧的成功结果未被使用、未触发任何事件）。
            assertEquals(newSession, h.client.sessionState.value)
            assertEquals(phaseAfterRelogin, h.client.connectionPhase.value)
            assertTrue(h.prefs.autoLoginAllowed)
            delay(30)
            assertTrue(h.log.events.isEmpty(), "stale download must not emit events: ${h.log.events}")
            assertEquals(1, h.handle.attachmentStartCalls.size)
        } finally {
            release.countDown()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun staleDownload401AfterLogoutAndReloginIsCancelledAndDoesNotClearNewSession() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            h.start()
            authenticate(h, accountId = "acc1111111111")
            h.handle.attachmentStartHandler = { f, d ->
                FakeFfiAttachmentDownloadHandle(f, d).also { fake ->
                    fake.waitResultHandler = {
                        entered.countDown()
                        if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("test latch not released")
                        throw FfiException.AuthRequired("device_revoked")
                    }
                }
            }
            val download = async(Dispatchers.Default) {
                failureOf { h.client.downloadAttachment("d".repeat(32), "/tmp/stale-401") }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))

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
            val failure = download.await()

            assertEquals(
                CoreFailure.Cancelled,
                failure,
                "stale 401 must be discarded, not surfaced as AuthRequired",
            )
            // 关键：旧 401 不能清掉新会话，也不能发 LoggedOut/OFFLINE 或禁用自动登录。
            assertEquals(newSession, h.client.sessionState.value)
            assertEquals(phaseAfterRelogin, h.client.connectionPhase.value)
            assertTrue(h.prefs.autoLoginAllowed, "stale 401 must not disable auto login")
            delay(30)
            assertTrue(h.log.events.isEmpty(), "stale 401 must not emit events: ${h.log.events}")
        } finally {
            release.countDown()
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun staleDownloadAfterLogoutOnlyIsCancelled() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            h.start()
            authenticate(h)
            h.handle.attachmentStartHandler = { f, d ->
                FakeFfiAttachmentDownloadHandle(f, d).also { fake ->
                    fake.waitResultHandler = {
                        entered.countDown()
                        if (!release.await(8, TimeUnit.SECONDS)) throw AssertionError("test latch not released")
                        55u
                    }
                }
            }
            val download = async(Dispatchers.Default) {
                failureOf { h.client.downloadAttachment("e".repeat(32), "/tmp/stale-logout") }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))

            h.client.logout()
            awaitUntil(description = "logged out") { h.client.sessionState.value is SessionState.LoggedOut }
            assertFalse(h.prefs.autoLoginAllowed)
            delay(20)
            h.log.clear()

            release.countDown()
            val failure = download.await()

            assertEquals(CoreFailure.Cancelled, failure)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertFalse(h.prefs.autoLoginAllowed)
            delay(30)
            assertTrue(h.log.events.isEmpty(), "stale logout download must not emit events: ${h.log.events}")
        } finally {
            release.countDown()
            h.client.stop()
            h.close()
        }
    }

    // ==================================================================
    // 未知错误 → Internal；协程 CancellationException 原样重抛
    // ==================================================================

    @Test
    fun unknownDownloadFailureMapsToInternalAndKeepsSession() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.attachmentDownloadFailure = IllegalStateException("jna boom")
            val failure = failureOf { h.client.downloadAttachment("f".repeat(32), "/tmp/unknown") }
            assertEquals(CoreFailure.Internal("ffi-download"), failure)
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertTrue(h.prefs.autoLoginAllowed)
            assertTrue(h.log.events.isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun cancellationExceptionFromFfiWaitResultBecomesCancelledCoreFailure() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            authenticate(h)
            h.handle.attachmentStartHandler = { f, d ->
                FakeFfiAttachmentDownloadHandle(f, d).also { fake ->
                    fake.waitResultHandler = { throw CancellationException("caller-cancelled") }
                }
            }
            val failure = failureOf { h.client.downloadAttachment("9".repeat(32), "/tmp/cancel") }
            assertEquals(CoreFailure.Cancelled, failure)
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertTrue(h.prefs.autoLoginAllowed)
            assertTrue(h.log.events.isEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }}
