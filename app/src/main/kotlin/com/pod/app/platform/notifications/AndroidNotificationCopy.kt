package com.pod.app.platform.notifications

import android.content.Context
import com.pod.app.R
import com.pod.app.bridge.SenderKind
import com.pod.app.feature.notifications.NotificationCopy

/** `NotificationCopy` 的 Android 实现：文案全部来自 `strings_notifications.xml`。 */
class AndroidNotificationCopy(context: Context) : NotificationCopy {

    private val appContext = context.applicationContext

    override fun fallbackTitle(): String =
        appContext.getString(R.string.notification_fallback_title)

    override fun senderFallback(kind: SenderKind): String = when (kind) {
        SenderKind.ACCOUNT -> appContext.getString(R.string.notification_sender_fallback_account)
        SenderKind.AGENT -> appContext.getString(R.string.notification_sender_fallback_agent)
        SenderKind.SYSTEM -> appContext.getString(R.string.notification_sender_fallback_system)
    }

    override fun attachmentSummary(name: String, count: Int): String {
        val display = name.trim().ifEmpty {
            appContext.getString(R.string.notification_attachment_unnamed)
        }
        return if (count <= 1) {
            appContext.getString(R.string.notification_body_attachment_single, display)
        } else {
            appContext.getString(R.string.notification_body_attachment_multiple, display, count)
        }
    }

    override fun emptyBody(): String = appContext.getString(R.string.notification_body_empty)

    override fun podSystemTitle(): String = appContext.getString(R.string.notification_pod_system_title)

    override fun podSystemDeviceRequestBody(): String =
        appContext.getString(R.string.notification_pod_system_request_body)
}
