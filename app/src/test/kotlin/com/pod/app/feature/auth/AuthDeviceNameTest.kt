package com.pod.app.feature.auth

import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.DeviceInfo
import com.pod.app.bridge.SessionState
import com.pod.app.platform.ANDROID_DEFAULT_DEVICE_NAME
import com.pod.app.platform.InMemoryAppPrefs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * M4 设备名规则（2026-12-15 用户定稿）的纯逻辑覆盖：
 * - 认证页只读显示本地缓存：未存（`null`）→ `Pod移动端`；存了 `""` → 空；其它原样（不 trim/不校验）；
 * - 登录同步：`core.devices()` 里 `current == true` 的 `name` 刷新缓存；失败忽略、无当前设备/空白名不覆盖；
 * - 本地手改的空串只在下次登录同步时被服务端值覆盖；
 * - 登录 / 会话复位 / 回登录页 / `logout` 不清缓存；`wipe` 清缓存见 [WipeLocalDataTest]；
 * - 三页设备名框（`AuthDeviceNameField`，只读、居中、灰色、无 hint）由 `AuthFlow` 把
 *   `resolveAuthDeviceName(appPrefs.deviceName)` 的值传入，`AuthServerUrlEntryTest` 覆盖页面接线。
 */
class AuthDeviceNameTest {

    @Test
    fun displayFallsBackToAndroidDefaultOnlyWhenCacheIsUnset() {
        assertEquals("Pod移动端", ANDROID_DEFAULT_DEVICE_NAME, "Android 平台默认名（无空格）")
        assertEquals("Pod移动端", resolveAuthDeviceName(null), "未存（null）→ 平台默认名")
        assertEquals("", resolveAuthDeviceName(""), "显式空串是合法值 → 原样显示空")
        assertEquals("我的手机", resolveAuthDeviceName("我的手机"), "有值原样显示")
        assertEquals("  spaced  ", resolveAuthDeviceName("  spaced  "), "不 trim、不校验，原样显示")
    }

    @Test
    fun inMemoryPrefsDistinguishUnsetFromEmptyStringAndUpdateFlow() {
        val prefs = InMemoryAppPrefs()
        assertNull(prefs.deviceName.value, "默认未存 → null")
        assertEquals("Pod移动端", resolveAuthDeviceName(prefs.deviceName.value))

        prefs.setDeviceName("")
        assertEquals("", prefs.deviceName.value, "空串是合法存储值（不当作未存）")
        assertEquals("", resolveAuthDeviceName(prefs.deviceName.value), "空串显示空，不回退默认名")

        prefs.setDeviceName("我的手机")
        assertEquals("我的手机", prefs.deviceName.value)
        prefs.setDeviceName(null)
        assertNull(prefs.deviceName.value, "清缓存后回到未存状态")
        assertEquals("Pod移动端", resolveAuthDeviceName(prefs.deviceName.value))

        assertEquals("X", InMemoryAppPrefs(deviceName = "X").deviceName.value, "测试构造参数 deviceName")
        assertEquals("", InMemoryAppPrefs(deviceName = "").deviceName.value, "可构造显式空缓存")
    }

    @Test
    fun syncRefreshTakesCurrentDeviceNameFromCoreDevices() = runBlocking {
        val fake = loggedOutFake()
        fake.start()
        val stub = StubPodCoreClient(
            delegate = fake,
            devicesOverride = {
                listOf(
                    DeviceInfo(deviceId = "d2", name = "Windows 桌面", current = false),
                    DeviceInfo(deviceId = "d1", name = "Pixel 8", current = true),
                )
            },
        )
        val prefs = InMemoryAppPrefs(deviceName = "旧缓存")

        syncDeviceNameCache(stub, prefs)

        assertEquals("Pixel 8", prefs.deviceName.value, "应取 current == true 的 name 写入缓存（忽略其它设备）")
        assertEquals("Pixel 8", resolveAuthDeviceName(prefs.deviceName.value))
        fake.stop()
    }

