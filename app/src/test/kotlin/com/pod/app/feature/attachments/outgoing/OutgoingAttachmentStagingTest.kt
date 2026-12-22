package com.pod.app.feature.attachments.outgoing

import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class OutgoingAttachmentStagingTest {

    @Test
    fun stagesStreamToPrivatePartAndSanitizesDisplayMetadata() = runBlocking {
        val root = newOutgoingStagingDir()
        try {
            val source = FakeAttachmentSource()
            source.put(
                "content://docs/1",
                displayName = "../evil/报告.pdf",
                bytes = "hello".toByteArray(StandardCharsets.UTF_8),
                declaredSize = 5L,
                mimeType = "application/pdf",
            )
            val staging = OutgoingAttachmentStaging(root, source, Dispatchers.Unconfined)
            val info = staging.inspect("content://docs/1")
            assertEquals("报告.pdf", info.displayName, "展示名净化，路径不参与磁盘路径")
            assertEquals(5L, info.declaredSize)
            assertEquals("application/pdf", info.mimeType)
            val result = assertIs<AttachmentStageResult.Success>(
                staging.stage(info, "att-1", 100L),
            )
            assertEquals(5L, result.sizeBytes)
            assertEquals(File(root, "att-1.part").absolutePath, result.path)
            assertEquals("hello", File(result.path).readText(StandardCharsets.UTF_8))
            assertTrue(root.listFiles().orEmpty().none { it.name.contains("报告") }, "用户文件名不进磁盘路径")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun knownOversizeIsRejectedBeforeOpeningOrCreatingPart() = runBlocking {
        val root = newOutgoingStagingDir()
        try {
            val source = FakeAttachmentSource()
            source.put("content://docs/big", "big.bin", ByteArray(20), declaredSize = 20L)
            val staging = OutgoingAttachmentStaging(root, source, Dispatchers.Unconfined)
            val result = assertIs<AttachmentStageResult.Rejected>(
                staging.stage(staging.inspect("content://docs/big"), "att-big", 10L),
            )
            assertEquals("too_large", result.code)
            assertEquals(20L, result.actualSize)
            assertEquals(0, source.openCount, "已知超限不应打开内容流")
            assertEquals(0, root.listFiles().orEmpty().count { it.name.endsWith(".part") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun unknownSizeOverflowStopsCopyAndDeletesPart() = runBlocking {
        val root = newOutgoingStagingDir()
        try {
            val source = FakeAttachmentSource()
            source.put("content://docs/unknown", "unknown.bin", ByteArray(35) { 7 }, declaredSize = null)
            val staging = OutgoingAttachmentStaging(root, source, Dispatchers.Unconfined)
            val info = staging.inspect("content://docs/unknown")
            assertEquals(null, info.declaredSize, "SIZE 未知允许 inspect")
            val result = assertIs<AttachmentStageResult.Rejected>(
                staging.stage(info, "att-unknown", 10L),
            )
            assertEquals("too_large", result.code)
            assertTrue((result.actualSize ?: 0L) > 10L)
            assertEquals(0, root.listFiles().orEmpty().count { it.name.endsWith(".part") }, "部分文件不可留下 .part")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun missingStreamRejectsWithoutLeavingPart() = runBlocking {
        val root = newOutgoingStagingDir()
        try {
            val source = FakeAttachmentSource()
            source.put("content://docs/gone", "gone.txt", ByteArray(1), declaredSize = null, failOpen = true)
            val staging = OutgoingAttachmentStaging(root, source, Dispatchers.Unconfined)
            val result = assertIs<AttachmentStageResult.Rejected>(
                staging.stage(staging.inspect("content://docs/gone"), "att-gone", 10L),
            )
            assertEquals("file_read_failed", result.code)
            assertEquals(0, root.listFiles().orEmpty().count { it.name.endsWith(".part") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun startupCleanupDeletesOnlyPartsOlderThan24Hours() = runBlocking {
        val root = newOutgoingStagingDir()
        try {
            val now = 10_000_000_000L
            val oldPart = File(root, "old.part").apply { writeText("old") }
            val freshPart = File(root, "fresh.part").apply { writeText("fresh") }
            val unrelated = File(root, "keep.txt").apply { writeText("keep") }
            oldPart.setLastModified(now - OUTGOING_STAGING_MAX_AGE_MS - 1_000L)
            freshPart.setLastModified(now - 60_000L)
            unrelated.setLastModified(now - OUTGOING_STAGING_MAX_AGE_MS - 1_000L)
            val source = FakeAttachmentSource()
            val staging = OutgoingAttachmentStaging(root, source, Dispatchers.Unconfined)
            val deleted = staging.cleanupStale(now, OUTGOING_STAGING_MAX_AGE_MS)
            assertEquals(1, deleted)
            assertFalse(oldPart.exists())
            assertTrue(freshPart.exists())
            assertTrue(unrelated.exists(), "只清 .part，不碰其他文件")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deleteRefusesPathsOutsideStagingRoot() = runBlocking {
        val root = newOutgoingStagingDir()
        val outside = newOutgoingStagingDir("pod-outside-test")
        try {
            val victim = File(outside, "victim.part").apply { writeText("x") }
            val source = FakeAttachmentSource()
            val staging = OutgoingAttachmentStaging(root, source, Dispatchers.Unconfined)
            staging.delete(victim.absolutePath)
            assertTrue(victim.exists(), "staging.delete 只允许 root 下 .part")
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }
}
