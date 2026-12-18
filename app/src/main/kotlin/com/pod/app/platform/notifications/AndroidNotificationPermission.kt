package com.pod.app.platform.notifications

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.pod.app.bridge.BridgeLog
import com.pod.app.feature.notifications.NotificationPermissionChecker

/**
 * 系统通知可用性/权限的 Android 实现与跳转工具。
 *
 * - API 33+：`POST_NOTIFICATIONS` 运行时权限（未授予 → `needsRuntimePermission=true`）；
 * - API 26–32：无运行时权限，仅看 `areNotificationsEnabled()`（系统通知总开关/渠道）；
 * - `isSystemEnabled()` 在 API 33+ 会同时反映权限与系统开关（`NotificationManagerCompat` 语义）。
 */
object NotificationPermissions {

    fun isSystemEnabled(context: Context): Boolean =
        NotificationManagerCompat.from(context.applicationContext).areNotificationsEnabled()

    fun needsRuntimePermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val granted = ContextCompat.checkSelfPermission(
            context.applicationContext,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        return !granted
    }

    /** 打开发送通知的系统设置页；不可用时回退到应用详情页。 */
    fun openSystemSettings(context: Context) {
        val appContext = context.applicationContext
        val notificationSettings = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, appContext.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            appContext.startActivity(notificationSettings)
            return
        } catch (notFound: ActivityNotFoundException) {
            BridgeLog.warn("notifications", "notification settings unavailable: ${notFound.javaClass.simpleName}")
        }
        val appDetails = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", appContext.packageName, null),
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            appContext.startActivity(appDetails)
        } catch (notFound: ActivityNotFoundException) {
            BridgeLog.warn("notifications", "app details settings unavailable: ${notFound.javaClass.simpleName}")
        }
    }
}

/** [NotificationPermissionChecker] 的 Android 实现（设置页/通知协调器共用）。 */
class AndroidNotificationPermission(context: Context) : NotificationPermissionChecker {

    private val appContext = context.applicationContext

    override fun isSystemEnabled(): Boolean = NotificationPermissions.isSystemEnabled(appContext)

    override fun needsRuntimePermission(): Boolean = NotificationPermissions.needsRuntimePermission(appContext)
}
