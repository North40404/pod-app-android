package com.pod.app.platform

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * App 级本地偏好（**非账号数据、非机密**）：独立于 `pod_core`（[com.pod.app.bridge.CorePrefs]
 * 只保留 `server_base_url` / `auto_login_allowed` 两项）。
 *
 * 当前包含：
 * - [notificationsEnabled]：「消息通知」开关（默认 **true**；登出保留，`wipe` 不清）；
 * - [notificationPermissionAsked]：Android 13+ 是否已发起过一次运行时权限请求（只问一次）；
 * - [deviceName]：本机设备名的**本地显示缓存**（`null` = 未存 → 认证页显示平台默认名
 *   [ANDROID_DEFAULT_DEVICE_NAME]；`""` 是合法值 → 显示空）。权威在服务端：登录同步后用
 *   `core.devices()` 的当前设备名刷新；`wipe` 清空（`setDeviceName(null)`），`logout` 保留；
 * - [attachmentDownloadTreeUri]：用户选择的附件保存目录 SAF tree URI（`null` = 默认：图片→相册
 *   `Pictures/Pod`、非图片→`下载/Pod`）；App 级偏好，登出/wipe 不清；
 * - server-switched 一次性标记：异址切换服务器成功并回到登录页后，根路由展示一次
 *   「服务器已切换，请重新登录；如需其它账号请先清空本机数据」提示（EX-3）。
 *
 * 单测/预览用 [InMemoryAppPrefs]；生产用 `AndroidAppPrefs`（`SharedPreferences("pod_prefs")`）。
 */
interface AppPrefs {
    /** 通知开关的响应式快照（Coordinator / 设置页共同观察）。 */
    val notificationsEnabled: StateFlow<Boolean>

    fun setNotificationsEnabled(enabled: Boolean)

    /** Android 13+ 首次进主界面请求通知权限后置 true（持久化）。 */
    val notificationPermissionAsked: Boolean

    fun markNotificationPermissionAsked()

    /** 异址切换服务器成功后置位；根路由在 `LoggedOut` 时消费并展示一次提示。 */
    fun markServerSwitchedNotice()

    /** 切换失败时回滚一次性标记。 */
    fun clearServerSwitchedNotice()

    /** 消费一次性标记：返回 `true` 表示本次应展示；读取后立即清除。 */
    fun consumeServerSwitchedNotice(): Boolean

    /**
     * 本机设备名本地显示缓存（M4 设备名规则）。
     *
     * - `null`：本地**未存** → 认证页显示平台默认名 [ANDROID_DEFAULT_DEVICE_NAME]（`Pod移动端`）；
     * - `""`：本地存了空串（合法值）→ 认证页显示空；
     * - 其它：原样显示（含手动改成的值）。
     *
     * 仅用于本地只读展示（认证页/设置页），不是安全边界、不上传；权威在服务端。
     */
    val deviceName: StateFlow<String?>

    /** 写入本地设备名缓存；`null` = 清除（下次显示平台默认名）。`wipe` 时传 `null`。 */
    fun setDeviceName(name: String?)

    /**
     * 自定义下载位置（SAF tree URI 字符串）；`null` = 默认（图片相册 `Pictures/Pod`，其它文件
     * `下载/Pod`）。App 级偏好：登出/wipe 不清；无效 URI 的可用性由保存时的平台实现检查。
     */
    val attachmentDownloadTreeUri: StateFlow<String?>

    /** 写入自定义下载位置；`null` = 恢复默认。 */
    fun setAttachmentDownloadTreeUri(uri: String?)
}

/**
 * Android 平台默认设备名（`Pod移动端`，无空格；M4 设备名规则）。
 *
 * **仅作本地缓存未存时的显示兜底**；服务端/core 按平台分配的默认名也是这个值（桥接层负责），
 * 认证页实际展示统一读 [AppPrefs.deviceName]，取 `null` 时才回落到本常量。
 */
const val ANDROID_DEFAULT_DEVICE_NAME: String = "Pod移动端"

