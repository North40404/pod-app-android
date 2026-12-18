package com.pod.app.platform

import android.content.Context
import android.util.Log
import com.pod.app.BuildConfig
import com.pod.app.bridge.AppContainer
import com.pod.app.bridge.BridgeLog
import com.pod.app.bridge.DefaultAppContainer
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.FakePodCoreConfig
import com.pod.app.bridge.UniffiFfiGateway
import com.pod.app.bridge.UniffiPodCoreClient
import java.io.File

/**
 * 容器组装工厂：按 `BuildConfig.CORE_BACKEND`（`fake`/`real`）选择 Fake 或真实客户端。
 *
 * 构建期开关（lead 已加 `app/build.gradle.kts`）：
 * - release 恒 `real`；
 * - M2 迭代期 debug 默认 `fake`（`-PpodCoreBackend=real` 可提前验证真实 core）；
 * - A+B+C 验收后由 lead 把 debug 默认切 `real`；
 * - 1.0 不提供设置页运行时切换（如需开发入口，仅 debug 隐藏开关，不进 release）。
 *
 * `real` 组装：
 * - `dataDir = filesDir`（root；core 自建 `accounts/`/`cache/`/`profile.db`）；
 * - `identityDir = filesDir/identity`（AndroidKeyStore 密文；`wipe` 由 `clearAll` 清）；
 * - `CorePrefs = AndroidCorePrefs`（`SharedPreferences("pod_core")`）；
 * - `AndroidKeyStore` 同时作为 `FfiKeyStore`/`FfiSecretStore`/`LocalIdentityCleaner`；
 * - `UniffiFfiGateway` → `com.pod.core.FfiCore.startWithStores`。
 *
 * **不**在 `onCreate` 启动 core（由根 Compose 的 `LaunchedEffect` 调 `start()`）；
 * 本工厂只做对象构造（轻量：不读 Keystore、不开库、不加载 native）。
 */
object AppContainerFactory {

    fun create(context: Context): AppContainer {
        val appContext = context.applicationContext
        return if (BuildConfig.CORE_BACKEND == "real") {
            createReal(appContext)
        } else {
            createFake()
        }
    }

    /** 开发/预览/UI 开发回归用 Fake（不联网、不落盘）。 */
    fun createFake(): AppContainer = DefaultAppContainer(
        FakePodCoreClient(
            FakePodCoreConfig.preview().copy(
                startAuthenticated = false,
                autoLoginSucceeds = false,
                commandDelayMs = 0L,
            ),
        ),
    )

    private fun createReal(context: Context): AppContainer {
        BridgeLog.writer = { message -> Log.w("PodBridge", message) }
        val filesDir = context.filesDir
        val prefs = AndroidCorePrefs(context)
        val keyStore = AndroidKeyStore(identityDir = File(filesDir, "identity"))
        val client = UniffiPodCoreClient(
            gateway = UniffiFfiGateway(),
            keyStore = keyStore,
            secretStore = keyStore,
            prefs = prefs,
            dataDir = filesDir.absolutePath,
            identityCleaner = keyStore,
        )
        return DefaultAppContainer(client)
    }
}
