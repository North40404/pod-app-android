package com.pod.app.feature.auth

import com.pod.app.ui.text.resolveForTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * 真机反馈修复（保留）：全新安装时登录页服务器地址为空，点「注册新账号 / 用恢复种子找回」
 * 应能直接进入对应页面（`AuthController.navigateTo` 不拦截），并在页内填写服务器地址后提交。
 *
 * M4 登录入口对齐桌面后**已无独立新设备填表页**：这里只覆盖登录 / 注册 / 找回三页；
 * 「登录返回 DeviceNotRegistered → 自动发起新设备入网」由 `LoginFlowTest` /
 * `NewDeviceEnrollmentFlowTest` 覆盖。
 *
 * 注册/找回两页共用可编辑的 `AuthServerUrlField`（绑定 `state.login.serverUrl`）：
 * - 空地址提交仍报既有「请先填写服务器地址」文案（来源 `strings_auth.xml`）；
 * - 页内填写的地址会用于 `configureServer` 并保留到返回登录页；
 * - 切页仍清掉上一页的错误/提示。
 */
class AuthServerUrlEntryTest {

    private val requiredServerMessage = "请先填写服务器地址（例如 https://pod.example.com）。"

    @Test
    fun blankServerUrlAllowsEnteringRegisterAndRecoverScreens() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val controller = AuthController(client, scope)
        assertEquals("", controller.state.value.login.serverUrl, "全新登录页服务器地址应为空")

        // 旧实现：空地址切页被拦，只弹「请先填写服务器地址」并留在 LOGIN。现在应直接进入目标页。
        controller.showRegister()
        assertEquals(AuthScreen.REGISTER, controller.state.value.screen)
        assertNull(controller.state.value.errorText, "空地址进入注册页不应报错")

        controller.showRecover()
        assertEquals(AuthScreen.RECOVER, controller.state.value.screen)
        assertNull(controller.state.value.errorText, "空地址进入找回页不应报错")

        controller.showLogin()
        assertEquals(AuthScreen.LOGIN, controller.state.value.screen)
        assertEquals("", controller.state.value.login.serverUrl, "切页不改用户输入的服务器地址")

        // 切页仍清掉上一页错误（保留既有行为）。
        controller.showRegister()
        controller.editRegisterPassword("fake-password")
        assertFalse(controller.register(), "空地址提交应失败")
        assertNotNull(controller.state.value.errorText)
        controller.showRecover()
        assertEquals(AuthScreen.RECOVER, controller.state.value.screen)
        assertNull(controller.state.value.errorText, "切页应清掉上一页错误")

