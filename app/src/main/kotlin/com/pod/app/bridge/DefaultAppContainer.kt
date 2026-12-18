package com.pod.app.bridge

/**
 * 默认容器：**薄壳**，显式接收一个 [PodCoreClient]（M2 起不再在内部默认 `Fake`）。
 *
 * - 生产组装在 `com.pod.app.platform.AppContainerFactory`（按 `BuildConfig.CORE_BACKEND` 选择
 *   `UniffiPodCoreClient` 或 `FakePodCoreClient`），`PodApplication` 只调工厂；
 * - 单测/预览/UI 开发仍可 `DefaultAppContainer(FakePodCoreClient(...))` 或 `AppContainerFactory.createFake()`；
 * - UI/ViewModel 只依赖 [AppContainer.podCore]/[PodCoreClient]，不感知具体实现。
 */
class DefaultAppContainer(
    override val podCore: PodCoreClient,
) : AppContainer
