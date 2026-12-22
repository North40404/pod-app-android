package com.pod.app.feature.settings

import com.pod.app.R
import com.pod.app.bridge.AttachmentCleanupScope
import com.pod.app.ui.text.resolveForTest
import com.pod.app.ui.text.uiText
import kotlin.test.Test
import kotlin.test.assertEquals

/** task-64 文案/scope token/字节格式：必含「只清理已发送附件（不含上传中/待发）」；不把 usage 与 bucket 画等号。 */
class SettingsAttachmentCleanupCopyTest {

    @Test
    fun cleanupCopyMatchesContractAndScopeLabels() {
        assertEquals("服务器附件", uiText(R.string.settings_attachment_cleanup_title).resolveForTest())
        assertEquals("清理服务器附件…", uiText(R.string.settings_attachment_cleanup_entry).resolveForTest())
        assertEquals("清理服务器附件", uiText(R.string.settings_attachment_cleanup_dialog_title).resolveForTest())
        assertEquals(
            "只清理已发送附件（不含上传中/待发）",
            uiText(R.string.settings_attachment_cleanup_attached_only_hint).resolveForTest(),
        )
        assertEquals("7 天外", uiText(AttachmentCleanupScope.OLDER_THAN_7D.labelRes()).resolveForTest())
        assertEquals("7 天内", uiText(AttachmentCleanupScope.WITHIN_7D.labelRes()).resolveForTest())
        assertEquals("全部", uiText(AttachmentCleanupScope.ALL.labelRes()).resolveForTest())
        assertEquals(listOf("older_than_7d", "within_7d", "all"), AttachmentCleanupScope.entries.map { it.wire })
        assertEquals(
            "清理范围，当前：7 天外",
            uiText(R.string.settings_attachment_cleanup_scope_current, "7 天外").resolveForTest(),
        )
    }

    @Test
    fun byteSummaryConfirmAndSuccessCopyUseFormatBytesAndResponseValues() {
        assertEquals("0 B", formatAttachmentCleanupBytes(0L))
        assertEquals("1.0 KB", formatAttachmentCleanupBytes(1024L))
        assertEquals("12.1 KB", formatAttachmentCleanupBytes(12_345L))
        assertEquals(
            "已用 1.0 KB / 配额 1.0 GB",
            uiText(R.string.settings_attachment_cleanup_usage, "1.0 KB", "1.0 GB").resolveForTest(),
        )
        assertEquals(
            "将清理 2 个附件，释放 12.1 KB",
            uiText(R.string.settings_attachment_cleanup_summary, 2, "12.1 KB").resolveForTest(),
        )
        assertEquals(
            "将删除 2 个附件（12.1 KB），不可恢复，且所有设备生效",
            uiText(R.string.settings_attachment_cleanup_confirm_message, 2, "12.1 KB").resolveForTest(),
        )
        assertEquals(
            "已清理 2 个附件，释放 12.1 KB",
            uiText(R.string.settings_attachment_cleanup_done, 2, "12.1 KB").resolveForTest(),
        )
        assertEquals("清理…", uiText(R.string.settings_attachment_cleanup_action).resolveForTest())
        assertEquals("确认清理", uiText(R.string.settings_attachment_cleanup_confirm_action).resolveForTest())
        assertEquals("清理中…", uiText(R.string.settings_attachment_cleanup_cleaning).resolveForTest())
    }
}
