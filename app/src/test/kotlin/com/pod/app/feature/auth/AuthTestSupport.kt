package com.pod.app.feature.auth

import com.pod.app.bridge.AccountInfo
import com.pod.app.bridge.AuthSession
import com.pod.app.bridge.DeviceInfo
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.FakePodCoreConfig
import com.pod.app.bridge.LoginResult
import com.pod.app.bridge.NewDeviceEnrollment
import com.pod.app.bridge.NewDeviceEnrollmentState
import com.pod.app.bridge.PodCoreClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlin.test.fail

/**
 * 登录 UI 单测的共享工具。
 *
 * 不新增依赖：用 `runBlocking` + `Dispatchers.Unconfined` 驱动 [AuthController]，
 * 新设备入网的轮询间隔注入成 1–2ms，用 [awaitUntil] 等待状态落定。
 *
 * M4 §0.2 起「新设备入网」没有独立填表入口：测试里用 [deviceNotRegisteredStub]（登录返回
 * `DeviceNotRegistered`）触发「登录 → 自动 `beginNewDeviceEnrollment` → 等待批准」流程。
 * M4 设备名规则起认证表单不再有 deviceName 字段；三页设备名由 `AppPrefs.deviceName` 只读展示。
 */

/** 单测固定服务器地址（**不是**产品默认值；产品里服务器地址默认为空）。 */
internal const val TEST_SERVER_URL: String = "https://pod.test.example"

/** Fake 种子账号（`acc0000000001`）。 */
internal const val TEST_ACCOUNT_ID: String = "acc0000000001"

/** Fake 的 26 位假恢复种子（仅 Fake 使用；真实种子由 core 生成）。 */
internal const val TEST_RECOVERY_SEED: String = "ABCDEFGHJKMNPQRSTVWXYZ0123"

/** 未登录的 Fake（`startAuthenticated = false`，命令零延迟，保证确定性）。 */
internal fun loggedOutFake(
    autoResolveEnrollmentPolls: Int = 2,
    enrollmentOutcome: String = NewDeviceEnrollmentState.APPROVED,
): FakePodCoreClient = FakePodCoreClient(
    FakePodCoreConfig(
        commandDelayMs = 0L,
        sendSettleDelayMs = 0L,
        startAuthenticated = false,
        autoResolveEnrollmentPolls = autoResolveEnrollmentPolls,
        enrollmentOutcome = enrollmentOutcome,
    ),
)

/** Unconfined 作用域：命令返回时状态已同步落定，便于在 `runBlocking` 里断言。 */
internal fun authTestScope(): CoroutineScope = CoroutineScope(Dispatchers.Unconfined + Job())

/** 轮询等待条件成立（轮询协程在别的线程推进 StateFlow）。 */
internal suspend fun awaitUntil(
    description: String,
    timeoutMs: Long = 3_000L,
    condition: () -> Boolean,
) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!condition()) {
        if (System.currentTimeMillis() > deadline) {
            fail("等待超时（${timeoutMs}ms）：$description")
        }
        delay(2L)
    }
}

/** 填好登录表单（服务器地址默认用 [TEST_SERVER_URL]；设备名不在表单里）。 */
internal fun AuthController.fillLoginForm(serverUrl: String = TEST_SERVER_URL) {
    editServerUrl(serverUrl)
    editAccountId(TEST_ACCOUNT_ID)
    editLoginPassword("fake-password")
}

/** 单测用登录会话（`complete` 成功路径的桩返回值；不含恢复种子）。 */
internal fun testAuthSession(deviceId: String = "d100"): AuthSession = AuthSession(
    account = AccountInfo(TEST_ACCOUNT_ID, "本机用户"),
    deviceId = deviceId,
)

/**
 * 最小桩：[PodCoreClient] 用 Kotlin 接口委托给 Fake，只覆盖需要注入结果的方法
 * （`DeviceNotRegistered`、`recover` 失败、`devices()` 刷新缓存等 Fake 不方便直接造的场景）。
 */
internal class StubPodCoreClient(
    private val delegate: PodCoreClient,
    private val registerOverride: (
        suspend (
            password: String,
            nickname: String?,
            inviteCode: String?,
        ) -> AuthSession
    )? = null,
    private val loginOverride: (
        suspend (accountId: String, password: String) -> LoginResult
    )? = null,
    private val recoverOverride: (
        suspend (recoverySeed: String, newPassword: String) -> AuthSession
    )? = null,
    private val pollEnrollmentOverride: (
        suspend (requestId: String) -> NewDeviceEnrollment
    )? = null,
    private val completeEnrollmentOverride: (
        suspend (requestId: String) -> AuthSession
    )? = null,
    private val cancelEnrollmentOverride: (suspend (requestId: String) -> Unit)? = null,
    private val wipeOverride: (suspend () -> Unit)? = null,
    private val devicesOverride: (suspend () -> List<DeviceInfo>)? = null,
) : PodCoreClient by delegate {

    override suspend fun register(
        password: String,
        nickname: String?,
        inviteCode: String?,
    ): AuthSession = registerOverride?.invoke(password, nickname, inviteCode)
        ?: delegate.register(password, nickname, inviteCode)

    override suspend fun login(
        accountId: String,
        password: String,
    ): LoginResult = loginOverride?.invoke(accountId, password)
        ?: delegate.login(accountId, password)

    override suspend fun recover(
        recoverySeed: String,
        newPassword: String,
    ): AuthSession = recoverOverride?.invoke(recoverySeed, newPassword)
        ?: delegate.recover(recoverySeed, newPassword)

    override suspend fun cancelNewDeviceEnrollment(requestId: String) {
        cancelEnrollmentOverride?.invoke(requestId)
            ?: delegate.cancelNewDeviceEnrollment(requestId)
    }

    override suspend fun pollNewDeviceEnrollment(requestId: String): NewDeviceEnrollment =
        pollEnrollmentOverride?.invoke(requestId)
            ?: delegate.pollNewDeviceEnrollment(requestId)

    override suspend fun completeNewDeviceEnrollment(requestId: String): AuthSession =
        completeEnrollmentOverride?.invoke(requestId)
            ?: delegate.completeNewDeviceEnrollment(requestId)

    override suspend fun wipe() {
        wipeOverride?.invoke() ?: delegate.wipe()
    }

    override suspend fun devices(): List<DeviceInfo> =
        devicesOverride?.invoke() ?: delegate.devices()
}

/**
 * 登录返回 `LoginResult.DeviceNotRegistered` 的桩（M4 §0.2 自动入网入口）：
 * `login()` 会自动调用 `beginNewDeviceEnrollment(accountId, password)`（委托 [delegate] 的 Fake）
 * 并进入等待老设备批准页；其余方法仍走 [delegate]。
 */
internal fun deviceNotRegisteredStub(
    delegate: PodCoreClient,
    pollEnrollmentOverride: (suspend (requestId: String) -> NewDeviceEnrollment)? = null,
    completeEnrollmentOverride: (suspend (requestId: String) -> AuthSession)? = null,
    cancelEnrollmentOverride: (suspend (requestId: String) -> Unit)? = null,
): StubPodCoreClient = StubPodCoreClient(
    delegate = delegate,
    loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
    pollEnrollmentOverride = pollEnrollmentOverride,
    completeEnrollmentOverride = completeEnrollmentOverride,
    cancelEnrollmentOverride = cancelEnrollmentOverride,
)
