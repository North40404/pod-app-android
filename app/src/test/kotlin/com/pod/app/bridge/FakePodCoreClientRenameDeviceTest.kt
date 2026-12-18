package com.pod.app.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * 设备名规则（2026-12-15 18:22）：Fake `renameDevice` 仅当前设备可改名；名字 trim 后 1–32 字符且
 * 不含控制字符；失败不改状态；成功仅更新 `deviceStore` 的 `name` 并返回 `DeviceInfo(current=true)`。
 * 错误码与真实 core/服务端同口径：403 `forbidden_device` / 400 `invalid_device_name` / 404 `device_not_found`。
 */
class FakePodCoreClientRenameDeviceTest {

    private val now = 1_766_000_000_000L

    private suspend fun failureOf(block: suspend () -> Unit): CoreFailure {
        try {
            block()
        } catch (e: CoreException) {
            return e.failure
        }
        throw AssertionError("expected CoreException")
    }

    private fun assertProtocol(failure: CoreFailure, status: Int, code: String) {
        assertTrue(failure is CoreFailure.Protocol, "expected Protocol, got $failure")
        assertEquals(status, failure.status)
        assertEquals(code, failure.code)
    }

    @Test
    fun renameCurrentDeviceTrimsNameUpdatesOnlyThatFieldAndReturnsCurrentDevice() = runBlocking {
        val fake = FakePodCoreClient(FakePodCoreConfig(now = { now }))
        val recorder = CoreEventRecorder(fake)
        try {
            fake.start()
            recorder.clear()
            val before = fake.devices()
            val currentBefore = before.single { it.current }
            val otherBefore = before.single { !it.current }

            val renamed = fake.renameDevice("d1", "  我的手机  ")

            assertEquals("d1", renamed.deviceId)
            assertEquals("我的手机", renamed.name)
            assertTrue(renamed.current)
            assertNull(renamed.revokedAt)
            // 除 name 外其它字段原样保留。
            assertEquals(currentBefore.copy(name = "我的手机"), renamed)
            // devices() 反映新名字；当前设备仍在最前；其它设备完全不受影响。
            val after = fake.devices()
            assertEquals(listOf("d1", "d2"), after.map { it.deviceId })
            assertEquals("我的手机", after[0].name)
            assertEquals(otherBefore, after[1])
            assertTrue(recorder.events.isEmpty(), "rename emits no core event")
        } finally {
            recorder.close()
            fake.stop()
        }
    }

    @Test
    fun renameRejectsOtherMissingAndRevokedDevicesWithServerCodes() = runBlocking {
        val fake = FakePodCoreClient(FakePodCoreConfig(now = { now }))
        try {
            fake.start()
            val before = fake.devices()

            // 其它未吊销设备（存在但非当前）→ 403 forbidden_device；名字不变。
            assertProtocol(
                failureOf { fake.renameDevice("d2", "越权改名") },
                403,
                CoreErrorCodes.FORBIDDEN_DEVICE,
            )
            assertEquals("Windows 桌面", fake.devices().single { it.deviceId == "d2" }.name)
            // 非法名字也要先被「仅当前设备」拦截（与 server 校验顺序一致）。
            assertProtocol(
                failureOf { fake.renameDevice("d2", "   ") },
                403,
                CoreErrorCodes.FORBIDDEN_DEVICE,
            )

            // 不存在 → 404 device_not_found。
            assertProtocol(
                failureOf { fake.renameDevice("d404", "x") },
                404,
                CoreErrorCodes.DEVICE_NOT_FOUND,
            )

            // 已吊销 → 404 device_not_found（不暴露/不允许改已吊销行）。
            fake.seedRevokedDevice(deviceId = "d9", name = "旧平板")
            assertProtocol(
                failureOf { fake.renameDevice("d9", "新名字") },
                404,
                CoreErrorCodes.DEVICE_NOT_FOUND,
            )
            assertEquals("旧平板", fake.devices().single { it.deviceId == "d9" }.name)

            // 全部失败后原有设备（除新 seed 的 d9 行）状态不变。
            assertEquals(
                before.map { it.deviceId to it.name },
                fake.devices().filter { it.deviceId != "d9" }.map { it.deviceId to it.name },
            )
        } finally {
            fake.stop()
        }
    }

