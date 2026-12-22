package com.pod.app.feature.attachments.outgoing

import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.AttachmentUploadState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AttachmentSendLogicTest {

    private val now = 1_000_000L

    private fun item(
        id: String,
        state: PendingAttachmentState,
        fileId: String? = null,
        expiresAtMs: Long? = null,
        error: com.pod.app.bridge.AttachmentUploadError? = null,
    ): PendingAttachment = PendingAttachment(
        localId = id,
        conversationId = "c1",
        displayName = "$id.txt",
        sizeBytes = 100L,
        state = state,
        progressBytes = 50L,
        uploadId = 1L,
        attachment = fileId?.let { AttachmentInfo(fileId, "chat", "$id.txt", size = 100L) },
        expiresAtMs = expiresAtMs,
        error = error,
    )

    @Test
    fun gateRequiresEveryAttachmentReady() {
        assertEquals(AttachmentSendGate.Open, AttachmentSendLogic.gate(emptyList(), now))
        for (state in listOf(
            PendingAttachmentState.PREPARING,
            PendingAttachmentState.QUEUED,
            PendingAttachmentState.UPLOADING,
            PendingAttachmentState.FAILED,
            PendingAttachmentState.EXPIRED,
        )) {
            val gate = AttachmentSendLogic.gate(listOf(item("a", state)), now)
            assertFalse(gate.isOpen, "$state must block")
        }
        assertTrue(AttachmentSendLogic.gate(listOf(item("a", PendingAttachmentState.READY)), now).isOpen)
    }

    @Test
    fun gateReasonsAreStableForWaitingFailedAndExpired() {
        assertEquals(
            AttachmentSendBlockReason.WAITING_UPLOAD,
            AttachmentSendLogic.gate(listOf(item("a", PendingAttachmentState.UPLOADING)), now).blockedReason,
        )
        assertEquals(
            AttachmentSendBlockReason.UPLOAD_FAILED,
            AttachmentSendLogic.gate(listOf(item("a", PendingAttachmentState.READY), item("b", PendingAttachmentState.FAILED)), now).blockedReason,
        )
        assertEquals(
            AttachmentSendBlockReason.EXPIRED,
            AttachmentSendLogic.gate(listOf(item("a", PendingAttachmentState.EXPIRED)), now).blockedReason,
        )
        assertEquals(
            AttachmentSendBlockReason.EXPIRED,
            AttachmentSendLogic.gate(
                listOf(item("a", PendingAttachmentState.READY, expiresAtMs = now)),
                now,
            ).blockedReason,
        )
    }

    @Test
    fun readyAttachmentsKeepSelectionOrderNotCompletionOrder() {
        val items = listOf(
            item("a", PendingAttachmentState.READY, "a".repeat(32)),
            item("b", PendingAttachmentState.READY, "b".repeat(32)),
            item("c", PendingAttachmentState.READY, "c".repeat(32)),
        )
        assertEquals(
            listOf("a".repeat(32), "b".repeat(32), "c".repeat(32)),
            AttachmentSendLogic.readyAttachments(items, now).map { it.fileId },
        )
    }

    @Test
    fun canSendAllowsAttachmentOnlyButNotEmptyTextWithoutAttachments() {
        assertFalse(AttachmentSendLogic.canSend("", emptyList(), now))
        assertFalse(AttachmentSendLogic.canSend("  ", emptyList(), now))
        assertTrue(AttachmentSendLogic.canSend("hello", emptyList(), now))
        val ready = listOf(item("a", PendingAttachmentState.READY, "a".repeat(32)))
        assertTrue(AttachmentSendLogic.canSend("", ready, now))
        assertTrue(AttachmentSendLogic.canSend("hello", ready, now))
        assertFalse(AttachmentSendLogic.canSend("hello", listOf(item("a", PendingAttachmentState.UPLOADING)), now))
    }

    @Test
    fun expiryMarksReadyItemsOnlyAndIdempotently() {
        val items = listOf(
            item("a", PendingAttachmentState.READY, expiresAtMs = now + 10L),
            item("b", PendingAttachmentState.READY, expiresAtMs = now + 100L),
            item("c", PendingAttachmentState.UPLOADING),
        )
        val (next, changed) = AttachmentSendLogic.expireDue(items, now + 50L)
        assertTrue(changed)
        assertEquals(PendingAttachmentState.EXPIRED, next[0].state)
        assertEquals(PendingAttachmentState.READY, next[1].state)
        assertEquals(PendingAttachmentState.UPLOADING, next[2].state)
        val (again, changedAgain) = AttachmentSendLogic.expireDue(next, now + 50L)
        assertFalse(changedAgain)
        assertEquals(next, again)
    }

    @Test
    fun uploadStateMappingMapsAllWireStatesAndCancelledIsRemoved() {
        assertEquals(PendingAttachmentState.QUEUED, AttachmentUploadState.QUEUED.toPendingAttachmentState())
        assertEquals(PendingAttachmentState.UPLOADING, AttachmentUploadState.UPLOADING.toPendingAttachmentState())
        assertEquals(PendingAttachmentState.READY, AttachmentUploadState.READY.toPendingAttachmentState())
        assertEquals(PendingAttachmentState.FAILED, AttachmentUploadState.FAILED.toPendingAttachmentState())
        assertEquals(PendingAttachmentState.EXPIRED, AttachmentUploadState.EXPIRED.toPendingAttachmentState())
        assertEquals(null, AttachmentUploadState.CANCELLED.toPendingAttachmentState())
        assertEquals(PendingAttachmentState.FAILED, AttachmentUploadState.UNKNOWN.toPendingAttachmentState())
        assertEquals(AttachmentUploadState.READY, AttachmentUploadState.fromWire("ready"))
        assertEquals(AttachmentUploadState.UNKNOWN, AttachmentUploadState.fromWire("future"))
    }

    @Test
    fun progressIsClampedAnd100PercentIsStillUploading() {
        val uploading = item("a", PendingAttachmentState.UPLOADING).copy(progressBytes = 50L, sizeBytes = 100L)
        assertEquals(50, uploading.progressPercent)
        assertEquals(100, uploading.copy(progressBytes = 100L).progressPercent)
        assertEquals(100, uploading.copy(progressBytes = 1000L).progressPercent)
        assertEquals(0, uploading.copy(sizeBytes = 0L).progressPercent)
        assertEquals(PendingAttachmentState.UPLOADING, uploading.state)
        assertFalse(AttachmentSendLogic.gate(listOf(uploading), now).isOpen)
        assertNull(AttachmentSendLogic.gate(listOf(item("a", PendingAttachmentState.READY)), now).blockedReason)
    }
}
