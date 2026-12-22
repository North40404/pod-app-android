package com.pod.app.feature.attachments

import com.pod.app.bridge.AttachmentDownload
import com.pod.app.bridge.AttachmentDownloadClass
import com.pod.app.bridge.AttachmentDownloadOrigin
import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LocalFailureKind
import com.pod.app.bridge.PodCoreClient
import java.io.File

/**
 * 附件缓存目录约定：`<filesDir>/cache/attachments`（与 core `attachments_cache_dir`
 * 及 `wipe` 清理的目录一致；见 `core/runtime/core.rs:94,1437`、`AppContainerFactory.kt:58,64`）。
 *
 * 缓存文件名为 32 位小写 hex 的 `fileId`；附件名（用户可控）绝不参与磁盘路径。
 */
object AttachmentPaths {
    const val CACHE_DIR_NAME: String = "cache"
    const val ATTACHMENTS_DIR_NAME: String = "attachments"

    /** `<filesDir>/cache/attachments`（与 core 使用的 `<dataDir>/cache/attachments` 同一公式）。 */
    fun cacheDir(filesDir: File): File = File(File(filesDir, CACHE_DIR_NAME), ATTACHMENTS_DIR_NAME)

    /** 设置页「清空本地缓存」：删掉附件目录下所有本体文件、share 副本；目录不存在视为成功。 */
    fun clearCache(cacheDir: File): Boolean {
        if (!cacheDir.exists()) return true
        val children = cacheDir.listFiles() ?: return false
        var ok = true
        for (child in children) {
            if (!child.deleteRecursively()) ok = false
        }
        return ok
    }
}

/**
 * 附件本地缓存（ATT-1，1.0 只收不发）：
 *
 * - 路径：`<cacheDir>/<fileId>`（仅当 `fileId` 通过 32 位小写 hex 校验，防路径穿越）；
 * - 缓存命中规则见 [AttachmentLogic.cacheUsable]：存在、长度 > 0，且 `expectedSize > 0` 时相等；
 * - [fetch] 只负责「建目录 → 调 core `downloadAttachment(fileId, destPath)` → 返回 core 报告的字节数」；
 *   大小校验/失败清理半成品由 [AttachmentViewModel] 统一处理；
 * - 每次新写入成功后由 AttachmentViewModel 调 [evictToBudget]（64MiB / 256 文件 LRU）；
 *   退出登录保留缓存；`core.wipe` / 设置「清空本地缓存」清空同目录；缓存缺失时下一次 ensure 重下。
 *
 * 纯 JVM 可测（`java.io.File` + Fake core）；不依赖 Android。
 */
