package com.pod.app.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `InMemoryAppPrefs` 语义自检（与 `AndroidAppPrefs` 的 SharedPreferences 语义一致）。 */
class AppPrefsTest {

    @Test
    fun `notifications default on and persist in memory prefs`() {
        val prefs = InMemoryAppPrefs()
        assertTrue(prefs.notificationsEnabled.value, "默认通知开关开启")
        prefs.setNotificationsEnabled(false)
        assertFalse(prefs.notificationsEnabled.value)
        prefs.setNotificationsEnabled(true)
        assertTrue(prefs.notificationsEnabled.value)

        val off = InMemoryAppPrefs(notificationsEnabled = false)
        assertFalse(off.notificationsEnabled.value)
    }

    @Test
    fun `permission asked flag defaults false and can be marked once`() {
        val prefs = InMemoryAppPrefs()
        assertFalse(prefs.notificationPermissionAsked)
        prefs.markNotificationPermissionAsked()
        assertTrue(prefs.notificationPermissionAsked)
        // 幂等。
        prefs.markNotificationPermissionAsked()
        assertTrue(prefs.notificationPermissionAsked)
    }

    @Test
    fun `server switched notice marker is one shot and can be rolled back`() {
        val prefs = InMemoryAppPrefs()
        assertFalse(prefs.consumeServerSwitchedNotice(), "未置位时消费返回 false")

        prefs.markServerSwitchedNotice()
        assertTrue(prefs.consumeServerSwitchedNotice(), "置位后首次消费返回 true")
        assertFalse(prefs.consumeServerSwitchedNotice(), "消费后清除，不可重复消费")

        // 切换失败回滚：置位后 clear 不再消费。
        prefs.markServerSwitchedNotice()
        prefs.clearServerSwitchedNotice()
        assertFalse(prefs.consumeServerSwitchedNotice())
    }

    @Test
    fun `attachment download tree URI defaults null and round trips`() {
        val prefs = InMemoryAppPrefs()
        assertNull(prefs.attachmentDownloadTreeUri.value, "默认：图片→相册、非图片→下载/Pod")

        val tree = "content://com.android.externalstorage.documents/tree/primary%3ADownload%2FPod"
        prefs.setAttachmentDownloadTreeUri(tree)
        assertEquals(tree, prefs.attachmentDownloadTreeUri.value)

        prefs.setAttachmentDownloadTreeUri(null)
        assertNull(prefs.attachmentDownloadTreeUri.value)

        val seeded = InMemoryAppPrefs(attachmentDownloadTreeUri = tree)
        assertEquals(tree, seeded.attachmentDownloadTreeUri.value)
    }
}
