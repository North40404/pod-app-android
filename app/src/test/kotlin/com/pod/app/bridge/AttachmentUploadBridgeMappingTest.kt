package com.pod.app.bridge

import com.pod.core.FfiAttachmentInfo
import com.pod.core.FfiAttachmentLimits
import com.pod.core.FfiAttachmentUploadError
import com.pod.core.FfiAttachmentUploadRequest
import com.pod.core.FfiAttachmentUploadView
import com.pod.core.FfiAttachmentUsage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AttachmentUploadBridgeMappingTest {

    private val info = FfiAttachmentInfo(
        fileId = "a".repeat(32),
        kind = "chat",
        name = "报告.pdf",
        mime = "application/pdf",
        size = 42L,
        durationMs = null,
    )

    @Test
    fun ffiUploadViewMapsAllFieldsToBridgeModel() {
        val view = FfiAttachmentUploadView(
            uploadId = 7UL,
            conversationId = "c1",
            state = "failed",
            bytesSent = 10UL,
            totalBytes = 42UL,
            attachment = info,
            expiresAtMs = 1_234L,
            error = FfiAttachmentUploadError("unavailable", "network", retryable = true, retryAfterMs = 500L),
            attempt = 3U,
        ).toBridge()
        assertEquals(7L, view.uploadId)
        assertEquals("c1", view.conversationId)
        assertEquals(AttachmentUploadState.FAILED, view.state)
        assertEquals(10L, view.bytesSent)
        assertEquals(42L, view.totalBytes)
        assertEquals("报告.pdf", view.attachment?.name)
        assertEquals(1_234L, view.expiresAtMs)
        assertEquals("unavailable", view.error?.code)
        assertEquals(true, view.error?.retryable)
        assertEquals(500L, view.error?.retryAfterMs)
        assertEquals(3, view.attempt)
        assertEquals(AttachmentUploadState.UNKNOWN, AttachmentUploadState.fromWire("future-state"))
    }

    @Test
    fun ffiUploadRequestMapsSourceAndDeclaredSize() {
        val request = AttachmentUploadRequest(
            conversationId = "c1",
            sourcePath = "/data/cache/outgoing-upload/att-1.part",
            displayName = "report.pdf",
            declaredSize = 42L,
        ).toFfi()
        assertEquals("c1", request.conversationId)
        assertEquals("/data/cache/outgoing-upload/att-1.part", request.sourcePath)
        assertEquals("report.pdf", request.displayName)
        assertEquals(42UL, request.declaredSize)
        assertNull(AttachmentUploadRequest("c1", "/x", "x", declaredSize = null).toFfi().declaredSize)
    }

    @Test
    fun attachmentSnapshotRoundTripsAndLimitsUsageMap() {
        val bridge = AttachmentInfo(
            fileId = "a".repeat(32),
            kind = "chat",
            name = "报告.pdf",
            mime = "application/pdf",
            size = 42L,
            durationMs = null,
        )
        val ffi = bridge.toFfi()
        assertEquals(bridge, ffi.toBridge())
        assertEquals(42L, ffi.size)
        assertEquals(null, ffi.durationMs)

        val limits = FfiAttachmentLimits(
            fileMaxBytes = 104_857_600UL,
            attachmentQuotaBytes = 1_073_741_824UL,
            attachmentPendingTtlMs = 3_600_000UL,
            maxAttachmentsPerMessage = 10U,
            fromServer = true,
        ).toBridge()
        assertEquals(104_857_600L, limits.fileMaxBytes)
        assertEquals(1_073_741_824L, limits.attachmentQuotaBytes)
        assertEquals(3_600_000L, limits.attachmentPendingTtlMs)
        assertEquals(10, limits.maxAttachmentsPerMessage)
        assertTrue(limits.fromServer)
        val usage = FfiAttachmentUsage(usedBytes = 5L, quotaBytes = 10L, fileCount = 2L).toBridge()
        assertEquals(AttachmentUsage(5L, 10L, 2L), usage)
    }
}
