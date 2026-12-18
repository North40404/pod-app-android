package com.pod.app.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * FakePodCoreClient 的 M4 语义（14-M4契约 §3.1/§3.2/§4.1）：
 * - `revokeDevice` 保留设备行并写 `revokedAt`（与真实 core/服务端一致）；
 * - `purgeDevice`：已吊销 → 删除行；当前设备/未吊销/不存在 → 400/409/404 协议码；
 * - `deleteAgent`：仅移出 agentStore，不改会话/消息；
 * - `seedRevokedDevice` / `failNextPurgeDevice` / `failNextDeleteAgent` 钩子；
 * - `simulateDeviceRequest` 与 approve/reject 的 resolved 事件。
 */
class FakePodCoreClientM4Test {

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
        assertFalse(failure.retryable, "M4 purge/delete protocol errors are not retryable")
    }

    // ==================================================================
    // 吊销保留行 + purge
    // ==================================================================

    @Test
    fun revokeRetainsRowWithRevokedAtAndPurgeRemovesRevokedRowOnly() = runBlocking {
        val fake = FakePodCoreClient(FakePodCoreConfig(now = { now }))
        val recorder = CoreEventRecorder(fake)
        try {
            fake.start()
            recorder.clear()
            assertEquals(listOf("d1", "d2"), fake.devices().map { it.deviceId })

            fake.revokeDevice("d2")

            // M4：吊销不再删行；revokedAt = now（与真实 core 一致，供后续 purge）。
            val revoked = fake.devices().single { it.deviceId == "d2" }
            assertEquals(now, revoked.revokedAt)
            assertFalse(revoked.current)
            // 重复吊销是幂等的：保留原 revokedAt（不刷新时间）。
            fake.revokeDevice("d2")
            assertEquals(now, fake.devices().single { it.deviceId == "d2" }.revokedAt)
            assertTrue(recorder.events.isEmpty(), "revoke must not emit core events")

            fake.purgeDevice("d2")
            assertEquals(listOf("d1"), fake.devices().map { it.deviceId })
            assertTrue(fake.devices().single().current)
            assertTrue(recorder.events.isEmpty(), "purge success emits no core event")

            // 重复 purge（已删）→ 404 device_not_found。
            assertProtocol(failureOf { fake.purgeDevice("d2") }, 404, CoreErrorCodes.DEVICE_NOT_FOUND)
        } finally {
            recorder.close()
            fake.stop()
        }
    }

    @Test
    fun purgeRejectsCurrentNotRevokedAndMissingWithProtocolCodes() = runBlocking {
        val fake = FakePodCoreClient(FakePodCoreConfig(now = { now }))
        try {
            fake.start()
            // 当前设备（未吊销）→ 400 cannot_purge_current_device（优先于 device_not_revoked）。
            assertProtocol(
                failureOf { fake.purgeDevice("d1") },
                400,
                CoreErrorCodes.CANNOT_PURGE_CURRENT_DEVICE,
            )
            // 存在但未吊销 → 409 device_not_revoked。
            assertProtocol(
                failureOf { fake.purgeDevice("d2") },
                409,
                CoreErrorCodes.DEVICE_NOT_REVOKED,
            )
            // 不存在 → 404 device_not_found。
            assertProtocol(
                failureOf { fake.purgeDevice("d404") },
                404,
                CoreErrorCodes.DEVICE_NOT_FOUND,
            )
            // 空白 id → 400 invalid_request（对齐 core 的 trim + 非空校验）。
            assertProtocol(failureOf { fake.purgeDevice("   ") }, 400, CoreErrorCodes.INVALID_REQUEST)
            // 失败不改状态：d1 当前、d2 仍在。
            assertEquals(listOf("d1", "d2"), fake.devices().map { it.deviceId })

            // 一次性注入失败原样保留协议信封（code/status/retryable/details）。
            fake.failNextPurgeDevice = CoreFailure.Protocol(
                code = CoreErrorCodes.RATE_LIMITED,
                httpStatus = 429,
                serverMessage = "slow down",
                retryable = true,
                details = """{"retryAfterMs":1000}""",
            )
            val injected = failureOf { fake.purgeDevice("d2") }
            assertEquals(CoreErrorCodes.RATE_LIMITED, injected.code)
            assertEquals(429, injected.status)
            assertTrue(injected.retryable)
            assertEquals("""{"retryAfterMs":1000}""", injected.details)
            assertNull(fake.failNextPurgeDevice, "failNextPurgeDevice must be one-shot")
            // 钩子已消费 → 回到真实语义（未吊销 → 409）。
            assertProtocol(
                failureOf { fake.purgeDevice("d2") },
                409,
                CoreErrorCodes.DEVICE_NOT_REVOKED,
            )
        } finally {
            fake.stop()
        }
    }

    @Test
    fun seedRevokedDeviceAddsPurgeableRowWithoutChangingDefaultSeed() = runBlocking {
        val fake = FakePodCoreClient(FakePodCoreConfig(now = { now }))
        try {
            fake.start()
            assertEquals(listOf("d1", "d2"), fake.devices().map { it.deviceId })

            val seeded = fake.seedRevokedDevice(
                deviceId = "d9",
                name = "旧平板",
                revokedAt = now - 10_000L,
            )
            assertEquals("d9", seeded.deviceId)
            assertEquals(now - 10_000L, seeded.revokedAt)
            assertFalse(seeded.current)

            val listed = fake.devices().single { it.deviceId == "d9" }
            assertEquals("旧平板", listed.name)
            assertEquals(now - 10_000L, listed.revokedAt)
            // 默认两台不受影响；新种子立即可 purge。
            assertEquals(3, fake.devices().size)
            fake.purgeDevice("d9")
            assertEquals(listOf("d1", "d2"), fake.devices().map { it.deviceId })

            // 同 id 重复 seed → 替换行（不重复）。
            fake.seedRevokedDevice(deviceId = "d9", name = "第一版")
            fake.seedRevokedDevice(deviceId = "d9", name = "第二版")
            assertEquals(3, fake.devices().size)
            assertEquals(1, fake.devices().count { it.deviceId == "d9" })
            assertEquals("第二版", fake.devices().single { it.deviceId == "d9" }.name)
        } finally {
            fake.stop()
        }
    }

    // ==================================================================
    // deleteAgent
    // ==================================================================

    @Test
    fun deleteAgentRemovesOnlyAgentEntryAndKeepsConversationsAndMessages() = runBlocking {
        val fake = FakePodCoreClient()
        val recorder = CoreEventRecorder(fake)
        try {
            fake.start()
            recorder.clear()
            val beforeConversations = fake.conversations()
            val beforeC1 = fake.messagesLatest("c1")
            val beforeC2 = fake.messagesLatest("c2")
            assertEquals(listOf("a1"), fake.agents().map { it.agentId })

            fake.deleteAgent("a1")

            assertTrue(fake.agents().isEmpty())
            assertEquals(beforeConversations, fake.conversations(), "conversations must stay intact")
            assertEquals(beforeC1, fake.messagesLatest("c1"), "c1 messages/history must stay intact")
            assertEquals(beforeC2, fake.messagesLatest("c2"))
            assertTrue(recorder.events.isEmpty(), "deleteAgent success emits no core event")
            // 重复删除 → 404 agent_not_found。
            assertProtocol(failureOf { fake.deleteAgent("a1") }, 404, CoreErrorCodes.AGENT_NOT_FOUND)
            assertProtocol(failureOf { fake.deleteAgent("   ") }, 400, CoreErrorCodes.INVALID_REQUEST)

            // 一次性失败钩子：原样透传，且不改 agentStore。
            val created = fake.createAgent("新联系人")
            fake.failNextDeleteAgent = CoreFailure.Transport(TransportKind.CONNECT, "offline", true)
            val injected = failureOf { fake.deleteAgent(created.agentId) }
            assertEquals(CoreFailure.Transport(TransportKind.CONNECT, "offline", true), injected)
            assertNull(fake.failNextDeleteAgent, "failNextDeleteAgent must be one-shot")
            assertTrue(fake.agents().any { it.agentId == created.agentId }, "injected failure must not delete")
            fake.deleteAgent(created.agentId)
            assertTrue(fake.agents().isEmpty())
        } finally {
            recorder.close()
            fake.stop()
        }
    }

    @Test
    fun purgeAndDeleteRequireRunningAndAuthenticated() = runBlocking {
        val notStarted = FakePodCoreClient()
        assertEquals(
            CoreFailure.NotReady("core 未启动：先调用 start()"),
            failureOf { notStarted.purgeDevice("d2") },
        )
        assertEquals(
            CoreFailure.NotReady("core 未启动：先调用 start()"),
            failureOf { notStarted.deleteAgent("a1") },
        )

        val loggedOut = FakePodCoreClient(FakePodCoreConfig(startAuthenticated = false))
        try {
            loggedOut.start()
            assertEquals(
                CoreFailure.AuthRequired("login_required"),
                failureOf { loggedOut.purgeDevice("d2") },
            )
            assertEquals(
                CoreFailure.AuthRequired("login_required"),
                failureOf { loggedOut.deleteAgent("a1") },
            )
        } finally {
            loggedOut.stop()
        }
    }

    // ==================================================================
    // DeviceRequest 模拟
    // ==================================================================

    @Test
    fun simulateDeviceRequestEmitsCreatedAndApproveEmitsResolved() = runBlocking {
        val fake = FakePodCoreClient(FakePodCoreConfig(now = { now }))
        val recorder = CoreEventRecorder(fake)
        try {
            fake.start()
            recorder.clear()
            val pending = fake.pendingRequests().single()

            val created = fake.simulateDeviceRequest("created")

            // 缺省字段沿用种子 pending dr1。
            assertEquals("created", created.event)
            assertEquals("dr1", created.requestId)
            assertEquals("pending", created.state)
            assertEquals(pending.deviceId, created.deviceId)
            assertEquals(pending.fingerprint, created.fingerprint)
            assertEquals(pending.roles, created.roles)
            assertEquals(pending.expiresAt, created.expiresAt)
            assertEquals(
                "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA",
                created.newDevicePubkey,
            )
            assertEquals("ae216c2ef5247a37", created.fingerprint)
            assertEquals(now, created.serverTime)
            assertEquals(listOf<CoreEvent>(created), recorder.events.toList())
            assertEquals("pending", fake.pendingRequests().single().state)

            // approve → Fake 发一条 resolved（state=approved、字段与请求一致）。
            fake.approvePendingRequest("dr1")
            val resolved = recorder.events.ofType<CoreEvent.DeviceRequest>().last()
            assertEquals("resolved", resolved.event)
            assertEquals("approved", resolved.state)
            assertEquals("dr1", resolved.requestId)
            assertEquals(created.deviceId, resolved.deviceId)
            assertEquals(created.newDevicePubkey, resolved.newDevicePubkey)
            assertEquals(created.fingerprint, resolved.fingerprint)
            assertEquals(created.roles, resolved.roles)
            assertEquals(created.expiresAt, resolved.expiresAt)
            assertEquals(now, resolved.serverTime)
            assertTrue(fake.pendingRequests().isEmpty())
            assertProtocol(
                failureOf { fake.approvePendingRequest("dr1") },
                409,
                CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED,
            )
            // 已处理再次 approve 不额外发事件。
            assertEquals(2, recorder.events.ofType<CoreEvent.DeviceRequest>().size)
        } finally {
            recorder.close()
            fake.stop()
        }
    }

    @Test
    fun simulateResolvedUpdatesPendingAndRejectEmitsResolved() = runBlocking {
        // 场景 1：手动 simulate resolved（rejected）→ 本地 pending 状态同步、列表不再返回。
        val first = FakePodCoreClient(FakePodCoreConfig(now = { now }))
        val firstRecorder = CoreEventRecorder(first)
        try {
            first.start()
            firstRecorder.clear()
            first.simulateDeviceRequest("created")
            val resolved = first.simulateDeviceRequest("resolved", state = "rejected")
            assertEquals("resolved", resolved.event)
            assertEquals("rejected", resolved.state)
            assertEquals("dr1", resolved.requestId)
            assertTrue(first.pendingRequests().isEmpty())
            assertProtocol(
                failureOf { first.approvePendingRequest("dr1") },
                409,
                CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED,
            )
        } finally {
            firstRecorder.close()
            first.stop()
        }

        // 场景 2：rejectPendingRequest → resolved/rejected 事件。
        val second = FakePodCoreClient(FakePodCoreConfig(now = { now }))
        val secondRecorder = CoreEventRecorder(second)
        try {
            second.start()
            secondRecorder.clear()
            second.rejectPendingRequest("dr1")
            val rejected = secondRecorder.events.ofType<CoreEvent.DeviceRequest>().single()
            assertEquals("resolved", rejected.event)
            assertEquals("rejected", rejected.state)
            assertEquals("dr1", rejected.requestId)
            assertEquals("d3", rejected.deviceId)
            assertEquals(
                "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA",
                rejected.newDevicePubkey,
            )
            assertEquals("ae216c2ef5247a37", rejected.fingerprint)
            assertTrue(second.pendingRequests().isEmpty())
        } finally {
            secondRecorder.close()
            second.stop()
        }

        // 场景 3：非种子 requestId 只在事件里；字段来自显式参数，未知串原样保留。
        val third = FakePodCoreClient(FakePodCoreConfig(now = { now }))
        val thirdRecorder = CoreEventRecorder(third)
        try {
            third.start()
            thirdRecorder.clear()
            val custom = third.simulateDeviceRequest(
                event = "created",
                requestId = "dr9",
                state = "pending",
                deviceId = "d9",
                newDevicePubkey = "pub-x",
                fingerprint = "fp-x",
                roles = listOf("app", "harness"),
                expiresAt = now + 1_000L,
                serverTime = now - 5L,
            )
            assertEquals("dr9", custom.requestId)
            assertEquals(listOf("app", "harness"), custom.roles)
            assertEquals(now + 1_000L, custom.expiresAt)
            assertEquals(now - 5L, custom.serverTime)
            // 未写入 pendingStore → approve 仍 404（Fake 的 pending 列表只由种子/入网流程维护）。
            assertProtocol(
                failureOf { third.approvePendingRequest("dr9") },
                404,
                CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND,
            )

            val unknown = third.simulateDeviceRequest("expired", requestId = "drx", state = "cancelled")
            assertEquals("expired", unknown.event)
            assertEquals("cancelled", unknown.state)
            assertEquals(2, thirdRecorder.events.ofType<CoreEvent.DeviceRequest>().size)
        } finally {
            thirdRecorder.close()
            third.stop()
        }
    }
}
