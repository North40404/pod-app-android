package com.pod.app.feature.settings

import com.pod.app.R
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.DeviceInfo
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.PendingRequest
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.bridge.TransportKind
import com.pod.app.feature.notifications.NotificationPermissionChecker
import com.pod.app.feature.notifications.NotificationTester
import com.pod.app.platform.InMemoryAppPrefs
import com.pod.app.ui.text.TestUiStrings
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.resolveForTest
import com.pod.app.ui.text.uiText
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 设置 ViewModel 的 JVM 单测：设备列表/吊销二次确认、清空所有聊天记录的普通二次确认、清空本机数据的 6 位确认、
 * 服务器切换与重新认证事件、待批准请求（加载/批准/拒绝/失败/终态/退出与 wipe 清理）、
 * 错误映射。
 */
class SettingsViewModelTest {

    private lateinit var core: FakePodCoreClient
    private lateinit var scope: CoroutineScope

    @BeforeTest
    fun setUp() {
        core = FakePodCoreClient()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() = runBlocking {
        scope.cancel()
        core.stop()
    }

    @Test
    fun `设备列表标记当前设备且吊销需要二次确认`() = runBlocking {
        core.start()
        val viewModel = SettingsViewModel(core, scope)
        var state = viewModel.uiState.awaitWhere { it.account != null && it.devices.isNotEmpty() }

        assertEquals("acc0000000001", state.account?.accountId)
        assertEquals("本机用户", state.account?.nickname)
        assertEquals("d1", state.currentDeviceId)
        val current = state.devices.single { it.current }
        assertEquals("d1", current.deviceId)
        assertTrue(state.devices.any { !it.current }, "种子应有一台非当前设备")

        // 当前设备：本地直接拒绝（不弹确认、不调用 core）。
        viewModel.requestRevoke(current)
        assertNull(viewModel.uiState.value.revokeCandidate)
        val cannotRevoke = viewModel.uiState.value.banner?.resolveForTest().orEmpty()
        assertTrue(
            cannotRevoke.contains("不能吊销当前设备"),
            "实际：$cannotRevoke",
        )
        viewModel.dismissBanner()

        // 其它设备：先弹确认，取消则不调用 core。
        val target = state.devices.single { !it.current }
        viewModel.requestRevoke(target)
        assertEquals(target.deviceId, viewModel.uiState.value.revokeCandidate?.deviceId)
        viewModel.dismissRevoke()
        assertNull(viewModel.uiState.value.revokeCandidate)
        assertTrue(core.devices().any { it.deviceId == target.deviceId })

        // 确认后调用 revokeDevice；吊销为软删，设备行保留并标记为已吊销（之后可删除）。
        viewModel.requestRevoke(target)
        viewModel.confirmRevoke()
        state = viewModel.uiState.awaitWhere { views ->
            views.revokeCandidate == null && !views.revoking &&
                views.devices.any { it.deviceId == target.deviceId && it.revokedAt != null }
        }
        assertEquals(2, state.devices.size, "吊销后设备行应保留（供后续「删除已吊销设备」）")
        val revokedRow = state.devices.single { it.deviceId == target.deviceId }
        assertFalse(revokedRow.current)
        assertNotNull(revokedRow.revokedAt)
        assertTrue(
            core.devices().any { it.deviceId == target.deviceId && it.revokedAt != null },
            "core 侧吊销应为软删（保留 revokedAt）",
        )
    }

    @Test
    fun `删除已吊销设备只对已吊销的非当前设备开放且需普通二次确认`() = runBlocking {
        core.start()
        val viewModel = SettingsViewModel(core, scope)
        var state = viewModel.uiState.awaitWhere {
            it.account != null && it.devices.isNotEmpty() && !it.devicesLoading
        }
        val current = state.devices.single { it.current }
        val activeOther = state.devices.single { !it.current && it.revokedAt == null }

        // 当前设备：本地直接拒绝（不弹确认、不调用 core）。
        viewModel.requestPurge(current)
        assertNull(viewModel.uiState.value.purgeCandidate)
        assertEquals("不能删除当前设备", viewModel.uiState.value.banner?.resolveForTest())
        viewModel.dismissBanner()

        // 未吊销设备：本地直接拒绝（不弹确认、不调用 core）。
        viewModel.requestPurge(activeOther)
        assertNull(viewModel.uiState.value.purgeCandidate)
        assertEquals("该设备尚未被吊销，不能删除", viewModel.uiState.value.banner?.resolveForTest())
        viewModel.dismissBanner()
        assertTrue(
            core.devices().any { it.deviceId == activeOther.deviceId && it.revokedAt == null },
            "本地拒绝不应调用 core 删除设备",
        )

        // 先吊销该设备（Fake 保留行并写 revokedAt），刷新后出现已吊销行。
        core.revokeDevice(activeOther.deviceId)
        viewModel.refreshDevices()
        state = viewModel.uiState.awaitWhere { views ->
            !views.devicesLoading &&
                views.devices.any { it.deviceId == activeOther.deviceId && it.revokedAt != null }
        }
        val revoked = state.devices.single { it.deviceId == activeOther.deviceId }
        assertFalse(revoked.current)

        // 请求删除：只打开普通二次确认，不调用 core、不要求输入数字。
        viewModel.requestPurge(revoked)
        assertEquals(revoked.deviceId, viewModel.uiState.value.purgeCandidate?.deviceId)
        assertFalse(viewModel.uiState.value.purging)
        assertTrue(core.devices().any { it.deviceId == revoked.deviceId })

        // 取消：不调用 core，已吊销行仍在。
        viewModel.dismissPurge()
        assertNull(viewModel.uiState.value.purgeCandidate)
        assertTrue(core.devices().any { it.deviceId == revoked.deviceId })

        // 确认：调用 purgeDevice 并移除该行；其他设备保留。
        viewModel.requestPurge(revoked)
        viewModel.confirmPurge()
        val done = viewModel.uiState.awaitWhere { views ->
            views.purgeCandidate == null && !views.purging &&
                views.devices.none { it.deviceId == revoked.deviceId }
        }
        assertEquals(1, done.devices.size)
        assertEquals("d1", done.devices.single().deviceId)
        assertTrue(core.devices().none { it.deviceId == revoked.deviceId })
        assertEquals(
            "已删除已吊销设备记录：Windows 桌面",
            done.notice?.resolveForTest(),
        )
        assertNull(done.banner)
    }

    @Test
    fun `删除已吊销设备失败时关闭确认并显示映射后的错误横幅 列表保持`() = runBlocking {
        core.start()
        core.revokeDevice("d2")
        val viewModel = SettingsViewModel(core, scope)
        var state = viewModel.uiState.awaitWhere {
            it.account != null && it.devices.any { device -> device.revokedAt != null }
        }
        val revoked = state.devices.single { it.revokedAt != null }

        // 409 device_not_revoked → 本地文案；关闭确认、保留列表。
        viewModel.requestPurge(revoked)
        core.failNextPurgeDevice = protocolFailure(CoreErrorCodes.DEVICE_NOT_REVOKED)
        viewModel.confirmPurge()
        state = viewModel.uiState.awaitWhere { it.banner != null && !it.purging }
        assertEquals("该设备尚未被吊销，不能删除", state.banner?.resolveForTest())
        assertFalse(state.banner?.resolveForTest().orEmpty().contains("server says"))
        assertNull(state.purgeCandidate)
        assertNull(state.notice)
        assertTrue(state.devices.any { it.deviceId == revoked.deviceId }, "失败时保留列表行")
        assertTrue(core.devices().any { it.deviceId == revoked.deviceId })
        viewModel.dismissBanner()

        // 400 cannot_purge_current_device → 本地文案。
        viewModel.requestPurge(revoked)
        core.failNextPurgeDevice = protocolFailure(CoreErrorCodes.CANNOT_PURGE_CURRENT_DEVICE)
        viewModel.confirmPurge()
        state = viewModel.uiState.awaitWhere { it.banner != null && !it.purging }
        assertEquals("不能删除当前设备", state.banner?.resolveForTest())
        assertTrue(state.devices.any { it.deviceId == revoked.deviceId })
        viewModel.dismissBanner()

        // 404 device_not_found（已不存在）→ 既有文案。
        viewModel.requestPurge(revoked)
        core.failNextPurgeDevice = protocolFailure(CoreErrorCodes.DEVICE_NOT_FOUND)
        viewModel.confirmPurge()
        state = viewModel.uiState.awaitWhere { it.banner != null && !it.purging }
        assertEquals("该设备不存在或已被移除", state.banner?.resolveForTest())
        assertTrue(state.devices.any { it.deviceId == revoked.deviceId })
        viewModel.dismissBanner()

        // 失败后候选已清空；再次确认不会重复调用 core。
        viewModel.confirmPurge()
        assertNull(viewModel.uiState.value.purgeCandidate)
        assertTrue(core.devices().any { it.deviceId == revoked.deviceId })
    }

    @Test
    fun `删除已吊销设备进行中忽略重复确认与取消`() = runBlocking {
        core.start()
        core.revokeDevice("d2")
        val client = PendingFlowClient(core)
        val viewModel = SettingsViewModel(client, scope)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && it.devices.any { device -> device.revokedAt != null }
        }
        val revoked = loaded.devices.single { it.revokedAt != null }

        viewModel.requestPurge(revoked)
        val gate = CompletableDeferred<Unit>()
        client.purgeGate = gate
        viewModel.confirmPurge()
        assertTrue(viewModel.uiState.value.purging, "确认后应立即进入删除中")
        assertEquals(revoked.deviceId, viewModel.uiState.value.purgeCandidate?.deviceId)
        assertEquals(1, client.purgeCalls)

        // 进行中：重复确认、取消、再次请求均被忽略；列表行尚未移除。
        viewModel.confirmPurge()
        viewModel.dismissPurge()
        viewModel.requestPurge(revoked)
        assertEquals(1, client.purgeCalls)
        assertTrue(viewModel.uiState.value.purging)
        assertEquals(revoked.deviceId, viewModel.uiState.value.purgeCandidate?.deviceId)
        assertTrue(viewModel.uiState.value.devices.any { it.deviceId == revoked.deviceId })

        gate.complete(Unit)
        val done = viewModel.uiState.awaitWhere { !it.purging && it.purgeCandidate == null }
        assertEquals(1, client.purgeCalls)
        assertTrue(done.devices.none { it.deviceId == revoked.deviceId })
        assertEquals(1, done.devices.size)
        assertEquals("已删除已吊销设备记录：Windows 桌面", done.notice?.resolveForTest())
    }

