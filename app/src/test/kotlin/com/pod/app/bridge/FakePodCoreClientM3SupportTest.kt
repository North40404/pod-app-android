package com.pod.app.bridge

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * FakePodCoreClient 的 M3 支撑钩子测试（EX-4 / EX-5 / ATT-1）：
 * - enrollmentOutcome 原样保留任意 state（invalidated/未知）；
 * - failNextEnrollmentPoll / failNextEnrollmentComplete 一次性失败钩子；
 * - simulateIncomingMessage 的 attachments / replay 可选参数（向后兼容）；
 * - downloadAttachment 写 `fake-attachment:<fileId>` + 失败/挂起钩子；
 * - start 记录 Android devicePlatform；wipe 不重置。
 */
class FakePodCoreClientM3SupportTest {

    private suspend fun failureOf(block: suspend () -> Unit): CoreFailure {
        try {
            block()
        } catch (e: CoreException) {
            return e.failure
        }
        throw AssertionError("expected CoreException")
    }

    private fun loggedOutFake(outcome: String, polls: Int = 1): FakePodCoreClient =
        FakePodCoreClient(
            FakePodCoreConfig(
                commandDelayMs = 0L,
                startAuthenticated = false,
                autoResolveEnrollmentPolls = polls,
                enrollmentOutcome = outcome,
            ),
        )

    // ==================================================================
    // EX-4 Fake enrollment
    // ==================================================================

    @Test
    fun enrollmentOutcomePreservesArbitraryStatesAndCompleteMatchesRealSemantics() = runBlocking {
        // 终态三类：poll 原样返回、停留终态；complete → 409 device_request_already_resolved。
        for (terminal in listOf(
            NewDeviceEnrollmentState.REJECTED,
            NewDeviceEnrollmentState.EXPIRED,
            NewDeviceEnrollmentState.INVALIDATED,
        )) {
            val fake = loggedOutFake(terminal)
            try {
                fake.start()
                val created = fake.beginNewDeviceEnrollment("acc0000000000", "pw")
                val polled = fake.pollNewDeviceEnrollment(created.requestId)
                assertEquals(terminal, polled.state, "enrollmentOutcome=$terminal must be preserved")
                assertTrue(polled.isTerminal, "$terminal should be terminal")
                val failure = failureOf { fake.completeNewDeviceEnrollment(created.requestId) }
                val protocol = failure as CoreFailure.Protocol
                assertEquals(409, protocol.httpStatus)
                assertEquals(CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED, protocol.code)
                // 再次 poll 仍保持终态，不被改成 approved。
                assertEquals(terminal, fake.pollNewDeviceEnrollment(created.requestId).state)
            } finally {
                fake.stop()
            }
        }

        // 未知 state：原样返回（不再 fallback→approved）；complete 按真实 core 语义 → 409 request_not_pending。
        val unknown = loggedOutFake("future_state")
        try {
            unknown.start()
            val created = unknown.beginNewDeviceEnrollment("acc0000000000", "pw")
            val polled = unknown.pollNewDeviceEnrollment(created.requestId)
            assertEquals("future_state", polled.state)
            assertTrue(polled.isTerminal, "未知 state 与 AuthController 的轮询一致，按终态停止")
            val failure = failureOf { unknown.completeNewDeviceEnrollment(created.requestId) }
            val protocol = failure as CoreFailure.Protocol
            assertEquals(409, protocol.httpStatus)
            assertEquals(CoreErrorCodes.REQUEST_NOT_PENDING, protocol.code)
            assertEquals("future_state", unknown.pollNewDeviceEnrollment(created.requestId).state)
        } finally {
            unknown.stop()
        }
    }

