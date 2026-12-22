package com.pod.app.feature.notifications

import com.pod.app.R
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.SessionState
import com.pod.app.platform.AppPrefs
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText

/**
 * 根级一次性提示（`AuthGate` 顶部展示，可关闭）：
 * - [isError] = true：[CoreEvent.AuthRequired] 触发的「登录状态已失效：…」；
 * - [isError] = false：切换服务器成功回到登录页后的「服务器已切换，请重新登录；…」。
 */
data class RootNotice(
    val message: UiMessage,
    val isError: Boolean,
)

/**
 * 根级提示归约（纯函数，JVM 可测；`PodApp` 在事件收集与 `sessionState` 监听中调用）。
 *
 * 规则（EX-1 / EX-3）：
 * - `CoreEvent.AuthRequired(reason)` → 用注入的映射（生产 = `authMessage`）生成
 *   `shell_auth_notice`（嵌套参数）作为错误提示；**不复用** `shell_auto_login_failed`；
 * - `SessionStateChanged(Authenticated)` → 清空旧提示（重新登录成功后不残留）；
 * - 其它事件保持当前提示；
 * - 异址切换服务器的一次性标记：仅当 `LoggedOut` 且标记为真时消费并返回提示（信息类）。
 */
internal object RootNoticePolicy {

    fun reduceAuthNotice(
        current: RootNotice?,
        event: CoreEvent,
        mapAuth: (String) -> UiMessage,
    ): RootNotice? = when (event) {
        is CoreEvent.AuthRequired -> RootNotice(
            message = uiText(R.string.shell_auth_notice, mapAuth(event.reason)),
            isError = true,
        )

        is CoreEvent.SessionStateChanged -> {
            if (event.state is SessionState.Authenticated) null else current
        }

        // FFI19：本地 pin/mute 偏好变化不改根级一次性提示。
        is CoreEvent.ConversationPreferenceChanged -> current

        else -> current
    }

    /**
     * 登录页/根门禁要展示的「服务器已切换」提示：
     * 仅 `LoggedOut` 且 [AppPrefs] 标记为真时消费标记并返回；否则返回 null（不消费）。
     */
    fun consumeServerSwitchedNotice(session: SessionState, prefs: AppPrefs): RootNotice? {
        if (session !is SessionState.LoggedOut) return null
        if (!prefs.consumeServerSwitchedNotice()) return null
        return RootNotice(
            message = uiText(R.string.shell_server_switched_notice),
            isError = false,
        )
    }
}
