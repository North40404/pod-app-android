package com.pod.app.feature.conversations

import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.FakePodCoreConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/**
 * 会话/聊天 ViewModel 单测的公共脚手架。
 *
 * 为什么用 `Dispatchers.Unconfined`：工程只声明了 `kotlin("test")` + `junit`，没有
 * `kotlinx-coroutines-test`（不能改 Gradle）。Unconfined + Fake 的零延迟让
 * 「订阅事件 → 命令 → 事件回调」在同一调用栈内同步完成，测试无需虚拟时间。
 */
internal fun testScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

/** 创建并启动 Fake core（`start()` 是查询命令的前置条件）。 */
internal suspend fun startedClient(
    config: FakePodCoreConfig = FakePodCoreConfig(),
): FakePodCoreClient {
    val client = FakePodCoreClient(config)
    client.start()
    return client
}

/** 轮询等待聊天状态满足条件（用于「发送结算有延迟」的用例，避免固定 sleep 抖动）。 */
internal suspend fun awaitChatState(
    viewModel: ChatViewModel,
    timeoutMs: Long = 3_000L,
    predicate: (ChatUiState) -> Boolean,
): ChatUiState = withTimeout(timeoutMs) {
    viewModel.state.first(predicate)
}
