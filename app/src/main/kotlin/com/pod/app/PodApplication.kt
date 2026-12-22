package com.pod.app

import android.app.Application
import com.pod.app.bridge.AppContainer
import com.pod.app.feature.attachments.outgoing.cleanupStaleStagingFiles
import com.pod.app.feature.attachments.outgoing.outgoingStagingDir
import com.pod.app.perf.PerfTrace
import com.pod.app.platform.AppContainerFactory
import java.io.File

/**
 * 进程入口：手工依赖容器在这里创建，生命周期与进程一致。
 *
 * M2 起由 `AppContainerFactory.create(this)` 按 `BuildConfig.CORE_BACKEND` 组装：
 * - `real` → `UniffiPodCoreClient`（经 `FfiCore.startWithStores` 注入 AndroidKeyStore/SecretStore）；
 * - `fake` → `FakePodCoreClient`（开发/预览/UI 开发回归；纯内存、不联网、不落盘）。
 *
 * **本类不在 `onCreate` 里启动 core**：`start()` / `autoLogin()` 由根 Compose
 * （`navigation.PodApp`）在首帧后的协程里执行一次，避免 Application 启动阶段阻塞主线程，
 * 也让启动失败可以通过可重试的错误页反馈给用户。
 *
 * M1 构建链探针 CoreAbiProbe 已在 M2 真机验证后按契约删除（M3 起不再写 core_abi.txt）。
 */
class PodApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainerFactory.create(this)
        // 附件发送 staging 残留清理（T6）：app 私有 cache/outgoing-upload 下 >24h 的 .part 在启动时后台删除；
        // 不恢复待发区（进程被杀即丢），未发送 pending 由服务端 TTL 回收。
        Thread({
            try {
                cleanupStaleStagingFiles(outgoingStagingDir(filesDir), System.currentTimeMillis())
            } catch (_: Exception) {
                // 启动清理 best-effort，不影响 app 启动。
            }
        }, "pod-outgoing-staging-cleanup").start()
        if (BuildConfig.DEBUG) {
            // 真机延迟探针只在 debug 构建落盘，便于 adb run-as 读取；release 不初始化。
            PerfTrace.init(File(filesDir, "perf.log"))
        }
    }
}
