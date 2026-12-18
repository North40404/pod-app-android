package com.pod.app.bridge

/**
 * 手工依赖容器：1.0 不引入 Hilt，进程级单例由 `PodApplication` 持有。
 */
interface AppContainer {

    /**
     * 进程级 core 客户端。
     *
     * 页面/ViewModel 只依赖本属性（以及 [PodCoreClient] 接口），**不要**直接 new 具体实现；
     * 默认容器在 FFI 接入前返回 [FakePodCoreClient]（仅开发/预览），接入后替换实现即可，
     * UI 代码无需改动。单元测试可传入自己的 [PodCoreClient]/[FakePodCoreClient]。
     */
    val podCore: PodCoreClient
}
