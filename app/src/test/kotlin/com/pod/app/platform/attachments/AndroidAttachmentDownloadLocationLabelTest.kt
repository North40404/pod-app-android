package com.pod.app.platform.attachments

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** `downloadLocationLabel` 纯字符串解析测试（不触碰 Android DocumentsContract）。 */
class AndroidAttachmentDownloadLocationLabelTest {

    @Test
    fun treeDocumentIdLabelUsesLastPathSegmentOrNull() {
        assertEquals("Pod", downloadLocationLabel("primary:Download/Pod"))
        assertEquals("Pod", downloadLocationLabel("primary:Download/Pod/"))
        assertEquals("My Folder", downloadLocationLabel("primary:Download/My Folder"))
        assertEquals("custom-id", downloadLocationLabel("provider:custom-id"))
        assertEquals("opaque", downloadLocationLabel("opaque"))
        assertNull(downloadLocationLabel(""))
        assertNull(downloadLocationLabel("   "))
        assertNull(downloadLocationLabel("primary:"))
        assertEquals("Download", downloadLocationLabel("primary:Download/"))
    }
}
