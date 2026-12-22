package com.pod.app.bridge

import com.pod.core.FfiKeyStore
import com.pod.core.FfiSecretNamespace
import com.pod.core.FfiSecretStore
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** 记录 [PodCoreClient.events]（线程安全；`Unconfined` 收集器会随 emit 同步追加）。 */
internal class EventLog(client: PodCoreClient) {
    val events = CopyOnWriteArrayList<CoreEvent>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val job: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        client.events.collect { events += it }
    }

    fun clear() {
        events.clear()
    }

    fun close() {
        job.cancel()
        scope.cancel()
    }
}

/** 自旋等待条件（真实定时器，避免新增 `kotlinx-coroutines-test` 依赖）。 */
internal suspend fun awaitUntil(
    timeoutMs: Long = 3_000L,
    description: String = "condition",
    condition: () -> Boolean,
) {
    try {
        withTimeout(timeoutMs) {
            while (!condition()) {
                delay(5L)
            }
        }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("timed out waiting for $description")
    }
}

/** 测试用最小 Keystore（客户端单测不碰真实存储；回调由 FakeFfiGateway 触发）。 */
internal class DummyFfiStores : FfiKeyStore, FfiSecretStore {
    override fun load(keyId: String): ByteArray? = null
    override fun save(keyId: String, record: ByteArray) = Unit
    override fun delete(keyId: String): Boolean = false
    override fun get(namespace: FfiSecretNamespace, name: String): ByteArray? = null
    override fun put(namespace: FfiSecretNamespace, name: String, value: ByteArray) = Unit
    override fun delete(namespace: FfiSecretNamespace, name: String): Boolean = false
}

/**
 * `UniffiPodCoreClient` 测试夹具：真实定时器、短轮询间隔/短刷新节流，便于用 `awaitUntil` 断言。
 */
internal class ClientHarness(
    val gateway: FakeFfiGateway = FakeFfiGateway(),
    val prefs: MemoryCorePrefs = MemoryCorePrefs(),
    val dataDir: String = "/tmp/pod-client-test",
    pollIdleDelayMs: Long = 2L,
    pollMaxIdleDelayMs: Long = 2L,
    // 默认与 pollMaxIdleDelayMs 相同 = 不开新增退避，保持既有测试节奏；退避测试显式调大。
    pollIdleBackoffMaxMs: Long = pollMaxIdleDelayMs,
    refreshThrottleMs: Long = 25L,
    refreshErrorThrottleMs: Long = 25L,
    pollErrorDelayMs: Long = 5L,
    val clock: () -> Long = { System.currentTimeMillis() },
    /** H1/FFI17 scheduler 单调时钟（测试推进 timer/wake；默认真实单调毫秒）。 */
    val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val handle get() = gateway.handle
    val stores = DummyFfiStores()

    @Volatile
    var clearAllCalls: Int = 0

    var clearAllFailure: Throwable? = null

    val client = UniffiPodCoreClient(
        gateway = gateway,
        keyStore = stores,
        secretStore = stores,
        prefs = prefs,
        dataDir = dataDir,
        identityCleaner = LocalIdentityCleaner {
            clearAllFailure?.let { throw it }
            clearAllCalls += 1
        },
        dispatcher = dispatcher,
        pollIdleDelayMs = pollIdleDelayMs,
        pollMaxIdleDelayMs = pollMaxIdleDelayMs,
        pollIdleBackoffMaxMs = pollIdleBackoffMaxMs,
        pollErrorDelayMs = pollErrorDelayMs,
        refreshThrottleMs = refreshThrottleMs,
        refreshErrorThrottleMs = refreshErrorThrottleMs,
        clock = clock,
        monotonicMs = monotonicMs,
    )

    val log = EventLog(client)

    suspend fun start(): ClientHarness {
        client.start()
        return this
    }

    fun close() {
        log.close()
    }
}

/** 取出事件类型的数量（测试辅助）。 */
internal inline fun <reified T : CoreEvent> EventLog.countOf(): Int = events.count { it is T }

internal inline fun <reified T : CoreEvent> EventLog.ofType(): List<T> = events.filterIsInstance<T>()

/** H1/FFI17 adapter 测试用脚本化 scheduler fake（next poll 队列 + report effects 队列；act 后才发布 poll）。 */
/** 脚本化 FFI17 fake：next 按队列返回 poll，report 按队列返回 effects。 */
internal class SyncSchedulerScript(private val h: ClientHarness) {
    val nextPolls = ConcurrentLinkedQueue<SyncSchedulerPoll>()
    val backfillEffects = ConcurrentLinkedQueue<List<SyncSchedulerEffect>>()
    val backfillErrorEffects = ConcurrentLinkedQueue<List<SyncSchedulerEffect>>()
    val warmEffects = ConcurrentLinkedQueue<List<SyncSchedulerEffect>>()
    val warmErrorEffects = ConcurrentLinkedQueue<List<SyncSchedulerEffect>>()
    @Volatile
    private var armed = false

    init {
        // 先不发布 next poll：测试把 action/effects/handler 全部装好后再 arm+wake，避免 worker 抢先 poll 半个脚本。
        h.handle.syncSchedulerNextHandler = {
            if (armed) nextPolls.poll() ?: SyncSchedulerPoll() else SyncSchedulerPoll()
        }
        h.handle.syncSchedulerReportBackfillHandler = { _, _, _ ->
            backfillEffects.poll() ?: emptyList()
        }
        h.handle.syncSchedulerReportBackfillErrorHandler = { _, _, _ ->
            backfillErrorEffects.poll() ?: emptyList()
        }
        h.handle.syncSchedulerReportWarmHandler = { _, _, _ ->
            warmEffects.poll() ?: emptyList()
        }
        h.handle.syncSchedulerReportWarmErrorHandler = { _, _, _ ->
            warmErrorEffects.poll() ?: emptyList()
        }
    }

    fun arm() {
        armed = true
    }

    fun backfillAction(
        jobId: Long,
        conversationId: String = "c1",
        afterSeq: Long = 1L,
        untilSeq: Long = 3L,
        limit: Int = 100,
        round: Int = 1,
        attempt: Int = 1,
    ) {
        nextPolls += SyncSchedulerPoll(
            action = SyncSchedulerAction(
                jobId = jobId,
                kind = SyncSchedulerKind.BACKFILL,
                conversationId = conversationId,
                afterSeq = afterSeq,
                untilSeq = untilSeq,
                limit = limit,
                round = round,
                attempt = attempt,
            ),
        )
    }

    fun warmAction(
        jobId: Long,
        conversationId: String = "c1",
        generation: Long = 7L,
    ) {
        nextPolls += SyncSchedulerPoll(
            action = SyncSchedulerAction(
                jobId = jobId,
                kind = SyncSchedulerKind.WARM_START,
                conversationId = conversationId,
                afterSeq = 0L,
                untilSeq = 0L,
                limit = 0,
                round = 0,
                attempt = 1,
                generation = generation,
            ),
        )
    }
}
