package com.pod.app.platform.notifications

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.pod.app.MainActivity
import com.pod.app.R
import com.pod.app.bridge.BridgeLog
import com.pod.app.feature.notifications.MessageNotifier
import com.pod.app.feature.notifications.NotificationContent
import com.pod.app.feature.notifications.NotificationContract
import com.pod.app.feature.notifications.NotificationTester

/**
 * 本地消息通知的 Android 实现（`NotificationCompat` + `NotificationChannel`）。
 *
 * 1.0 约束：不接 FCM / 无前台服务 / 仅进程存活时由 `CoreEvent` 触发；本类只负责「发/取消」，
 * 何时发由 [com.pod.app.feature.notifications.NotificationCoordinator] 决定。
 *
 * - 渠道：`pod_messages`（IMPORTANCE_DEFAULT；名称/描述资源化；`minSdk 26` 无旧版分支）；
 * - 同会话 `tag = conversationId`、`id = 1`：新消息原地更新同一条通知；
 * - `Visibility.PRIVATE` + `setPublicVersion`：锁屏只显示「你有一条新消息」，不暴露正文；
 * - 点击：`PendingIntent` → `MainActivity`（`singleTop` + `onNewIntent`），extra 携带
 *   [NotificationContract.EXTRA_OPEN_CONVERSATION_ID]；`autoCancel`；
 * - 所有 `notify` 先检查系统开关/权限；权限竞态抛 `SecurityException` 只记录诊断，不崩溃。
 */
class AndroidMessageNotifier(context: Context) : MessageNotifier, NotificationTester {

    private val appContext = context.applicationContext
    private val manager = NotificationManagerCompat.from(appContext)

    init {
        ensureChannel()
    }

    private fun platformManager(): NotificationManager? =
        appContext.getSystemService(NotificationManager::class.java)

    private fun ensureChannel() {
        val nm = platformManager() ?: return
        if (nm.getNotificationChannel(NotificationContract.CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            NotificationContract.CHANNEL_ID,
            appContext.getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = appContext.getString(R.string.notification_channel_description)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        nm.createNotificationChannel(channel)
    }

    /** 锁屏公开版本：只有应用名 + 通用提示，不含会话标题/正文。 */
    private fun publicVersion(): Notification =
        NotificationCompat.Builder(appContext, NotificationContract.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_message)
            .setContentTitle(appContext.getString(R.string.notification_public_title))
            .setContentText(appContext.getString(R.string.notification_public_body))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(openAppPendingIntent(requestCode = 0, conversationId = null))
            .build()

    private fun openAppPendingIntent(requestCode: Int, conversationId: String?): PendingIntent {
        val intent = Intent(appContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (conversationId != null) {
                putExtra(NotificationContract.EXTRA_OPEN_CONVERSATION_ID, conversationId)
            }
        }
        return PendingIntent.getActivity(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    @SuppressLint("MissingPermission") // 已在调用前用 NotificationPermissions.isSystemEnabled 检查
    override fun notify(conversationId: String, content: NotificationContent) {
        if (!NotificationPermissions.isSystemEnabled(appContext)) return
        ensureChannel()
        val notification = buildMessageNotification(conversationId, content) ?: return
        try {
            manager.notify(conversationId, NotificationContract.NOTIFICATION_ID, notification)
        } catch (denied: SecurityException) {
            // Android 13+ 权限被撤回的竞态：静默降级为不发通知（只记诊断，不携带正文）。
            BridgeLog.warn("notifications", "notify denied: ${denied.javaClass.simpleName}")
        }
    }

    private fun buildMessageNotification(
        conversationId: String,
        content: NotificationContent,
    ): Notification? {
        val builder = NotificationCompat.Builder(appContext, NotificationContract.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_message)
            .setContentTitle(content.title)
            .setContentText(content.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content.body))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion())
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setWhen(if (content.whenMs > 0L) content.whenMs else System.currentTimeMillis())
            .setShowWhen(true)
            .setContentIntent(openAppPendingIntent(conversationId.hashCode(), conversationId))
            .setNumber(content.unreadCount.coerceAtLeast(0))
        if (content.unreadCount > 1) {
            builder.setSubText(
                appContext.getString(R.string.notification_unread_count, content.unreadCount),
            )
        }
        return builder.build()
    }

    override fun cancel(conversationId: String) {
        manager.cancel(conversationId, NotificationContract.NOTIFICATION_ID)
    }

    override fun cancelAll() {
        manager.cancelAll()
    }

    @SuppressLint("MissingPermission") // 已在调用前用 NotificationPermissions.isSystemEnabled 检查
    override fun showTestNotification(): Boolean {
        if (!NotificationPermissions.isSystemEnabled(appContext)) return false
        ensureChannel()
        val title = appContext.getString(R.string.notification_test_title)
        val body = appContext.getString(R.string.notification_test_body)
        val notification = NotificationCompat.Builder(appContext, NotificationContract.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_message)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion())
            .setAutoCancel(true)
            .setContentIntent(openAppPendingIntent(requestCode = 1, conversationId = null))
            .build()
        return try {
            manager.notify(
                NotificationContract.TEST_NOTIFICATION_TAG,
                NotificationContract.TEST_NOTIFICATION_ID,
                notification,
            )
            true
        } catch (denied: SecurityException) {
            BridgeLog.warn("notifications", "test notify denied: ${denied.javaClass.simpleName}")
            false
        }
    }
}