    // -----------------------------------------------------------------
    // 重命名当前设备（设备名规则：仅当前设备；唯一改名渠道）
    // -----------------------------------------------------------------

    @Test
    fun `仅当前设备可打开重命名弹窗 预填当前名字且取消不调用core`() = runBlocking {
        core.start()
        val prefs = InMemoryAppPrefs(deviceName = "旧缓存")
        val client = PendingFlowClient(core)
        val viewModel = SettingsViewModel(client, scope, appPrefs = prefs)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && it.devices.isNotEmpty() && !it.devicesLoading
        }
        val current = loaded.devices.single { it.current }
        val other = loaded.devices.single { !it.current && it.revokedAt == null }
        assertEquals("Pixel 8", current.name)

        // 非当前设备：UI 无入口，VM 也直接拒绝；不打开弹窗、不调用 core。
        viewModel.requestRename(other)
        assertNull(viewModel.uiState.value.renameDialog)
        assertEquals("只能重命名当前设备", viewModel.uiState.value.banner?.resolveForTest())
        assertEquals(0, client.renameCalls)
        viewModel.dismissBanner()

        // 已吊销设备同样不能重命名。
        val revoked = core.seedRevokedDevice()
        viewModel.refreshDevices()
        viewModel.uiState.awaitWhere { views ->
            !views.devicesLoading && views.devices.any { it.deviceId == revoked.deviceId }
        }
        viewModel.requestRename(revoked)
        assertNull(viewModel.uiState.value.renameDialog)
        assertEquals("只能重命名当前设备", viewModel.uiState.value.banner?.resolveForTest())
        assertEquals(0, client.renameCalls)
        viewModel.dismissBanner()

        // 当前设备：打开弹窗，预填当前名字。
        viewModel.requestRename(current)
        val dialog = assertNotNull(viewModel.uiState.value.renameDialog)
        assertEquals("d1", dialog.deviceId)
        assertEquals("Pixel 8", dialog.input)
        assertFalse(dialog.saving)
        assertNull(dialog.error)
        assertNull(viewModel.uiState.value.banner)

