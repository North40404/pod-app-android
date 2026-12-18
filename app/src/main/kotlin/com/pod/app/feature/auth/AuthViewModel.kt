package com.pod.app.feature.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.pod.app.bridge.PodCoreClient
import com.pod.app.platform.AppPrefs
import com.pod.app.platform.InMemoryAppPrefs
import kotlinx.coroutines.flow.StateFlow

/**
 * 登录前流程的 ViewModel：把 [AuthController] 挂到 `viewModelScope`，让轮询/命令在配置变更后存活。
 *
 * 业务逻辑全部在 [AuthController]（可注入 `CoroutineScope` + `PodCoreClient` + `AppPrefs`，JVM 单测
 * 直接用它），这里只做生命周期收尾，避免把 Compose 与 coroutine 测试库耦合在一起。
 */
class AuthViewModel(
    core: PodCoreClient,
    appPrefs: AppPrefs = InMemoryAppPrefs(),
    enrollmentPollIntervalMs: Long = AuthController.DEFAULT_ENROLLMENT_POLL_INTERVAL_MS,
) : ViewModel() {

    /** 业务逻辑与状态（页面只读 [state]、通过 [controller] 的公开方法发事件）。 */
    val controller: AuthController = AuthController(
        core = core,
        scope = viewModelScope,
        enrollmentPollIntervalMs = enrollmentPollIntervalMs,
        appPrefs = appPrefs,
    )

    /** 登录前流程状态快照。 */
    val state: StateFlow<AuthUiState> = controller.state

    override fun onCleared() {
        controller.close()
    }

    /**
     * 手工 DI 用的工厂：不引入 Hilt，直接注入进程级 [PodCoreClient] 与 App 级偏好（设备名缓存）。
     */
    class Factory(
        private val core: PodCoreClient,
        private val appPrefs: AppPrefs = InMemoryAppPrefs(),
    ) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(AuthViewModel::class.java)) {
                "AuthViewModel.Factory 不支持 ${modelClass.name}"
            }
            @Suppress("UNCHECKED_CAST")
            return AuthViewModel(core, appPrefs) as T
        }
    }
}