class AttachmentCache(
    private val cacheDir: File,
    private val client: PodCoreClient,
    private val maxBytes: Long = MAX_BYTES,
    private val maxFiles: Int = MAX_FILES,
) {

    companion object {
        /** 附件缓存硬上限（docs §2）：64 MiB / 256 个文件。 */
        const val MAX_BYTES: Long = 64L * 1024L * 1024L
        const val MAX_FILES: Int = 256
        private val evictionLock = Any()
    }

    /** 缓存文件绝对路径；非法 `fileId` 抛 [IllegalArgumentException]（调用方应先校验）。 */
    fun pathFor(fileId: String): String {
        require(AttachmentLogic.isValidFileId(fileId)) { "invalid attachment fileId" }
        return File(cacheDir, fileId).absolutePath
    }

    /** 缓存文件是否存在（非法 `fileId` 一律 false）。 */
    fun exists(fileId: String): Boolean {
        if (!AttachmentLogic.isValidFileId(fileId)) return false
        return File(cacheDir, fileId).isFile
    }

    /** 缓存文件长度；不存在/非法 id 返回 0。 */
    fun length(fileId: String): Long {
        if (!AttachmentLogic.isValidFileId(fileId)) return 0L
        val file = File(cacheDir, fileId)
        return if (file.isFile) file.length() else 0L
    }

    /** 是否可直接复用缓存（存在、长度 > 0，且已知期望大小时相等）。 */
    fun isValidCopy(fileId: String, expectedSize: Long): Boolean {
        if (!AttachmentLogic.isValidFileId(fileId)) return false
        val file = File(cacheDir, fileId)
        return AttachmentLogic.cacheUsable(
            fileExists = file.isFile,
            fileLength = file.length(),
            expectedSize = expectedSize,
        )
    }

    /** 删除缓存文件（失败/大小不符/解码失败重试前清理；不存在则无操作）。 */
    fun delete(fileId: String) {
        if (!AttachmentLogic.isValidFileId(fileId)) return
        val file = File(cacheDir, fileId)
        if (file.exists()) file.delete()
    }

    /**
     * 按最旧修改时间淘汰附件缓存（LRU），回到 [maxBytes] / [maxFiles] 预算内。
     *
     * 只统计缓存目录本体的 fileId 文件；`share/` 下的临时命名副本不参与预算。
     * 刚写入的 [preserveFileId] 永不在此次淘汰；单个文件自身超过 [maxBytes] 时允许其独占，
     * 否则 90MiB 大文件下载成功后会被自己立刻删掉。
     *
     * @return 被删除的 fileId 列表。
     */
    fun evictToBudget(preserveFileId: String? = null): List<String> = synchronized(evictionLock) {
        if (!cacheDir.isDirectory) return emptyList()
        val files = cacheDir.listFiles()?.filter { it.isFile && AttachmentLogic.isValidFileId(it.name) }
            ?: return emptyList()
        var totalBytes = files.sumOf { it.length() }
        var count = files.size
        if (totalBytes <= maxBytes && count <= maxFiles) return emptyList()
        val removed = ArrayList<String>()
        val oldestFirst = files.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        for (file in oldestFirst) {
            if (totalBytes <= maxBytes && count <= maxFiles) break
            if (file.name == preserveFileId) continue
            val length = file.length()
            if (file.delete()) {
                totalBytes -= length
                count -= 1
                removed += file.name
            }
        }
        removed
    }

    /**
     * 确保缓存目录存在（FFI 不创建父目录；契约要求宿主先建）。
     * 失败抛 `Local(STORAGE)`（由 VM 转成可重试的本地存储错误）。
     */
    fun ensureCacheDir() {
        if (cacheDir.isDirectory) return
        if (!cacheDir.mkdirs() && !cacheDir.isDirectory) {
            throw CoreException(
                CoreFailure.Local(LocalFailureKind.STORAGE, "cannot create attachment cache dir"),
            )
        }
    }

    /**
     * 调 core 下载附件到缓存路径，返回 core 报告的字节数（不校验大小，由调用方用
     * [AttachmentLogic.isValidDownloadedSize] 校验并清理半成品）。
     *
     * 失败抛 [CoreException]：401 → `AuthRequired`；404 → `Protocol(not_found)`；网络 → `Transport`；
     * 目录/IO → `Local(STORAGE)`；非法 id → `Protocol(invalid_request)`（在调用 core 之前拦截）。
     */
    suspend fun fetch(attachment: AttachmentInfo): Long {
        val fileId = attachment.fileId
        return client.downloadAttachment(fileId, preparePath(attachment))
    }

    /**
     * 开始一次可读进度、可取消的 core 下载，返回 bridge 句柄（不等待完成）。
     *
     * 与 [fetch] 一样先校验 `fileId`、确保缓存目录存在；大小校验与失败清理仍由 [AttachmentViewModel]
     * 在 `handle.awaitResult()` 返回后统一处理。
     */
    suspend fun startDownload(
        attachment: AttachmentInfo,
        downloadClass: AttachmentDownloadClass = AttachmentDownloadClass.CHAT_ATTACH,
        origin: AttachmentDownloadOrigin = AttachmentDownloadOrigin.EXPLICIT,
    ): AttachmentDownload {
        val fileId = attachment.fileId
        return client.startAttachmentDownload(fileId, preparePath(attachment), downloadClass, origin)
    }

    /**
     * 读取缓存文件全部字节（文本预览用；调用方先校验 `fileId` 与 [isValidCopy]）。
     * 不存在/非法 id 返回 null；IO/权限异常原样抛出，由 [AttachmentViewModel] 转成可读的预览错误。
     */
    fun readBytes(fileId: String): ByteArray? {
        if (!AttachmentLogic.isValidFileId(fileId)) return null
        val file = File(cacheDir, fileId)
        return if (file.isFile) file.readBytes() else null
    }

    /** 校验 `fileId` + 建缓存目录 + 返回缓存目标路径（[fetch]/[startDownload] 共用）。 */
    private fun preparePath(attachment: AttachmentInfo): String {
        val fileId = attachment.fileId
        if (!AttachmentLogic.isValidFileId(fileId)) {
            throw CoreException(
                CoreFailure.Protocol(
                    code = CoreErrorCodes.INVALID_REQUEST,
                    httpStatus = 400,
                    serverMessage = "invalid attachment fileId",
                    retryable = false,
                ),
            )
        }
        ensureCacheDir()
        return pathFor(fileId)
    }
}
