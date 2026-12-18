package com.pod.app.feature.notifications

import com.pod.app.R
import com.pod.app.bridge.AccountInfo
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.SessionState
import com.pod.app.platform.InMemoryAppPrefs
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.resolveForTest
import com.pod.app.ui.text.uiText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 根级提示归约单测（EX-1 AuthRequired 提示 / EX-3 服务器已切换提示）。 */
class RootNoticesTest {

    private val loggedOut = SessionState.LoggedOut
    private val authenticated = SessionState.Authenticated(
        account = AccountInfo(accountId = "acc0000000001", nickname = "本机用户"),
        deviceId = "d1",
    )

    private val reasonMapper: (String) -> UiMessage = { reason -> UiMessage.Raw("原因:$reason") }

    @Test
    fun `authRequired maps reason and wraps with shell_auth_notice`() {
        val notice = assertNotNull(
            RootNoticePolicy.reduceAuthNotice(null, CoreEvent.AuthRequired("device_revoked"), reasonMapper),
        )
        assertTrue(notice.isError)
        assertEquals("登录状态已失效：原因:device_revoked", notice.message.resolveForTest())
        assertEquals(
            uiText(R.string.shell_auth_notice, UiMessage.Raw("原因:device_revoked")).resolveForTest(),
            notice.message.resolveForTest(),
        )
    }

    @Test
    fun `authenticated clears previous notice while loggedOut and other events keep it`() {
        val current = RootNotice(message = uiText(R.string.shell_server_switched_notice), isError = false)

        // 重新认证成功：清空旧提示。
        assertNull(
            RootNoticePolicy.reduceAuthNotice(
                current,
                CoreEvent.SessionStateChanged(authenticated),
                reasonMapper,
            ),
        )
        // 登出事件不清除（AuthRequired 通常先于 LoggedOut 到达，提示要继续显示）。
        assertEquals(
            current,
            RootNoticePolicy.reduceAuthNotice(
                current,
                CoreEvent.SessionStateChanged(loggedOut),
                reasonMapper,
            ),
        )
        // 无关事件保持当前提示。
        assertEquals(
            current,
            RootNoticePolicy.reduceAuthNotice(
                current,
                CoreEvent.ConnectionChanged(com.pod.app.bridge.ConnectionPhase.ONLINE),
                reasonMapper,
            ),
        )
        // 新的 AuthRequired 覆盖旧提示。
        val newNotice = assertNotNull(
            RootNoticePolicy.reduceAuthNotice(
                current,
                CoreEvent.AuthRequired("token_rejected"),
                reasonMapper,
            ),
        )
        assertTrue(newNotice.isError)
        assertEquals("登录状态已失效：原因:token_rejected", newNotice.message.resolveForTest())
    }

    @Test
    fun `server switched notice is consumed once only when logged out`() {
        val prefs = InMemoryAppPrefs(serverSwitchedNotice = true)

        // 仍在认证态：不消费、不展示（标记保留给 LoggedOut 时用）。
        assertNull(RootNoticePolicy.consumeServerSwitchedNotice(authenticated, prefs))

        val notice = assertNotNull(RootNoticePolicy.consumeServerSwitchedNotice(loggedOut, prefs))
        assertFalse(notice.isError, "服务器切换提示是信息类，不是错误")
        assertEquals(
            uiText(R.string.shell_server_switched_notice).resolveForTest(),
            notice.message.resolveForTest(),
        )
        assertNull(RootNoticePolicy.consumeServerSwitchedNotice(loggedOut, prefs), "一次性标记消费后不再展示")

        // 没有标记时返回 null。
        assertNull(RootNoticePolicy.consumeServerSwitchedNotice(loggedOut, InMemoryAppPrefs()))
    }
}
