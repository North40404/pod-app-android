package com.pod.app.feature.settings

import com.pod.app.R
import com.pod.app.bridge.AttachmentCleanupScope
import com.pod.app.feature.attachments.AttachmentLogic

/** 服务器附件清理 UI 复用的字节格式（与附件卡同一 format_bytes 口径）；0/未知回退 `0 B`。 */
internal fun formatAttachmentCleanupBytes(bytes: Long): String =
    AttachmentLogic.formatFileSize(bytes) ?: "0 B"

/** 下拉框/确认文案的 scope 标签资源（固定顺序：7 天外 / 7 天内 / 全部）。 */
internal fun AttachmentCleanupScope.labelRes(): Int = when (this) {
    AttachmentCleanupScope.OLDER_THAN_7D -> R.string.settings_attachment_cleanup_scope_older_than_7d
    AttachmentCleanupScope.WITHIN_7D -> R.string.settings_attachment_cleanup_scope_within_7d
    AttachmentCleanupScope.ALL -> R.string.settings_attachment_cleanup_scope_all
}
