package com.pod.app.feature.auth

import com.pod.app.bridge.CoreException
import com.pod.app.bridge.PodCoreClient
import com.pod.app.platform.ANDROID_DEFAULT_DEVICE_NAME
import com.pod.app.platform.AppPrefs
import kotlin.coroutines.cancellation.CancellationException

/**
 * 认证页（登录 / 注册 / 找回）设备名的只读显示值（M4 设备名规则）。
 *
 * - 本地缓存 `null`（未存）→ Android 平台默认名 [ANDROID_DEFAULT_DEVICE_NAME]（`Pod移动端`）；
 * - 本地已存值（**包括手动改成空串 `""`**）→ 原样显示（`""` 就显示空）。
 *
 * 只看本地缓存 [AppPrefs.deviceName]：不按 trusted/untrusted 分支、不校验、不上传；
 * 权威在服务端，每次登录同步时用服务端当前设备名刷新缓存。认证页不可编辑。
 */
internal fun resolveAuthDeviceName(cachedDeviceName: String?): String =
    cachedDeviceName ?: ANDROID_DEFAULT_DEVICE_NAME

/**
 * 登录同步刷新本地设备名缓存（M4 设备名规则）：`core.devices()` → 当前设备（`current == true`）
 * 的 `name` → `appPrefs.setDeviceName(name)`。
 *
 * - **异步、失败忽略**：不抛异常、不阻塞登录、不展示错误；失败时本地缓存保留旧值/默认名；
 * - 没有 `current == true` 的设备、或服务端名称为空白时不覆盖缓存；
 * - 由根路由在每次「进入 Authenticated」（密码登录 / 自动登录 / 注册 / 找回 / 新设备完成）后
 *   只调用一次（见 `navigation/PodApp` 的会话同步 effect）。
 */
internal suspend fun syncDeviceNameCache(core: PodCoreClient, appPrefs: AppPrefs) {
    val currentDeviceName = try {
        core.devices().firstOrNull { it.current }?.name
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: CoreException) {
        // 失败忽略：缓存刷新只是显示同步，不能影响已完成的登录。
        return
    } catch (error: Exception) {
        // 兜底：损坏的 core 实现 / 映射异常同样不阻塞登录（best-effort）。
        return
    }
    if (!currentDeviceName.isNullOrBlank()) {
        appPrefs.setDeviceName(currentDeviceName)
    }
}