    @Test
    fun enrollmentPollAndCompleteFailureHooksAreOneShot() = runBlocking {
        val fake = loggedOutFake(NewDeviceEnrollmentState.APPROVED, polls = 1)
        try {
            fake.start()
            val created = fake.beginNewDeviceEnrollment("acc0000000000", "pw")
            val transport = CoreFailure.Transport(TransportKind.CONNECT, "offline", true)

            fake.failNextEnrollmentPoll = transport
            assertEquals(transport, failureOf { fake.pollNewDeviceEnrollment(created.requestId) })
            assertNull(fake.failNextEnrollmentPoll, "poll hook must be consumed once")
            // 失败钩子未推进状态：下一次 poll 才到 approved。
            val approved = fake.pollNewDeviceEnrollment(created.requestId)
            assertTrue(approved.isApproved)

            fake.failNextEnrollmentComplete = CoreFailure.Transport(TransportKind.TIMEOUT, "slow", true)
            assertEquals(
                CoreFailure.Transport(TransportKind.TIMEOUT, "slow", true),
                failureOf { fake.completeNewDeviceEnrollment(created.requestId) },
            )
            assertNull(fake.failNextEnrollmentComplete, "complete hook must be consumed once")
            assertTrue(fake.sessionState.value is SessionState.LoggedOut, "failed complete must not log in")

            // 重试 complete 成功（记录/密钥仍在）。
            val session = fake.completeNewDeviceEnrollment(created.requestId)
            assertEquals("d100", session.deviceId)
            assertTrue(fake.sessionState.value is SessionState.Authenticated)
        } finally {
            fake.stop()
        }
    }

    // ==================================================================
    // EX-4 simulateIncomingMessage attachments / replay（向后兼容）
    // ==================================================================

    @Test
    fun simulateIncomingMessageCarriesAttachmentsAndReplay() = runBlocking {
        val fake = FakePodCoreClient()
        val recorder = CoreEventRecorder(fake)
        try {
            fake.start()
            recorder.clear()
            val attachment = AttachmentInfo(
                fileId = "a".repeat(32),
                kind = "chat",
                name = "photo.png",
                mime = "image/png",
                size = 3L,
                durationMs = null,
            )

            val replayed = fake.simulateIncomingMessage(
                conversationId = "c1",
                text = "补发带附件",
                attachments = listOf(attachment),
                replay = true,
            )

            assertEquals(listOf(attachment), replayed.attachments)
            val appended = recorder.events.ofType<CoreEvent.MessageAppended>().single()
            assertTrue(appended.replay)
            assertEquals("补发带附件", appended.message.text)
            assertEquals(listOf(attachment), appended.message.attachments)
            assertTrue(recorder.events.ofType<CoreEvent.ConversationChanged>().isNotEmpty())

            // 旧调用方式（3 个位置参数）兼容：attachments 默认空、replay 默认 false。
            recorder.clear()
            val normal = fake.simulateIncomingMessage("c1", "普通消息", null)
            assertTrue(normal.attachments.isEmpty())
            assertFalse(normal.isMine)
            val normalEvent = recorder.events.ofType<CoreEvent.MessageAppended>().single()
            assertFalse(normalEvent.replay)
            assertTrue(normalEvent.message.attachments.isEmpty())
        } finally {
            recorder.close()
            fake.stop()
        }
    }

    // ==================================================================
    // EX-5 Fake platform record
    // ==================================================================

    @Test
    fun startRecordsAndroidDevicePlatformAndWipeKeepsIt() = runBlocking {
        val fake = FakePodCoreClient(FakePodCoreConfig(startAuthenticated = false))
        try {
            assertTrue(fake.devicePlatformCalls.isEmpty())
            fake.start()
            assertEquals("android", fake.devicePlatform)
            assertEquals(listOf<String?>("android"), fake.devicePlatformCalls)

            fake.stop()
            fake.start()
            assertEquals(listOf<String?>("android", "android"), fake.devicePlatformCalls)

            // 平台是宿主能力，wipe 不重置；设备种子列表在 wipe 后清空不影响平台记录。
            fake.wipe()
            assertEquals("android", fake.devicePlatform)
            assertEquals(2, fake.devicePlatformCalls.size)
        } finally {
            fake.stop()
        }
    }

    // ==================================================================
    // ATT-1 Fake downloadAttachment
    // ==================================================================

