package com.pod.app.feature.auth

import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.NewDeviceEnrollmentState
import com.pod.app.bridge.SessionState
import com.pod.app.ui.text.resolveForTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** 登录页流程：成功、未注册设备、core 错误码→中文映射。 */
class LoginFlowTest {

    @Test
    fun loginConfiguresServerThenAuthenticatesAndClearsPassword() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val controller = AuthController(client, scope)

        controller.fillLoginForm(serverUrl = "$TEST_SERVER_URL/")

        assertTrue(controller.login(), "登录应成功")

        val state = controller.state.value
        val session = assertNotNull(state.authenticated, "成功后应有一次性登录结果")
        assertEquals(TEST_ACCOUNT_ID, session.account.accountId)
        assertNull(session.recoverySeed, "登录会话不应携带恢复种子")
        assertNull(state.errorText)
        assertFalse(state.submitting)
        assertEquals("", state.login.password, "登录成功后应清掉内存里的密码")
        assertEquals(
            TEST_SERVER_URL,
            client.serverBaseUrl,
            "应先 configureServer 并交给 core 规范化（去掉末尾斜杠）",
        )
        assertTrue(client.sessionState.value is SessionState.Authenticated)

        scope.cancel()
        client.stop()
    }

    @Test
    fun loginDeviceNotRegisteredAutomaticallyStartsNewDeviceEnrollment() = runBlocking {
        // M4 §0.2 登录入口对齐桌面：DeviceNotRegistered 不再报错/引导独立入口，而是自动 begin 入网。
        val fake = loggedOutFake(autoResolveEnrollmentPolls = -1)
        fake.start()
        val scope = authTestScope()
        val controller = AuthController(core = deviceNotRegisteredStub(fake), scope = scope)
        controller.fillLoginForm()

        assertTrue(controller.login(), "DeviceNotRegistered 应自动发起新设备入网并进入等待批准")

        val state = controller.state.value
        assertEquals(AuthScreen.NEW_DEVICE_PENDING, state.screen, "应直接进入等待老设备批准页")
        val pending = assertNotNull(state.pendingApproval, "应展示等待批准快照（指纹/设备名）")
        assertEquals(NewDeviceEnrollmentState.PENDING, pending.state)
        assertEquals(ApprovalSource.ENROLLMENT, pending.source)
        assertTrue(pending.polling, "进入等待页后应开始自动轮询")
        assertNotNull(pending.requestId, "自动入网应持有 requestId")
        assertTrue(
            Regex("[0-9a-f]{16}").matches(pending.fingerprint),
            "应展示 16 位指纹：${pending.fingerprint}",
        )
        assertEquals("Pod移动端", pending.deviceName, "设备名来自入网响应（Fake/服务端默认名）")
        assertNull(state.errorText, "自动入网后不应残留 DeviceNotRegistered 错误")
        assertNull(state.noticeText)
        assertNull(state.authenticated, "未获批准前不应登录")
        assertFalse(state.submitting)
        assertTrue(fake.sessionState.value is SessionState.LoggedOut)
        // 登录表单凭据保留（终态「重新发起入网」直接复用；密码不清空）。
        assertEquals(TEST_ACCOUNT_ID, state.login.accountId)
        assertEquals("fake-password", state.login.password)

        // 取消等待 → 回登录页；不产生错误。
        controller.cancelNewDeviceEnrollmentNow()
        assertEquals(AuthScreen.LOGIN, controller.state.value.screen)
        assertNull(controller.state.value.pendingApproval)
        assertNull(controller.state.value.errorText)

        scope.cancel()
        fake.stop()
    }

    @Test
    fun loginInvalidCredentialsShowsChineseErrorAndKeepsForm() = runBlocking {
        // core 抛协议错误 invalid_credentials → 按 code 映射中文，不展示原始 message。
        val fake = loggedOutFake()
        fake.start()
        val scope = authTestScope()
        fake.failNextLogin = CoreFailure.Protocol(
            code = CoreErrorCodes.INVALID_CREDENTIALS,
            httpStatus = 401,
            serverMessage = "invalid credentials (fake)",
            retryable = false,
        )
        val controller = AuthController(fake, scope)
        controller.fillLoginForm()

        assertFalse(controller.login())
        val state = controller.state.value
        assertEquals("账号或密码不正确。", state.errorText?.resolveForTest())
        val errorText = state.errorText?.resolveForTest().orEmpty()
        assertFalse(
            errorText.contains("invalid credentials"),
            "不应把 core/服务端英文原文展示给用户：$errorText",
        )
        assertNull(state.authenticated)
        assertNull(state.pendingApproval, "invalid_credentials 不应自动发起入网")
        assertEquals(AuthScreen.LOGIN, state.screen)
        assertFalse(state.submitting)
        assertEquals(TEST_ACCOUNT_ID, state.login.accountId, "失败后表单应保留")
        assertEquals("fake-password", state.login.password, "失败后表单应保留")

        scope.cancel()
        fake.stop()
    }

    @Test
    fun loginDeviceNotRegisteredFallsBackToLoginErrorWhenAutoEnrollmentBeginFails() = runBlocking {
        // DeviceNotRegistered 后的自动 begin 若失败：留在登录页展示映射后的错误（其它失败仍走 fail(authMessage())）。
        val fake = loggedOutFake()
        fake.start()
        val scope = authTestScope()
        fake.failNextEnrollment = CoreFailure.Protocol(
            code = CoreErrorCodes.DEVICE_LIMIT_REACHED,
            httpStatus = 403,
            serverMessage = "too many devices (fake)",
            retryable = false,
        )
        val controller = AuthController(core = deviceNotRegisteredStub(fake), scope = scope)
        controller.fillLoginForm()

        assertFalse(controller.login(), "自动 begin 失败应返回 false")
        val state = controller.state.value
        assertEquals(AuthScreen.LOGIN, state.screen, "begin 失败应留在登录页（不进入等待页）")
        assertNull(state.pendingApproval)
        assertNull(state.authenticated)
        assertFalse(state.submitting)
        assertEquals(
            "该账号的设备数量已达上限，请先在老设备上移除不用的设备。",
            state.errorText?.resolveForTest(),
            "begin 失败应走 authMessage 映射",
        )
        assertEquals(TEST_ACCOUNT_ID, state.login.accountId, "失败后登录表单应保留")
        assertEquals("fake-password", state.login.password, "失败后登录表单应保留")

        scope.cancel()
        fake.stop()
    }

    @Test
    fun loginValidatesServerUrlBeforeCallingCore() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val controller = AuthController(client, scope)
        controller.editAccountId(TEST_ACCOUNT_ID)
        controller.editLoginPassword("fake-password")

        assertFalse(controller.login(), "服务器地址为空时不应调用 core")

        val state = controller.state.value
        val error = assertNotNull(state.errorText).resolveForTest()
        assertTrue(error.contains("服务器地址"), "应提示填写服务器地址：$error")
        assertNull(state.authenticated)

        scope.cancel()
        client.stop()
    }

    @Test
    fun localValidationCopyResolvesFromResources() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val controller = AuthController(client, scope)

        // 服务器地址为空仍可进入注册 / 找回页（真机修复保留；已无独立新设备填表页）。
        // 空地址的「必填」校验保留在提交时（见下；页面编辑/提交覆盖在 AuthServerUrlEntryTest）。
        controller.showRegister()
        assertEquals(AuthScreen.REGISTER, controller.state.value.screen)
        assertNull(controller.state.value.errorText, "空地址切页不应报错")
        controller.showRecover()
        assertEquals(AuthScreen.RECOVER, controller.state.value.screen)
        assertNull(controller.state.value.errorText, "空地址切页不应报错")

        // 空地址直接提交（注册页）：仍报既有「必填」文案（来源 strings_auth.xml），留在当前页、保留表单。
        controller.showRegister()
        controller.editRegisterPassword("fake-password")
        assertFalse(controller.register())
        assertEquals(
            "请先填写服务器地址（例如 https://pod.example.com）。",
            controller.state.value.errorText?.resolveForTest(),
        )
        assertEquals(AuthScreen.REGISTER, controller.state.value.screen)
        assertNull(controller.state.value.recoverySeedPrompt)
        assertEquals("fake-password", controller.state.value.register.password, "失败后表单应保留")

        // 空地址直接提交（找回页）：同样报既有「必填」文案，留在当前页、保留表单。
        controller.showRecover()
        controller.editRecoverySeed(TEST_RECOVERY_SEED)
        controller.editRecoverPassword("new-fake-password")
        assertFalse(controller.recover())
        assertEquals(
            "请先填写服务器地址（例如 https://pod.example.com）。",
            controller.state.value.errorText?.resolveForTest(),
        )
        assertEquals(AuthScreen.RECOVER, controller.state.value.screen)
        assertNull(controller.state.value.recoverySeedPrompt)
        assertEquals(TEST_RECOVERY_SEED, controller.state.value.recover.recoverySeed, "失败后表单应保留")
        assertEquals("new-fake-password", controller.state.value.recover.newPassword, "失败后表单应保留")
        controller.showLogin()
        assertEquals(AuthScreen.LOGIN, controller.state.value.screen)

        controller.editServerUrl(TEST_SERVER_URL)

        // 恢复种子形状校验：动态长度（26）由位置参数填入。
        controller.showRecover()
        controller.editRecoverySeed("too-short")
        controller.editRecoverPassword("new-fake-password")
        assertFalse(controller.recover())
        assertEquals(
            "恢复种子应为 26 位字母数字（不含 I、L、O、U），请核对后重试。",
            controller.state.value.errorText?.resolveForTest(),
        )

        // 新密码长度校验：动态下限（8）由位置参数填入。
        controller.editRecoverySeed(TEST_RECOVERY_SEED)
        controller.editRecoverPassword("short")
        assertFalse(controller.recover())
        assertEquals("密码至少 8 位。", controller.state.value.errorText?.resolveForTest())

        // 注册昵称上限校验：动态上限（32）由位置参数填入。
        controller.showRegister()
        controller.editRegisterPassword("fake-password")
        controller.editRegisterNickname("x".repeat(AuthController.MAX_NICKNAME_CHARS + 1))
        assertFalse(controller.register())
        assertEquals("昵称不能超过 32 个字符。", controller.state.value.errorText?.resolveForTest())

        scope.cancel()
        client.stop()
    }

    @Test
    fun serverUrlIsPrefilledFromCoreOnlyWhenFormIsBlank() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val controller = AuthController(client, scope)

        // M2 §5.2-6：登录页可从 core.serverBaseUrl 预填（Real 为持久化 server_base_url；Fake 为开发默认值）。
        val coreServer = client.serverBaseUrl
        assertTrue(coreServer.isNotBlank(), "Fake 应有默认服务器地址用于预填验证")
        controller.prefillServerUrlIfBlank(coreServer)
        assertEquals(coreServer, controller.state.value.login.serverUrl, "空表单应被预填")

        // 用户已经输入的内容不被覆盖。
        controller.editServerUrl("https://user-typed.example")
        controller.prefillServerUrlIfBlank("https://other.example")
        assertEquals(
            "https://user-typed.example",
            controller.state.value.login.serverUrl,
            "预填不得覆盖用户输入",
        )

        // 空/空白来源不填。
        val blankController = AuthController(client, scope)
        blankController.prefillServerUrlIfBlank("   ")
        assertEquals("", blankController.state.value.login.serverUrl, "空白来源不应预填")

        scope.cancel()
        client.stop()
    }
}
