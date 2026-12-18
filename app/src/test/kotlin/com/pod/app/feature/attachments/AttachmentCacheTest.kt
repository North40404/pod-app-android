package com.pod.app.feature.attachments

import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.FakePodCoreConfig
import com.pod.app.bridge.LocalFailureKind
import com.pod.app.bridge.TransportKind
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * 附件缓存层单测（ATT-1）：路径公式、目录创建、缓存命中规则、core 调用、非法 id 拦截、写目录失败。
 * 使用 FakePodCoreClient + 临时目录，不触碰 Android。
 */
class AttachmentCacheTest {

    private lateinit var tempRoot: File
    private lateinit var cacheDir: File
    private lateinit var client: FakePodCoreClient
    private lateinit var cache: AttachmentCache

    @BeforeTest
    fun setUp() {
        tempRoot = tempCacheDir()
        cacheDir = File(tempRoot, "cache/attachments")
        client = FakePodCoreClient(FakePodCoreConfig())
        runBlocking { client.start() }
        cache = AttachmentCache(cacheDir, client)
    }

    @AfterTest
    fun tearDown() {
        runBlocking { client.stop() }
        tempRoot.deleteRecursively()
    }

    @Test
    fun fetchCreatesCacheDirAndWritesFakeBytes() = runBlocking {
        val attachment = imageAttachment()
        assertFalse(cacheDir.exists(), "初始缓存目录不存在（由宿主下载前创建）")

        val reported = cache.fetch(attachment)

        assertEquals(FAKE_DOWNLOAD_SIZE, reported)
        val expectedPath = File(cacheDir, attachment.fileId).absolutePath
        assertEquals(expectedPath, cache.pathFor(attachment.fileId))
        assertEquals(listOf(attachment.fileId to expectedPath), client.attachmentDownloadCalls.toList())
        assertTrue(cacheDir.isDirectory)
        assertTrue(cache.exists(attachment.fileId))
        assertEquals(FAKE_DOWNLOAD_SIZE, cache.length(attachment.fileId))
        assertEquals(
            "fake-attachment:${attachment.fileId}",
            File(expectedPath).readText(Charsets.UTF_8),
        )
        // 期望大小未知（0）或相等时都可复用；长度不符不可复用。
        assertTrue(cache.isValidCopy(attachment.fileId, FAKE_DOWNLOAD_SIZE))
        assertTrue(cache.isValidCopy(attachment.fileId, 0L))
        assertFalse(cache.isValidCopy(attachment.fileId, FAKE_DOWNLOAD_SIZE + 1L))
    }

    @Test
    fun cacheHitRulesIgnoreMissingAndInvalidFiles() {
        cacheDir.mkdirs()
        val file = File(cacheDir, TEST_IMAGE_FILE_ID)
        file.writeBytes(ByteArray(FAKE_DOWNLOAD_SIZE.toInt()) { 7 })

        assertTrue(cache.isValidCopy(TEST_IMAGE_FILE_ID, FAKE_DOWNLOAD_SIZE))
        assertTrue(cache.isValidCopy(TEST_IMAGE_FILE_ID, 0L))
        assertFalse(cache.isValidCopy(TEST_IMAGE_FILE_ID, 1L))
        assertFalse(cache.isValidCopy(TEST_FILE_FILE_ID, 0L), "别的 fileId 未缓存")
        assertFalse(cache.isValidCopy("bad-id", 0L), "非法 id 一律 false")
        assertFalse(cache.exists("bad-id"))
        assertEquals(0L, cache.length("bad-id"))

        // 空文件不算命中（旧下载的半成品不能复用）。
        file.writeBytes(ByteArray(0))
        assertFalse(cache.isValidCopy(TEST_IMAGE_FILE_ID, 0L))
    }

    @Test
    fun deleteRemovesCachedFile() = runBlocking {
        val attachment = imageAttachment()
        cache.fetch(attachment)
        val path = cache.pathFor(attachment.fileId)
        assertTrue(File(path).isFile)

        cache.delete(attachment.fileId)
        assertFalse(File(path).exists())
        assertFalse(cache.exists(attachment.fileId))
        assertFalse(cache.isValidCopy(attachment.fileId, 0L))

        // 重复删除/非法 id 不抛。
        cache.delete(attachment.fileId)
        cache.delete("bad-id")
    }

    @Test
    fun evictToBudgetEvictsOldestByMtimeUntilFileCountWithinBudget() {
        cacheDir.mkdirs()
        val ids = listOf("1".repeat(32), "2".repeat(32), "3".repeat(32))
        fun write(id: String, bytes: Int, mtime: Long) {
            val file = File(cacheDir, id)
            file.writeBytes(ByteArray(bytes) { 1 })
            assertTrue(file.setLastModified(mtime))
        }
        write(ids[0], 10, 1_000L)
        write(ids[1], 10, 3_000L)
        write(ids[2], 10, 2_000L)
        val limited = AttachmentCache(cacheDir, client, maxBytes = 100L, maxFiles = 2)

        val removed = limited.evictToBudget()

        assertEquals(listOf(ids[0]), removed, "应优先删最旧 mtime 的缓存")
        assertFalse(File(cacheDir, ids[0]).exists())
        assertTrue(File(cacheDir, ids[1]).exists())
        assertTrue(File(cacheDir, ids[2]).exists())
    }

