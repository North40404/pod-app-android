package com.pod.app.navigation

import com.pod.app.bridge.AccountInfo
import com.pod.app.bridge.AuthSession
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LoginResult
import com.pod.app.bridge.TransportKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * task-7：自动登录网络失败后的前台/网络恢复重试协调器。
 * 用纯 JVM + 注入 autoLogin，不依赖 Android 生命周期。
 */
class AutoLoginRecoveryControllerTest {
    private val authenticated = LoginResult.Authenticated(
        AuthSession(account = AccountInfo("acc0000000000", "测试用户"), deviceId = "d1"),
    )
    private val transport = CoreFailure.Transport(TransportKind.CONNECT, "offline", true)

    @Test
    fun foregroundVisibleRetriesTransientFailureAndSuccessStops() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var calls = 0
        val controller = AutoLoginRecoveryController(
            scope = scope,
            autoLogin = { calls += 1; authenticated },
            canAttempt = { true },
        )
        try {
            controller.recordFailure(transport)
            assertTrue(controller.state.value.retryable)
            assertTrue(controller.state.value.showRetry)

            controller.onForegroundVisible()

            assertEquals(1, calls)
            assertNull(controller.state.value.failure)
            assertFalse(controller.state.value.retrying)

            controller.onForegroundVisible()
            controller.onNetworkAvailable()
            controller.onManualRetry()
            assertEquals(1, calls, "成功后面向恢复信号不得再触发自动登录")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun networkAvailableRetriesTransientFailureAndSuccessStops() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var calls = 0
        val controller = AutoLoginRecoveryController(
            scope = scope,
            autoLogin = { calls += 1; authenticated },
            canAttempt = { true },
        )
        try {
            controller.recordFailure(transport)
            controller.onNetworkAvailable()
            assertEquals(1, calls)
            assertNull(controller.state.value.failure)
            controller.onNetworkAvailable()
            assertEquals(1, calls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun nonRetryableFailureIsNotRetriedByAnySignalOrManualRetry() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var calls = 0
        val authRequired = CoreFailure.AuthRequired("device_revoked")
        val controller = AutoLoginRecoveryController(
            scope = scope,
            autoLogin = { calls += 1; authenticated },
            canAttempt = { true },
        )
        try {
            controller.recordFailure(authRequired)
            assertFalse(controller.state.value.retryable)
            assertFalse(controller.state.value.showRetry)
            controller.onForegroundVisible()
            controller.onNetworkAvailable()
            controller.onManualRetry()
            assertEquals(0, calls)
            assertEquals(authRequired, controller.state.value.failure)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun manualRetryCallsTransientFailureAndSuccessStops() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var calls = 0
        val controller = AutoLoginRecoveryController(
            scope = scope,
            autoLogin = { calls += 1; authenticated },
            canAttempt = { true },
        )
        try {
            controller.recordFailure(transport)
            controller.onManualRetry()
            assertEquals(1, calls)
            assertNull(controller.state.value.failure)
            assertFalse(controller.state.value.retrying)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun concurrentSignalsShareOneInFlightRetry() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val controller = AutoLoginRecoveryController(
            scope = scope,
            autoLogin = {
                calls += 1
                gate.await()
                authenticated
            },
            canAttempt = { true },
        )
        try {
            controller.recordFailure(transport)
            controller.onForegroundVisible()
            assertTrue(controller.state.value.retrying)
            assertFalse(controller.state.value.showRetry, "in-flight 时手动重试按钮应禁用/隐藏")
            controller.onNetworkAvailable()
            controller.onManualRetry()
            controller.onForegroundVisible()
            assertEquals(1, calls, "in-flight 时不得并发重复调用 autoLogin")

            gate.complete(Unit)
            val done = withTimeout(2_000L) { controller.state.first { it.failure == null && !it.retrying } }
            assertNull(done.failure)
            assertEquals(1, calls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun nonAuthenticatedResultStopsRetryPendingInsteadOfRetryingForever() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var calls = 0
        val controller = AutoLoginRecoveryController(
            scope = scope,
            autoLogin = { calls += 1; LoginResult.DeviceNotRegistered },
            canAttempt = { true },
        )
        try {
            controller.recordFailure(transport)
            controller.onNetworkAvailable()
            assertEquals(1, calls)
            assertNull(controller.state.value.failure, "DeviceNotRegistered 不是可重试的临时网络失败，清 pending")
            controller.onNetworkAvailable()
            controller.onManualRetry()
            assertEquals(1, calls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedRetryUpdatesFailureAndAnotherSignalMayRetryAgainWithoutLooping() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var calls = 0
        val controller = AutoLoginRecoveryController(
            scope = scope,
            autoLogin = { calls += 1; throw com.pod.app.bridge.CoreException(transport) },
            canAttempt = { true },
        )
        try {
            controller.recordFailure(transport)
            controller.onForegroundVisible()
            assertEquals(1, calls)
            assertEquals(transport, controller.state.value.failure)
            assertFalse(controller.state.value.retrying)
            assertTrue(controller.state.value.showRetry)

            // 单次信号只触发一次；没有自旋/无限循环，下一信号才允许再试。
            assertEquals(1, calls)
            controller.onNetworkAvailable()
            assertEquals(2, calls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun canAttemptGateBlocksRetryAndDismissOnlyHidesNoticeNotRetryEligibility() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var canAttempt = false
        var calls = 0
        val controller = AutoLoginRecoveryController(
            scope = scope,
            autoLogin = { calls += 1; authenticated },
            canAttempt = { canAttempt },
        )
        try {
            controller.recordFailure(transport)
            controller.onForegroundVisible()
            assertEquals(0, calls)

            controller.dismissNotice()
            assertNull(controller.state.value.visibleFailure)
            assertTrue(controller.state.value.showRetry, "关闭提示只隐藏文案，仍保留临时失败的重试资格")

            canAttempt = true
            controller.onNetworkAvailable()
            assertEquals(1, calls)
            assertNull(controller.state.value.failure)
        } finally {
            scope.cancel()
        }
    }
}