    @Test
    fun downloadAttachmentWritesFakeBytesAndHonorsFailureHooks() = runBlocking {
        val fake = FakePodCoreClient()
        val dir = Files.createTempDirectory("pod-fake-attachment-test").toFile()
        try {
            fake.start()
            val fileId = "f".repeat(32)
            val target = File(dir, fileId)
            val expected = "fake-attachment:$fileId".toByteArray(Charsets.UTF_8)

            val written = fake.downloadAttachment(fileId, target.absolutePath)
            assertEquals(expected.size.toLong(), written)
            assertTrue(target.isFile)
            assertTrue(expected.contentEquals(target.readBytes()))
            assertEquals(listOf(fileId to target.absolutePath), fake.attachmentDownloadCalls)

            // 一次性 Local(STORAGE) 失败：不写目标、不消费第二次。
            val failedTarget = File(dir, "failed-$fileId")
            fake.failNextAttachmentDownload = CoreFailure.Local(
                LocalFailureKind.STORAGE,
                "disk full",
            )
            assertEquals(
                CoreFailure.Local(LocalFailureKind.STORAGE, "disk full"),
                failureOf { fake.downloadAttachment(fileId, failedTarget.absolutePath) },
            )
            assertFalse(failedTarget.exists(), "failed download must not leave a file")
            assertEquals(2, fake.attachmentDownloadCalls.size)

            // 父目录不存在 → Local(STORAGE)（Fake 不创建目录）。
            val missingParent = File(File(dir, "missing-parent"), fileId)
            assertEquals(
                CoreFailure.Local(LocalFailureKind.STORAGE, "attachment parent directory missing"),
                failureOf { fake.downloadAttachment(fileId, missingParent.absolutePath) },
            )
            assertFalse(missingParent.exists())
            assertEquals(3, fake.attachmentDownloadCalls.size)

            // 失败钩子已消费，下一调用可继续成功。
            assertTrue(fake.downloadAttachment(fileId, target.absolutePath) == expected.size.toLong())
        } finally {
            fake.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloadAttachmentRequiresRunningAndAuthenticated() = runBlocking {
        val fake = FakePodCoreClient()
        val dir = Files.createTempDirectory("pod-fake-attachment-auth").toFile()
        try {
            assertEquals(
                CoreFailure.NotReady("core 未启动：先调用 start()"),
                failureOf { fake.downloadAttachment("a".repeat(32), File(dir, "x").absolutePath) },
            )
            assertTrue(fake.attachmentDownloadCalls.isEmpty())

            val loggedOut = FakePodCoreClient(FakePodCoreConfig(startAuthenticated = false))
            try {
                loggedOut.start()
                assertEquals(
                    CoreFailure.AuthRequired("login_required"),
                    failureOf { loggedOut.downloadAttachment("a".repeat(32), File(dir, "y").absolutePath) },
                )
                assertTrue(loggedOut.attachmentDownloadCalls.isEmpty())
            } finally {
                loggedOut.stop()
            }
        } finally {
            fake.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun attachmentDownloadGateHoldsConcurrentCallers() = runBlocking {
        val fake = FakePodCoreClient()
        val dir = Files.createTempDirectory("pod-fake-attachment-gate").toFile()
        val gate = CompletableDeferred<Unit>()
        try {
            fake.start()
            fake.attachmentDownloadGate = gate
            val id1 = "1".repeat(32)
            val id2 = "2".repeat(32)
            val file1 = File(dir, id1)
            val file2 = File(dir, id2)

            val first = async(Dispatchers.Default) { fake.downloadAttachment(id1, file1.absolutePath) }
            val second = async(Dispatchers.Default) { fake.downloadAttachment(id2, file2.absolutePath) }
            awaitUntil(description = "both callers recorded") { fake.attachmentDownloadCalls.size == 2 }
            delay(30)
            assertFalse(first.isCompleted, "gate must hold first caller")
            assertFalse(second.isCompleted, "gate must hold second caller")
            assertFalse(file1.exists())
            assertFalse(file2.exists())

            gate.complete(Unit)
            assertEquals("fake-attachment:$id1".toByteArray().size.toLong(), first.await())
            assertEquals("fake-attachment:$id2".toByteArray().size.toLong(), second.await())
            assertTrue(file1.isFile && file2.isFile)
            assertEquals(2, fake.attachmentDownloadCalls.size)
        } finally {
            fake.attachmentDownloadGate = null
            if (!gate.isCompleted) gate.complete(Unit)
            fake.stop()
            dir.deleteRecursively()
        }
    }
}
