package com.pod.app.feature.conversations

import com.pod.app.bridge.AttachmentUploadError
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.TransportKind
import com.pod.app.bridge.awaitUntil
import com.pod.app.feature.attachments.outgoing.AttachmentSendBlockReason
import com.pod.app.feature.attachments.outgoing.AttachmentSendLogic
import com.pod.app.feature.attachments.outgoing.AttachmentUploadStore
import com.pod.app.feature.attachments.outgoing.FakeAttachmentSource
import com.pod.app.feature.attachments.outgoing.OutgoingAttachmentStaging
import com.pod.app.feature.attachments.outgoing.PendingAttachmentState
import com.pod.app.feature.attachments.outgoing.newOutgoingStagingDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** ChatViewModel ↔ account-scoped upload store 的发送门、顺序、失败气泡与重试（T6）。 */
class ChatViewModelAttachmentTest {

    private class Harness {
        val scope = testScope()
        val core = FakePodCoreClient()
        val root = newOutgoingStagingDir()
        val source = FakeAttachmentSource()
        val staging = OutgoingAttachmentStaging(root, source, Dispatchers.Unconfined)
        lateinit var store: AttachmentUploadStore
        lateinit var viewModel: ChatViewModel

        suspend fun start() {
            core.start()
            store = AttachmentUploadStore(core, staging, scope)
            viewModel = ChatViewModel(
                conversationId = "c1",
                client = core,
                externalScope = scope,
                attachmentStore = store,
            )
            awaitUntil(description = "chat content") { viewModel.state.value.phase == ChatPhase.CONTENT }
        }

        fun putFile(locator: String, name: String, content: String) {
            source.put(locator, name, content.toByteArray())
        }

        fun close() {
            scope.cancel()
            runBlocking { runCatching { core.stop() } }
            root.deleteRecursively()
        }
    }

    @Test
    fun queuedAttachmentsBlockSendAndAllReadyAllowsAttachmentOnlySendInSelectionOrder() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.putFile("content://docs/a", "a.pdf", "AAAAA")
            h.putFile("content://docs/b", "b.jpg", "BBBBBBB")
            h.viewModel.addAttachments(listOf("content://docs/a", "content://docs/b"))
            awaitUntil(description = "two queued") {
                h.viewModel.state.value.pendingAttachments.let { it.size == 2 && it.all { p -> p.state == PendingAttachmentState.QUEUED } }
            }
            assertEquals(2, h.viewModel.state.value.pendingAttachments.size)
            assertEquals(
                AttachmentSendBlockReason.WAITING_UPLOAD,
                h.viewModel.state.value.attachmentGate.blockedReason,
            )
            assertTrue(h.core.attachmentSendWithAttachmentsCalls.isEmpty(), "选完只上传，不自动发送")

            val beforeCount = h.viewModel.state.value.messages.size
            assertNull(h.viewModel.send(""), "empty-draft click during blocked gate → guard null")
            assertNull(h.viewModel.send("hello"), "上传中发送门必须拦住不发送")
            assertEquals(beforeCount, h.viewModel.state.value.messages.size, "被拦时不应插入乐观行")
            assertEquals(2, h.viewModel.state.value.pendingAttachments.size, "被拦时不清待发项")
            assertTrue(h.core.attachmentSendWithAttachmentsCalls.isEmpty())

            val ids = h.viewModel.state.value.pendingAttachments.map { it.uploadId!! }
            // 完成顺序 B→A，发送仍必须按选择顺序 A→B。
            val viewB = h.core.completeAttachmentUploadForTest(ids[1], expiresAtMs = System.currentTimeMillis() + 60_000L)
            val viewA = h.core.completeAttachmentUploadForTest(ids[0], expiresAtMs = System.currentTimeMillis() + 60_000L)
            awaitUntil(description = "all ready") {
                h.viewModel.state.value.let { it.pendingAttachments.size == 2 && it.attachmentGate.isOpen }
            }
            assertTrue(h.core.attachmentSendWithAttachmentsCalls.isEmpty(), "全部 Ready 后也不自动发送")
            assertTrue(h.viewModel.state.value.hasReadyAttachments)

