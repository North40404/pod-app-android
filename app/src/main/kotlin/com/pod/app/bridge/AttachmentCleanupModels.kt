package com.pod.app.bridge

/** 服务器附件清理范围（协议 scope 原样 token；UI 文案由资源映射）。 */
enum class AttachmentCleanupScope(val wire: String) {
    OLDER_THAN_7D("older_than_7d"),
    WITHIN_7D("within_7d"),
    ALL("all"),
    ;

    companion object {
        fun fromWire(wire: String): AttachmentCleanupScope? = entries.firstOrNull { it.wire == wire }
    }
}

/** 服务端只清 attached（permanent、未删除）；scope 固定为 older_than_7d / within_7d / all。 */
data class AttachmentCleanupBucket(
    val scope: String,
    val fileCount: Long,
    val bytes: Long,
)

/** preview 的 usage 包含 pending+attached；buckets 只含 attached，二者不得假设相等。 */
data class AttachmentCleanupPreview(
    val cutoffAt: Long,
    val buckets: List<AttachmentCleanupBucket>,
    val usage: AttachmentUsage,
)

data class AttachmentCleanupResult(
    val scope: String,
    val removedFiles: Long,
    val removedBytes: Long,
    val usage: AttachmentUsage,
)

/** 按 scope 取 bucket；缺失/未知 bucket fail-safe 为空（0/0），不崩。 */
fun AttachmentCleanupPreview.bucketFor(scope: AttachmentCleanupScope): AttachmentCleanupBucket =
    buckets.firstOrNull { it.scope == scope.wire }
        ?: AttachmentCleanupBucket(scope = scope.wire, fileCount = 0L, bytes = 0L)
