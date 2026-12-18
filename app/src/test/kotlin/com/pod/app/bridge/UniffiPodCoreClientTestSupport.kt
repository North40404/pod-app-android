package com.pod.app.bridge

import com.pod.core.FfiKeyStore
import com.pod.core.FfiSecretNamespace
import com.pod.core.FfiSecretStore
import java.util.concurrent.CopyOnWriteArrayList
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
    // Backfill 测试默认用短退避（生产默认 500ms/1s，见 UniffiPodCoreClient 构造参数）。
    backfillLimit: UInt = 100u,
    backfillMaxRounds: Int = 10,
    backfillMaxAttempts: Int = 3,
    backfillRetryDelaysMs: List<Long> = listOf(5L, 10L),
    val clock: () -> Long = { System.currentTimeMillis() },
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
        dispatcher = Dispatchers.Default,
        pollIdleDelayMs = pollIdleDelayMs,
        pollMaxIdleDelayMs = pollMaxIdleDelayMs,
        pollIdleBackoffMaxMs = pollIdleBackoffMaxMs,
        pollErrorDelayMs = pollErrorDelayMs,
        refreshThrottleMs = refreshThrottleMs,
        refreshErrorThrottleMs = refreshErrorThrottleMs,
        backfillLimit = backfillLimit,
        backfillMaxRounds = backfillMaxRounds,
        backfillMaxAttempts = backfillMaxAttempts,
        backfillRetryDelaysMs = backfillRetryDelaysMs,
        clock = clock,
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