        // 修改后取消：不调用 core、不改列表、不改本地缓存。
        viewModel.updateRenameInput("不会保存的名字")
        assertEquals("不会保存的名字", viewModel.uiState.value.renameDialog?.input)
        viewModel.dismissRename()
        assertNull(viewModel.uiState.value.renameDialog)
        assertEquals(0, client.renameCalls)
        assertEquals("Pixel 8", core.devices().single { it.current }.name)
        assertEquals("旧缓存", prefs.deviceName.value)
        assertEquals("Pixel 8", viewModel.uiState.value.currentDevice?.name)
    }

    @Test
    fun `重命名当前设备成功更新列表与本地缓存并给提示`() = runBlocking {
        core.start()
        val prefs = InMemoryAppPrefs(deviceName = "旧缓存")
        val client = PendingFlowClient(core)
        val viewModel = SettingsViewModel(client, scope, appPrefs = prefs)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && it.devices.isNotEmpty() && !it.devicesLoading
        }
        val current = loaded.devices.single { it.current }
        val other = loaded.devices.single { !it.current && it.revokedAt == null }

        viewModel.requestRename(current)
        viewModel.updateRenameInput("  我的手机  ")
        val devicesCallsBefore = client.devicesCalls
        viewModel.confirmRename()
        val done = viewModel.uiState.awaitWhere { views ->
            views.renameDialog == null && !views.devicesLoading &&
                views.devices.any { it.deviceId == "d1" && it.name == "我的手机" }
        }

        // 调用 core 时传 trim 后的名字；返回值用于更新列表，并刷新 devices()。
        assertEquals(1, client.renameCalls)
        assertEquals(listOf("d1" to "我的手机"), client.renamed)
        assertTrue(client.devicesCalls > devicesCallsBefore, "改名成功后应刷新 devices()")
        assertEquals("我的手机", core.devices().single { it.deviceId == "d1" }.name)
        assertEquals("我的手机", done.devices.single { it.deviceId == "d1" }.name)
        assertEquals(other.name, done.devices.single { it.deviceId == other.deviceId }.name)

        // 本地显示缓存同步为新名字；成功提示；无错误横幅。
        assertEquals("我的手机", prefs.deviceName.value)
        assertEquals("设备已重命名为：我的手机", done.notice?.resolveForTest())
        assertNull(done.banner)
        assertNull(done.renameDialog)
    }

    @Test
    fun `重命名本地校验空名字与超长在弹窗内拦截且不调用core`() = runBlocking {
        core.start()
        val prefs = InMemoryAppPrefs(deviceName = "旧缓存")
        val client = PendingFlowClient(core)
        val viewModel = SettingsViewModel(client, scope, appPrefs = prefs)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && it.devices.isNotEmpty() && !it.devicesLoading
        }
        val current = loaded.devices.single { it.current }
        viewModel.requestRename(current)

        // 空白（trim 后为空）：本地拦截，错误在弹窗内，不调用 core。
        viewModel.updateRenameInput("   ")
        viewModel.confirmRename()
        var dialog = assertNotNull(viewModel.uiState.value.renameDialog)
        assertEquals("设备名不能为空", dialog.error?.resolveForTest())
        assertFalse(dialog.saving)
        assertEquals(0, client.renameCalls)

        // 超过 32 字符：本地拦截；修改输入会清除旧错误。
        viewModel.updateRenameInput("a".repeat(33))
        assertNull(viewModel.uiState.value.renameDialog?.error)
        viewModel.confirmRename()
        dialog = assertNotNull(viewModel.uiState.value.renameDialog)
        assertEquals("设备名最多 32 个字符", dialog.error?.resolveForTest())
        assertEquals(0, client.renameCalls)

        // 控制字符：本地拦截。
        viewModel.updateRenameInput("a\u0001b")
        viewModel.confirmRename()
        dialog = assertNotNull(viewModel.uiState.value.renameDialog)
        assertEquals("设备名不能包含控制字符", dialog.error?.resolveForTest())
        assertEquals(0, client.renameCalls)

        // 32 字符边界合法（含前后空白，提交时 trim）：成功。
        val name32 = "a".repeat(32)
        viewModel.updateRenameInput("  $name32  ")
        viewModel.confirmRename()
        val done = viewModel.uiState.awaitWhere { it.renameDialog == null && !it.devicesLoading }
        assertEquals(1, client.renameCalls)
        assertEquals(listOf("d1" to name32), client.renamed)
        assertEquals(name32, done.devices.single { it.deviceId == "d1" }.name)
        assertEquals(name32, prefs.deviceName.value)
    }

    @Test
    fun `重命名服务端错误在弹窗内映射展示且不改列表与缓存`() = runBlocking {
        core.start()
        val prefs = InMemoryAppPrefs(deviceName = null)
        val client = PendingFlowClient(core)
        val viewModel = SettingsViewModel(client, scope, appPrefs = prefs)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && it.devices.isNotEmpty() && !it.devicesLoading
        }
        val current = loaded.devices.single { it.current }

        // 400 invalid_device_name：新增文案映射到弹窗内，保留弹窗与输入。
        viewModel.requestRename(current)
        viewModel.updateRenameInput("服务端不接受的名字")
        client.renameFailure = protocolFailure(CoreErrorCodes.INVALID_DEVICE_NAME)
        viewModel.confirmRename()
        val firstError = viewModel.uiState.awaitWhere { views ->
            views.renameDialog?.error != null && views.renameDialog?.saving == false
        }.renameDialog
        val invalidNameError = assertNotNull(firstError).error?.resolveForTest()
        assertEquals("设备名需为 1–32 个字符，且不能包含控制字符", invalidNameError)
        assertFalse(invalidNameError.orEmpty().contains("server says"), "不得展示服务端原文")
        assertEquals("服务端不接受的名字", firstError?.input)
        assertEquals(1, client.renameCalls)
        assertNull(prefs.deviceName.value, "失败不得写本地设备名缓存")
        assertEquals("Pixel 8", viewModel.uiState.value.currentDevice?.name)
        assertNull(viewModel.uiState.value.banner, "错误在弹窗内展示，不另弹横幅")
        assertEquals("Pixel 8", core.devices().single { it.current }.name)

        // 修改输入清除错误，重试仍失败（404）：显示既有 device_not_found 文案。
        client.renameFailure = protocolFailure(CoreErrorCodes.DEVICE_NOT_FOUND)
        viewModel.updateRenameInput("仍会失败")
        assertNull(viewModel.uiState.value.renameDialog?.error)
        viewModel.confirmRename()
        val secondError = viewModel.uiState.awaitWhere { views ->
            views.renameDialog?.error?.resolveForTest() == "该设备不存在或已被移除"
        }.renameDialog
        assertEquals("仍会失败", secondError?.input)
        assertEquals(2, client.renameCalls)
        assertNull(prefs.deviceName.value)
        assertEquals("Pixel 8", viewModel.uiState.value.currentDevice?.name)

        // 错误后改为合法名重试成功：关闭弹窗、刷新列表、写缓存。
        viewModel.updateRenameInput("新手机")
        viewModel.confirmRename()
        val done = viewModel.uiState.awaitWhere { it.renameDialog == null && !it.devicesLoading }
        assertEquals(3, client.renameCalls)
        assertEquals("新手机", prefs.deviceName.value)
        assertEquals("新手机", done.devices.single { it.deviceId == "d1" }.name)
        assertEquals("设备已重命名为：新手机", done.notice?.resolveForTest())
        assertNull(done.banner)
    }

    @Test
    fun `重命名进行中忽略重复确认取消与输入`() = runBlocking {
        core.start()
        val prefs = InMemoryAppPrefs()
        val client = PendingFlowClient(core)
        val viewModel = SettingsViewModel(client, scope, appPrefs = prefs)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && it.devices.isNotEmpty() && !it.devicesLoading
        }
        val current = loaded.devices.single { it.current }

        viewModel.requestRename(current)
        viewModel.updateRenameInput("进行中的名字")
        val gate = CompletableDeferred<Unit>()
        client.renameGate = gate
        viewModel.confirmRename()

        val inFlight = viewModel.uiState.value
        assertTrue(assertNotNull(inFlight.renameDialog).saving, "确认后应立即进入保存中")
        assertEquals(1, client.renameCalls)
        assertNull(prefs.deviceName.value, "进行中不得提前写缓存")

        // 进行中：重复确认、取消、输入修改均被忽略。
        viewModel.confirmRename()
        viewModel.dismissRename()
        viewModel.updateRenameInput("不能改")
        assertEquals(1, client.renameCalls)
        val still = assertNotNull(viewModel.uiState.value.renameDialog)
        assertTrue(still.saving)
        assertEquals("进行中的名字", still.input)
        assertEquals("Pixel 8", viewModel.uiState.value.currentDevice?.name)

        gate.complete(Unit)
        val done = viewModel.uiState.awaitWhere { it.renameDialog == null && !it.devicesLoading }
        assertEquals(1, client.renameCalls)
        assertEquals("进行中的名字", done.devices.single { it.deviceId == "d1" }.name)
        assertEquals("进行中的名字", prefs.deviceName.value)
        assertEquals("设备已重命名为：进行中的名字", done.notice?.resolveForTest())
    }

    @Test
    fun `设置页加载与刷新设备不覆盖本地设备名缓存`() = runBlocking {
        core.start()
        val manuallyEdited = "用户手改的本地缓存"
        val prefs = InMemoryAppPrefs(deviceName = manuallyEdited)
        val viewModel = SettingsViewModel(core, scope, appPrefs = prefs)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && it.devices.isNotEmpty() && !it.devicesLoading
        }
        assertEquals("Pixel 8", loaded.devices.single { it.current }.name)
        assertEquals(
            manuallyEdited,
            prefs.deviceName.value,
            "设置页初始化/devices() 加载不得用服务端设备名覆盖本地缓存",
        )

        viewModel.refreshDevices()
        viewModel.uiState.awaitWhere { !it.devicesLoading && it.devices.isNotEmpty() }
        viewModel.refreshAll()
        viewModel.uiState.awaitWhere { !it.devicesLoading && !it.pendingLoading }
        assertEquals(manuallyEdited, prefs.deviceName.value, "普通刷新不得覆盖本地缓存")

        // 用户手改成空串也原样保留（不被 devices() 加载覆盖）。
        prefs.setDeviceName("")
        viewModel.refreshDevices()
        viewModel.uiState.awaitWhere { !it.devicesLoading && it.devices.isNotEmpty() }
        assertEquals("", prefs.deviceName.value, "空串本地缓存不应被普通刷新覆盖")
    }

    @Test
    fun `清空本机数据需要输入 6 位确认码才会调用 wipe`() = runBlocking {
        core.start()
        val prefs = InMemoryAppPrefs(deviceName = "Pod移动端")
        val viewModel = SettingsViewModel(
            podCore = core,
            scope = scope,
            wipeChallengeGenerator = { "246810" },
            appPrefs = prefs,
        )
        viewModel.uiState.awaitWhere { it.account != null }
        assertEquals("Pod移动端", prefs.deviceName.value, "wipe 前本地应保有设备名缓存")

        viewModel.openWipeDialog()
        val dialog = assertNotNull(viewModel.uiState.value.wipeDialog)
        assertEquals("246810", dialog.challenge)
        assertEquals(6, dialog.challenge.length)

        // 输入过滤：只保留数字，最多 6 位。
        viewModel.updateWipeInput("12ab34")
        assertEquals("1234", viewModel.uiState.value.wipeDialog?.input)

        // 不一致：提示错误且绝不调用 wipe。
        viewModel.confirmWipe()
        val mismatch = assertNotNull(viewModel.uiState.value.wipeDialog)
        assertEquals("输入与确认码不一致，请重新输入", mismatch.error?.resolveForTest())
        assertTrue(
            core.sessionState.value is SessionState.Authenticated,
            "确认码不匹配时不得清空数据",
        )
        assertEquals(
            "Pod移动端",
            prefs.deviceName.value,
            "确认码不匹配时不得清空本地设备名缓存",
        )

        // 一致：调用 wipe，发出 Wiped 事件并切到未登录。
        viewModel.updateWipeInput("246810")
        assertTrue(viewModel.uiState.value.wipeDialog?.confirmed == true)
        viewModel.confirmWipe()
        val event = withTimeout(2_000) { viewModel.events.first() }
        assertEquals(SettingsEvent.Wiped, event)
        assertNull(viewModel.uiState.value.wipeDialog)
        assertTrue(core.sessionState.value is SessionState.LoggedOut)
        val wiped = viewModel.uiState.awaitWhere { it.account == null }
        assertFalse(wiped.isAuthenticated)
        assertTrue(wiped.devices.isEmpty())
        assertTrue(core.moments().items.isEmpty(), "wipe 后本地动态应为空")
        assertNull(prefs.deviceName.value, "wipe 成功应清空本地设备名显示缓存")
        assertTrue(prefs.notificationsEnabled.value, "wipe 不清通知开关等其它 App 偏好")
    }

    @Test
    fun `服务器地址本地校验且同址保存不调用core不登出`() = runBlocking {
        core.start()
        val prefs = InMemoryAppPrefs()
        val viewModel = SettingsViewModel(core, scope, appPrefs = prefs)
        viewModel.uiState.awaitWhere { it.account != null }
        assertEquals("https://pod.example.com", viewModel.uiState.value.serverBaseUrl)

        viewModel.openServerEditor()
        viewModel.updateServerInput("   ")
        viewModel.saveServer()
        assertEquals(
            "服务器地址不能为空",
            viewModel.uiState.value.serverEditor?.error?.resolveForTest(),
        )
        assertTrue(core.sessionState.value is SessionState.Authenticated, "本地校验失败不得切换服务器")

        viewModel.updateServerInput("ftp://invalid")
        viewModel.saveServer()
        assertEquals(
            "服务器地址不合法：需以 http:// 或 https:// 开头并包含主机名，不能包含空白、查询参数或 # 片段",
            viewModel.uiState.value.serverEditor?.error?.resolveForTest(),
        )
        viewModel.updateServerInput("https://pod.example.com/?x=1")
        viewModel.saveServer()
        assertEquals(
            "服务器地址不合法：需以 http:// 或 https:// 开头并包含主机名，不能包含空白、查询参数或 # 片段",
            viewModel.uiState.value.serverEditor?.error?.resolveForTest(),
            "共享 URL 谓词应与 core normalize_base_url 同口径（拒绝 query）",
        )
        assertTrue(core.sessionState.value is SessionState.Authenticated, "本地校验失败不得切换服务器")

        // 同 origin（大小写/尾斜杠差异也算同址）：不调 core.configureServer、不登出、不置切换标记。
        viewModel.updateServerInput("https://POD.example.com/")
        viewModel.saveServer()
        val same = viewModel.uiState.value
        assertNull(same.serverEditor)
        assertNull(same.serverSwitchConfirm)
        assertEquals("服务器地址未变化", same.notice?.resolveForTest())
        assertNull(same.banner)
        assertTrue(core.sessionState.value is SessionState.Authenticated, "同址保存不得登出")
        assertEquals(
            "https://pod.example.com",
            core.serverBaseUrl,
            "同址保存不得改写 core.serverBaseUrl",
        )
        assertFalse(prefs.consumeServerSwitchedNotice(), "同址保存不得置切换标记")
        assertNull(
            withTimeoutOrNull(120) { viewModel.events.first() },
            "同址保存不应发出 ServerConfigured 事件",
        )
    }

    @Test
    fun `异址切换先二次确认并回登录页提示重新认证`() = runBlocking {
        core.start()
        val prefs = InMemoryAppPrefs()
        val viewModel = SettingsViewModel(core, scope, appPrefs = prefs)
        viewModel.uiState.awaitWhere { it.account != null }

        viewModel.openServerEditor()
        viewModel.updateServerInput("https://other.example.com/")
        viewModel.saveServer()
        val pending = viewModel.uiState.value
        assertNull(pending.serverEditor)
        val confirm = assertNotNull(pending.serverSwitchConfirm)
        assertEquals("https://pod.example.com", confirm.fromUrl)
        assertEquals("https://other.example.com", confirm.toUrl)
        assertFalse(confirm.saving)
        // 只打开确认：尚未调用 core、未登出、未置切换标记。
        assertTrue(core.sessionState.value is SessionState.Authenticated)
        assertEquals("https://pod.example.com", core.serverBaseUrl)
        assertFalse(prefs.consumeServerSwitchedNotice())

        // 取消：不调用 core、不登出。
        viewModel.dismissServerSwitch()
        assertNull(viewModel.uiState.value.serverSwitchConfirm)
        assertTrue(core.sessionState.value is SessionState.Authenticated)
        assertEquals("https://pod.example.com", core.serverBaseUrl)

        // 重新确认：置一次性标记 + configureServer → LoggedOut（根路由据此展示“服务器已切换”提示）。
        viewModel.openServerEditor()
        viewModel.updateServerInput("https://other.example.com/")
        viewModel.saveServer()
        assertNotNull(viewModel.uiState.value.serverSwitchConfirm)
        viewModel.confirmServerSwitch()
        val event = withTimeout(2_000) { viewModel.events.first() }
        assertEquals(SettingsEvent.ServerConfigured("https://other.example.com"), event)
        assertEquals("https://other.example.com", viewModel.uiState.value.serverBaseUrl)
        val loggedOut = viewModel.uiState.awaitWhere { it.account == null }
        assertFalse(loggedOut.isAuthenticated)
        assertTrue(core.sessionState.value is SessionState.LoggedOut)
        assertNull(loggedOut.serverSwitchConfirm)
        assertNull(loggedOut.banner, "重新认证提示改由根级提示承载，不再用设置页错误横幅")
        assertTrue(prefs.consumeServerSwitchedNotice(), "异址切换成功应置一次性标记供根路由消费")
        assertFalse(prefs.consumeServerSwitchedNotice(), "一次性标记只能消费一次")
    }

    @Test
    fun `通知开关默认开启并持久化到App偏好`() = runBlocking {
        core.start()
        val prefs = InMemoryAppPrefs()
        val permission = FakeNotificationPermission(systemEnabled = true, runtimeRequired = false)
        val viewModel = SettingsViewModel(
            podCore = core,
            scope = scope,
            appPrefs = prefs,
            notificationPermission = permission,
        )
        viewModel.uiState.awaitWhere { it.account != null }
        val initial = viewModel.uiState.value
        assertTrue(initial.notificationsEnabled, "默认通知开关开启")
        assertTrue(initial.notificationsSystemEnabled)
        assertFalse(initial.notificationsRuntimePermissionRequired)

        viewModel.setNotificationsEnabled(false)
        assertFalse(viewModel.uiState.value.notificationsEnabled)
        assertFalse(prefs.notificationsEnabled.value, "关闭应写入 App 偏好")

        viewModel.setNotificationsEnabled(true)
        assertTrue(viewModel.uiState.value.notificationsEnabled)
        assertTrue(prefs.notificationsEnabled.value, "开启应写入 App 偏好")
    }

    @Test
    fun `系统通知不可用与权限拒绝的状态和测试通知`() = runBlocking {
        core.start()
        val prefs = InMemoryAppPrefs()
        val permission = FakeNotificationPermission(systemEnabled = false, runtimeRequired = true)
        val tester = FakeNotificationTester(posted = true)
        val viewModel = SettingsViewModel(
            podCore = core,
            scope = scope,
            appPrefs = prefs,
            notificationPermission = permission,
            notificationTester = tester,
        )
        viewModel.uiState.awaitWhere { it.account != null }
        assertFalse(viewModel.uiState.value.notificationsSystemEnabled)
        assertTrue(viewModel.uiState.value.notificationsRuntimePermissionRequired)

        // 系统不可用：测试通知不投递并给错误横幅（不静默）。
        viewModel.sendTestNotification()
        assertEquals(0, tester.calls)
        assertEquals(
            "无法发送测试通知，请先开启系统通知权限。",
            viewModel.uiState.value.banner?.resolveForTest(),
        )

        // Android 13+ 运行时权限被拒绝：开关回退为关闭并持久化 + 可重试提示。
        viewModel.setNotificationsEnabled(true)
        assertTrue(prefs.notificationsEnabled.value)
        viewModel.onNotificationPermissionDenied()
        assertFalse(viewModel.uiState.value.notificationsEnabled)
        assertFalse(prefs.notificationsEnabled.value, "权限被拒绝后应持久化关闭")
        assertTrue(
            viewModel.uiState.value.banner?.resolveForTest().orEmpty().contains("未获得通知权限"),
            "实际：${viewModel.uiState.value.banner?.resolveForTest()}",
        )

        // 系统可用后：刷新状态、可重新开启、测试通知发送成功。
        permission.systemEnabled = true
        permission.runtimeRequired = false
        viewModel.refreshNotificationState()
        assertTrue(viewModel.uiState.value.notificationsSystemEnabled)
        assertFalse(viewModel.uiState.value.notificationsRuntimePermissionRequired)
        viewModel.setNotificationsEnabled(true)
        assertTrue(prefs.notificationsEnabled.value)
        viewModel.sendTestNotification()
        assertEquals(1, tester.calls)
        assertEquals("测试通知已发送", viewModel.uiState.value.notice?.resolveForTest())
        assertNull(viewModel.uiState.value.banner)
    }

    @Test
    fun `错误映射保留 code 分支且文案来自资源`() {
        assertNull(CoreFailure.Cancelled.toSettingsMessage())

        assertEquals(
            "登录状态已失效，请重新登录",
            CoreFailure.AuthRequired("session_expired").toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            "客户端与服务器协议版本不一致，请升级应用后重试",
            CoreFailure.VersionMismatch(expected = 4, got = 3).toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            "网络请求超时，请稍后重试",
            CoreFailure.Transport(
                kind = TransportKind.TIMEOUT,
                detail = "timeout",
                retryable = true,
            ).toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            "不能吊销当前设备",
            protocolFailure(CoreErrorCodes.FORBIDDEN_DEVICE).toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            "该设备不存在或已被移除",
            protocolFailure(CoreErrorCodes.DEVICE_NOT_FOUND).toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            "该设备已被吊销",
            protocolFailure(CoreErrorCodes.DEVICE_REVOKED).toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            "服务器地址不合法（需以 http:// 或 https:// 开头）",
            protocolFailure(CoreErrorCodes.INVALID_REQUEST).toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            "操作过于频繁，请稍后重试",
            protocolFailure(CoreErrorCodes.RATE_LIMITED).toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            "服务暂不可用，请稍后重试",
            protocolFailure(CoreErrorCodes.UNAVAILABLE).toSettingsMessage()?.resolveForTest(),
        )
        // 待批准请求的终态/已处理错误（老设备批准/拒绝路径）。
        assertEquals(
            "该设备请求已被处理（可能已在其它设备上批准或拒绝），列表已刷新",
            protocolFailure(CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED)
                .toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            "该设备请求不存在或已过期，列表已刷新",
            protocolFailure(CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND)
                .toSettingsMessage()?.resolveForTest(),
        )
        assertEquals(
            "该设备请求已不在等待批准状态，列表已刷新",
            protocolFailure(CoreErrorCodes.REQUEST_NOT_PENDING)
                .toSettingsMessage()?.resolveForTest(),
        )

        // 未知 code 走默认分支：带 code 但绝不展示服务端原文。
        val unknown = protocolFailure("unknown_code", serverMessage = "服务端原文")
            .toSettingsMessage()
        assertEquals("操作失败，请稍后重试（unknown_code）", unknown?.resolveForTest())
        assertFalse(unknown?.resolveForTest().orEmpty().contains("服务端原文"))

        // 本地校验/兜底文案同样来自资源。
        assertEquals(
            "操作已取消",
            uiText(R.string.settings_error_cancelled).resolveForTest(),
        )
        assertEquals(
            "服务器地址不能为空",
            uiText(R.string.settings_server_error_empty).resolveForTest(),
        )
        assertEquals(
            "输入与确认码不一致，请重新输入",
            uiText(R.string.settings_wipe_error_mismatch).resolveForTest(),
        )

        // 待批准请求文案（空态/安全提示/成功提示）同样来自资源，占位符可正常格式化。
        assertEquals(
            "没有待批准的新设备。",
            uiText(R.string.settings_pending_empty).resolveForTest(),
        )
        val securityHint = uiText(R.string.settings_pending_hint).resolveForTest()
        assertTrue(securityHint.contains("指纹"), "安全提示应要求核对指纹：$securityHint")
        assertTrue(securityHint.contains("不认识"), "安全提示应说明不认识的设备不要批准：$securityHint")
        assertEquals(
            "已批准设备：win-approver",
            uiText(R.string.settings_pending_notice_approved, UiMessage.Raw("win-approver"))
                .resolveForTest(),
        )
        assertEquals(
            "已拒绝设备：未命名设备",
            uiText(
                R.string.settings_pending_notice_rejected,
                uiText(R.string.settings_pending_unknown_device),
            ).resolveForTest(),
        )
    }

    // -----------------------------------------------------------------
    // 待批准请求（本机作为老设备批准/拒绝新设备）
    // -----------------------------------------------------------------

    @Test
    fun `登录后自动加载待批准请求且刷新入口同时刷新设备与请求`() = runBlocking {
        val client = PendingFlowClient(core)
        val viewModel = SettingsViewModel(client, scope)
        // 尚未登录：不请求 pending / devices，也不显示错误。
        assertEquals(0, client.pendingCalls)
        assertEquals(0, client.devicesCalls)
        assertTrue(viewModel.uiState.value.pendingRequests.isEmpty())
        assertNull(viewModel.uiState.value.pendingError)
        assertFalse(viewModel.uiState.value.pendingLoading)

        core.start()
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && !it.pendingLoading && it.pendingRequests.isNotEmpty()
        }
        val request = loaded.pendingRequests.single()
        assertEquals("dr1", request.requestId)
        assertEquals("iPad Air", request.deviceName)
        assertEquals("ios", request.platform)
        assertEquals(listOf("app"), request.roles)
        assertEquals(
            "ae216c2ef5247a37",
            request.fingerprint,
            "指纹必须原样展示，不截断不重排",
        )
        assertNull(loaded.pendingError)
        assertFalse(loaded.pendingErrorRetryable)
        assertFalse(loaded.pendingBusy)
        assertTrue(client.pendingCalls >= 1, "登录后应自动加载待批准请求")
        assertTrue(client.devicesCalls >= 1, "登录后仍应自动加载设备列表")

        // 「刷新设备」入口：同时刷新设备列表 + 待批准列表。
        val pendingBefore = client.pendingCalls
        val devicesBefore = client.devicesCalls
        viewModel.refreshAll()
        val refreshed = viewModel.uiState.awaitWhere {
            !it.pendingLoading && !it.devicesLoading && it.pendingRequests.isNotEmpty()
        }
        assertTrue(client.pendingCalls > pendingBefore, "刷新入口应刷新待批准列表")
        assertTrue(client.devicesCalls > devicesBefore, "刷新入口应刷新设备列表")
        assertEquals(1, refreshed.pendingRequests.size)
    }

    @Test
    fun `没有待批准请求时为空列表且无错误`() = runBlocking {
        core.start()
        // 先让唯一请求被处理（模拟没有待批准的新设备）。
        core.approvePendingRequest("dr1")
        val viewModel = SettingsViewModel(core, scope)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && !it.pendingLoading && it.devices.isNotEmpty()
        }
        assertTrue(loaded.pendingRequests.isEmpty())
        assertNull(loaded.pendingError)
        assertFalse(loaded.pendingErrorRetryable)
        assertFalse(loaded.pendingBusy)
        assertTrue(loaded.devices.any { it.current }, "设备列表不应受待批准请求影响")
        // 空态文案来自资源（UI 渲染 settings_pending_empty）。
        assertEquals("没有待批准的新设备。", uiText(R.string.settings_pending_empty).resolveForTest())
    }

    @Test
    fun `待批准列表加载失败展示错误并可重试`() = runBlocking {
        core.start()
        val client = PendingFlowClient(core)
        client.pendingFailure = CoreFailure.Transport(
            kind = TransportKind.CONNECT,
            detail = "down",
            retryable = true,
        )
        val viewModel = SettingsViewModel(client, scope)
        val failed = viewModel.uiState.awaitWhere {
            it.account != null && !it.pendingLoading && it.pendingError != null
        }
        assertEquals("网络连接失败，请检查网络后重试", failed.pendingError?.resolveForTest())
        assertTrue(failed.pendingErrorRetryable, "Transport 错误应保留可重试")
        assertTrue(failed.pendingRequests.isEmpty())
        assertTrue(failed.devices.isNotEmpty(), "待批准加载失败不应影响设备列表")

        // 重试：刷新待批准列表成功 → 清空错误并加载请求。
        viewModel.refreshPending()
        val retried = viewModel.uiState.awaitWhere {
            it.pendingError == null && !it.pendingLoading && it.pendingRequests.isNotEmpty()
        }
        assertEquals(1, retried.pendingRequests.size)
        assertFalse(retried.pendingErrorRetryable)
    }

    @Test
    fun `批准成功刷新待批准与设备列表并显示成功提示`() = runBlocking {
        core.start()
        val client = PendingFlowClient(core)
        val viewModel = SettingsViewModel(client, scope)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && !it.pendingLoading && it.pendingRequests.isNotEmpty()
        }
        val request = loaded.pendingRequests.single()

        // 点击「批准」只打开二次确认；取消不调用 core、请求保留。
        viewModel.requestApprove(request)
        val confirm = assertNotNull(viewModel.uiState.value.pendingConfirm)
        assertEquals(PendingDecision.APPROVE, confirm.decision)
        assertEquals(request.requestId, confirm.request.requestId)
        viewModel.dismissPendingConfirm()
        assertNull(viewModel.uiState.value.pendingConfirm)
        assertTrue(client.approvedIds.isEmpty(), "取消二次确认不得调用 approve")
        assertTrue(core.pendingRequests().any { it.requestId == "dr1" })

        // 确认 → approvePendingRequest；成功后提示 + 刷新待批准 + 刷新设备。
        val pendingBefore = client.pendingCalls
        val devicesBefore = client.devicesCalls
        viewModel.requestApprove(request)
        assertEquals(PendingDecision.APPROVE, viewModel.uiState.value.pendingConfirm?.decision)
        viewModel.confirmPendingDecision()
        val done = viewModel.uiState.awaitWhere {
            it.notice != null && it.pendingAction == null && it.pendingRequests.isEmpty()
        }
        assertEquals(listOf("dr1"), client.approvedIds)
        assertEquals("已批准设备：iPad Air", done.notice?.resolveForTest())
        assertNull(done.pendingError)
        assertNull(done.pendingConfirm)
        assertFalse(done.pendingBusy)
        assertTrue(done.pendingRequests.isEmpty())
        assertTrue(core.pendingRequests().isEmpty(), "批准后请求应从 core 的待批准列表消失")
        assertTrue(client.pendingCalls > pendingBefore, "批准成功后应刷新待批准列表")
        assertTrue(client.devicesCalls > devicesBefore, "批准成功后应刷新设备列表")
        assertTrue(done.devices.any { it.deviceId == "d-new" }, "批准后新增设备应出现在设备列表")

        // 提示是一次性可关闭的。
        viewModel.dismissNotice()
        assertNull(viewModel.uiState.value.notice)
    }

    @Test
    fun `拒绝成功刷新待批准列表并显示拒绝提示`() = runBlocking {
        core.start()
        val client = PendingFlowClient(core)
        val viewModel = SettingsViewModel(client, scope)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && !it.pendingLoading && it.pendingRequests.isNotEmpty()
        }
        val request = loaded.pendingRequests.single()
        val pendingBefore = client.pendingCalls
        viewModel.requestReject(request)
        assertEquals(PendingDecision.REJECT, viewModel.uiState.value.pendingConfirm?.decision)
        viewModel.confirmPendingDecision()
        val done = viewModel.uiState.awaitWhere {
            it.notice != null && it.pendingAction == null && it.pendingRequests.isEmpty()
        }
        assertEquals(listOf("dr1"), client.rejectedIds)
        assertTrue(client.approvedIds.isEmpty())
        assertEquals("已拒绝设备：iPad Air", done.notice?.resolveForTest())
        assertNull(done.pendingError)
        assertTrue(done.pendingRequests.isEmpty())
        assertTrue(core.pendingRequests().isEmpty())
        assertTrue(client.pendingCalls > pendingBefore, "拒绝成功后应刷新待批准列表")
        assertEquals(2, done.devices.size, "拒绝不应新增设备")
    }

    @Test
    fun `批准失败按错误码映射并保留可重试`() = runBlocking {
        core.start()
        val client = PendingFlowClient(core)
        client.approveFailure = CoreFailure.Transport(
            kind = TransportKind.TIMEOUT,
            detail = "timeout",
            retryable = true,
        )
        val viewModel = SettingsViewModel(client, scope)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && !it.pendingLoading && it.pendingRequests.isNotEmpty()
        }
        val request = loaded.pendingRequests.single()

        viewModel.requestApprove(request)
        viewModel.confirmPendingDecision()
        val failed = viewModel.uiState.awaitWhere {
            it.pendingError != null && it.pendingAction == null
        }
        assertEquals("网络请求超时，请稍后重试", failed.pendingError?.resolveForTest())
        assertTrue(failed.pendingErrorRetryable, "Transport 错误应保留可重试")
        assertNull(failed.pendingConfirm)
        assertNull(failed.notice)
        assertFalse(failed.pendingBusy)
        assertEquals(1, failed.pendingRequests.size, "失败后保留待批准列表，可再次操作")
        assertTrue(client.approvedIds.isEmpty())

        // 重试入口：刷新待批准列表成功 → 清空错误并保留列表。
        val callsBefore = client.pendingCalls
        viewModel.refreshPending()
        val retried = viewModel.uiState.awaitWhere {
            it.pendingError == null && !it.pendingLoading
        }
        assertTrue(client.pendingCalls > callsBefore)
        assertEquals(1, retried.pendingRequests.size)

        // 不可重试的协议错误：透传 retryable=false，文案来自资源。
        client.approveFailure = protocolFailure(CoreErrorCodes.RATE_LIMITED)
        viewModel.requestApprove(retried.pendingRequests.single())
        viewModel.confirmPendingDecision()
        val rateLimited = viewModel.uiState.awaitWhere {
            it.pendingError != null && it.pendingAction == null
        }
        assertEquals("操作过于频繁，请稍后重试", rateLimited.pendingError?.resolveForTest())
        assertFalse(rateLimited.pendingErrorRetryable)
        assertEquals(1, rateLimited.pendingRequests.size)
    }

    @Test
    fun `待批准操作进行中禁用重复提交`() = runBlocking {
        core.start()
        val client = PendingFlowClient(core)
        val gate = CompletableDeferred<Unit>()
        client.approveGate = gate
        val viewModel = SettingsViewModel(client, scope)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && !it.pendingLoading && it.pendingRequests.isNotEmpty()
        }
        val request = loaded.pendingRequests.single()

        viewModel.requestApprove(request)
        viewModel.confirmPendingDecision()
        val inFlight = viewModel.uiState.value
        assertEquals(
            PendingActionState(requestId = "dr1", decision = PendingDecision.APPROVE),
            inFlight.pendingAction,
        )
        assertTrue(inFlight.pendingBusy)
        assertNull(inFlight.pendingConfirm)
        assertNull(inFlight.notice)

        // 进行中：再次请求 / 确认都被忽略，不会重复调用 core。
        viewModel.requestReject(request)
        assertNull(viewModel.uiState.value.pendingConfirm, "进行中不应打开新的确认弹窗")
        viewModel.requestApprove(request)
        assertNull(viewModel.uiState.value.pendingConfirm)
        viewModel.confirmPendingDecision()
        assertTrue(client.approvedIds.isEmpty(), "进行中不得重复调用 approve")
        assertEquals(inFlight.pendingAction, viewModel.uiState.value.pendingAction)

        // 放行：完成后清空进行中状态、显示提示并刷新列表。
        gate.complete(Unit)
        val done = viewModel.uiState.awaitWhere {
            it.pendingAction == null && it.notice != null && it.pendingRequests.isEmpty()
        }
        assertEquals(listOf("dr1"), client.approvedIds)
        assertEquals("已批准设备：iPad Air", done.notice?.resolveForTest())
        assertFalse(done.pendingBusy)
    }

    @Test
    fun `请求已被其它设备处理时提示并刷新列表`() = runBlocking {
        core.start()
        val viewModel = SettingsViewModel(core, scope)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && !it.pendingLoading && it.pendingRequests.isNotEmpty()
        }
        val request = loaded.pendingRequests.single()
        // 模拟另一台老设备已批准：Fake 再次批准会抛 409 device_request_already_resolved。
        core.approvePendingRequest("dr1")
        assertTrue(core.pendingRequests().isEmpty())

        viewModel.requestApprove(request)
        viewModel.confirmPendingDecision()
        val stale = viewModel.uiState.awaitWhere {
            it.notice != null && it.pendingAction == null && it.pendingRequests.isEmpty()
        }
        assertEquals(
            "该设备请求已被处理（可能已在其它设备上批准或拒绝），列表已刷新",
            stale.notice?.resolveForTest(),
        )
        assertNull(stale.pendingError)
        assertNull(stale.pendingConfirm)
        assertTrue(stale.pendingRequests.isEmpty(), "刷新后不再显示已处理的请求")
    }

    @Test
    fun `请求不存在时按已失效处理并刷新`() = runBlocking {
        core.start()
        val client = PendingFlowClient(core)
        client.approveFailure = protocolFailure(CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND)
        val viewModel = SettingsViewModel(client, scope)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && !it.pendingLoading && it.pendingRequests.isNotEmpty()
        }
        viewModel.requestApprove(loaded.pendingRequests.single())
        viewModel.confirmPendingDecision()
        val stale = viewModel.uiState.awaitWhere {
            it.notice != null && it.pendingAction == null && it.pendingRequests.isEmpty()
        }
        assertEquals("该设备请求不存在或已过期，列表已刷新", stale.notice?.resolveForTest())
        assertNull(stale.pendingError)
        assertTrue(client.approvedIds.isEmpty())
    }

    @Test
    fun `设备名缺失时使用兜底文案`() = runBlocking {
        core.start()
        val client = PendingFlowClient(core)
        val base = core.pendingRequests().single()
        client.pendingOverride = listOf(
            base.copy(deviceName = "   ", platform = null, roles = emptyList()),
        )
        val viewModel = SettingsViewModel(client, scope)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && !it.pendingLoading && it.pendingRequests.isNotEmpty()
        }
        val request = loaded.pendingRequests.single()
        assertEquals("   ", request.deviceName)
        assertNull(request.platform)
        assertTrue(request.roles.isEmpty())

        viewModel.requestReject(request)
        viewModel.confirmPendingDecision()
        val done = viewModel.uiState.awaitWhere { it.notice != null && it.pendingAction == null }
        assertEquals("已拒绝设备：未命名设备", done.notice?.resolveForTest())
        assertTrue(done.pendingRequests.isEmpty(), "刷新后请求消失")
    }

    @Test
    fun `退出登录清空待批准状态`() = runBlocking {
        core.start()
        core.revokeDevice("d2")
        val viewModel = SettingsViewModel(core, scope)
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && !it.pendingLoading && it.pendingRequests.isNotEmpty() &&
                it.devices.any { device -> device.revokedAt != null }
        }
        viewModel.requestApprove(loaded.pendingRequests.single())
        assertNotNull(viewModel.uiState.value.pendingConfirm)
        viewModel.requestPurge(loaded.devices.single { it.revokedAt != null })
        assertNotNull(viewModel.uiState.value.purgeCandidate)

        viewModel.requestLogout()
        viewModel.confirmLogout()
        val loggedOut = viewModel.uiState.awaitWhere {
            it.account == null && it.pendingRequests.isEmpty()
        }
        assertNull(loggedOut.pendingConfirm)
        assertNull(loggedOut.pendingAction)
        assertNull(loggedOut.pendingError)
        assertNull(loggedOut.notice)
        assertFalse(loggedOut.pendingLoading)
        assertFalse(loggedOut.pendingErrorRetryable)
        assertTrue(loggedOut.devices.isEmpty())
        assertNull(loggedOut.purgeCandidate, "退出登录应清空待确认的删除设备操作")
        assertFalse(loggedOut.purging)
        assertNull(loggedOut.revokeCandidate)
        assertFalse(loggedOut.revoking)
    }

    @Test
    fun `清空本机数据清空待批准状态`() = runBlocking {
        core.start()
        core.revokeDevice("d2")
        val viewModel = SettingsViewModel(
            podCore = core,
            scope = scope,
            wipeChallengeGenerator = { "246810" },
        )
        val loaded = viewModel.uiState.awaitWhere {
            it.account != null && !it.pendingLoading && it.pendingRequests.isNotEmpty() &&
                it.devices.any { device -> device.revokedAt != null }
        }
        viewModel.requestReject(loaded.pendingRequests.single())
        assertNotNull(viewModel.uiState.value.pendingConfirm)
        viewModel.requestPurge(loaded.devices.single { it.revokedAt != null })
        assertNotNull(viewModel.uiState.value.purgeCandidate)

        viewModel.openWipeDialog()
        viewModel.updateWipeInput("246810")
        viewModel.confirmWipe()
        val wiped = viewModel.uiState.awaitWhere { it.account == null && it.wipeDialog == null }
        assertTrue(wiped.pendingRequests.isEmpty())
        assertNull(wiped.pendingConfirm)
        assertNull(wiped.pendingAction)
        assertNull(wiped.pendingError)
        assertNull(wiped.notice)
        assertFalse(wiped.pendingLoading)
        assertTrue(wiped.devices.isEmpty())
        assertNull(wiped.purgeCandidate, "清空本机数据应清空待确认的删除设备操作")
        assertFalse(wiped.purging)
        assertNull(wiped.revokeCandidate)
        assertFalse(wiped.revoking)
    }

    // -----------------------------------------------------------------
    // 清空所有聊天记录（设置 → 文件与缓存；普通二次确认）
    // -----------------------------------------------------------------

    @Test
    fun `清空所有聊天记录先弹普通确认 取消不调用 core`() = runBlocking {
        core.start()
        val client = ClearAllChatsTestClient(core)
        val viewModel = SettingsViewModel(client, scope)
        viewModel.uiState.awaitWhere { it.account != null }

        viewModel.requestClearAllChats()
        val dialog = assertNotNull(viewModel.uiState.value.clearAllChatsDialog)
        assertFalse(dialog.clearing)
        assertNull(dialog.error)
        assertNull(viewModel.uiState.value.wipeDialog, "普通确认不是清空本机数据的 6 位数字流程")
        assertTrue(client.calls.isEmpty(), "打开确认框不应调用 core")
        assertEquals(0, client.conversationsCalls)

        // 取消：只关确认框，不调用 core，消息原样保留。
        viewModel.dismissClearAllChats()
        assertNull(viewModel.uiState.value.clearAllChatsDialog)
        assertTrue(client.calls.isEmpty())
        assertTrue(core.messagesLatest("c1").messages.isNotEmpty())

        // 再次打开并确认：确认后才开始「快照 → 清空 → 上报已读」。
        viewModel.requestClearAllChats()
        viewModel.confirmClearAllChats()
        val done = viewModel.uiState.awaitWhere {
            it.clearAllChatsDialog == null && it.notice != null
        }
        assertEquals(1, client.snapshotCalls)
        assertEquals(1, client.clearCalls)
        assertEquals(2, client.markReadCalls.size)
        assertNull(done.banner)
    }

    @Test
    fun `未登录时不能发起清空所有聊天记录 会话结束清理确认框`() = runBlocking {
        val client = ClearAllChatsTestClient(core)
        val viewModel = SettingsViewModel(client, scope)
        assertFalse(viewModel.uiState.value.isAuthenticated)

        // core 未启动（未登录）：入口/确认都不可用。
        viewModel.requestClearAllChats()
        viewModel.confirmClearAllChats()
        assertNull(viewModel.uiState.value.clearAllChatsDialog)
        assertTrue(client.calls.isEmpty())

        core.start()
        viewModel.uiState.awaitWhere { it.isAuthenticated }
        viewModel.requestClearAllChats()
        assertNotNull(viewModel.uiState.value.clearAllChatsDialog)

        // 会话结束（退出/被登出）：确认弹窗随账号状态清掉，之后入口/确认均不可用。
        core.logout()
        viewModel.uiState.awaitWhere { !it.isAuthenticated && it.clearAllChatsDialog == null }
        viewModel.confirmClearAllChats()
        viewModel.requestClearAllChats()
        assertNull(viewModel.uiState.value.clearAllChatsDialog)
        assertTrue(client.calls.isEmpty(), "未登录或会话结束后不应调用清空链路")
    }

    @Test
    fun `清空所有聊天记录先取含隐藏快照再清空并只对lastSeq大于0的会话逐个上报`() = runBlocking {
        core.start()
        core.hideConversation("c2", 123L)
        val client = ClearAllChatsTestClient(core)
        client.snapshotExtra = listOf(
            ConversationSummary(
                conversationId = "c-empty",
                type = ConversationType.DM_USER,
                title = "空会话",
                lastSeq = 0L,
            ),
        )
        val viewModel = SettingsViewModel(client, scope)
        viewModel.uiState.awaitWhere { it.account != null }
        assertEquals(listOf("c1"), core.conversations().map { it.conversationId }, "c2 应为已隐藏")
        assertEquals(
            listOf("c1", "c2"),
            core.conversationsIncludingHidden().map { it.conversationId },
            "会话快照应包含已隐藏的 c2",
        )

        viewModel.requestClearAllChats()
        viewModel.confirmClearAllChats()
        val done = viewModel.uiState.awaitWhere {
            it.clearAllChatsDialog == null && it.notice != null
        }

        assertEquals(0, client.conversationsCalls, "不得改用 conversations() 取快照")
        assertEquals(
            listOf("snapshot", "clearAll", "markRead:c1:45", "markRead:c2:8"),
            client.calls,
            "顺序必须是含隐藏快照 → clearAll → 按快照逐个上报（跳过 lastSeq=0 的 c-empty）",
        )
        assertEquals(listOf("c1" to 45L, "c2" to 8L), client.markReadCalls)
        assertEquals(54, client.lastClearedCount)
        assertNull(done.banner)
        assertEquals("已清空本机所有聊天记录（54 条）", done.notice?.resolveForTest())

        // 本机所有普通会话（含已隐藏）的消息、预览、未读清零；隐藏状态、lastSeq 保留。
        assertTrue(core.messagesLatest("c1").messages.isEmpty())
        assertTrue(core.messagesLatest("c2").messages.isEmpty())
        val includingHidden = core.conversationsIncludingHidden()
        assertEquals(listOf("c1", "c2"), includingHidden.map { it.conversationId })
        assertTrue(includingHidden.all { it.unreadCount == 0 && it.lastPreview == null })
        val c1 = includingHidden.single { it.conversationId == "c1" }
        assertEquals(45L, c1.lastSeq)
        assertEquals(45L, c1.readSeq)
        val c2 = includingHidden.single { it.conversationId == "c2" }
        assertEquals(8L, c2.lastSeq)
        assertEquals(8L, c2.readSeq)
        assertEquals(listOf("c1"), core.conversations().map { it.conversationId }, "清空不改变隐藏状态")
    }

    @Test
    fun `清空所有聊天记录已读上报单项失败仍继续并提示首个失败`() = runBlocking {
        core.start()
        val client = ClearAllChatsTestClient(core)
        client.markReadFailures["c1"] = protocolFailure(CoreErrorCodes.RATE_LIMITED)
        client.markReadFailures["c2"] = protocolFailure(CoreErrorCodes.UNAVAILABLE)
        val viewModel = SettingsViewModel(client, scope)
        viewModel.uiState.awaitWhere { it.account != null }
        viewModel.requestClearAllChats()
        viewModel.confirmClearAllChats()
        val done = viewModel.uiState.awaitWhere {
            it.clearAllChatsDialog == null && it.notice != null
        }

        assertEquals(listOf("c1" to 45L, "c2" to 8L), client.markReadCalls, "c1 失败不应中断后续 c2 上报")
        assertEquals(54, client.lastClearedCount, "已读上报失败不回滚本机清空")
        assertEquals(
            "已清空本机所有聊天记录（54 条）；已读上报失败：操作过于频繁，请稍后重试",
            done.notice?.resolveForTest(),
            "提示带首个失败的映射文案，不是后一个错误",
        )
        assertNull(done.banner)
        assertTrue(core.messagesLatest("c1").messages.isEmpty())
        assertTrue(core.messagesLatest("c2").messages.isEmpty())
        val c1 = core.conversationsIncludingHidden().single { it.conversationId == "c1" }
        assertEquals(45L, c1.lastSeq, "清空不改 lastSeq")
        assertEquals(43L, c1.readSeq, "上报失败未推进本机 readSeq（Fake 在抛错前不调用 markRead）")
        assertEquals(0, c1.unreadCount, "本机未读已被 clearAll 清零")
    }

    @Test
    fun `清空所有聊天记录取快照失败不清空 保留弹窗报错并可重试`() = runBlocking {
        core.start()
        val client = ClearAllChatsTestClient(core)
        client.snapshotFailure = protocolFailure(CoreErrorCodes.UNAVAILABLE)
        val viewModel = SettingsViewModel(client, scope)
        viewModel.uiState.awaitWhere { it.account != null }
        viewModel.requestClearAllChats()
        viewModel.confirmClearAllChats()
        val failed = viewModel.uiState.awaitWhere {
            it.clearAllChatsDialog?.let { dialog -> !dialog.clearing && dialog.error != null } == true
        }
        assertEquals("服务暂不可用，请稍后重试", failed.clearAllChatsDialog?.error?.resolveForTest())
        assertNull(failed.notice)
        assertNull(failed.banner)
        assertEquals(listOf("snapshot"), client.calls)
        assertEquals(0, client.clearCalls, "快照失败不得调用 clearAll")
        assertTrue(client.markReadCalls.isEmpty())
        assertTrue(core.messagesLatest("c1").messages.isNotEmpty(), "快照失败时本机消息应保留")

        // 弹窗仍在且恢复可点：重试后走完整流程并成功。
        viewModel.confirmClearAllChats()
        val done = viewModel.uiState.awaitWhere {
            it.clearAllChatsDialog == null && it.notice != null
        }
        assertEquals(2, client.snapshotCalls)
        assertEquals(1, client.clearCalls)
        assertEquals("已清空本机所有聊天记录（54 条）", done.notice?.resolveForTest())
        assertTrue(core.messagesLatest("c1").messages.isEmpty())
    }

    @Test
    fun `清空所有聊天记录清空失败显示错误并保留可重试状态`() = runBlocking {
        core.start()
        val client = ClearAllChatsTestClient(core)
        client.clearFailure = protocolFailure(CoreErrorCodes.UNAVAILABLE)
        val viewModel = SettingsViewModel(client, scope)
        viewModel.uiState.awaitWhere { it.account != null }
        viewModel.requestClearAllChats()
        viewModel.confirmClearAllChats()
        val failed = viewModel.uiState.awaitWhere {
            it.clearAllChatsDialog?.let { dialog -> !dialog.clearing && dialog.error != null } == true
        }
        assertEquals("服务暂不可用，请稍后重试", failed.clearAllChatsDialog?.error?.resolveForTest())
        assertNull(failed.notice)
        assertEquals(1, client.snapshotCalls)
        assertEquals(1, client.clearCalls)
        assertTrue(client.markReadCalls.isEmpty(), "清空失败后不得上报已读")
        assertTrue(core.messagesLatest("c1").messages.isNotEmpty(), "清空失败时本机消息应保留")

        // 错误后同一弹窗仍可重试：再次确认重新取快照并成功。
        viewModel.confirmClearAllChats()
        val done = viewModel.uiState.awaitWhere {
            it.clearAllChatsDialog == null && it.notice != null
        }
        assertEquals(2, client.snapshotCalls)
        assertEquals(2, client.clearCalls)
        assertEquals("已清空本机所有聊天记录（54 条）", done.notice?.resolveForTest())
    }

    @Test
    fun `清空所有聊天记录进行中忽略重复确认取消与重新打开`() = runBlocking {
        core.start()
        val client = ClearAllChatsTestClient(core)
        val gate = CompletableDeferred<Unit>()
        client.clearGate = gate
        val viewModel = SettingsViewModel(client, scope)
        viewModel.uiState.awaitWhere { it.account != null }
        viewModel.requestClearAllChats()
        viewModel.confirmClearAllChats()

        val inFlight = assertNotNull(viewModel.uiState.value.clearAllChatsDialog)
        assertTrue(inFlight.clearing)
        assertEquals(1, client.snapshotCalls)
        assertEquals(1, client.clearCalls, "确认后应已进入 clearAll 并挂在闸门上")

        // 进行中：重复确认、取消、重新打开全部被忽略，不能再次进入快照/清空。
        viewModel.confirmClearAllChats()
        viewModel.dismissClearAllChats()
        viewModel.requestClearAllChats()
        assertEquals(1, client.snapshotCalls)
        assertEquals(1, client.clearCalls)
        assertTrue(viewModel.uiState.value.clearAllChatsDialog?.clearing == true)
        assertTrue(client.markReadCalls.isEmpty())

        gate.complete(Unit)
        val done = viewModel.uiState.awaitWhere {
            it.clearAllChatsDialog == null && it.notice != null
        }
        assertEquals(1, client.snapshotCalls)
        assertEquals(1, client.clearCalls)
        assertEquals(2, client.markReadCalls.size)
        assertEquals("已清空本机所有聊天记录（54 条）", done.notice?.resolveForTest())

        // 成功关闭弹窗后再次确认也是无操作（不会重复清空）。
        viewModel.confirmClearAllChats()
        assertEquals(1, client.clearCalls)
    }

    @Test
    fun `清空所有聊天记录文案对齐桌面普通二次确认`() {
        assertEquals("文件与缓存", TestUiStrings.template("settings_section_files_cache"))
        assertEquals("清空所有聊天记录…", TestUiStrings.template("settings_clear_all_chats_entry"))
        assertEquals("清空所有聊天记录？", TestUiStrings.template("settings_clear_all_chats_dialog_title"))
        assertEquals(
            "将清除本机所有会话的消息、列表预览与未读标记，并向服务端上报全部已读；服务端消息和其他设备不受影响。Pod系统通知不在范围内。",
            TestUiStrings.template("settings_clear_all_chats_dialog_message"),
        )
        assertEquals("本机删除后无法恢复。", TestUiStrings.template("settings_clear_all_chats_dialog_irreversible"))
        assertEquals("清空所有聊天记录", TestUiStrings.template("settings_clear_all_chats_confirm"))
        assertEquals("取消", TestUiStrings.template("settings_cancel"))
        assertEquals(
            "已清空本机所有聊天记录（%1\$d 条）；已读上报失败：%2\$s",
            TestUiStrings.template("settings_clear_all_chats_notice_read_failed"),
        )
    }

    // -----------------------------------------------------------------
    // 下载位置（App 级偏好：SAF tree URI；登出/wipe 不清）
    // -----------------------------------------------------------------

    @Test
    fun `下载位置从偏好投影 设置与恢复默认会持久化并提示`() = runBlocking {
        val tree = "content://com.android.externalstorage.documents/tree/primary%3ADownload%2FPod"
        val prefs = InMemoryAppPrefs(attachmentDownloadTreeUri = tree)
        val viewModel = SettingsViewModel(core, scope, appPrefs = prefs)
        assertEquals(tree, viewModel.uiState.value.attachmentDownloadTreeUri)
        assertFalse(viewModel.uiState.value.isAuthenticated, "下载位置是 App 级偏好，不依赖登录")

        val next = "content://tree/custom-location"
        viewModel.setAttachmentDownloadLocation(next)
        assertEquals(next, prefs.attachmentDownloadTreeUri.value)
        assertEquals(next, viewModel.uiState.value.attachmentDownloadTreeUri)
        assertEquals("下载位置已更改", viewModel.uiState.value.notice?.resolveForTest())
        assertNull(viewModel.uiState.value.banner)

        // 空白 URI 忽略，不覆盖已选目录。
        viewModel.setAttachmentDownloadLocation("   ")
        assertEquals(next, prefs.attachmentDownloadTreeUri.value)

        // 选择器/持久授权失败：旧值保留，错误横幅显示，提示清空。
        viewModel.onAttachmentDownloadLocationFailed()
        assertEquals(next, viewModel.uiState.value.attachmentDownloadTreeUri)
        assertEquals("无法使用所选文件夹，请重试", viewModel.uiState.value.banner?.resolveForTest())
        assertNull(viewModel.uiState.value.notice)

        viewModel.resetAttachmentDownloadLocation()
        assertNull(prefs.attachmentDownloadTreeUri.value)
        assertNull(viewModel.uiState.value.attachmentDownloadTreeUri)
        assertEquals("已恢复默认下载位置", viewModel.uiState.value.notice?.resolveForTest())
        assertNull(viewModel.uiState.value.banner)
    }

    @Test
    fun `下载位置偏好登出保留`() = runBlocking {
        core.start()
        val tree = "content://tree/keep-after-logout"
        val prefs = InMemoryAppPrefs(attachmentDownloadTreeUri = tree)
        val viewModel = SettingsViewModel(core, scope, appPrefs = prefs)
        viewModel.uiState.awaitWhere { it.account != null }
        assertEquals(tree, viewModel.uiState.value.attachmentDownloadTreeUri)

        viewModel.requestLogout()
        viewModel.confirmLogout()
        viewModel.uiState.awaitWhere { it.account == null }
        assertEquals(tree, prefs.attachmentDownloadTreeUri.value)
        assertEquals(tree, viewModel.uiState.value.attachmentDownloadTreeUri)

        // 登出后仍可修改（不是账号数据）。
        val next = "content://tree/logged-out-change"
        viewModel.setAttachmentDownloadLocation(next)
        assertEquals(next, prefs.attachmentDownloadTreeUri.value)
        assertEquals(next, viewModel.uiState.value.attachmentDownloadTreeUri)
    }

    @Test
    fun `下载位置偏好清空本机数据后保留`() = runBlocking {
        core.start()
        val tree = "content://tree/keep-after-wipe"
        val prefs = InMemoryAppPrefs(attachmentDownloadTreeUri = tree)
        val viewModel = SettingsViewModel(
            podCore = core,
            scope = scope,
            wipeChallengeGenerator = { "246810" },
            appPrefs = prefs,
        )
        viewModel.uiState.awaitWhere { it.account != null }
        viewModel.openWipeDialog()
        viewModel.updateWipeInput("246810")
        viewModel.confirmWipe()
        viewModel.uiState.awaitWhere { it.account == null && it.wipeDialog == null }

        assertEquals(tree, prefs.attachmentDownloadTreeUri.value)
        assertEquals(tree, viewModel.uiState.value.attachmentDownloadTreeUri)
    }

    @Test
    fun `清空本地缓存删除附件与share副本并回到非清空中状态`() = runBlocking {
        core.start()
        val cacheDir = Files.createTempDirectory("pod-settings-cache-test").toFile()
        try {
            val bodyId = "a".repeat(32)
            val body = File(cacheDir, bodyId).apply { writeText("cached") }
            val shareDir = File(cacheDir, "share/$bodyId").apply { mkdirs() }
            val copy = File(shareDir, "cat.png").apply { writeText("shared copy") }
            val viewModel = SettingsViewModel(core, scope, attachmentCacheDir = cacheDir)
            viewModel.uiState.awaitWhere { it.account != null }

            viewModel.clearAttachmentCache()
            val done = viewModel.uiState.awaitWhere {
                it.notice?.resolveForTest() == "已清空本地缓存" && !it.attachmentCacheClearing
            }

            assertFalse(body.exists(), "清缓存必须删除附件缓存本体")
            assertFalse(copy.exists(), "清缓存也必须删除 share 临时副本")
            assertTrue(cacheDir.isDirectory, "保留缓存根目录")
            assertEquals(0, cacheDir.listFiles()?.size ?: 0)
            assertTrue(done.notice != null)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    private fun protocolFailure(
        code: String,
        serverMessage: String = "server says",
    ): CoreFailure.Protocol = CoreFailure.Protocol(
        code = code,
        httpStatus = 400,
        serverMessage = serverMessage,
        retryable = false,
    )
}

/**
 * 测试用 `PodCoreClient` 包装：委托 [FakePodCoreClient]，只覆盖设备 / 待批准相关方法。
 *
 * 用途：
 * - 统计 `pendingRequests()` / `devices()` 调用次数，验证批准/拒绝/刷新后确实重新拉取；
 * - 一次性注入失败（[approveFailure] / [rejectFailure] / [pendingFailure]）；
 * - 用 [approveGate] 让 approve 挂起，观察「进行中」状态与防重复；
 * - 统计/挂起/注入 `renameDevice` 失败（[renameCalls] / [renamed] / [renameGate] / [renameFailure]）；
 * - 批准成功后把新设备加入 `devices()` 结果（Fake 不模拟真实 core 的「批准 → 新设备入列」）；
 * - 用 [pendingOverride] 模拟已处理/过期请求不再出现在列表、或设备名缺失等边界数据。
 */
private class PendingFlowClient(
    private val delegate: FakePodCoreClient,
) : PodCoreClient by delegate {

    var pendingCalls: Int = 0
    var devicesCalls: Int = 0
    val approvedIds: MutableList<String> = mutableListOf()
    val rejectedIds: MutableList<String> = mutableListOf()
    var purgeCalls: Int = 0
        private set

    var renameCalls: Int = 0
        private set
    val renamed: MutableList<Pair<String, String>> = mutableListOf()

    /** 非空时 `renameDevice` 先等待该闸门（用于观察「保存中」状态与防重复）。 */
    var renameGate: CompletableDeferred<Unit>? = null

    /** 非空时下一次 `renameDevice` 直接失败（一次性；不调用 delegate）。 */
    var renameFailure: CoreFailure? = null

    /** 非空时 `purgeDevice` 先等待该闸门（用于观察「删除中」状态与防重复）。 */
    var purgeGate: CompletableDeferred<Unit>? = null

    /** 非空时 approve 先等待该闸门（用于观察「批准中」状态）；取走后自动清空。 */
    var approveGate: CompletableDeferred<Unit>? = null

    var approveFailure: CoreFailure? = null
    var rejectFailure: CoreFailure? = null
    var pendingFailure: CoreFailure? = null

    /** 批准成功后设备列表新增的设备（真实 core 会在批准后把新设备加入设备列表）。 */
    var approvedNewDevice: DeviceInfo? = null

    /** 非空时覆盖 `pendingRequests()` 返回（模拟请求已被处理/过期或边界字段）。 */
    var pendingOverride: List<PendingRequest>? = null

    override suspend fun pendingRequests(): List<PendingRequest> {
        pendingCalls += 1
        pendingFailure?.let { failure ->
            pendingFailure = null
            throw CoreException(failure)
        }
        return pendingOverride ?: delegate.pendingRequests()
    }

    override suspend fun devices(): List<DeviceInfo> {
        devicesCalls += 1
        val extra = approvedNewDevice?.let { listOf(it) }.orEmpty()
        return delegate.devices() + extra
    }

    override suspend fun approvePendingRequest(requestId: String) {
        approveGate?.let { gate ->
            approveGate = null
            gate.await()
        }
        approveFailure?.let { failure ->
            approveFailure = null
            if (failure is CoreFailure.Protocol && failure.code in STALE_CODES) {
                pendingOverride = emptyList()
            }
            throw CoreException(failure)
        }
        delegate.approvePendingRequest(requestId)
        pendingOverride = null
        approvedIds += requestId
        approvedNewDevice = DeviceInfo(
            deviceId = "d-new",
            name = "新设备",
            platform = "windows",
            roles = listOf("app"),
            fingerprint = "0123456789abcdef",
            current = false,
        )
    }

    override suspend fun rejectPendingRequest(requestId: String) {
        rejectFailure?.let { failure ->
            rejectFailure = null
            if (failure is CoreFailure.Protocol && failure.code in STALE_CODES) {
                pendingOverride = emptyList()
            }
            throw CoreException(failure)
        }
        delegate.rejectPendingRequest(requestId)
        pendingOverride = null
        rejectedIds += requestId
    }

    override suspend fun purgeDevice(deviceId: String) {
        purgeCalls += 1
        purgeGate?.let { gate ->
            purgeGate = null
            gate.await()
        }
        delegate.purgeDevice(deviceId)
    }

    override suspend fun renameDevice(deviceId: String, name: String): DeviceInfo {
        renameCalls += 1
        renamed += deviceId to name
        renameGate?.let { gate ->
            renameGate = null
            gate.await()
        }
        renameFailure?.let { failure ->
            renameFailure = null
            throw CoreException(failure)
        }
        return delegate.renameDevice(deviceId, name)
    }

    private companion object {
        val STALE_CODES: Set<String> = setOf(
            CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED,
            CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND,
            CoreErrorCodes.REQUEST_NOT_PENDING,
        )
    }
}

/**
 * 测试用 `PodCoreClient` 包装：委托 [FakePodCoreClient]，只覆盖「清空所有聊天记录」链路。
 *
 * - [calls] 按调用顺序记录 snapshot / clearAll / markRead:id:seq；
 * - [snapshotExtra] 追加到真实快照（用于构造 lastSeq = 0 的会话边界）；
 * - [snapshotFailure] / [clearFailure] / [markReadFailures] 一次性失败注入；
 * - [clearGate] 挂起 clearAllConversationMessages，用于观察进行中状态与防重复提交。
 */
private class ClearAllChatsTestClient(
    private val delegate: FakePodCoreClient,
) : PodCoreClient by delegate {

    val calls: MutableList<String> = mutableListOf()
    val markReadCalls: MutableList<Pair<String, Long>> = mutableListOf()
    var conversationsCalls: Int = 0
        private set
    var snapshotCalls: Int = 0
        private set
    var clearCalls: Int = 0
        private set
    var lastClearedCount: Int? = null
        private set

    var snapshotExtra: List<ConversationSummary> = emptyList()
    var snapshotFailure: CoreFailure? = null
    var clearFailure: CoreFailure? = null
    val markReadFailures: MutableMap<String, CoreFailure> = mutableMapOf()
    var clearGate: CompletableDeferred<Unit>? = null

    override suspend fun conversations(limit: Int): List<ConversationSummary> {
        conversationsCalls += 1
        return delegate.conversations(limit)
    }

    override suspend fun conversationsIncludingHidden(limit: Int): List<ConversationSummary> {
        snapshotCalls += 1
        calls += "snapshot"
        snapshotFailure?.let { failure ->
            snapshotFailure = null
            throw CoreException(failure)
        }
        return delegate.conversationsIncludingHidden(limit) + snapshotExtra
    }

    override suspend fun clearAllConversationMessages(): Int {
        clearCalls += 1
        calls += "clearAll"
        clearGate?.let { gate ->
            clearGate = null
            gate.await()
        }
        clearFailure?.let { failure ->
            clearFailure = null
            throw CoreException(failure)
        }
        return delegate.clearAllConversationMessages().also { lastClearedCount = it }
    }

    override suspend fun markRead(conversationId: String, readSeq: Long) {
        calls += "markRead:$conversationId:$readSeq"
        markReadCalls += conversationId to readSeq
        markReadFailures.remove(conversationId)?.let { failure ->
            throw CoreException(failure)
        }
        delegate.markRead(conversationId, readSeq)
    }
}

/** 测试用通知权限/系统开关状态（可变，便于模拟权限授予/拒绝/系统关闭）。 */
private class FakeNotificationPermission(
    var systemEnabled: Boolean,
    var runtimeRequired: Boolean,
) : NotificationPermissionChecker {
    override fun isSystemEnabled(): Boolean = systemEnabled

    override fun needsRuntimePermission(): Boolean = runtimeRequired
}

/** 测试用「发送测试通知」端口：记录投递次数。 */
private class FakeNotificationTester(var posted: Boolean = true) : NotificationTester {
    var calls: Int = 0
        private set

    override fun showTestNotification(): Boolean {
        calls += 1
        return posted
    }
}

/** 等待 UiState 满足条件（2s 超时；`Unconfined` 下通常已同步就绪）。 */
private suspend fun <T> StateFlow<T>.awaitWhere(predicate: (T) -> Boolean): T =
    withTimeout(2_000) { first(predicate) }
