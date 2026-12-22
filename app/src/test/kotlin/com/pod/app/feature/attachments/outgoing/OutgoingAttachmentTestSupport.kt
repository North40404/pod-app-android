package com.pod.app.feature.attachments.outgoing

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

/** JVM staging 测试用内容源：按 locator 映射假 content URI 的元数据与字节流。 */
internal class FakeAttachmentSource : AttachmentSource {
    data class Entry(
        val displayName: String?,
        val declaredSize: Long?,
        val mimeType: String?,
        val bytes: ByteArray,
        val failOpen: Boolean = false,
    )

    val entries = LinkedHashMap<String, Entry>()
    var openCount: Int = 0
        private set

    fun put(
        locator: String,
        displayName: String?,
        bytes: ByteArray,
        declaredSize: Long? = bytes.size.toLong(),
        mimeType: String? = "application/octet-stream",
        failOpen: Boolean = false,
    ) {
        entries[locator] = Entry(displayName, declaredSize, mimeType, bytes, failOpen)
    }

    override fun displayName(locator: String): String? = entries[locator]?.displayName
    override fun sizeBytes(locator: String): Long? = entries[locator]?.declaredSize
    override fun mimeType(locator: String): String? = entries[locator]?.mimeType
    override fun fallbackName(locator: String): String? = locator.substringAfterLast('/')
    override fun openInput(locator: String): InputStream? {
        openCount += 1
        val entry = entries[locator] ?: return null
        if (entry.failOpen) return null
        return ByteArrayInputStream(entry.bytes)
    }
}

internal fun newOutgoingStagingDir(prefix: String = "pod-outgoing-test"): File =
    Files.createTempDirectory(prefix).toFile()

internal fun OutgoingAttachmentStaging.stageForTest(
    source: FakeAttachmentSource,
    locator: String,
    localId: String,
    maxBytes: Long,
): AttachmentStageResult {
    return kotlinx.coroutines.runBlocking { stage(inspect(locator), localId, maxBytes) }
}

/** 创建可按需抛 IOException 的内容源（模拟复制中途失败）。 */
internal class ThrowingInputStream(private val failAfter: Int) : InputStream() {
    private var count = 0
    override fun read(): Int = throw IOException("read failed")
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (count >= failAfter) throw IOException("read failed")
        val n = minOf(len, failAfter - count, 4)
        for (i in 0 until n) b[off + i] = 'x'.code.toByte()
        count += n
        return n
    }
}
