package com.pod.app.feature.attachments

import com.pod.app.R
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LocalFailureKind
import com.pod.app.feature.conversations.UiError
import com.pod.app.feature.conversations.toUiError
import com.pod.app.ui.text.uiText

/**
 * 附件错误 → [UiError]：底层复用 conversations 的 `CoreFailure.toUiError()`（穷尽全部 sealed 子类，
 * 文案资源在 `strings_conversations.xml`），这里只覆盖附件语义差异：
 *
 * - 404 `not_found` → 附件专用「附件不存在或已被删除」（不可重试；提示可重拉消息）；
 * - 400 `invalid_request`（非法 fileId/请求）→ 附件不可用（不可重试）；
 * - `Local(STORAGE)`（缓存目录/落盘失败）→ 允许重试的本地存储文案；
 * - `Backpressure`（FFI16 显式下载队列满）→「下载队列已满，请稍后再试」（可重试）；
 * - 其它（Transport/RateLimited/Unavailable/Internal/VersionMismatch/...）沿用通用映射；
 * - `AuthRequired` / `Cancelled` 由 [AttachmentViewModel] 静默处理，不会走到这里展示。
 */
internal fun CoreFailure.toAttachmentUiError(): UiError = when (this) {
    is CoreFailure.Backpressure -> UiError(
        message = uiText(R.string.attachment_error_download_queue_full),
        code = code,
        retryable = true,
    )
    is CoreFailure.Protocol -> when (code) {
        CoreErrorCodes.NOT_FOUND -> UiError(
            message = uiText(R.string.attachment_error_not_found),
            code = code,
            retryable = false,
        )
        CoreErrorCodes.INVALID_REQUEST -> UiError(
            message = uiText(R.string.attachment_error_invalid),
            code = code,
            retryable = false,
        )
        else -> toUiError()
    }
    is CoreFailure.Local -> when (kind) {
        LocalFailureKind.STORAGE -> UiError(
            message = uiText(R.string.attachment_error_storage),
            code = code,
            retryable = true,
        )
        else -> toUiError()
    }
    else -> toUiError()
}

/** 非 `CoreFailure` 的附件本地错误（下载结果校验/操作时缓存已失效）。 */
internal object AttachmentErrors {
    /** 下载字节数与元数据/落盘长度不一致（协议 §4.4 C2）；可重试。 */
    fun sizeMismatch(): UiError = UiError(
        message = uiText(R.string.attachment_error_size_mismatch),
        code = "attachment.size_mismatch",
        retryable = true,
    )

    /** 动作弹窗/保存/分享时发现缓存文件已被清理（如 `wipe` 或外部删除）；可重试。 */
    fun unavailable(): UiError = UiError(
        message = uiText(R.string.attachment_error_unavailable),
        code = "attachment.unavailable",
        retryable = true,
    )

    /** 文本预览超过 2 MiB 上限（元数据预检或实际字节兜底）；不重试。 */
    fun previewTooLarge(): UiError = UiError(
        message = uiText(R.string.attachment_preview_too_large),
        code = "attachment.preview_too_large",
        retryable = false,
    )

    /** 读取本地缓存文本预览失败；可重试。 */
    fun previewReadFailed(): UiError = UiError(
        message = uiText(R.string.attachment_preview_read_failed),
        code = "attachment.preview_read_failed",
        retryable = true,
    )
}