    @Test
    fun syncRefreshIgnoresFailuresAndKeepsLocalCache() = runBlocking {
        val fake = loggedOutFake()
        fake.start()
        val prefs = InMemoryAppPrefs(deviceName = "本地缓存")

        val failingStub = StubPodCoreClient(
            delegate = fake,
            devicesOverride = {
                throw CoreException(
                    CoreFailure.Protocol(
                        code = CoreErrorCodes.INVALID_CREDENTIALS,
                        httpStatus = 401,
                        serverMessage = "auth required (fake)",
                        retryable = false,
                    ),
                )
            },
        )
        syncDeviceNameCache(failingStub, prefs) // 失败忽略：不抛异常、不阻塞登录
        assertEquals("本地缓存", prefs.deviceName.value, "devices() 失败忽略：不覆盖本地缓存")

        val crashingStub = StubPodCoreClient(
            delegate = fake,
            devicesOverride = { throw IllegalStateException("broken core (fake)") },
        )
        syncDeviceNameCache(crashingStub, prefs) // 兜底同样不抛
        assertEquals("本地缓存", prefs.deviceName.value, "未知异常同样忽略：不覆盖本地缓存")

        val noCurrentStub = StubPodCoreClient(
            delegate = fake,
            devicesOverride = {
                listOf(DeviceInfo(deviceId = "d2", name = "Windows 桌面", current = false))
            },
        )
        syncDeviceNameCache(noCurrentStub, prefs)
        assertEquals("本地缓存", prefs.deviceName.value, "没有 current 设备时不覆盖缓存")

        val blankNameStub = StubPodCoreClient(
            delegate = fake,
            devicesOverride = {
                listOf(DeviceInfo(deviceId = "d1", name = "   ", current = true))
            },
        )
        syncDeviceNameCache(blankNameStub, prefs)
        assertEquals("本地缓存", prefs.deviceName.value, "服务端名称为空白时不覆盖缓存")

        val emptyListStub = StubPodCoreClient(
            delegate = fake,
            devicesOverride = { emptyList() },
        )
        syncDeviceNameCache(emptyListStub, prefs)
        assertEquals("本地缓存", prefs.deviceName.value, "devices() 为空不覆盖缓存")

        fake.stop()
    }

    @Test
    fun manualEmptyCacheIsShownAsEmptyAndOverriddenOnlyOnNextLoginSync() = runBlocking {
        val fake = loggedOutFake()
        fake.start()
        val stub = StubPodCoreClient(
            delegate = fake,
            devicesOverride = {
                listOf(DeviceInfo(deviceId = "d1", name = "Pod移动端", current = true))
            },
        )
        // 用户把本地缓存手动改成空串 → 认证页显示空；下一次登录同步时用服务端当前设备名覆盖回。
        val prefs = InMemoryAppPrefs(deviceName = "")
        assertEquals("", resolveAuthDeviceName(prefs.deviceName.value), "手动改空后认证页显示空")

        syncDeviceNameCache(stub, prefs)

        assertEquals("Pod移动端", prefs.deviceName.value, "下次登录同步应覆盖回服务端当前设备名")
        assertEquals("Pod移动端", resolveAuthDeviceName(prefs.deviceName.value))
        fake.stop()
    }

    @Test
    fun loginSessionResetAndLogoutKeepCachedDeviceName() = runBlocking {
        val fake = loggedOutFake()
        fake.start()
        val scope = authTestScope()
        val prefs = InMemoryAppPrefs(deviceName = "我的手机")
        val controller = AuthController(fake, scope, appPrefs = prefs)
        controller.fillLoginForm()

        assertTrue(controller.login(), "密码登录应成功")
        assertEquals("我的手机", prefs.deviceName.value, "登录成功本身不清设备名缓存（随后由根路由 devices() 同步刷新）")
        assertNotNull(controller.consumeAuthenticatedAndReset(), "一次性登录结果应可交接")

        // 一次性结果交接 / 回登录页 / 切注册页再返回：都不清缓存。
        controller.showLogin()
        controller.showRegister()
        controller.showLogin()
        assertEquals("我的手机", prefs.deviceName.value, "会话复位 / 回登录页 / 切页都不清缓存")

        // 注销（core.logout）：保留本地设备名缓存，下次登录同步再刷新。
        fake.logout()
        assertTrue(fake.sessionState.value is SessionState.LoggedOut)
        assertEquals("我的手机", prefs.deviceName.value, "logout 不清设备名缓存")
        assertEquals("我的手机", resolveAuthDeviceName(prefs.deviceName.value))

        scope.cancel()
        fake.stop()
    }
}
