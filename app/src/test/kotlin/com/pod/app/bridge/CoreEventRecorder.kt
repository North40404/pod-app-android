package com.pod.app.bridge

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * JVM 单测用的事件记录器（仅测试源集）。
 *
 * 用 `Dispatchers.Unconfined` + `CoroutineStart.UNDISPATCHED` 让订阅在构造时同步注册，
 * 且 Fake 的 `emit` 会在命令调用线程内同步恢复收集器——因此 `client.sendText(...)`
 * 返回时事件已经按序进入 [events]，无需 `kotlinx-coroutines-test`。
 */
internal class CoreEventRecorder(client: PodCoreClient) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    val events: MutableList<CoreEvent> = mutableListOf()

    private val job: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        client.events.collect { event -> events += event }
    }

    fun clear() {
        events.clear()
    }

    fun close() {
        job.cancel()
        scope.cancel()
    }
}

/** 便捷过滤（测试断言用）。 */
internal inline fun <reified T : CoreEvent> List<CoreEvent>.ofType(): List<T> =
    filterIsInstance<T>()