    @Test
    fun evictToBudgetEvictsOldestUntilBytesWithinLimitAndProtectsNewFile() {
        cacheDir.mkdirs()
        val ids = listOf("a".repeat(32), "b".repeat(32), "c".repeat(32))
        fun write(id: String, bytes: Int, mtime: Long): File {
            val file = File(cacheDir, id)
            file.writeBytes(ByteArray(bytes) { 2 })
            assertTrue(file.setLastModified(mtime))
            return file
        }
        write(ids[0], 40, 1_000L)
        write(ids[1], 40, 2_000L)
        write(ids[2], 40, 3_000L)
        val limited = AttachmentCache(cacheDir, client, maxBytes = 50L, maxFiles = 10)

        val removed = limited.evictToBudget()

        assertEquals(listOf(ids[0], ids[1]), removed, "删除旧文件后 40B 回到 50B 预算内")
        assertFalse(File(cacheDir, ids[0]).exists())
        assertFalse(File(cacheDir, ids[1]).exists())
        assertTrue(File(cacheDir, ids[2]).exists())

        // 90MiB 这类单个文件自身超预算：保护刚写入文件，不能下载成功立即被自己删掉。
        val big = write("d".repeat(32), 60, 4_000L)
        val removedAgain = limited.evictToBudget(preserveFileId = big.name)
        assertTrue(big.exists(), "新写入的单个大文件必须保留")
        assertFalse(File(cacheDir, ids[2]).exists(), "旧缓存仍应被淘汰")
        assertTrue(ids[2] in removedAgain)
    }

    @Test
    fun clearCacheDeletesBodyAndShareCopiesButKeepsCacheRoot() {
        cacheDir.mkdirs()
        val body = File(cacheDir, "e".repeat(32)).apply { writeText("body") }
        val share = File(cacheDir, "share/${body.name}").apply { mkdirs() }
        val copy = File(share, "cat.png").apply { writeText("share") }

        assertTrue(AttachmentPaths.clearCache(cacheDir))

        assertFalse(body.exists())
        assertFalse(copy.exists())
        assertTrue(cacheDir.isDirectory, "清缓存保留根目录；同目录后续下载可继续使用")
        assertEquals(0, cacheDir.listFiles()?.size ?: 0)
    }

    @Test
    fun invalidFileIdIsRejectedBeforeCallingCore() = runBlocking {
        val bad = imageAttachment(fileId = "../evil")
        val error = assertFailsWith<CoreException> { cache.fetch(bad) }.failure
        assertIs<CoreFailure.Protocol>(error)
        assertEquals(CoreErrorCodes.INVALID_REQUEST, error.code)
        assertEquals(400, error.status)
        assertFalse(error.retryable)
        assertTrue(client.attachmentDownloadCalls.isEmpty(), "非法 id 不得调用 core 下载")

        val rejected = assertFailsWith<IllegalArgumentException> { cache.pathFor("../evil") }
        assertTrue(rejected.message?.contains("invalid") == true, "pathFor 必须拒绝非法 id")
        assertEquals(0, client.attachmentDownloadCalls.size, "被拒绝的调用不应触发 core 下载")
    }

    @Test
    fun cacheDirBlockedByFileFailsWithRetryableStorageError() = runBlocking {
        val blocked = File(tempRoot, "blocked")
        blocked.writeText("not a directory")
        val blockedCache = AttachmentCache(File(blocked, "cache/attachments"), client)

        val error = assertFailsWith<CoreException> {
            blockedCache.fetch(imageAttachment())
        }.failure
        assertIs<CoreFailure.Local>(error)
        assertEquals(LocalFailureKind.STORAGE, error.kind)
        assertTrue(client.attachmentDownloadCalls.isEmpty(), "建目录失败不应发起下载")
    }

    @Test
    fun coreFailuresPropagateFromFetch() = runBlocking {
        client.failNextAttachmentDownload = CoreFailure.Transport(
            TransportKind.TIMEOUT,
            "timeout",
            retryable = true,
        )
        val error = assertFailsWith<CoreException> {
            cache.fetch(imageAttachment())
        }.failure
        assertIs<CoreFailure.Transport>(error)
        assertEquals(TransportKind.TIMEOUT, error.kind)
        assertFalse(File(cacheDir, TEST_IMAGE_FILE_ID).exists(), "Fake 失败不写目标文件")

        // 失败钩子一次性：下一次可成功。
        assertEquals(FAKE_DOWNLOAD_SIZE, cache.fetch(imageAttachment()))
        assertTrue(cache.isValidCopy(TEST_IMAGE_FILE_ID, FAKE_DOWNLOAD_SIZE))
    }
}