            val clientMsgId = assertNotNull(h.viewModel.send(""))
            awaitUntil(description = "attachment-only message synced and pending consumed") {
                val current = h.viewModel.state.value
                current.pendingAttachments.isEmpty() &&
                    current.messages.any { it.clientMsgId == clientMsgId && it.state == MessageState.SYNCED }
            }
            val calls = h.core.attachmentSendWithAttachmentsCalls.single()
            assertEquals(
                listOf(viewA.attachment!!.fileId, viewB.attachment!!.fileId),
                calls.map { it.fileId },
                "只带 chat fileId 引用且严格按选择顺序",
            )
            assertEquals(listOf("a.pdf", "b.jpg"), calls.map { it.name }, "用 server 返回的附件快照")
            assertTrue(calls.all { it.kind == "chat" && it.durationMs == null }, "只带 chat 引用")
            val sent = h.viewModel.state.value.messages.first { it.clientMsgId == clientMsgId }
            assertEquals("", sent.text, "空文本 + Ready 附件允许发送")
            assertEquals(calls.map { it.fileId }, sent.attachments.map { it.fileId })
            assertTrue(h.store.state.value.itemsFor("c1").isEmpty(), "发送后待发区清空")

            // always-clickable 发送后再次点击（草稿/待发区已清）：守卫 null，不重复入队/不新增行。
            val afterCount = h.viewModel.state.value.messages.size
            assertNull(h.viewModel.send(""))
            assertEquals(afterCount, h.viewModel.state.value.messages.size)
            assertEquals(1, h.core.attachmentSendWithAttachmentsCalls.size)
            assertEquals(1, h.viewModel.state.value.messages.count { it.clientMsgId == clientMsgId })
        } finally {
            h.close()
        }
    }

    @Test
    fun failedAttachmentSendKeepsFailedBubbleWithAttachmentsAndRetryUsesSendWithAttachmentsSameClientMsgId() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.putFile("content://docs/a", "a.pdf", "AAAAA")
            h.viewModel.addAttachments(listOf("content://docs/a"))
            awaitUntil(description = "queued") { h.viewModel.state.value.pendingAttachments.singleOrNull()?.state == PendingAttachmentState.QUEUED }
            val uploadId = h.viewModel.state.value.pendingAttachments.single().uploadId!!
            h.core.completeAttachmentUploadForTest(uploadId, expiresAtMs = System.currentTimeMillis() + 60_000L)
            awaitUntil(description = "ready") { h.viewModel.state.value.attachmentGate.isOpen }

            h.core.failNextSend = CoreFailure.Transport(TransportKind.HTTP, "test send failure", retryable = true)
            val clientMsgId = assertNotNull(h.viewModel.send("caption"))
            awaitUntil(description = "failed bubble") {
                h.viewModel.state.value.messages.any { it.clientMsgId == clientMsgId && it.state == MessageState.FAILED }
            }
            val failed = h.viewModel.state.value.messages.first { it.clientMsgId == clientMsgId }
            assertEquals(listOf("a.pdf"), failed.attachments.map { it.name })
            assertTrue(h.viewModel.state.value.pendingAttachments.isEmpty(), "失败不回填待发区")
            assertTrue(h.store.state.value.itemsFor("c1").isEmpty(), "发送入队即清待发区")
            assertEquals(1, h.core.attachmentSendWithAttachmentsCalls.size)
            assertEquals(1, h.viewModel.state.value.messages.count { it.clientMsgId == clientMsgId })

            // 重试：带附件必须走 sendTextWithAttachments（FFI 成功后会 mark_bound），复用同 clientMsgId；不重传。
            h.viewModel.retry(clientMsgId)
            awaitUntil(description = "retried synced") {
                h.viewModel.state.value.messages.any { it.clientMsgId == clientMsgId && it.state == MessageState.SYNCED }
            }
            assertEquals(2, h.core.attachmentSendWithAttachmentsCalls.size, "重试走带附件发送入口")
            assertTrue(h.core.attachmentUploadRetryCalls.isEmpty(), "消息重试不重新上传附件")
            assertEquals(1, h.viewModel.state.value.messages.count { it.clientMsgId == clientMsgId }, "同 clientMsgId 不新增行")
            val synced = h.viewModel.state.value.messages.first { it.clientMsgId == clientMsgId }
            assertEquals(listOf("a.pdf"), synced.attachments.map { it.name })
            assertEquals(listOf(h.core.attachmentSendWithAttachmentsCalls[0][0].fileId), synced.attachments.map { it.fileId })
        } finally {
            h.close()
        }
    }

    @Test
    fun tenReadySendFailureReleasesFfiDraftQuotaAllowsNewAttachmentAndRetrySucceeds() = runBlocking {
        val h = Harness()
        h.start()
        try {
            val locators = (0 until 10).map { "content://docs/$it" }
            locators.forEachIndexed { i, locator -> h.putFile(locator, "f$i.txt", "content-$i") }
            h.viewModel.addAttachments(locators)
            awaitUntil(description = "10 queued") {
                h.viewModel.state.value.pendingAttachments.let { it.size == 10 && it.all { p -> p.state == PendingAttachmentState.QUEUED } }
            }
            val uploadIds = h.viewModel.state.value.pendingAttachments.map { it.uploadId!! }
            uploadIds.forEach { id ->
                h.core.completeAttachmentUploadForTest(id, expiresAtMs = System.currentTimeMillis() + 60_000L)
            }
            awaitUntil(description = "10 ready") {
                h.viewModel.state.value.let { it.pendingAttachments.size == 10 && it.attachmentGate.isOpen }
            }
            assertEquals(10, h.core.attachmentDraftActiveCountForTest("c1"))

            h.core.failNextSend = CoreFailure.Transport(TransportKind.HTTP, "send failure", retryable = true)
            val clientMsgId = assertNotNull(h.viewModel.send(""))
            awaitUntil(description = "failed bubble") {
                h.viewModel.state.value.messages.any { it.clientMsgId == clientMsgId && it.state == MessageState.FAILED }
            }
            assertTrue(h.viewModel.state.value.pendingAttachments.isEmpty())
            assertEquals(0, h.core.attachmentDraftActiveCountForTest("c1"), "发送失败后 FFI 草稿名额已释放")
            assertTrue(
                h.core.attachmentUploadReleaseDraftCalls.any { (conv, ids) -> conv == "c1" && ids.toSet() == uploadIds.toSet() },
                "本地乐观行建立后调 releaseAttachmentUploadDrafts(conversationId, uploadIds)",
            )

            // 旧 10 个不再占 per-conv ≤10：再 add 1 必须成功 start（不再被 FFI invalid_attachments 拒绝）。
            h.putFile("content://docs/new", "new.txt", "new")
            h.viewModel.addAttachments(listOf("content://docs/new"))
            awaitUntil(description = "new attachment queued after send failure") {
                h.viewModel.state.value.pendingAttachments.singleOrNull()?.let { it.displayName == "new.txt" && it.state == PendingAttachmentState.QUEUED } == true
            }
            assertEquals(2, h.core.attachmentUploadStartCalls.size, "旧 10 个不挡新 start")
            assertEquals(1, h.core.attachmentDraftActiveCountForTest("c1"))

            // 失败消息仍可用原 clientMsgId + 原 refs 重试（不重新上传），成功不增行。
            h.viewModel.retry(clientMsgId)
            awaitUntil(description = "failed attachment message retried") {
                h.viewModel.state.value.messages.any { it.clientMsgId == clientMsgId && it.state == MessageState.SYNCED }
            }
            assertEquals(2, h.core.attachmentSendWithAttachmentsCalls.size)
            assertTrue(h.core.attachmentUploadRetryCalls.isEmpty(), "消息重试不重新上传")
            assertEquals(1, h.viewModel.state.value.messages.count { it.clientMsgId == clientMsgId })
            assertEquals(1, h.core.attachmentDraftActiveCountForTest("c1"), "只剩新 add 的 queued 项占 count")
        } finally {
            h.close()
        }
    }

    @Test
    fun pendingAttachmentsSurviveChatViewModelRecreationAcrossConversationSwitch() = runBlocking {
        val storeScope = testScope()
        val core = FakePodCoreClient()
        core.start()
        val root = newOutgoingStagingDir()
        val source = FakeAttachmentSource()
        val staging = OutgoingAttachmentStaging(root, source, Dispatchers.Unconfined)
        val store = AttachmentUploadStore(core, staging, storeScope)
        val scope1 = testScope()
        val scope2 = testScope()
        val scope1b = testScope()
        try {
            source.put("content://docs/a", "a.txt", "AAAA".toByteArray())
            source.put("content://docs/b", "b.txt", "BBBB".toByteArray())
            val vm1 = ChatViewModel(conversationId = "c1", client = core, externalScope = scope1, attachmentStore = store)
            awaitUntil(description = "vm1 content") { vm1.state.value.phase == ChatPhase.CONTENT }
            vm1.addAttachments(listOf("content://docs/a"))
            awaitUntil(description = "c1 queued") { vm1.state.value.pendingAttachments.singleOrNull()?.state == PendingAttachmentState.QUEUED }
            val c1UploadId = vm1.state.value.pendingAttachments.single().uploadId

            // 切到另一个会话：c2 看不到 c1 的待发项；上传状态仍按会话保存在账号级 store。
            val vm2 = ChatViewModel(conversationId = "c2", client = core, externalScope = scope2, attachmentStore = store)
            awaitUntil(description = "vm2 content") { vm2.state.value.phase == ChatPhase.CONTENT }
            assertTrue(vm2.state.value.pendingAttachments.isEmpty())
            vm2.addAttachments(listOf("content://docs/b"))
            awaitUntil(description = "c2 queued") { vm2.state.value.pendingAttachments.singleOrNull()?.state == PendingAttachmentState.QUEUED }
            val c2UploadId = vm2.state.value.pendingAttachments.single().uploadId

            // 模拟 ChatOverlay 的 per-conversation ViewModelStore 被清：销毁 vm1 的 scope，再切回 c1 新建 VM。
            scope1.cancel()
            val vm1b = ChatViewModel(conversationId = "c1", client = core, externalScope = scope1b, attachmentStore = store)
            awaitUntil(description = "recreated vm1 sees preserved pending") {
                vm1b.state.value.phase == ChatPhase.CONTENT && vm1b.state.value.pendingAttachments.size == 1
            }
            assertEquals(c1UploadId, vm1b.state.value.pendingAttachments.single().uploadId)
            assertEquals(PendingAttachmentState.QUEUED, vm1b.state.value.pendingAttachments.single().state)
            assertEquals(c2UploadId, vm2.state.value.pendingAttachments.single().uploadId, "c2 状态不被 c1 切回影响")
            assertTrue(vm1b.state.value.pendingAttachments.single().stagedPath != null)
        } finally {
            scope1.cancel()
            scope1b.cancel()
            scope2.cancel()
            storeScope.cancel()
            runBlocking { runCatching { core.stop() } }
            root.deleteRecursively()
        }
    }

    @Test
    fun failedUploadBlocksSendAndExpiredBlocksUntilRemoved() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.putFile("content://docs/a", "a.pdf", "AAAAA")
            h.viewModel.addAttachments(listOf("content://docs/a"))
            awaitUntil(description = "queued") { h.viewModel.state.value.pendingAttachments.singleOrNull()?.state == PendingAttachmentState.QUEUED }
            val id = h.viewModel.state.value.pendingAttachments.single().uploadId!!
            h.core.updateAttachmentUploadForTest(id) {
                it.copy(
                    state = com.pod.app.bridge.AttachmentUploadState.FAILED,
                    error = AttachmentUploadError("too_large", "too big", retryable = false, retryAfterMs = null),
                    attempt = 1,
                )
            }
            awaitUntil(description = "failed gate") { h.viewModel.state.value.attachmentGate.blockedReason == AttachmentSendBlockReason.UPLOAD_FAILED }
            assertNull(h.viewModel.send("hello"))
            assertEquals(1, h.viewModel.state.value.pendingAttachments.size)
            assertEquals(PendingAttachmentState.FAILED, h.viewModel.state.value.pendingAttachments.single().state)
            val localId = h.viewModel.state.value.pendingAttachments.single().localId
            h.viewModel.removeOrCancelAttachment(localId)
            awaitUntil(description = "removed") { h.viewModel.state.value.pendingAttachments.isEmpty() }
            assertTrue(h.viewModel.state.value.attachmentGate.isOpen)

            // 过期（Ready past expiresAt）同样 gate blocked：点击发送也 return null、不产生新行。
            h.putFile("content://docs/expired", "expired.pdf", "EEEEE")
            h.viewModel.addAttachments(listOf("content://docs/expired"))
            awaitUntil(description = "queued expired item") {
                h.viewModel.state.value.pendingAttachments.singleOrNull()?.state == PendingAttachmentState.QUEUED
            }
            val expiredId = h.viewModel.state.value.pendingAttachments.single().uploadId!!
            h.core.completeAttachmentUploadForTest(expiredId, expiresAtMs = 1L)
            awaitUntil(description = "expired gate") {
                h.viewModel.state.value.attachmentGate.blockedReason == AttachmentSendBlockReason.EXPIRED
            }
            val beforeExpiredClick = h.viewModel.state.value.messages.size
            assertNull(h.viewModel.send(""))
            assertNull(h.viewModel.send("expired hello"))
            assertEquals(beforeExpiredClick, h.viewModel.state.value.messages.size)
            assertEquals(PendingAttachmentState.EXPIRED, h.viewModel.state.value.pendingAttachments.single().state)
        } finally {
            h.close()
        }
    }

    @Test
    fun `attachment send with quote passes replyToMessageId and preserves reply pointer on retry`() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.putFile("content://docs/q", "quoted.pdf", "AAAA")
            h.viewModel.addAttachments(listOf("content://docs/q"))
            awaitUntil(description = "queued") {
                h.viewModel.state.value.pendingAttachments.singleOrNull()?.state == PendingAttachmentState.QUEUED
            }
            val uploadId = h.viewModel.state.value.pendingAttachments.single().uploadId!!
            h.core.completeAttachmentUploadForTest(uploadId, expiresAtMs = System.currentTimeMillis() + 60_000L)
            awaitUntil(description = "ready") { h.viewModel.state.value.attachmentGate.isOpen }
            val target = h.viewModel.state.value.messages.first { it.messageId != null && it.seq > 0L }
            h.viewModel.onQuote(target)
            assertNotNull(h.viewModel.state.value.quotePreview)

            h.core.failNextSend = CoreFailure.Transport(TransportKind.HTTP, "fail", retryable = true)
            val clientMsgId = assertNotNull(h.viewModel.send("带引用附件"))
            assertNull(h.viewModel.state.value.quoteTarget, "提交即清预览")
            awaitUntil(description = "attachment quoted failed bubble") {
                h.viewModel.state.value.messages.any { it.clientMsgId == clientMsgId && it.state == MessageState.FAILED }
            }
            val failed = h.viewModel.state.value.messages.single { it.clientMsgId == clientMsgId }
            assertEquals(target.messageId, failed.replyToId)
            assertEquals(target.seq, failed.replyToSeq)
            assertEquals(listOf("quoted.pdf"), failed.attachments.map { it.name })
            val storedFailed = h.core.messagesLatest("c1", 200).messages.single { it.clientMsgId == clientMsgId }
            assertEquals(target.messageId, storedFailed.replyToId)
            assertEquals(target.seq, storedFailed.replyToSeq)

            h.viewModel.retry(clientMsgId)
            awaitUntil(description = "attachment quoted retry synced") {
                h.viewModel.state.value.messages.any { it.clientMsgId == clientMsgId && it.state == MessageState.SYNCED }
            }
            assertEquals(2, h.core.attachmentSendWithAttachmentsCalls.size, "重试仍走 sendTextWithAttachments")
            val synced = h.viewModel.state.value.messages.single { it.clientMsgId == clientMsgId }
            assertEquals(target.messageId, synced.replyToId, "重试不丢持久 pointer")
            assertEquals(target.seq, synced.replyToSeq)
            val storedSynced = h.core.messagesLatest("c1", 200).messages.single { it.clientMsgId == clientMsgId }
            assertEquals(target.messageId, storedSynced.replyToId)
            assertEquals(target.seq, storedSynced.replyToSeq)
        } finally {
            h.close()
        }
    }

}
