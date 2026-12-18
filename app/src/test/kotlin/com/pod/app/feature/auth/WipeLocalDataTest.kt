package com.pod.app.feature.auth

import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.SessionState
import com.pod.app.bridge.TransportKind
import com.pod.app.platform.InMemoryAppPrefs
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
 * 登录/注册页「清空本机数据」入口（D7）。
 *
 * 场景：本机已绑定其他账号时 `register` 会返回 `NotReady`，而登录前进不了设置页；
 * 入口需二次确认后才调 `core.wipe()`，成功有提示、失败有映射错误，且默认登录流程不变。
 */
class WipeLocalDataTest {

    @Test
    fun wipeRequiresSecondConfirmationThenClearsLocalDataAndReturnsToLogin() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val controller = AuthController(client, scope)
        controller.fillLoginForm()
        controller.showRegister()
        controller.editRegisterPassword("fake-password")
        controller.editRegisterNickname("本机用户")

        // 入口：只打开二次确认，不调 core。
        controller.requestWipeLocalData()
        assertTrue(controller.state.value.wipeConfirmVisible, "入口应先弹二次确认")
        assertTrue(client.sessionState.value is SessionState.LoggedOut)
        controller.dismissWipeLocalData()
        assertFalse(controller.state.value.wipeConfirmVisible, "取消后关闭弹窗")
        assertEquals("fake-password", controller.state.value.register.password, "取消不改变表单")

        // 二次确认后才执行 wipe：回登录页 + 一次性提示 + 清掉敏感输入 + 保留服务器地址。
        controller.requestWipeLocalData()
        assertTrue(controller.wipeLocalData(), "wipe 应成功")
        val state = controller.state.value
        assertEquals(AuthScreen.LOGIN, state.screen)
        assertFalse(state.wipeConfirmVisible)
        assertFalse(state.submitting)
        assertNull(state.errorText)
        assertEquals(
            "已清空本机数据，可以重新注册、用恢复种子找回，或让老设备批准入网。",
            assertNotNull(state.noticeText).resolveForTest(),
        )
        assertEquals(TEST_SERVER_URL, state.login.serverUrl, "清空后保留服务器地址，便于直接重新注册/登录")
        assertEquals("", state.login.accountId)
        assertEquals("", state.login.password)
        assertEquals("", state.register.password)
        assertEquals("", state.register.nickname)
        assertEquals("", state.recover.recoverySeed)
        assertNull(state.pendingApproval)
        assertNull(state.recoverySeedPrompt)
        assertNull(state.authenticated)
        assertTrue(client.sessionState.value is SessionState.LoggedOut)

        // D7 目的：清空后可以立即重新注册，不再被本机绑定守卫拦住。
        controller.editRegisterPassword("another-fake-password")
        assertTrue(controller.register())
        assertNotNull(controller.state.value.recoverySeedPrompt, "清空后可重新注册并进入种子确认")

        scope.cancel()
        client.stop()
    }

    @Test
    fun wipeFailureShowsMappedErrorAndKeepsCurrentPage() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val stub = StubPodCoreClient(
            delegate = client,
            wipeOverride = {
                throw CoreException(
                    CoreFailure.Transport(
                        kind = TransportKind.TIMEOUT,
                        detail = "wipe timed out (fake)",
                        retryable = true,
                    ),
                )
            },
        )
        val controller = AuthController(stub, scope)
        controller.fillLoginForm()
        controller.showRegister()
        controller.editRegisterPassword("fake-password")
        controller.requestWipeLocalData()

        assertFalse(controller.wipeLocalData(), "core 失败时应返回 false")
        val state = controller.state.value
        assertEquals(AuthScreen.REGISTER, state.screen, "失败后留在当前页")
        assertFalse(state.wipeConfirmVisible, "失败后弹窗关闭")
        assertFalse(state.submitting, "失败后恢复按钮可用")
        assertEquals("fake-password", state.register.password, "失败后保留表单")
        assertEquals(
            "清空本机数据失败：请求超时，请检查网络后重试。",
            state.errorText?.resolveForTest(),
            "失败提示应嵌套映射后的 core 错误文案",
        )
        assertNull(state.noticeText, "失败时不展示成功提示")

        scope.cancel()
        client.stop()
    }

    @Test
    fun registerNotReadyGuidancePointsToWipeEntry() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val stub = StubPodCoreClient(
            delegate = client,
            registerOverride = { _, _, _ ->
                throw CoreException(CoreFailure.NotReady("本机已绑定其他账号"))
            },
        )
        val controller = AuthController(stub, scope)
        controller.fillLoginForm()
        controller.showRegister()
        controller.editRegisterPassword("fake-password")

        assertFalse(controller.register())
        val state = controller.state.value
        assertEquals(AuthScreen.REGISTER, state.screen)
        val error = assertNotNull(state.errorText).resolveForTest()
        assertTrue(
            error.contains("清空本机数据"),
            "NotReady 文案应引导登录/注册页的清空本机数据入口：$error",
        )

        scope.cancel()
        client.stop()
    }

    @Test
    fun wipeClearsCachedDeviceNameSoAuthPagesFallBackToPlatformDefault() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val appPrefs = InMemoryAppPrefs(deviceName = "我的手机")
        val controller = AuthController(client, scope, appPrefs = appPrefs)
        assertEquals("我的手机", resolveAuthDeviceName(appPrefs.deviceName.value))

        controller.fillLoginForm()
        controller.showRegister()
        controller.requestWipeLocalData()
        assertTrue(controller.wipeLocalData(), "wipe 应成功")

        assertNull(appPrefs.deviceName.value, "wipe 成功后应清掉本地设备名缓存（M4 设备名规则）")
        assertEquals(
            "Pod移动端",
            resolveAuthDeviceName(appPrefs.deviceName.value),
            "缓存清掉后认证页回落到 Android 平台默认名",
        )

        scope.cancel()
        client.stop()
    }

    @Test
    fun wipeFailureKeepsCachedDeviceName() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val appPrefs = InMemoryAppPrefs(deviceName = "保留的名字")
        val stub = StubPodCoreClient(
            delegate = client,
            wipeOverride = {
                throw CoreException(
                    CoreFailure.Transport(
                        kind = TransportKind.TIMEOUT,
                        detail = "wipe timed out (fake)",
                        retryable = true,
                    ),
                )
            },
        )
        val controller = AuthController(stub, scope, appPrefs = appPrefs)
        controller.fillLoginForm()
        controller.requestWipeLocalData()

        assertFalse(controller.wipeLocalData(), "core 失败时应返回 false")
        assertEquals("保留的名字", appPrefs.deviceName.value, "wipe 失败不得清掉本地设备名缓存")
        assertEquals("保留的名字", resolveAuthDeviceName(appPrefs.deviceName.value))

        scope.cancel()
        client.stop()
    }
}
