package com.pod.app.feature.notifications

import com.pod.app.bridge.SenderKind

/** 通知/深链的稳定常量（通知构建、MainActivity 读取、PodApp/MainShell 传递共用）。 */
object NotificationContract {
    /** 通知点击 Intent 的 extra：要打开的会话 id。 */
    const val EXTRA_OPEN_CONVERSATION_ID = "pod_open_conversation_id"

    /** 通知渠道 id（创建幂等；名称/描述走 `strings_notifications.xml`）。 */
    const val CHANNEL_ID = "pod_messages"

    /** 同会话通知共用固定 id（`tag = conversationId`），新消息原地更新同一条。 */
    const val NOTIFICATION_ID = 1

    /** 「发送测试通知」专用 tag/id。 */
    const val TEST_NOTIFICATION_TAG = "pod_test_notification"
    const val TEST_NOTIFICATION_ID = 2
}

/**
 * 一条本地通知的内容（纯数据，JVM 可测；Android 侧再包 `NotificationCompat`）。
 *
 * @property title 会话标题（优先）或发送者名/兜底。
 * @property body 正文摘要（单行截断）或 `[附件] 文件名` / 空正文兜底。
 * @property unreadCount 近似未读数（用于 `setNumber`/副标题；仅展示用途）。
 * @property whenMs 消息时间（毫秒；<=0 用当前时间）。
 */
data class NotificationContent(
    val title: String,
    val body: String,
    val unreadCount: Int = 0,
    val whenMs: Long = 0L,
)

/** 通知发送端口：生产 = `AndroidMessageNotifier`；JVM 单测 = 记录型 fake。 */
interface MessageNotifier {
    fun notify(conversationId: String, content: NotificationContent)

    /** 取消某会话的通知（已读/打开会话/清理）。 */
    fun cancel(conversationId: String)

    /** 取消全部通知（登出/AuthRequired/关闭通知开关/Shutdown）。 */
    fun cancelAll()
}

/** 「发送测试通知」端口（设置页用；生产由 `AndroidMessageNotifier` 实现）。 */
interface NotificationTester {
    /** 返回是否已投递（系统通知不可用时返回 false，不抛异常）。 */
    fun showTestNotification(): Boolean
}

/** 通知文案依赖（Android 侧读资源；JVM 单测用固定字符串 fake）。 */
interface NotificationCopy {
    /** 会话标题未知且发送者无名字时的兜底标题。 */
    fun fallbackTitle(): String

    /** 发送者无展示名时按类型兜底。 */
    fun senderFallback(kind: SenderKind): String

    /** 纯附件消息的正文摘要（`name` 可能为空；`count` 为附件数量）。 */
    fun attachmentSummary(name: String, count: Int): String

    /** 正文与附件都为空的兜底（正常消息不会出现）。 */
    fun emptyBody(): String

    /** Pod系统 会话/通知的固定标题（`Pod系统`，无空格；官方身份，不是「服务器」）。 */
    fun podSystemTitle(): String

    /** Pod系统 新设备请求待批准通知的正文（提示核对指纹）。 */
    fun podSystemDeviceRequestBody(): String
}

/**
 * 系统通知可用性端口（与 Android API 解耦，便于单测）：
 * - [isSystemEnabled]：系统层是否允许通知（API 33+ 运行时权限 + 通知总开关/渠道；API 26–32 用
 *   `NotificationManagerCompat.areNotificationsEnabled()`）；
 * - [needsRuntimePermission]：是否还需要 Android 13+ `POST_NOTIFICATIONS` 运行时权限。
 */
interface NotificationPermissionChecker {
    fun isSystemEnabled(): Boolean

    fun needsRuntimePermission(): Boolean
}

/** 默认/测试用：系统通知始终可用且无需运行时权限。 */
object AlwaysAllowedNotificationPermission : NotificationPermissionChecker {
    override fun isSystemEnabled(): Boolean = true

    override fun needsRuntimePermission(): Boolean = false
}
