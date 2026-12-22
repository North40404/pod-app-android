package com.pod.app.bridge

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Fake 必须模拟 FFI 新语义：per-conv draft ≤max、prepare 成功即 mark_bound、release 释放、expired 不计。 */
class FakeAttachmentUploadDraftTest {

    private fun request(conversationId: String, file: File): AttachmentUploadRequest =
        AttachmentUploadRequest(conversationId, file.absolutePath, file.name, file.length())

    @Test
    fun fakeStartEnforcesPerConversationDraftLimitAndReleaseFreesIt() = runBlocking {
        val core = FakePodCoreClient()
        core.start()
        val dir = Files.createTempDirectory("fake-attachment-draft").toFile()
        try {
            val files = (0 until 10).map { i -> File(dir, "f$i.bin").apply { writeText("file-$i") } }
            val views = core.startAttachmentUploads(files.map { request("c1", it) })
            assertEquals(10, views.size)
            views.forEach { core.completeAttachmentUploadForTest(it.uploadId, expiresAtMs = System.currentTimeMillis() + 60_000L) }
            assertEquals(10, core.attachmentDraftActiveCountForTest("c1"))

            val extra = File(dir, "extra.bin").apply { writeText("extra") }
            val failure = assertFailsWith<CoreException> {
                core.startAttachmentUploads(listOf(request("c1", extra)))
            }
            val protocol = assertIs<CoreFailure.Protocol>(failure.failure)
            assertEquals(400, protocol.httpStatus)
            assertEquals("invalid_attachments", protocol.code, "与 FFI start_batch per-conv 超限错误同口径")
            assertEquals(10, core.attachmentDraftActiveCountForTest("c1"), "整批 start 失败不得部分入队")

            // release_drafts 只移除 ready/failed/expired/cancelled，不 DELETE；释放后可再 start。
            core.releaseAttachmentUploadDrafts("c1", views.map { it.uploadId })
            assertEquals(0, core.attachmentDraftActiveCountForTest("c1"))
            val restarted = core.startAttachmentUploads(listOf(request("c1", extra)))
            assertEquals(1, restarted.size)
            assertEquals(1, core.attachmentDraftActiveCountForTest("c1"))
            assertEquals("c1" to views.map { it.uploadId }, core.attachmentUploadReleaseDraftCalls.single())
        } finally {
            runCatching { core.stop() }
            dir.deleteRecursively()
        }
    }

    @Test
    fun fakeSendMarksBoundAfterPrepareEvenWhenNetworkFailsAndExpiredStopsCounting() = runBlocking {
        val core = FakePodCoreClient()
        core.start()
        val dir = Files.createTempDirectory("fake-attachment-bound").toFile()
        try {
            val file = File(dir, "a.bin").apply { writeText("AAAA") }
            val view = core.startAttachmentUploads(listOf(request("c1", file))).single()
            val ready = core.completeAttachmentUploadForTest(view.uploadId, expiresAtMs = System.currentTimeMillis() + 60_000L)
            val attachment = ready.attachment!!
            assertEquals(1, core.attachmentDraftActiveCountForTest("c1"))

            core.failNextSend = CoreFailure.Transport(TransportKind.HTTP, "network", retryable = true)
            assertFailsWith<CoreException> {
                core.sendTextWithAttachments("c1", "", "client-bound-1", null, listOf(attachment))
            }
            // 新 FFI send_text_with_attachments：prepare 成功（本地 row 已建）即 mark_bound，随后网络失败也清账。
            assertEquals(0, core.attachmentDraftActiveCountForTest("c1"), "prepare 成功即释放 draft，即使发送失败")

            // 另一个 Ready 项到达 TTL expired 后不计 draft。
            val file2 = File(dir, "b.bin").apply { writeText("BBBB") }
            val view2 = core.startAttachmentUploads(listOf(request("c1", file2))).single()
            val ready2 = core.completeAttachmentUploadForTest(
                view2.uploadId,
                expiresAtMs = System.currentTimeMillis() + 60_000L,
            )
            assertEquals(1, core.attachmentDraftActiveCountForTest("c1"))
            core.updateAttachmentUploadForTest(ready2.uploadId) { it.copy(state = AttachmentUploadState.EXPIRED) }
            assertEquals(0, core.attachmentDraftActiveCountForTest("c1"), "expired 不占 per-conv draft")

            // READY 已过 expiresAt：不等 poll，start_batch 入口 expire_due 语义不计数。
            val file3 = File(dir, "c.bin").apply { writeText("CCCC") }
            val view3 = core.startAttachmentUploads(listOf(request("c1", file3))).single()
            core.completeAttachmentUploadForTest(view3.uploadId, expiresAtMs = 1_000L)
            assertEquals(0, core.attachmentDraftActiveCountForTest("c1"), "READY past expiresAt 也算 expired")
        } finally {
            runCatching { core.stop() }
            dir.deleteRecursively()
        }
    }
}
