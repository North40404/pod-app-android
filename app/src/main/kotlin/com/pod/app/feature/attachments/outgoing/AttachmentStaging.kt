package com.pod.app.feature.attachments.outgoing

import com.pod.app.feature.attachments.AttachmentLogic
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 选中项的平台元数据（SAF/content URI 由 Android 源实现查询；JVM 测试用 fake）。 */
data class AttachmentSourceInfo(
    val locator: String,
    val displayName: String,
    val declaredSize: Long?,
    val mimeType: String?,
)

sealed interface AttachmentStageResult {
    data class Success(
        val path: String,
        val sizeBytes: Long,
        val mimeType: String?,
    ) : AttachmentStageResult

    data class Rejected(
        val code: String,
        val displayName: String,
        val actualSize: Long? = null,
    ) : AttachmentStageResult
}

/** Android 平台端口：只负责 URI 元数据查询与打开内容流（不把 content:// 交给 core）。 */
interface AttachmentSource {
    fun displayName(locator: String): String?
    fun sizeBytes(locator: String): Long?
    fun mimeType(locator: String): String?
    fun fallbackName(locator: String): String?
    fun openInput(locator: String): InputStream?
}

/** 待发附件 staging 端口（生产=SAF URI → app 私有 cache/outgoing-upload/<localId>.part）。 */
interface AttachmentStaging {
    suspend fun inspect(locator: String): AttachmentSourceInfo
    suspend fun stage(info: AttachmentSourceInfo, localId: String, maxBytes: Long): AttachmentStageResult
    suspend fun delete(path: String)
    suspend fun cleanupStale(nowMs: Long, maxAgeMs: Long): Int
}

/**
 * 纯 JVM 可测的 staging：流式复制到 `<rootDir>/<localId>.part`，按 maxBytes 提前截断/拒绝；
 * 部分失败/超限一律删除 .part，绝不留下可误发文件。用户文件名只用于展示，绝不参与磁盘路径。
 */
class OutgoingAttachmentStaging(
    private val rootDir: File,
    private val source: AttachmentSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AttachmentStaging {

    init {
        // 目录在 stage 时再建；这里不触碰磁盘（Application 启动线程也可安全单独调用 cleanup）。
    }

    override suspend fun inspect(locator: String): AttachmentSourceInfo = withContext(ioDispatcher) {
        val rawName = runCatching { source.displayName(locator) }.getOrNull()
        val fallback = runCatching { source.fallbackName(locator) }.getOrNull()
        val sanitized = AttachmentLogic.sanitizeFileName(rawName.orEmpty())
            .ifBlank { AttachmentLogic.sanitizeFileName(fallback.orEmpty()) }
            .ifBlank { UNTITLED }
        val declared = runCatching { source.sizeBytes(locator) }.getOrNull()?.takeIf { it >= 0L }
        val mime = runCatching { source.mimeType(locator) }.getOrNull()?.takeIf { it.isNotBlank() }
        AttachmentSourceInfo(locator, sanitized, declared, mime)
    }

    override suspend fun stage(
        info: AttachmentSourceInfo,
        localId: String,
        maxBytes: Long,
    ): AttachmentStageResult = withContext(ioDispatcher) {
        require(SAFE_LOCAL_ID.matches(localId)) { "invalid local upload id" }
        val limit = if (maxBytes <= 0L) Long.MAX_VALUE else maxBytes
        if (info.declaredSize != null && info.declaredSize > limit) {
            return@withContext AttachmentStageResult.Rejected(
                code = "too_large",
                displayName = info.displayName,
                actualSize = info.declaredSize,
            )
        }
        if (!rootDir.exists() && !rootDir.mkdirs() && !rootDir.isDirectory) {
            return@withContext AttachmentStageResult.Rejected("staging_failed", info.displayName)
        }
        val target = File(rootDir, "$localId.part")
        val input = try {
            source.openInput(info.locator)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
        if (input == null) {
            return@withContext AttachmentStageResult.Rejected("file_read_failed", info.displayName)
        }
        var total = 0L
        try {
            input.use { stream ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > limit) {
                            break
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }
            if (total > limit) {
                target.delete()
                AttachmentStageResult.Rejected("too_large", info.displayName, total)
            } else {
                AttachmentStageResult.Success(
                    path = target.absolutePath,
                    sizeBytes = total,
                    mimeType = info.mimeType,
                )
            }
        } catch (_: IOException) {
            target.delete()
            AttachmentStageResult.Rejected("file_read_failed", info.displayName)
        } catch (_: SecurityException) {
            target.delete()
            AttachmentStageResult.Rejected("file_read_failed", info.displayName)
        }
    }

    override suspend fun delete(path: String) {
        withContext(ioDispatcher) { deleteStagingFileWithin(rootDir, path) }
    }

    override suspend fun cleanupStale(nowMs: Long, maxAgeMs: Long): Int = withContext(ioDispatcher) {
        cleanupStaleStagingFiles(rootDir, nowMs, maxAgeMs)
    }

    private companion object {
        const val COPY_BUFFER_BYTES = 64 * 1024
        const val UNTITLED = "未命名附件"
        val SAFE_LOCAL_ID = Regex("[A-Za-z0-9_-]{1,96}")
    }
}

/** 仅允许删 rootDir 下的 .part 文件；拒绝任意路径穿越。 */
internal fun deleteStagingFileWithin(rootDir: File, path: String): Boolean {
    return try {
        val target = File(path)
        val root = rootDir.canonicalFile
        val canonical = target.canonicalFile
        if (canonical.parentFile == root && canonical.name.endsWith(".part") && canonical.isFile) {
            canonical.delete()
        } else {
            false
        }
    } catch (_: IOException) {
        false
    }
}

/** 启动清残留：删掉 mtime 早于 now-24h 的 .part（纯函数，Application 启动线程可直接调用）。 */
fun cleanupStaleStagingFiles(
    rootDir: File,
    nowMs: Long,
    maxAgeMs: Long = OUTGOING_STAGING_MAX_AGE_MS,
): Int {
    if (!rootDir.isDirectory) return 0
    val cutoff = nowMs - maxAgeMs
    var deleted = 0
    for (file in rootDir.listFiles().orEmpty()) {
        if (!file.isFile || !file.name.endsWith(".part")) continue
        if (file.lastModified() <= cutoff) {
            if (file.delete()) deleted += 1
        }
    }
    return deleted
}

const val OUTGOING_STAGING_DIR_NAME: String = "outgoing-upload"
const val OUTGOING_STAGING_MAX_AGE_MS: Long = 24L * 60L * 60L * 1000L

/** `<filesDir>/cache/outgoing-upload`（app 私有；与下载缓存分开）。 */
fun outgoingStagingDir(filesDir: File): File =
    File(File(filesDir, "cache"), OUTGOING_STAGING_DIR_NAME)