    @Test
    fun renameValidatesTrimmedNameLengthAndControlCharacters() = runBlocking {
        val fake = FakePodCoreClient(FakePodCoreConfig(now = { now }))
        try {
            fake.start()
            val original = fake.devices().single { it.current }.name
            val badNames = listOf(
                "",
                "   ",
                "\t\n",
                "a".repeat(33),
                "bad\nname",
                "名字\u0000尾",
            )
            for (bad in badNames) {
                assertProtocol(
                    failureOf { fake.renameDevice("d1", bad) },
                    400,
                    CoreErrorCodes.INVALID_DEVICE_NAME,
                )
            }
            assertEquals(original, fake.devices().single { it.current }.name, "invalid names must not change state")

            // 边界：trim 后 1 字符 / 32 字符合法（多字节字符按码点计）。
            assertEquals("A", fake.renameDevice("d1", "  A  ").name)
            val thirtyTwo = "名".repeat(32)
            assertEquals(thirtyTwo, fake.renameDevice("d1", thirtyTwo).name)
            assertEquals(thirtyTwo, fake.devices().single { it.current }.name)
        } finally {
            fake.stop()
        }
    }

    @Test
    fun renameRequiresRunningAndAuthenticatedAndHonorsFailureHook() = runBlocking {
        val notStarted = FakePodCoreClient()
        assertEquals(
            CoreFailure.NotReady("core 未启动：先调用 start()"),
            failureOf { notStarted.renameDevice("d1", "x") },
        )

        val loggedOut = FakePodCoreClient(FakePodCoreConfig(startAuthenticated = false))
        try {
            loggedOut.start()
            assertEquals(
                CoreFailure.AuthRequired("login_required"),
                failureOf { loggedOut.renameDevice("d1", "x") },
            )
        } finally {
            loggedOut.stop()
        }

        val fake = FakePodCoreClient(FakePodCoreConfig(now = { now }))
        try {
            fake.start()
            val before = fake.devices().single { it.current }
            fake.failNextRenameDevice = CoreFailure.Transport(TransportKind.CONNECT, "offline", true)
            assertEquals(
                CoreFailure.Transport(TransportKind.CONNECT, "offline", true),
                failureOf { fake.renameDevice("d1", "新名字") },
            )
            assertNull(fake.failNextRenameDevice, "failNextRenameDevice must be one-shot")
            assertEquals(before, fake.devices().single { it.current }, "injected failure must not change the device")
            // 钩子消费后重试成功。
            assertEquals("新名字", fake.renameDevice("d1", "新名字").name)
        } finally {
            fake.stop()
        }
    }

    @Test
    fun newDeviceEnrollmentUsesServerDefaultNameAndCanThenBeRenamed() = runBlocking {
        val fake = FakePodCoreClient(FakePodCoreConfig(startAuthenticated = false, now = { now }))
        try {
            fake.start()
            val enrollment = fake.beginNewDeviceEnrollment("acc0000000001", "pw")
            assertEquals("Pod移动端", enrollment.deviceName)
            fake.pollNewDeviceEnrollment(enrollment.requestId)
            fake.pollNewDeviceEnrollment(enrollment.requestId)
            fake.completeNewDeviceEnrollment(enrollment.requestId)

            val current = fake.devices().single { it.current }
            assertEquals(enrollment.deviceId, current.deviceId)
            assertEquals("Pod移动端", current.name)

            // 入网后的新当前设备可改名；旧种子设备 d1 此时是非当前设备 → 403。
            val renamed = fake.renameDevice(current.deviceId, "  新手机  ")
            assertEquals("新手机", renamed.name)
            assertTrue(renamed.current)
            assertProtocol(
                failureOf { fake.renameDevice("d1", "旧设备改名") },
                403,
                CoreErrorCodes.FORBIDDEN_DEVICE,
            )
        } finally {
            fake.stop()
        }
    }
}
