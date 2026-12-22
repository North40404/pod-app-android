package com.pod.app.feature.attachments.outgoing

import com.pod.app.R
import com.pod.app.bridge.AttachmentUploadError
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText

/**
 * 附件上传错误码 → 用户文案（契约 §3.4）。未知码统一安全兜底，不直接展示服务端/调试文本。
 */
fun uploadErrorUiMessage(code: String): UiMessage = when (code.lowercase()) {
    "too_large", "file_too_large", "payload_too_large" -> uiText(R.string.attachment_upload_error_too_large)
    "quota_exceeded" -> uiText(R.string.attachment_upload_error_quota_exceeded)
    "rate_limited" -> uiText(R.string.attachment_upload_error_rate_limited)
    "storage_full" -> uiText(R.string.attachment_upload_error_storage_full)
    "unavailable", "transport", "network", "internal", "upload_failed",
    "service_unavailable", "bad_gateway" -> uiText(R.string.attachment_upload_error_unavailable)
    "auth_required", "unauthorized" -> uiText(R.string.attachment_upload_error_auth_required)
    "expired", "attachment_expired", "attachment_not_found", "not_found", "404" ->
        uiText(R.string.attachment_upload_error_expired)
    "conflict", "attachment_already_used", "attachment_in_use", "409" ->
        uiText(R.string.attachment_upload_error_conflict)
    "invalid_request", "invalid_attachments", "invalid_upload_id", "400" ->
        uiText(R.string.attachment_upload_error_invalid)
    "backpressure", "queue_full" -> uiText(R.string.attachment_upload_error_queue_full)
    "file_read_failed" -> uiText(R.string.attachment_upload_error_file_read)
    "staging_failed" -> uiText(R.string.attachment_upload_error_staging)
    "upload_timeout", "timeout" -> uiText(R.string.attachment_upload_error_upload_timeout)
    else -> uiText(R.string.attachment_upload_error_unknown)
}

fun AttachmentUploadError.toUiMessage(): UiMessage = uploadErrorUiMessage(code)

/** 把 `start/retry/cancel` 等 CoreException 映射为待发区/横幅文案（不吞异常；仅在边界转文案）。 */
fun CoreFailure.toAttachmentUploadMessage(): UiMessage = when (this) {
    is CoreFailure.Backpressure -> uiText(R.string.attachment_upload_error_queue_full)
    is CoreFailure.AuthRequired -> uiText(R.string.attachment_upload_error_auth_required)
    CoreFailure.Cancelled -> uiText(R.string.attachment_upload_error_unknown)
    is CoreFailure.NotReady -> uiText(R.string.attachment_upload_error_unknown)
    is CoreFailure.Protocol -> uploadErrorUiMessage(code)
    is CoreFailure.Transport -> if (kind == TransportKind.TIMEOUT) {
        uiText(R.string.attachment_upload_error_upload_timeout)
    } else {
        uiText(R.string.attachment_upload_error_unavailable)
    }
    is CoreFailure.Local -> uiText(R.string.attachment_upload_error_staging)
    is CoreFailure.VersionMismatch -> uiText(R.string.attachment_upload_error_unknown)
    is CoreFailure.Internal -> uiText(R.string.attachment_upload_error_unknown)
}
