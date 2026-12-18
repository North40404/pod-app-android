package com.pod.app.feature.auth

import com.pod.app.bridge.SessionState
import com.pod.app.navigation.shouldKeepAuthFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * P0 恢复种子门禁（`tmp/pod-app-android/m2/DECISIONS.md` P0；client-contract §5.2-4 / §5.3-1）。
 *
 * 根路由 `PodApp` 用 [shouldKeepAuthFlow] 决定「继续渲染 AuthFlow」还是「切 MainShell」。
 * 这里用真实 `AuthController` + Fake 驱动注册 / 找回 / 登录，验证 hold 覆盖两段：
 * 1. `recoverySeedPrompt != null`（种子弹窗未确认）；
 * 2. `authenticated != null`（一次性结果已产生、尚未被 `AuthFlow` 交接，保证 `onAuthenticated` 触发）。
 */
class AuthRecoveryGateTest {

    @Test
    fun rootGateHoldsAuthFlowWhileSeedPromptIsOpenAndUntilResultIsHandedOff() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val controller = AuthController(client, scope, seedConfirmCodeGenerator = { "654321" })
        assertFalse(shouldKeepAuthFlow(controller.state.value), "未开始认证不 hold")

        controller.fillLoginForm()
        controller.showRegister()
        controller.editRegisterPassword("fake-password")
        assertTrue(controller.register())

        // 注册成功：core 已经 sessionState=Authenticated —— 这正是旧实现会把种子弹窗顶掉的原因。
        assertTrue(
            client.sessionState.value is SessionState.Authenticated,
            "register 成功时 core 已置 Authenticated",
        )
        val promptState = controller.state.value
        assertNotNull(promptState.recoverySeedPrompt, "种子弹窗应处于打开状态")
        assertNull(promptState.authenticated, "确认前不产生一次性登录结果")
        assertTrue(
            shouldKeepAuthFlow(promptState),
            "种子未确认时根路由必须保持 AuthFlow（不能切 MainShell）",
        )

        // 错误数字：弹窗仍在、仍 hold。
        controller.editSeedConfirmInput("000000")
        controller.confirmRecoverySeed()
        assertNotNull(controller.state.value.recoverySeedPrompt, "错误数字不能关闭弹窗")
        assertTrue(shouldKeepAuthFlow(controller.state.value), "确认失败仍须 hold")

        // 正确数字：弹窗关闭、产生一次性结果；在 AuthFlow 交接前仍须 hold（保证 onAuthenticated 触发）。
        controller.editSeedConfirmInput("654321")
        controller.confirmRecoverySeed()
        val confirmed = controller.state.value
        assertNull(confirmed.recoverySeedPrompt)
        assertNotNull(confirmed.authenticated)
        assertTrue(
            shouldKeepAuthFlow(confirmed),
            "一次性结果未交接前仍须 hold，保证 AuthFlow 能触发 onAuthenticated",
        )

        // AuthFlow 的 LaunchedEffect 调 consumeAuthenticatedAndReset()：交接成功、状态复位、hold 解除。
        val handedOff = assertNotNull(controller.consumeAuthenticatedAndReset())
        assertEquals(TEST_ACCOUNT_ID, handedOff.account.accountId)
        assertNull(handedOff.recoverySeed, "交接的会话不含恢复种子")
        val afterHandoff = controller.state.value
        assertFalse(shouldKeepAuthFlow(afterHandoff), "交接后 hold 解除，根路由才可切 MainShell")
        assertEquals(AuthScreen.LOGIN, afterHandoff.screen, "复位后下一次从登录页开始")
        assertEquals("", afterHandoff.login.serverUrl, "复位清空表单，下次由 core.serverBaseUrl 预填")
        assertNull(afterHandoff.authenticated)
        assertNull(controller.consumeAuthenticatedAndReset(), "一次性交接只能成功一次")

        scope.cancel()
        client.stop()
    }

    @Test
    fun recoverFlowHoldsForNewSeedUntilConfirmedAndHandedOff() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val controller = AuthController(client, scope, seedConfirmCodeGenerator = { "246810" })
        controller.fillLoginForm()
        controller.showRecover()
        controller.editRecoverySeed(TEST_RECOVERY_SEED)
        controller.editRecoverPassword("new-fake-password")
        assertTrue(controller.recover())

        assertTrue(client.sessionState.value is SessionState.Authenticated)
        val prompt = assertNotNull(controller.state.value.recoverySeedPrompt)
        assertEquals(TEST_RECOVERY_SEED, prompt.seed)
        assertTrue(shouldKeepAuthFlow(controller.state.value), "找回成功后种子未确认必须 hold")

        controller.editSeedConfirmInput("246810")
        controller.confirmRecoverySeed()
        val confirmed = controller.state.value
        assertNull(confirmed.recoverySeedPrompt)
        assertNotNull(confirmed.authenticated)
        assertTrue(shouldKeepAuthFlow(confirmed))

        val handedOff = assertNotNull(controller.consumeAuthenticatedAndReset())
        assertEquals(TEST_ACCOUNT_ID, handedOff.account.accountId)
        assertFalse(shouldKeepAuthFlow(controller.state.value))
        assertEquals(AuthScreen.LOGIN, controller.state.value.screen)

        scope.cancel()
        client.stop()
    }

    @Test
    fun normalLoginHoldsOnlyUntilResultIsHandedOff() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val controller = AuthController(client, scope)
        controller.fillLoginForm()
        assertTrue(controller.login())

        assertTrue(client.sessionState.value is SessionState.Authenticated)
        assertNotNull(controller.state.value.authenticated)
        assertTrue(
            shouldKeepAuthFlow(controller.state.value),
            "登录成功的一次性结果在交接前保持 hold，保证 onAuthenticated 回调",
        )

        val handedOff = assertNotNull(controller.consumeAuthenticatedAndReset())
        assertEquals(TEST_ACCOUNT_ID, handedOff.account.accountId)
        assertFalse(shouldKeepAuthFlow(controller.state.value), "交接后不再 hold")
        assertEquals(AuthScreen.LOGIN, controller.state.value.screen)
        assertEquals("", controller.state.value.login.password, "密码不残留")
        assertEquals("", controller.state.value.login.accountId, "账号不残留")

        scope.cancel()
        client.stop()
    }
}
