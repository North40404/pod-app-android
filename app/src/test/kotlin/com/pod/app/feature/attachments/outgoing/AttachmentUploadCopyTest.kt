package com.pod.app.feature.attachments.outgoing

import com.pod.app.R
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.text.resolveForTest
import com.pod.app.ui.text.uiText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AttachmentUploadCopyTest {

    @Test
    fun uploadErrorCodesMapToContractCopy() {
        assertEquals("文件超过上限", uploadErrorUiMessage("too_large").resolveForTest())
        assertEquals("附件空间不足", uploadErrorUiMessage("quota_exceeded").resolveForTest())
        assertEquals("上传较频繁，稍后会自动重试", uploadErrorUiMessage("rate_limited").resolveForTest())
        assertEquals("服务器存储空间不足，暂时不能上传", uploadErrorUiMessage("storage_full").resolveForTest())
        assertEquals("网络错误，可重试", uploadErrorUiMessage("unavailable").resolveForTest())
        assertEquals("登录已失效，请重新登录", uploadErrorUiMessage("auth_required").resolveForTest())
        assertEquals("附件已过期或已被清理，请重新选择", uploadErrorUiMessage("not_found").resolveForTest())
        assertEquals("附件已用于其他消息，请重新选择", uploadErrorUiMessage("conflict").resolveForTest())
        assertEquals("文件名或参数非法，请重新选择", uploadErrorUiMessage("invalid_request").resolveForTest())
        assertEquals("上传队列已满，请稍后再试", uploadErrorUiMessage("backpressure").resolveForTest())
        assertEquals("上传超时，请重试", uploadErrorUiMessage("timeout").resolveForTest())
        assertEquals("上传失败，请重试", uploadErrorUiMessage("some_future_code").resolveForTest())
    }

    @Test
    fun coreFailuresMapToUploadNotices() {
        assertEquals(
            "上传队列已满，请稍后再试",
            CoreFailure.Backpressure("full").toAttachmentUploadMessage().resolveForTest(),
        )
        assertEquals(
            "文件超过上限",
            CoreFailure.Protocol("too_large", 413, "x", retryable = false).toAttachmentUploadMessage().resolveForTest(),
        )
        assertEquals(
            "上传超时，请重试",
            CoreFailure.Transport(TransportKind.TIMEOUT, "x", retryable = true).toAttachmentUploadMessage().resolveForTest(),
        )
        assertEquals(
            "网络错误，可重试",
            CoreFailure.Transport(TransportKind.CONNECT, "x", retryable = true).toAttachmentUploadMessage().resolveForTest(),
        )
    }

    @Test
    fun pendingAreaAndActionAccessibilityCopyAndTagsAreStable() {
        val uploading = uiText(R.string.attachment_upload_item_uploading, "report.pdf", 45).resolveForTest()
        assertEquals("附件 report.pdf 上传中 45%", uploading)
        assertEquals("附件 report.pdf 准备中", uiText(R.string.attachment_upload_item_preparing, "report.pdf").resolveForTest())
        assertEquals("附件 report.pdf 排队中", uiText(R.string.attachment_upload_item_queued, "report.pdf").resolveForTest())
        assertEquals("附件 report.pdf 已就绪", uiText(R.string.attachment_upload_item_ready, "report.pdf").resolveForTest())
        assertEquals("附件 report.pdf 已过期，请重新选择", uiText(R.string.attachment_upload_item_expired, "report.pdf").resolveForTest())
        assertEquals(
            "附件 report.pdf 上传失败，文件超过上限",
            uiText(R.string.attachment_upload_item_failed, "report.pdf", "文件超过上限").resolveForTest(),
        )
        assertEquals("取消上传附件 report.pdf", uiText(R.string.attachment_upload_cancel_description, "report.pdf").resolveForTest())
        assertEquals("重试上传附件 report.pdf", uiText(R.string.attachment_upload_retry_description, "report.pdf").resolveForTest())
        assertEquals("移除附件 report.pdf", uiText(R.string.attachment_upload_remove_description, "report.pdf").resolveForTest())
        assertEquals("添加附件", uiText(R.string.attachment_upload_add).resolveForTest())
        assertEquals("等待全部附件上传完成后才能发送", uiText(R.string.attachment_upload_gate_waiting).resolveForTest())
        assertEquals("有附件上传失败，请重试或移除后再发送", uiText(R.string.attachment_upload_gate_failed).resolveForTest())
        assertEquals("附件已过期，请重新选择", uiText(R.string.attachment_upload_gate_expired).resolveForTest())
        assertEquals("每条消息最多 10 个附件", uiText(R.string.attachment_upload_notice_too_many, 10).resolveForTest())
        assertEquals("上传队列已满，请稍后再试", uiText(R.string.attachment_upload_notice_queue_full).resolveForTest())
        assertEquals("取消上传附件 report.pdf", uiText(R.string.attachment_upload_cancel_description, "report.pdf").resolveForTest())
        assertEquals("chat.attachment.add", SemanticIds.CHAT_ATTACHMENT_ADD)
        assertEquals("chat.attachment.pending_list", SemanticIds.CHAT_ATTACHMENT_PENDING_LIST)
        assertEquals("chat.attachment.item.att-1", SemanticIds.chatAttachmentItem("att-1"))
        assertEquals("chat.attachment.cancel.att-1", SemanticIds.chatAttachmentCancel("att-1"))
        assertEquals("chat.attachment.retry.att-1", SemanticIds.chatAttachmentRetry("att-1"))
        assertEquals("chat.attachment.remove.att-1", SemanticIds.chatAttachmentRemove("att-1"))
        assertTrue(SemanticIds.CHAT_ATTACHMENT_GATE_REASON.startsWith("chat.attachment."))
    }
}
