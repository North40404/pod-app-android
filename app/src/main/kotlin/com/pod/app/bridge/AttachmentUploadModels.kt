package com.pod.app.bridge

/**
 * 附件上传限制快照（FFI14 `FfiAttachmentLimits` 的 Kotlin 领域模型）。
 * 默认值与 pod-core 协议兜底一致（Q1–Q12 默认口径）。
 */
data class AttachmentLimits(
    val fileMaxBytes: Long,
    val attachmentQuotaBytes: Long,
    val attachmentPendingTtlMs: Long,
    val maxAttachmentsPerMessage: Int,
    val fromServer: Boolean,
) {
    companion object {
        const val DEFAULT_FILE_MAX_BYTES: Long = 100L * 1024L * 1024L
        const val DEFAULT_QUOTA_BYTES: Long = 1024L * 1024L * 1024L
        const val DEFAULT_PENDING_TTL_MS: Long = 60L * 60L * 1000L
        const val DEFAULT_MAX_ATTACHMENTS_PER_MESSAGE: Int = 10

        val Defaults: AttachmentLimits = AttachmentLimits(
            fileMaxBytes = DEFAULT_FILE_MAX_BYTES,
            attachmentQuotaBytes = DEFAULT_QUOTA_BYTES,
            attachmentPendingTtlMs = DEFAULT_PENDING_TTL_MS,
            maxAttachmentsPerMessage = DEFAULT_MAX_ATTACHMENTS_PER_MESSAGE,
            fromServer = false,
        )
    }
}

/** 账号聊天附件配额用量（`GET /attachments/usage` 或 upload 200 的 usage）。 */
data class AttachmentUsage(
    val usedBytes: Long,
    val quotaBytes: Long,
    val fileCount: Long,
)

/** 上传项错误快照（协议 code 或本地 upload_timeout/transport_read 等）；UI 按 code 分支。 */
data class AttachmentUploadError(
    val code: String,
    val message: String,
    val retryable: Boolean,
    val retryAfterMs: Long?,
)

/** FFI14 上传状态 wire 串；未知值 fail-safe 为 UNKNOWN（发送门视作未就绪）。 */
enum class AttachmentUploadState(val wire: String) {
    QUEUED("queued"),
    UPLOADING("uploading"),
    READY("ready"),
    FAILED("failed"),
    CANCELLED("cancelled"),
    EXPIRED("expired"),
    UNKNOWN("unknown"),
    ;

    companion object {
        fun fromWire(wire: String): AttachmentUploadState =
            entries.firstOrNull { it.wire == wire } ?: UNKNOWN
    }
}

/** `startAttachmentUploads` 单项请求：sourcePath 只供 core 本地读，不进 HTTP。 */
data class AttachmentUploadRequest(
    val conversationId: String,
    val sourcePath: String,
    val displayName: String,
    val declaredSize: Long? = null,
)

/** 上传项完整快照（start/retry 返回值与 `AttachmentUploadUpdated` 同形）。 */
data class AttachmentUploadView(
    val uploadId: Long,
    val conversationId: String,
    val state: AttachmentUploadState,
    val bytesSent: Long,
    val totalBytes: Long,
    val attachment: AttachmentInfo?,
    val expiresAtMs: Long?,
    val error: AttachmentUploadError?,
    val attempt: Int,
)