/** 内存实现：JVM 单测 / 预览用；语义与 Android 实现一致。 */
class InMemoryAppPrefs(
    notificationsEnabled: Boolean = true,
    notificationPermissionAsked: Boolean = false,
    serverSwitchedNotice: Boolean = false,
    deviceName: String? = null,
    attachmentDownloadTreeUri: String? = null,
) : AppPrefs {
    private val _notificationsEnabled = MutableStateFlow(notificationsEnabled)
    override val notificationsEnabled: StateFlow<Boolean> = _notificationsEnabled.asStateFlow()

    override fun setNotificationsEnabled(enabled: Boolean) {
        _notificationsEnabled.value = enabled
    }

    @Volatile
    override var notificationPermissionAsked: Boolean = notificationPermissionAsked
        private set

    override fun markNotificationPermissionAsked() {
        notificationPermissionAsked = true
    }

    @Volatile
    private var serverSwitched: Boolean = serverSwitchedNotice

    override fun markServerSwitchedNotice() {
        serverSwitched = true
    }

    override fun clearServerSwitchedNotice() {
        serverSwitched = false
    }

    override fun consumeServerSwitchedNotice(): Boolean {
        if (!serverSwitched) return false
        serverSwitched = false
        return true
    }

    private val _deviceName = MutableStateFlow(deviceName)

    override val deviceName: StateFlow<String?> = _deviceName.asStateFlow()

    override fun setDeviceName(name: String?) {
        _deviceName.value = name
    }

    private val _attachmentDownloadTreeUri = MutableStateFlow(attachmentDownloadTreeUri)

    override val attachmentDownloadTreeUri: StateFlow<String?> =
        _attachmentDownloadTreeUri.asStateFlow()

    override fun setAttachmentDownloadTreeUri(uri: String?) {
        _attachmentDownloadTreeUri.value = uri
    }
}

/**
 * Android 实现：`SharedPreferences("pod_prefs")`（明文、非机密；与 `pod_core` 分开）。
 *
 * 使用 `commit()`（低频、非高频路径）：通知开关/一次性标记需要立即落盘，避免进程被杀后丢状态。
 */
class AndroidAppPrefs(context: Context) : AppPrefs {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _notificationsEnabled =
        MutableStateFlow(prefs.getBoolean(KEY_NOTIFICATIONS_ENABLED, true))

    override val notificationsEnabled: StateFlow<Boolean> = _notificationsEnabled.asStateFlow()

    override fun setNotificationsEnabled(enabled: Boolean) {
        val changed = prefs.getBoolean(KEY_NOTIFICATIONS_ENABLED, true) != enabled
        if (changed) {
            prefs.edit().putBoolean(KEY_NOTIFICATIONS_ENABLED, enabled).commit()
        }
        _notificationsEnabled.value = enabled
    }

    override val notificationPermissionAsked: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, false)

    override fun markNotificationPermissionAsked() {
        prefs.edit().putBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, true).commit()
    }

    override fun markServerSwitchedNotice() {
        prefs.edit().putBoolean(KEY_SERVER_SWITCHED_NOTICE, true).commit()
    }

    override fun clearServerSwitchedNotice() {
        prefs.edit().putBoolean(KEY_SERVER_SWITCHED_NOTICE, false).commit()
    }

    override fun consumeServerSwitchedNotice(): Boolean {
        if (!prefs.getBoolean(KEY_SERVER_SWITCHED_NOTICE, false)) return false
        prefs.edit().putBoolean(KEY_SERVER_SWITCHED_NOTICE, false).commit()
        return true
    }

    // M4 设备名：`contains` 区分「未存」（null → 平台默认名）与「显式空串」（"" → 显示空）。
    private val _deviceName = MutableStateFlow(
        if (prefs.contains(KEY_DEVICE_NAME)) prefs.getString(KEY_DEVICE_NAME, "").orEmpty() else null,
    )

    override val deviceName: StateFlow<String?> = _deviceName.asStateFlow()

    override fun setDeviceName(name: String?) {
        if (name == null) {
            prefs.edit().remove(KEY_DEVICE_NAME).commit()
        } else {
            prefs.edit().putString(KEY_DEVICE_NAME, name).commit()
        }
        _deviceName.value = name
    }

    // 下载位置（SAF tree URI）：表里存字符串；null = 删除 key（默认按图片/非图片分类型保存）。
    private val _attachmentDownloadTreeUri = MutableStateFlow(
        prefs.getString(KEY_ATTACHMENT_DOWNLOAD_TREE_URI, null),
    )

    override val attachmentDownloadTreeUri: StateFlow<String?> =
        _attachmentDownloadTreeUri.asStateFlow()

    override fun setAttachmentDownloadTreeUri(uri: String?) {
        if (uri == null) {
            prefs.edit().remove(KEY_ATTACHMENT_DOWNLOAD_TREE_URI).commit()
        } else {
            prefs.edit().putString(KEY_ATTACHMENT_DOWNLOAD_TREE_URI, uri).commit()
        }
        _attachmentDownloadTreeUri.value = uri
    }

    companion object {
        const val PREFS_NAME = "pod_prefs"
        const val KEY_NOTIFICATIONS_ENABLED = "notifications_enabled"
        const val KEY_NOTIFICATION_PERMISSION_ASKED = "notification_permission_asked"
        const val KEY_SERVER_SWITCHED_NOTICE = "server_switched_notice"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_ATTACHMENT_DOWNLOAD_TREE_URI = "attachment_download_tree_uri"
    }
}
