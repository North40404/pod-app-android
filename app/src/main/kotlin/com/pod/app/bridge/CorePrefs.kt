package com.pod.app.bridge

/**
 * 真实客户端的最小本地启动状态（非机密；对齐 ffi-contract §2.6/§6.7、DECISIONS D11）。
 *
 * 只持久化两项：
 * - [serverBaseUrl]：上次成功配置/认证的服务端地址（规范化后、无尾斜杠；`""` = 未设置）；
 * - [autoLoginAllowed]：冷启动是否允许自动登录（默认 `true`；`logout`/`wipe`/`AuthRequired`/
 *   换服/`DeviceNotRegistered` 时置 `false`；认证成功置 `true`）。
 *
 * 不存 token / 恢复种子 / 密码 / 设备密钥。Android 实现见 `platform.AndroidCorePrefs`
 * （`SharedPreferences("pod_core")`，key `server_base_url` / `auto_login_allowed`）。
 */
interface CorePrefs {
    var serverBaseUrl: String

    var autoLoginAllowed: Boolean
}

/** 内存实现：JVM 单测/预览用；语义与 Android 实现一致。 */
class MemoryCorePrefs(
    serverBaseUrl: String = "",
    autoLoginAllowed: Boolean = true,
) : CorePrefs {
    @Volatile
    override var serverBaseUrl: String = serverBaseUrl

    @Volatile
    override var autoLoginAllowed: Boolean = autoLoginAllowed
}
