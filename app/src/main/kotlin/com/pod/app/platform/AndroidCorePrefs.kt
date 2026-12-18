package com.pod.app.platform

import android.content.Context
import com.pod.app.bridge.CorePrefs
import com.pod.app.bridge.normalizeServerUrl

/**
 * `CorePrefs` 的 Android 实现：`SharedPreferences("pod_core")`（明文、非机密；ffi-contract §2.6/R7）。
 *
 * key：`server_base_url`（默认 `""`）、`auto_login_allowed`（默认 `true`）。
 * 使用 `commit()` 而非 `apply()`：这两项决定冷启动是否自动登录/连哪个服务器，认证/登出/切服后
 * 立即落盘，避免进程被杀时丢 `server_base_url` 导致下次无法自动登录（调用线程为 `Dispatchers.Default`，
 * 低频、非主线程）。
 */
class AndroidCorePrefs(context: Context) : CorePrefs {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override var serverBaseUrl: String
        get() = prefs.getString(KEY_SERVER_BASE_URL, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_SERVER_BASE_URL, normalizeServerUrl(value)).commit()
        }

    override var autoLoginAllowed: Boolean
        get() = prefs.getBoolean(KEY_AUTO_LOGIN_ALLOWED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_LOGIN_ALLOWED, value).commit()
        }

    companion object {
        const val PREFS_NAME = "pod_core"
        const val KEY_SERVER_BASE_URL = "server_base_url"
        const val KEY_AUTO_LOGIN_ALLOWED = "auto_login_allowed"
    }
}
