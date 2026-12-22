package com.pod.app.feature.attachments.outgoing

import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.AttachmentLimits
import com.pod.app.bridge.AttachmentUploadError
import com.pod.app.bridge.AttachmentUploadRequest
import com.pod.app.bridge.AttachmentUploadView
import com.pod.app.bridge.AttachmentUsage
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.TransportKind
import com.pod.app.bridge.awaitUntil
import com.pod.app.ui.text.resolveForTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

class AttachmentUploadStoreTest {

    private class Harness(private val nowFn: () -> Long = { System.currentTimeMillis() }) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val core = FakePodCoreClient()
        val root: File = newOutgoingStagingDir()
        val source = FakeAttachmentSource()
        val staging = OutgoingAttachmentStaging(root, source, Dispatchers.Unconfined)
        lateinit var store: AttachmentUploadStore

        suspend fun start() {
            core.start()
            store = AttachmentUploadStore(
                client = core,
                staging = staging,
                scope = scope,
                now = nowFn,
            )
        }

        fun putFile(locator: String, name: String, content: String, declaredSize: Long? = content.toByteArray().size.toLong()) {
            source.put(locator, name, content.toByteArray(), declaredSize)
        }

        fun close() {
            scope.cancel()
            runBlocking { runCatching { core.stop() } }
            root.deleteRecursively()
        }
    }

    private suspend fun Harness.awaitQueued(conversationId: String = "c1", count: Int) {
        awaitUntil(description = "$count queued attachments") {
            val items = store.state.value.itemsFor(conversationId)
            items.size == count && items.all {
                it.state == PendingAttachmentState.QUEUED && it.uploadId != null && it.stagedPath != null
            }
        }
    }

    @Test
    fun addStagesToPrivatePartsThenQueuesInSelectionOrderAndReadyUsesServerSnapshots() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.putFile("content://docs/a", "a.pdf", "AAAAA")
            h.putFile("content://docs/b", "b.jpg", "BBBBBBB")
            h.store.addAttachments("c1", listOf("content://docs/a", "content://docs/b"))
            h.awaitQueued(count = 2)
            val queued = h.store.state.value.itemsFor("c1")
            assertEquals(listOf("a.pdf", "b.jpg"), queued.map { it.displayName })
            assertEquals(listOf(5L, 7L), queued.map { it.sizeBytes })
            val requests = h.core.attachmentUploadStartCalls.single()
            assertEquals(2, requests.size)
            assertTrue(requests.all { it.sourcePath.startsWith(h.root.absolutePath) && !it.sourcePath.startsWith("content://") })
            assertTrue(requests.all { File(it.sourcePath).isFile }, "staging 完整后才入队")
            assertEquals("AAAAA", File(requests[0].sourcePath).readText())
            assertEquals(listOf("a.pdf", "b.jpg"), requests.map { it.displayName })

            val idA = queued[0].uploadId!!
            val idB = queued[1].uploadId!!
            h.core.updateAttachmentUploadForTest(idA) { it.copy(state = com.pod.app.bridge.AttachmentUploadState.UPLOADING, bytesSent = 2L) }
            awaitUntil(description = "uploading progress") {
                h.store.state.value.itemsFor("c1")[0].let { it.state == PendingAttachmentState.UPLOADING && it.progressPercent == 40 }
            }
            assertEquals(
                AttachmentSendBlockReason.WAITING_UPLOAD,
                AttachmentSendLogic.gate(h.store.state.value.itemsFor("c1"), h.store.let { System.currentTimeMillis() }).blockedReason,
            )

            // 完成顺序与选择顺序相反：B 先 Ready，A 后 Ready；待发区顺序必须仍是 A、B。
            val readyB = h.core.completeAttachmentUploadForTest(idB, expiresAtMs = System.currentTimeMillis() + 60_000L)
            val readyA = h.core.completeAttachmentUploadForTest(idA, expiresAtMs = System.currentTimeMillis() + 60_000L)
            awaitUntil(description = "both ready") {
                val items = h.store.state.value.itemsFor("c1")
                items.size == 2 && items.all { it.state == PendingAttachmentState.READY }
            }
            val ready = h.store.state.value.itemsFor("c1")
            assertEquals(listOf("a.pdf", "b.jpg"), ready.map { it.displayName }, "完成乱序不改选择顺序")
            assertEquals(
                listOf(readyA.attachment!!.fileId, readyB.attachment!!.fileId),
                ready.map { assertNotNull(it.attachment).fileId },
            )
            assertEquals(
                listOf(readyA.attachment!!.fileId, readyB.attachment!!.fileId),
                AttachmentSendLogic.readyAttachments(ready, System.currentTimeMillis()).map { it.fileId },
            )
            assertTrue(AttachmentSendLogic.gate(ready, System.currentTimeMillis()).isOpen)
            awaitUntil(description = "staging deleted after ready") {
                !File(requests[0].sourcePath).exists() && !File(requests[1].sourcePath).exists()
            }
            assertTrue(ready.all { it.stagedPath == null }, "Ready 后不再保留 staging 路径")
        } finally {
            h.close()
        }
    }

    @Test
    fun tenUnsentItemsCountTowardLimitAndNextSelectionIsRejectedAsWholeBatch() = runBlocking {
        val h = Harness()
        h.start()
        try {
            val locators = (0 until 10).map { "content://docs/$it" }
            locators.forEachIndexed { i, locator -> h.putFile(locator, "f$i.txt", "$i") }
            h.store.addAttachments("c1", locators)
            h.awaitQueued(count = 10)
            assertEquals(1, h.core.attachmentUploadStartCalls.size)

            h.putFile("content://docs/extra", "extra.txt", "x")
            h.store.addAttachments("c1", listOf("content://docs/extra"))
            awaitUntil(description = "too many notice") { h.store.state.value.noticeFor("c1") != null }
            assertEquals("每条消息最多 10 个附件", h.store.state.value.noticeFor("c1")!!.resolveForTest())
            assertEquals(10, h.store.state.value.itemsFor("c1").size, "整批拒绝，不部分加入")
            assertEquals(1, h.core.attachmentUploadStartCalls.size, "整批拒绝不调用 start")
            assertEquals(10, h.root.listFiles().orEmpty().count { it.name.endsWith(".part") })
        } finally {
            h.close()
        }
    }

    @Test
    fun knownAndUnknownOversizeAreRejectedWhileValidItemStillQueues() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.core.attachmentLimitsForTest = AttachmentLimits.Defaults.copy(fileMaxBytes = 8L)
            h.putFile("content://docs/known", "known.bin", "123456789", declaredSize = 9L)
            h.putFile("content://docs/unknown", "unknown.bin", "123456789012", declaredSize = null)
            h.putFile("content://docs/ok", "ok.txt", "OK", declaredSize = 2L)
            h.store.addAttachments(
                "c1",
                listOf("content://docs/known", "content://docs/unknown", "content://docs/ok"),
            )
            h.awaitQueued(count = 1)
            val items = h.store.state.value.itemsFor("c1")
            assertEquals(listOf("ok.txt"), items.map { it.displayName })
            assertEquals(1, h.core.attachmentUploadStartCalls.size)
            assertEquals(1, h.root.listFiles().orEmpty().count { it.name.endsWith(".part") })
            val notice = assertNotNull(h.store.state.value.noticeFor("c1")).resolveForTest()
            assertTrue(notice.contains("known.bin") && notice.contains("超过单文件上限"), "notice=$notice")
            assertTrue(notice.contains("8 B"), "显示 limits 值: $notice")
        } finally {
            h.close()
        }
    }

    @Test
    fun quotaBlocksOnlyWhenFreshUsageExplicitlyExceedsAndStaleUsageNeverBlocks() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.core.attachmentLimitsForTest = AttachmentLimits.Defaults.copy(attachmentQuotaBytes = 10L)
            h.core.attachmentUsageForTest = AttachmentUsage(usedBytes = 8L, quotaBytes = 10L, fileCount = 1L)
            h.putFile("content://docs/q1", "q1.txt", "12345", declaredSize = 5L)
            h.store.addAttachments("c1", listOf("content://docs/q1"))
            awaitUntil(description = "quota notice") { h.store.state.value.noticeFor("c1") != null }
            assertEquals(
                "附件空间不足（已用 8 B / 配额 10 B）",
                h.store.state.value.noticeFor("c1")!!.resolveForTest(),
            )
            assertTrue(h.store.state.value.itemsFor("c1").isEmpty())
            assertTrue(h.core.attachmentUploadStartCalls.isEmpty())
            assertEquals(0, h.root.listFiles().orEmpty().count { it.name.endsWith(".part") })

            // 新 usage 不超 → 允许；即使 quota 值很小。
            h.core.attachmentUsageForTest = AttachmentUsage(usedBytes = 4L, quotaBytes = 10L, fileCount = 1L)
            h.putFile("content://docs/q2", "q2.txt", "123", declaredSize = 3L)
            h.store.addAttachments("c1", listOf("content://docs/q2"))
            h.awaitQueued(count = 1)
            assertTrue(h.store.state.value.noticeFor("c1") == null)

            // usage refresh 失败：不得用旧缓存（100/10）拦截；让服务端/core 定论。
            h.core.attachmentUsageForTest = AttachmentUsage(usedBytes = 100L, quotaBytes = 10L, fileCount = 2L)
            h.core.failNextAttachmentUsageRefresh = CoreFailure.Transport(TransportKind.HTTP, "test", retryable = true)
            h.putFile("content://docs/q3", "q3.txt", "1234", declaredSize = 4L)
            h.store.addAttachments("c1", listOf("content://docs/q3"))
            awaitUntil(description = "stale usage does not block") {
                h.store.state.value.itemsFor("c1").size == 2 &&
                    h.store.state.value.itemsFor("c1").all { it.state == PendingAttachmentState.QUEUED }
            }
        } finally {
            h.close()
        }
    }

    @Test
    fun queueFullBackpressureRejectsWholeNewBatchButKeepsExistingItems() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.core.attachmentUploadQueueCapacity = 1
            h.putFile("content://docs/a", "a.txt", "a")
            h.putFile("content://docs/b", "b.txt", "bb")
            h.putFile("content://docs/c", "c.txt", "ccc")
            h.store.addAttachments("c1", listOf("content://docs/a"))
            h.awaitQueued(count = 1)
            val existing = h.store.state.value.itemsFor("c1").single()

            h.store.addAttachments("c1", listOf("content://docs/b", "content://docs/c"))
            awaitUntil(description = "queue full notice") { h.store.state.value.noticeFor("c1") != null }
            assertEquals("上传队列已满，请稍后再试", h.store.state.value.noticeFor("c1")!!.resolveForTest())
            assertEquals(listOf(existing.localId), h.store.state.value.itemsFor("c1").map { it.localId })
            assertEquals(1, h.root.listFiles().orEmpty().count { it.name.endsWith(".part") }, "新 batch staging 清理、旧项不动")
            assertTrue(File(existing.stagedPath!!).isFile)
            assertEquals(2, h.core.attachmentUploadStartCalls.size, "新 batch 确实尝试过一次原子 start 并被拒")
        } finally {
            h.close()
        }
    }

    @Test
    fun failedUploadCanRetrySameUploadIdThenCancelDeletesStaging() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.putFile("content://docs/a", "a.txt", "AAAA")
            h.store.addAttachments("c1", listOf("content://docs/a"))
            h.awaitQueued(count = 1)
            val queued = h.store.state.value.itemsFor("c1").single()
            val id = queued.uploadId!!
            val localId = queued.localId
            val path = queued.stagedPath!!
            // 429 自动重试已由 core 耗尽（attempt=3, rate_limited）：host 不再自动重试，只能手动。
            h.core.updateAttachmentUploadForTest(id) {
                it.copy(
                    state = com.pod.app.bridge.AttachmentUploadState.FAILED,
                    error = AttachmentUploadError("rate_limited", "test", retryable = true, retryAfterMs = 1_000L),
                    attempt = 3,
                )
            }
            awaitUntil(description = "failed") { h.store.state.value.itemsFor("c1").single().state == PendingAttachmentState.FAILED }
            val failed = h.store.state.value.itemsFor("c1").single()
            assertTrue(failed.canRetry)
            assertEquals(
                AttachmentSendBlockReason.UPLOAD_FAILED,
                AttachmentSendLogic.gate(h.store.state.value.itemsFor("c1"), System.currentTimeMillis()).blockedReason,
            )

            h.store.retryAttachment("c1", localId)
            awaitUntil(description = "retried queued") {
                h.store.state.value.itemsFor("c1").single().let { it.state == PendingAttachmentState.QUEUED && it.error == null }
            }
            val retried = h.store.state.value.itemsFor("c1").single()
            assertEquals(id, retried.uploadId, "重试复用同 upload id")
            assertEquals(4, retried.attempt, "429 耗尽后手动重试接续 attempt 4")
            assertEquals(listOf(id), h.core.attachmentUploadRetryCalls)
            assertEquals(path, retried.stagedPath, "失败项保留 staging 供重试")

            h.store.removeAttachment("c1", localId)
            awaitUntil(description = "removed/cancel") { h.store.state.value.itemsFor("c1").isEmpty() }
            awaitUntil(description = "staging deleted on cancel") { !File(path).exists() }
            awaitUntil(description = "cancel called") { h.core.attachmentUploadCancelCalls.contains(id) }
        } finally {
            h.close()
        }
    }

    @Test
    fun readyTtlAutomaticallyBecomesExpiredBlocksSendAndRemoveCallsCancel() = runBlocking {
        var clock = 1_000_000L
        val h = Harness(nowFn = { clock })
        h.start()
        try {
            h.putFile("content://docs/a", "a.txt", "AAAA")
            h.store.addAttachments("c1", listOf("content://docs/a"))
            h.awaitQueued(count = 1)
            val id = h.store.state.value.itemsFor("c1").single().uploadId!!
            val path = h.store.state.value.itemsFor("c1").single().stagedPath!!
            h.core.completeAttachmentUploadForTest(id, expiresAtMs = clock + 40L)
            awaitUntil(description = "ready before ttl") {
                h.store.state.value.itemsFor("c1").single().state == PendingAttachmentState.READY
            }
            awaitUntil(description = "staging deleted at ready") { !File(path).exists() }
            assertTrue(AttachmentSendLogic.gate(h.store.state.value.itemsFor("c1"), clock).isOpen)
            awaitUntil(timeoutMs = 1_500L, description = "ttl auto expire") {
                h.store.state.value.itemsFor("c1").single().state == PendingAttachmentState.EXPIRED
            }
            val expired = h.store.state.value.itemsFor("c1").single()
            assertFalse(expired.canRetry)
            assertEquals(
                AttachmentSendBlockReason.EXPIRED,
                AttachmentSendLogic.gate(h.store.state.value.itemsFor("c1"), clock).blockedReason,
            )
            h.store.removeAttachment("c1", expired.localId)
            awaitUntil(description = "remove expired") { h.store.state.value.itemsFor("c1").isEmpty() }
            awaitUntil(description = "cancel expired") { h.core.attachmentUploadCancelCalls.contains(id) }
        } finally {
            h.close()
        }
    }

    @Test
    fun conversationStateIsKeptAndLogoutOrServerSwitchClearsItemsAndStaging() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.putFile("content://docs/a", "a.txt", "AAAA")
            h.putFile("content://docs/b", "b.txt", "BBBB")
            h.store.addAttachments("c1", listOf("content://docs/a"))
            h.awaitQueued("c1", count = 1)
            h.store.addAttachments("c2", listOf("content://docs/b"))
            h.awaitQueued("c2", count = 1)
            val pathA = h.store.state.value.itemsFor("c1").single().stagedPath!!
            val pathB = h.store.state.value.itemsFor("c2").single().stagedPath!!
            assertEquals(listOf("a.txt"), h.store.state.value.itemsFor("c1").map { it.displayName })
            assertEquals(listOf("b.txt"), h.store.state.value.itemsFor("c2").map { it.displayName })

            h.core.logout()
            awaitUntil(description = "logout clears all conversations") { h.store.state.value.conversations.isEmpty() }
            assertTrue(h.store.state.value.notices.isEmpty())
            awaitUntil(description = "logout deletes staging") { !File(pathA).exists() && !File(pathB).exists() }
            assertNull(h.store.state.value.usage)

            // 重新登录同账号：不恢复旧待发项；新添加可用。
            h.core.login("acc-me", "pw")
            h.putFile("content://docs/c", "c.txt", "CCCC")
            h.store.addAttachments("c1", listOf("content://docs/c"))
            h.awaitQueued("c1", count = 1)
            assertEquals(listOf("c.txt"), h.store.state.value.itemsFor("c1").map { it.displayName })

            // 换服（configureServer 会 LoggedOut）：清空并删除 staging。
            val pathC = h.store.state.value.itemsFor("c1").single().stagedPath!!
            h.core.configureServer("http://new-server.example:8080")
            awaitUntil(description = "server switch clears") { h.store.state.value.conversations.isEmpty() }
            awaitUntil(description = "server switch deletes staging") { !File(pathC).exists() }
        } finally {
            h.close()
        }
    }

    @Test
    fun coreQueuedAttemptEventsDriveUiWithoutHostRetryAndManualRetryContinuesAtAttempt4() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.putFile("content://docs/a", "a.txt", "AAAA")
            h.store.addAttachments("c1", listOf("content://docs/a"))
            h.awaitQueued(count = 1)
            val id = h.store.state.value.itemsFor("c1").single().uploadId!!
            val localId = h.store.state.value.itemsFor("c1").single().localId

            // H3：core 自动重试只发 queued（attempt=下一次，error 保留最近错误，bytesSent=0）；
            // host 不再调 retryAttachmentUpload，也不弹错误 notice。
            h.core.updateAttachmentUploadForTest(id) {
                it.copy(
                    state = com.pod.app.bridge.AttachmentUploadState.QUEUED,
                    error = AttachmentUploadError("unavailable", "net down", retryable = true, retryAfterMs = null),
                    attempt = 2,
                    bytesSent = 0L,
                )
            }
            awaitUntil(description = "core queued attempt2 mapped") {
                h.store.state.value.itemsFor("c1").single().let {
                    it.state == PendingAttachmentState.QUEUED && it.attempt == 2 &&
                        it.error?.code == "unavailable" && it.error?.retryable == true
                }
            }
            assertEquals(0, h.core.attachmentUploadRetryCalls.size, "queued 自动重试事件不得触发 host retry")
            assertNull(h.store.state.value.noticeFor("c1"), "自动重试中不弹错误")
            assertFalse(h.store.state.value.itemsFor("c1").single().canRetry, "queued 不可手动 retry")

            h.core.updateAttachmentUploadForTest(id) {
                it.copy(
                    state = com.pod.app.bridge.AttachmentUploadState.QUEUED,
                    error = AttachmentUploadError("internal", "5xx", retryable = true, retryAfterMs = null),
                    attempt = 3,
                    bytesSent = 0L,
                )
            }
            awaitUntil(description = "core queued attempt3 mapped") {
                h.store.state.value.itemsFor("c1").single().let { it.state == PendingAttachmentState.QUEUED && it.attempt == 3 }
            }
            assertEquals(0, h.core.attachmentUploadRetryCalls.size)

            // attempt3 仍失败 → core 只发最终 Failed（retryable=true 仅供手动 Retry）。
            h.core.updateAttachmentUploadForTest(id) {
                it.copy(
                    state = com.pod.app.bridge.AttachmentUploadState.FAILED,
                    error = AttachmentUploadError("unavailable", "still down", retryable = true, retryAfterMs = null),
                    attempt = 3,
                )
            }
            awaitUntil(description = "final failed attempt3 mapped") {
                h.store.state.value.itemsFor("c1").single().state == PendingAttachmentState.FAILED
            }
            delay(30)
            assertEquals(0, h.core.attachmentUploadRetryCalls.size, "最终 Failed 只等用户手动 Retry，不得自动调用")
            assertNull(h.store.state.value.noticeFor("c1"))
            assertTrue(h.store.state.value.itemsFor("c1").single().canRetry)
            assertEquals(3, h.store.state.value.itemsFor("c1").single().attempt)

            h.store.retryAttachment("c1", localId)
            awaitUntil(description = "manual retry queued attempt4") {
                h.store.state.value.itemsFor("c1").single().let { it.state == PendingAttachmentState.QUEUED && it.attempt == 4 }
            }
            assertEquals(listOf(id), h.core.attachmentUploadRetryCalls, "手动 retry 只调一次同 uploadId")
            assertNull(h.store.state.value.itemsFor("c1").single().error)

            // 手动 retry 后 attempt4 再失败：预算已耗尽，host 仍不得自动 retry。
            h.core.updateAttachmentUploadForTest(id) {
                it.copy(
                    state = com.pod.app.bridge.AttachmentUploadState.FAILED,
                    error = AttachmentUploadError("unavailable", "still down", retryable = true, retryAfterMs = null),
                    attempt = 4,
                )
            }
            awaitUntil(description = "manual retry attempt4 failed") {
                h.store.state.value.itemsFor("c1").single().state == PendingAttachmentState.FAILED
            }
            delay(30)
            assertEquals(1, h.core.attachmentUploadRetryCalls.size, "手动 retry 后失败不得再自动/双重重试")
            assertTrue(h.store.state.value.itemsFor("c1").single().canRetry)
        } finally {
            h.close()
        }
    }

    @Test
    fun rateLimitedQueuedAndNonRetryableFailedEventsNeverTriggerHostRetry() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.putFile("content://docs/a", "a.txt", "AAAA")
            h.putFile("content://docs/b", "b.txt", "BBBB")
            h.store.addAttachments("c1", listOf("content://docs/a", "content://docs/b"))
            h.awaitQueued(count = 2)
            val idA = h.store.state.value.itemsFor("c1")[0].uploadId!!
            val idB = h.store.state.value.itemsFor("c1")[1].uploadId!!

            // 429, attempt1 → core 发 queued attempt2（仍在原 FIFO 位/全局 pause 由 core 管）；
            // host 只显示 Queued + 最近错误，不调用 retry API，不弹 Error。
            h.core.updateAttachmentUploadForTest(idA) {
                it.copy(
                    state = com.pod.app.bridge.AttachmentUploadState.QUEUED,
                    error = AttachmentUploadError("rate_limited", "slow", retryable = true, retryAfterMs = 1_000L),
                    attempt = 2,
                    bytesSent = 0L,
                )
            }
            // 400/413/507 等 Terminal：一次最终 Failed，retryable=false（无手动 Retry）。
            h.core.updateAttachmentUploadForTest(idB) {
                it.copy(
                    state = com.pod.app.bridge.AttachmentUploadState.FAILED,
                    error = AttachmentUploadError("too_large", "too big", retryable = false, retryAfterMs = null),
                    attempt = 1,
                )
            }
            awaitUntil(description = "queued attempt2 + nonretryable failed") {
                val items = h.store.state.value.itemsFor("c1")
                items[0].state == PendingAttachmentState.QUEUED && items[0].attempt == 2 &&
                    items[0].error?.code == "rate_limited" && items[0].error?.retryAfterMs == 1_000L &&
                    items[1].state == PendingAttachmentState.FAILED && items[1].attempt == 1
            }
            delay(30)
            assertTrue(h.core.attachmentUploadRetryCalls.isEmpty(), "queued/failed event 都不得触发 host 自动 retry")
            assertTrue(h.store.state.value.itemsFor("c1")[0].error?.retryable == true)
            assertFalse(h.store.state.value.itemsFor("c1")[0].canRetry, "queued 尚不可手动 retry")
            assertFalse(h.store.state.value.itemsFor("c1")[1].canRetry, "retryable=false 不显示 Retry")
            assertNull(h.store.state.value.noticeFor("c1"))

            // 429 第 3 次仍失败 → 最终 Failed（attempt3），可按手动 Retry；host 仍不自动。
            h.core.updateAttachmentUploadForTest(idA) {
                it.copy(
                    state = com.pod.app.bridge.AttachmentUploadState.FAILED,
                    error = AttachmentUploadError("rate_limited", "slow", retryable = true, retryAfterMs = 1_000L),
                    attempt = 3,
                )
            }
            awaitUntil(description = "429 exhausted failed attempt3") {
                h.store.state.value.itemsFor("c1")[0].state == PendingAttachmentState.FAILED
            }
            val failed = h.store.state.value.itemsFor("c1")[0]
            assertEquals(3, failed.attempt)
            assertTrue(failed.canRetry)
            assertTrue(h.core.attachmentUploadRetryCalls.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun expiredItemsDoNotCountTowardLocalLimitOrFakeDraftLimit() = runBlocking {
        var clock = 1_000_000L
        val h = Harness(nowFn = { clock })
        h.start()
        try {
            h.core.attachmentLimitsForTest = AttachmentLimits.Defaults.copy(maxAttachmentsPerMessage = 2)
            h.putFile("content://docs/a", "a.txt", "AAAA")
            h.putFile("content://docs/b", "b.txt", "BBBB")
            h.putFile("content://docs/c", "c.txt", "CCCC")
            h.store.addAttachments("c1", listOf("content://docs/a", "content://docs/b"))
            h.awaitQueued(count = 2)
            val ids = h.store.state.value.itemsFor("c1").map { it.uploadId!! }
            // 两项 Ready 且 expiresAt<=now（TTL 到）：本地 timer 立即 Expired。
            h.core.completeAttachmentUploadForTest(ids[0], expiresAtMs = clock)
            h.core.completeAttachmentUploadForTest(ids[1], expiresAtMs = clock)
            awaitUntil(description = "both expired") {
                h.store.state.value.itemsFor("c1").let { it.size == 2 && it.all { p -> p.state == PendingAttachmentState.EXPIRED } }
            }
            assertEquals(0, h.core.attachmentDraftActiveCountForTest("c1"), "expired 不再占 FFI per-conv draft 名额")

            // 本地 count 也排除 EXPIRED（契约 §2.3 的计数状态不含 Expired）；TTL 后可直接再选。
            h.store.addAttachments("c1", listOf("content://docs/c"))
            awaitUntil(description = "add after ttl") {
                h.store.state.value.itemsFor("c1").any { it.displayName == "c.txt" && it.state == PendingAttachmentState.QUEUED }
            }
            assertEquals(3, h.store.state.value.itemsFor("c1").size, "旧 expired 项保留；新项可加")
            assertEquals(2, h.core.attachmentUploadStartCalls.size, "TTL 后新批成功 start")
            assertEquals(1, h.core.attachmentDraftActiveCountForTest("c1"), "仅新 queued 项占 count")
        } finally {
            h.close()
        }
    }

    @Test
    fun removingPreparingItemWhileStartSuspendedCancelsReturnedOrphanUpload() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val core = FakePodCoreClient()
        core.start()
        val root = newOutgoingStagingDir()
        val source = FakeAttachmentSource()
        val staging = OutgoingAttachmentStaging(root, source, Dispatchers.Unconfined)
        val client = StartGateClient(core)
        val gate = CompletableDeferred<Unit>()
        client.startGate = gate
        val store = AttachmentUploadStore(client, staging, scope)
        try {
            source.put("content://docs/a", "a.txt", "AAAA".toByteArray())
            store.addAttachments("c1", listOf("content://docs/a"))
            awaitUntil(description = "start entered") { client.startEntered.isCompleted }
            awaitUntil(description = "preparing with staged path before start return") {
                store.state.value.itemsFor("c1").singleOrNull()?.let {
                    it.state == PendingAttachmentState.PREPARING && it.stagedPath != null && it.uploadId == null
                } == true
            }
            val preparing = store.state.value.itemsFor("c1").single()
            val stagedPath = preparing.stagedPath!!

            // start 往返中用户移除：此时 uploadId 仍为 null，remove 自身无法 cancel。
            store.removeAttachment("c1", preparing.localId)
            awaitUntil(description = "item removed") { store.state.value.itemsFor("c1").isEmpty() }
            awaitUntil(description = "staging removed") { !File(stagedPath).exists() }

            gate.complete(Unit)
            awaitUntil(description = "returned upload orphan cancelled") {
                core.attachmentUploadCancelCalls.isNotEmpty()
            }
            assertEquals(1, core.attachmentUploadCancelCalls.size)
            assertEquals(1, core.attachmentUploadStartCalls.size)
            assertEquals(0, core.attachmentDraftActiveCountForTest("c1"), "孤儿 upload 不应占 draft")
            assertTrue(store.state.value.itemsFor("c1").isEmpty())
        } finally {
            scope.cancel()
            runBlocking { runCatching { core.stop() } }
            root.deleteRecursively()
        }
    }
}

/** startAttachmentUploads 可被测试 gate 卡住：用于覆盖 start 往返中本地移除 PREPARING 的孤儿清理。 */
private class StartGateClient(private val delegate: FakePodCoreClient) : PodCoreClient by delegate {
    var startGate: CompletableDeferred<Unit>? = null
    val startEntered = CompletableDeferred<Unit>()

    override suspend fun startAttachmentUploads(requests: List<AttachmentUploadRequest>): List<AttachmentUploadView> {
        // 先让 Fake 真正创建 queued upload，再卡住返回：模拟 start 已建立 FFI 项但 view 尚未交到 store。
        val views = delegate.startAttachmentUploads(requests)
        startEntered.complete(Unit)
        startGate?.await()
        return views
    }
}
