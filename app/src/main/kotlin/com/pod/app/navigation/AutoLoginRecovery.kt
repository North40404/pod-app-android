package com.pod.app.navigation

import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LoginResult
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 一次启动自动登录失败后的恢复状态。
 *
 * - [failure]：最近一次 autoLogin 的 CoreException.failure；成功后清空。
 * - [retrying]：有一次由可见/网络/手动触发的 autoLogin 正在进行（in-flight 去重）。
 * - [noticeDismissed]：用户点过「知道了」只隐藏提示，不剥夺网络/前台恢复时的重试资格。
 */
internal data class AutoLoginRecoveryState(
    val failure: CoreFailure? = null,
    val retrying: Boolean = false,
    val noticeDismissed: Boolean = false,
) {
    /** 仅 `CoreFailure.retryable` 的失败才允许自动/手动重试；AuthRequired/Local(CRYPTO) 等为 false。 */
    val retryable: Boolean get() = failure?.retryable == true

    val showRetry: Boolean get() = retryable && !retrying

    /** 仍需要显示给用户的失败；被「知道了」隐藏时为 null。 */
    val visibleFailure: CoreFailure? get() = failure.takeUnless { noticeDismissed }
}

/**
 * 自动登录网络失败后的**事件驱动**重试协调器（task-7）。
 *
 * 只在以下条件全部成立时调用 [autoLogin]：
 * - 最近一次 autoLogin 失败仍可重试（CoreFailure.retryable）；
 * - 调用方门禁允许（生产：bootPhase Ready + sessionState LoggedOut）；
 * - 没有已在进行的一次重试（in-flight 去重）。
 *
 * 可见性/网络恢复/手动重试只是触发信号；每次触发最多一次，不自旋、不无限循环。
 * 成功后清空失败态，后续信号不再调用；非 retryable 失败完全不会重试。
 *
 * 只在主线程（Compose UI 调度器）调用触发方法。
 */
internal class AutoLoginRecoveryController(
    private val scope: CoroutineScope,
    private val autoLogin: suspend () -> LoginResult,
    private val canAttempt: () -> Boolean,
) {
    private val _state = MutableStateFlow(AutoLoginRecoveryState())
    val state: StateFlow<AutoLoginRecoveryState> = _state.asStateFlow()

    private var retryInFlight = false

    /** 初始启动的 autoLogin 抛异常时记录；不会自动立刻重试（等生命周期/网络信号或手动点击）。 */
    fun recordFailure(failure: CoreFailure) {
        if (retryInFlight) return
        _state.value = AutoLoginRecoveryState(failure = failure)
    }

    fun onForegroundVisible() { retryIfEligible() }

    fun onNetworkAvailable() { retryIfEligible() }

    fun onManualRetry() { retryIfEligible() }

    /** 「知道了」只隐藏提示；后续可见/网络信号仍可重试，成功或非 retryable 由状态自然处理。 */
    fun dismissNotice() {
        _state.update { state ->
            if (state.failure == null) state else state.copy(noticeDismissed = true)
        }
    }

    /** 进入 Authenticated 后调用：清掉旧提示与失败态，成功即停止后续重试。 */
    fun clear() {
        _state.value = AutoLoginRecoveryState()
    }

    private fun retryIfEligible() {
        val current = _state.value
        val failure = current.failure ?: return
        if (retryInFlight || !failure.retryable || !canAttempt()) return
        retryInFlight = true
        _state.update { it.copy(retrying = true) }
        scope.launch {
            try {
                // 成功路径由 sessionState 切主界面；这里清空失败状态并停止后续信号触发。
                // DeviceNotRegistered/PendingApproval 不是可自动重试的临时失败，也清掉 pending。
                autoLogin()
                _state.value = AutoLoginRecoveryState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: CoreException) {
                _state.update { state ->
                    // 如果期间已成功登录/显式 clear，不要把旧失败写回来。
                    if (state.failure == null) state else state.copy(
                        failure = e.failure,
                        noticeDismissed = false,
                    )
                }
            } catch (_: Throwable) {
                _state.update { state ->
                    if (state.failure == null) state else state.copy(
                        failure = CoreFailure.Internal("auto-login-retry"),
                        noticeDismissed = false,
                    )
                }
            } finally {
                retryInFlight = false
                _state.update { state ->
                    if (state.failure == null) state else state.copy(retrying = false)
                }
            }
        }
    }
}
