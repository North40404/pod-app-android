package com.pod.app.platform

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 进程内「应用是否可见」跟踪（`ActivityLifecycleCallbacks` started 计数）。
 *
 * - `onActivityStarted` +1 / `onActivityStopped` -1；计数 > 0 视为应用可见；
 * - 多 Activity / 权限对话框 / 系统设置返回都能正确计数；
 * - 由 [com.pod.app.MainActivity] 在 `onCreate` 调 [register] 注册一次（幂等）；
 * - 通知协调器在「应用可见且正在查看该会话」时抑制通知；其它可见 Tab / 后台都通知。
 *
 * 注意：这是进程存活视角的近似（锁屏/系统杀进程/多窗口不保证与桌面 `document.hidden` 完全一致）；
 * 1.0 通知本身也只在进程存活时可靠。
 */
object AppVisibility : Application.ActivityLifecycleCallbacks {

    private val startedCount = AtomicInteger(0)
    private val registered = AtomicBoolean(false)

    private val _visible = MutableStateFlow(false)

    /** 响应式快照：是否有 Activity 处于 started 状态。 */
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    /** 同步读取当前是否可见（通知协调器每次事件时读取）。 */
    fun isVisible(): Boolean = _visible.value

    /** 注册 Activity 生命周期回调；重复调用无副作用（只注册一次）。 */
    fun register(application: Application) {
        if (!registered.compareAndSet(false, true)) return
        application.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityStarted(activity: Activity) {
        startedCount.incrementAndGet()
        _visible.value = true
    }

    override fun onActivityStopped(activity: Activity) {
        val remaining = startedCount.updateAndGet { current -> if (current > 0) current - 1 else 0 }
        _visible.value = remaining > 0
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit
}
