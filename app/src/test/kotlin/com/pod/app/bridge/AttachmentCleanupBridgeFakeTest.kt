package com.pod.app.bridge

import com.pod.core.FfiAttachmentCleanupBucket
import com.pod.core.FfiAttachmentCleanupPreview
import com.pod.core.FfiAttachmentCleanupResult
import com.pod.core.FfiAttachmentUsage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class AttachmentCleanupBridgeFakeTest {

    private val quota = 1_073_741_824UL

    @Test
    fun ffiCleanupDtosMapUlongToLongAndScopesStayTokens() {
        val preview = FfiAttachmentCleanupPreview(
            cutoffAt = 1_797_000_000_000L,
            buckets = listOf(
                FfiAttachmentCleanupBucket("older_than_7d", 2UL, 12_345UL),
                FfiAttachmentCleanupBucket("within_7d", 1UL, 678UL),
                FfiAttachmentCleanupBucket("all", 3UL, 13_023UL),
            ),
            usage = FfiAttachmentUsage(usedBytes = 15_000L, quotaBytes = quota.toLong(), fileCount = 7L),
        ).toBridge()
        assertEquals(1_797_000_000_000L, preview.cutoffAt)
        assertEquals(AttachmentCleanupBucket("older_than_7d", 2L, 12_345L), preview.buckets[0])
        assertEquals(AttachmentCleanupBucket("within_7d", 1L, 678L), preview.buckets[1])
        assertEquals(AttachmentCleanupBucket("all", 3L, 13_023L), preview.buckets[2])
        assertEquals(AttachmentUsage(15_000L, quota.toLong(), 7L), preview.usage)
        assertEquals(preview.buckets[0], preview.bucketFor(AttachmentCleanupScope.OLDER_THAN_7D))
        assertEquals(AttachmentCleanupBucket("all", 3L, 13_023L), preview.bucketFor(AttachmentCleanupScope.ALL), "all bucket 映射")
        assertEquals(AttachmentCleanupScope.OLDER_THAN_7D, AttachmentCleanupScope.fromWire("older_than_7d"))
        assertEquals(AttachmentCleanupScope.WITHIN_7D, AttachmentCleanupScope.fromWire("within_7d"))
        assertEquals(AttachmentCleanupScope.ALL, AttachmentCleanupScope.fromWire("all"))
        assertEquals(null, AttachmentCleanupScope.fromWire("7d"))
        assertEquals(listOf("older_than_7d", "within_7d", "all"), AttachmentCleanupScope.entries.map { it.wire })

        val result = FfiAttachmentCleanupResult(
            scope = "older_than_7d",
            removedFiles = 2UL,
            removedBytes = 12_345UL,
            usage = FfiAttachmentUsage(678L, quota.toLong(), 1L),
        ).toBridge()
        assertEquals("older_than_7d", result.scope)
        assertEquals(2L, result.removedFiles)
        assertEquals(12_345L, result.removedBytes)
        assertEquals(AttachmentUsage(678L, quota.toLong(), 1L), result.usage)
    }

    @Test
    fun fakeCleanupPreviewAndCleanupUpdateUsageBucketsAndCalls() = runBlocking {
        val core = FakePodCoreClient()
        core.start()
        try {
            val usage = AttachmentUsage(15_000L, quota.toLong(), 7L)
            core.attachmentUsageForTest = usage
            core.attachmentCleanupPreviewForTest = AttachmentCleanupPreview(
                cutoffAt = 1_797_000_000_000L,
                buckets = listOf(
                    AttachmentCleanupBucket("older_than_7d", 2L, 12_345L),
                    AttachmentCleanupBucket("within_7d", 1L, 678L),
                    AttachmentCleanupBucket("all", 3L, 13_023L),
                ),
                usage = AttachmentUsage(13_023L, quota.toLong(), 3L),
            )
            val preview = core.attachmentCleanupPreview()
            assertEquals(1, core.attachmentCleanupPreviewCalls)
            assertEquals(13_023L, core.attachmentUsageForTest.usedBytes, "preview 成功回写 usage cache")
            assertEquals(2L, preview.bucketFor(AttachmentCleanupScope.OLDER_THAN_7D).fileCount)

            val result = core.cleanupAttachments("older_than_7d")
            assertEquals("older_than_7d", result.scope)
            assertEquals(2L, result.removedFiles)
            assertEquals(12_345L, result.removedBytes)
            assertEquals(678L, result.usage.usedBytes)
            assertEquals(1L, result.usage.fileCount)
            assertEquals(result.usage, core.attachmentUsageForTest)
            assertEquals(listOf("older_than_7d"), core.attachmentCleanupCalls.toList())

            val after = core.attachmentCleanupPreview()
            assertEquals(0L, after.bucketFor(AttachmentCleanupScope.OLDER_THAN_7D).fileCount)
            assertEquals(1L, after.bucketFor(AttachmentCleanupScope.WITHIN_7D).fileCount)
            assertEquals(1L, after.bucketFor(AttachmentCleanupScope.ALL).fileCount)
            assertEquals(678L, after.usage.usedBytes)

            val failure = assertFailsWith<CoreException> { core.cleanupAttachments("bogus_scope") }
            val protocol = assertIs<CoreFailure.Protocol>(failure.failure)
            assertEquals(400, protocol.httpStatus)
            assertEquals("invalid_request", protocol.code)
            assertEquals(1, core.attachmentCleanupCalls.size, "非法 scope 不调用、不改状态")

            core.failNextAttachmentCleanupPreview = CoreFailure.Transport(TransportKind.CONNECT, "offline", retryable = true)
            assertFailsWith<CoreException> { core.attachmentCleanupPreview() }
            assertEquals(3, core.attachmentCleanupPreviewCalls)
            assertEquals(678L, core.attachmentUsageForTest.usedBytes, "失败不清 usage")
            assertTrue(core.attachmentCleanupPreviewCalls == 3)
        } finally {
            runCatching { core.stop() }
        }
    }
}