        scope.cancel()
        client.stop()
    }

    @Test
    fun blankServerSubmitOnRegisterAndRecoverStillReportsRequiredAndStaysOnPage() = runBlocking {
        // 注册页
        run {
            val client = loggedOutFake()
            client.start()
            val scope = authTestScope()
            val controller = AuthController(client, scope)
            controller.showRegister()
            controller.editRegisterPassword("fake-password")

            assertFalse(controller.register(), "空地址注册应失败")
            assertEquals(
                requiredServerMessage,
                controller.state.value.errorText?.resolveForTest(),
                "空地址注册应报既有「必填」文案",
            )
            assertEquals(AuthScreen.REGISTER, controller.state.value.screen, "失败后留在注册页")
            assertNull(controller.state.value.recoverySeedPrompt)
            assertNull(controller.state.value.authenticated)
            assertEquals("fake-password", controller.state.value.register.password, "失败后保留表单")

            scope.cancel()
            client.stop()
        }

        // 找回页
        run {
            val client = loggedOutFake()
            client.start()
            val scope = authTestScope()
            val controller = AuthController(client, scope)
            controller.showRecover()
            controller.editRecoverySeed(TEST_RECOVERY_SEED)
            controller.editRecoverPassword("new-fake-password")

            assertFalse(controller.recover(), "空地址找回应失败")
            assertEquals(
                requiredServerMessage,
                controller.state.value.errorText?.resolveForTest(),
                "空地址找回应报既有「必填」文案",
            )
            assertEquals(AuthScreen.RECOVER, controller.state.value.screen, "失败后留在找回页")
            assertNull(controller.state.value.recoverySeedPrompt)
            assertNull(controller.state.value.authenticated)
            assertEquals(TEST_RECOVERY_SEED, controller.state.value.recover.recoverySeed, "失败后保留表单")
            assertEquals("new-fake-password", controller.state.value.recover.newPassword, "失败后保留表单")

            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun serverUrlEditedOnRegisterAndRecoverIsUsedForSubmission() = runBlocking {
        // 注册页：空地址进入 → 页内填写地址 → 提交成功且 configureServer 用填写的地址。
        run {
            val client = loggedOutFake()
            client.start()
            val scope = authTestScope()
            val controller = AuthController(client, scope, seedConfirmCodeGenerator = { "123456" })
            controller.showRegister()
            assertEquals(AuthScreen.REGISTER, controller.state.value.screen)

            controller.editServerUrl(TEST_SERVER_URL)
            assertEquals(TEST_SERVER_URL, controller.state.value.login.serverUrl, "页内输入应写入共享的 serverUrl")
            controller.editRegisterPassword("fake-password")

            assertTrue(controller.register(), "页内填好服务器地址后注册应成功")
            assertEquals(TEST_SERVER_URL, client.serverBaseUrl, "注册提交前应 configureServer 页内填写的地址")
            assertNotNull(controller.state.value.recoverySeedPrompt, "注册成功应进入种子确认")

            scope.cancel()
            client.stop()
        }

        // 找回页：空地址进入 → 页内填写地址 → 提交成功。
        run {
            val client = loggedOutFake()
            client.start()
            val scope = authTestScope()
            val controller = AuthController(client, scope, seedConfirmCodeGenerator = { "123456" })
            controller.showRecover()
            assertEquals(AuthScreen.RECOVER, controller.state.value.screen)

            controller.editServerUrl(TEST_SERVER_URL)
            controller.editRecoverySeed(TEST_RECOVERY_SEED)
            controller.editRecoverPassword("new-fake-password")

            assertTrue(controller.recover(), "页内填好服务器地址后找回应成功")
            assertEquals(TEST_SERVER_URL, client.serverBaseUrl, "找回提交前应 configureServer 页内填写的地址")
            assertNotNull(controller.state.value.recoverySeedPrompt, "找回成功应进入新种子确认")

            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun serverUrlEditedOnSubpagesIsKeptWhenReturningToLogin() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val controller = AuthController(client, scope)

        // 注册页改地址 → 返回登录页：输入保留。
        controller.showRegister()
        controller.editServerUrl("https://typed-on-register.example")
        controller.showLogin()
        assertEquals(AuthScreen.LOGIN, controller.state.value.screen)
        assertEquals(
            "https://typed-on-register.example",
            controller.state.value.login.serverUrl,
            "从注册页返回登录页应保留填写的服务器地址",
        )
        assertNull(controller.state.value.errorText)

        // 找回页改地址 → 返回登录页：输入保留。
        controller.showRecover()
        controller.editServerUrl("https://typed-on-recover.example")
        controller.showLogin()
        assertEquals("https://typed-on-recover.example", controller.state.value.login.serverUrl)

        // 保留的地址可直接用于登录，登录页无需重填。
        controller.editAccountId(TEST_ACCOUNT_ID)
        controller.editLoginPassword("fake-password")
        assertTrue(controller.login(), "返回登录页后应可直接用保留的服务器地址登录")
        assertEquals("https://typed-on-recover.example", client.serverBaseUrl)
        assertNotNull(controller.state.value.authenticated)

        scope.cancel()
        client.stop()
    }
}
