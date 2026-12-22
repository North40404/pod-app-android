package com.pod.app.feature.attachments.outgoing

import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.AttachmentUploadError
import com.pod.app.bridge.AttachmentUploadState

/** 待发区单项的本地状态机（对应契约 §3.2；Cancelled 为终端，UI 直接移除不显示）。 */
enum class PendingAttachmentState {
    PREPARING,
    QUEUED,
    UPLOADING,
    READY,
    FAILED,
    EXPIRED,
    CANCELLED,
}

/**
 * 一条待发附件（按选择顺序存在会话的 items 列表中；localId 用于 UI/测试定位，uploadId 来自 core）。
 */
data class PendingAttachment(
    val localId: String,
    val conversationId: String,
    val displayName: String,
    val mimeType: String? = null,
    val sizeBytes: Long = 0L,
    val state: PendingAttachmentState = PendingAttachmentState.PREPARING,
    val progressBytes: Long = 0L,
    val uploadId: Long? = null,
    val attachment: AttachmentInfo? = null,
    val expiresAtMs: Long? = null,
    val error: AttachmentUploadError? = null,
    val stagedPath: String? = null,
    val attempt: Int = 0,
) {
    /** 上传进度百分比（0..100）；total 未知时为 0。100% 仍为 Uploading，只有 Ready 才是成功。 */
    val progressPercent: Int
        get() = if (sizeBytes <= 0L) 0 else ((progressBytes.coerceIn(0L, sizeBytes) * 100L) / sizeBytes).toInt()

    val canRetry: Boolean
        get() = state == PendingAttachmentState.FAILED && uploadId != null && error?.retryable == true

    val canCancel: Boolean
        get() = state == PendingAttachmentState.PREPARING ||
            state == PendingAttachmentState.QUEUED ||
            state == PendingAttachmentState.UPLOADING

    val isReady: Boolean get() = state == PendingAttachmentState.READY
}

/** 发送门被阻断的稳定原因（文案由 UI 资源映射）。 */
enum class AttachmentSendBlockReason {
    WAITING_UPLOAD,
    UPLOAD_FAILED,
    EXPIRED,
    NOT_READY,
}

/** 当前待发区能否发送附件：全部 READY 且未过 TTL 才 OPEN。 */
data class AttachmentSendGate(
    val blockedReason: AttachmentSendBlockReason? = null,
) {
    val isOpen: Boolean get() = blockedReason == null

    companion object {
        val Open = AttachmentSendGate()
    }
}

/**
 * 发送门纯逻辑（无 Android/Compose 依赖）：
 * - 任何 Preparing/Queued/Uploading → WAITING_UPLOAD；
 * - 任何 Failed → UPLOAD_FAILED；
 * - 任何 Expired 或 Ready 到了 expiresAtMs → EXPIRED；
 * - 其余非 Ready → NOT_READY；
 * - 全部 Ready → Open；空列表也是 Open（由文本是否非空控制发送按钮）。
 */
object AttachmentSendLogic {
    fun gate(items: List<PendingAttachment>, nowMs: Long): AttachmentSendGate {
        if (items.isEmpty()) return AttachmentSendGate.Open
        if (items.any { it.state == PendingAttachmentState.FAILED }) {
            return AttachmentSendGate(AttachmentSendBlockReason.UPLOAD_FAILED)
        }
        if (items.any { it.isExpired(nowMs) }) {
            return AttachmentSendGate(AttachmentSendBlockReason.EXPIRED)
        }
        if (items.any { it.state == PendingAttachmentState.PREPARING ||
                it.state == PendingAttachmentState.QUEUED ||
                it.state == PendingAttachmentState.UPLOADING
            }
        ) {
            return AttachmentSendGate(AttachmentSendBlockReason.WAITING_UPLOAD)
        }
        if (items.any { it.state != PendingAttachmentState.READY }) {
            return AttachmentSendGate(AttachmentSendBlockReason.NOT_READY)
        }
        return AttachmentSendGate.Open
    }

    fun canSend(text: String, items: List<PendingAttachment>, nowMs: Long): Boolean =
        gate(items, nowMs).isOpen && (text.isNotBlank() || items.isNotEmpty())

    /** Ready 附件的 server 快照，严格按待发区选择顺序（不是完成顺序）。 */
    fun readyAttachments(items: List<PendingAttachment>, nowMs: Long): List<AttachmentInfo> {
        if (!gate(items, nowMs).isOpen) return emptyList()
        return items.mapNotNull { item ->
            if (item.state == PendingAttachmentState.READY) item.attachment else null
        }
    }

    /** 将 READY 且已经到 TTL 的项标成 EXPIRED（本地兜底；服务端过期也走 view.state）。 */
    fun expireDue(items: List<PendingAttachment>, nowMs: Long): Pair<List<PendingAttachment>, Boolean> {
        var changed = false
        val next = items.map { item ->
            if (item.state == PendingAttachmentState.READY &&
                item.expiresAtMs != null &&
                item.expiresAtMs <= nowMs
            ) {
                changed = true
                item.copy(state = PendingAttachmentState.EXPIRED)
            } else {
                item
            }
        }
        return next to changed
    }

    private fun PendingAttachment.isExpired(nowMs: Long): Boolean =
        state == PendingAttachmentState.EXPIRED ||
            (state == PendingAttachmentState.READY && expiresAtMs != null && expiresAtMs <= nowMs)
}

/** 将 core 的 upload view 状态映射到待发区；Cancelled 返回 null（本地直接移除）。 */
fun AttachmentUploadState.toPendingAttachmentState(): PendingAttachmentState? = when (this) {
    AttachmentUploadState.QUEUED -> PendingAttachmentState.QUEUED
    AttachmentUploadState.UPLOADING -> PendingAttachmentState.UPLOADING
    AttachmentUploadState.READY -> PendingAttachmentState.READY
    AttachmentUploadState.FAILED -> PendingAttachmentState.FAILED
    AttachmentUploadState.EXPIRED -> PendingAttachmentState.EXPIRED
    AttachmentUploadState.CANCELLED -> null
    AttachmentUploadState.UNKNOWN -> PendingAttachmentState.FAILED
}
