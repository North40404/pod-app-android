package com.pod.app.feature.attachments

import com.pod.app.bridge.AttachmentDownloadProgress
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.FakePodCoreConfig
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * 附件下载进度/取消（FFI interface 9）的 VM 测试：进度只更新目标 fileId、未知 total 的不确定进度、
 * 取消静默回 IDLE 且不落盘、桥接 Cancelled（旧代次）静默、取消后同 fileId 重下不被旧结果串扰、
 * 离页 onCleared 取消在途下载、并发去重。
 */
class AttachmentDownloadProgressViewModelTest {

    private lateinit var tempRoot: File
    private lateinit var cacheDir: File
    private lateinit var client: FakePodCoreClient
    private lateinit var exporter: FakeAttachmentExporter
    private lateinit var scope: CoroutineScope
    private lateinit var viewModel: AttachmentViewModel

    @BeforeTest
    fun setUp() {
        tempRoot = tempCacheDir()
        cacheDir = File(tempRoot, "cache/attachments")
        client = FakePodCoreClient(FakePodCoreConfig())
        runBlocking { client.start() }
        exporter = FakeAttachmentExporter()
        scope = attachmentTestScope()
        viewModel = AttachmentViewModel(
            client = client,
            cacheDir = cacheDir,
            exporter = exporter,
            externalScope = scope,
            progressPollIntervalMs = 5L,
        )
    }

    @AfterTest
    fun tearDown() {
        client.attachmentDownloadGate = null
        scope.cancel()
        runBlocking { client.stop() }
        tempRoot.deleteRecursively()
    }

    @Test
    fun progressUpdatesOnlyTargetFileAndReachesReady() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val first = fileAttachment(fileId = "1".repeat(32), name = "first.pdf")
        val second = fileAttachment(fileId = "2".repeat(32), name = "second.pdf")

        viewModel.onAttachmentClick(first)
        viewModel.onAttachmentClick(second)
        assertEquals(2, client.attachmentDownloadHandles.size)
        val initial = viewModel.state.value
        assertEquals(AttachmentTransfer.DOWNLOADING, initial.stateOf(first.fileId).transfer)
        assertEquals(
            AttachmentDownloadProgress(0L, null),
            initial.stateOf(first.fileId).downloadProgress,
        )
        val secondBefore = initial.stateOf(second.fileId)

        client.attachmentDownloadHandles[0].setProgress(received = 12L, total = 48L)
        val updated = awaitAttachmentState(viewModel) {
            it.stateOf(first.fileId).downloadProgress == AttachmentDownloadProgress(12L, 48L)
        }
        val progress = updated.stateOf(first.fileId).downloadProgress
        assertEquals(AttachmentDownloadProgress(12L, 48L), progress)
        assertEquals(0.25f, progress?.fraction)
        assertSame(secondBefore, updated.stateOf(second.fileId), "只替换目标 fileId 的 AttachmentState")
        assertEquals(AttachmentTransfer.DOWNLOADING, updated.stateOf(second.fileId).transfer)

        gate.complete(Unit)
        val ready = awaitAttachmentState(viewModel) {
            it.stateOf(first.fileId).transfer == AttachmentTransfer.READY &&
                it.stateOf(second.fileId).transfer == AttachmentTransfer.READY
        }
        assertEquals(AttachmentTransfer.READY, ready.stateOf(first.fileId).transfer)
        assertNull(ready.stateOf(first.fileId).downloadProgress)
        assertTrue(File(cacheDir, first.fileId).isFile)
        assertTrue(File(cacheDir, second.fileId).isFile)
        assertEquals(2, client.attachmentDownloadCalls.size)
    }

    @Test
    fun unknownTotalProgressStaysIndeterminateAndStillReachesReady() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = fileAttachment()
        viewModel.onAttachmentClick(attachment)
        val handle = client.attachmentDownloadHandles.single()
        handle.setProgress(received = 10L, total = null)

        val progressState = awaitAttachmentState(viewModel) {
            it.stateOf(attachment.fileId).downloadProgress == AttachmentDownloadProgress(10L, null)
        }
        assertNull(progressState.stateOf(attachment.fileId).downloadProgress?.fraction)

        gate.complete(Unit)
        val ready = awaitAttachmentState(viewModel) {
            it.stateOf(attachment.fileId).transfer == AttachmentTransfer.READY
        }
        assertTrue(File(cacheDir, attachment.fileId).isFile)
        assertEquals(FAKE_DOWNLOAD_SIZE, File(cacheDir, attachment.fileId).length())
        assertEquals(attachment, ready.fileActions, "非图片成功仍弹既有动作弹窗")
    }

    @Test
    fun cancelIsSilentReturnsIdlePreventsWriteAndAllowsRedownload() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = fileAttachment()
        viewModel.onAttachmentClick(attachment)
        assertEquals(AttachmentTransfer.DOWNLOADING, viewModel.state.value.stateOf(attachment.fileId).transfer)
        val handle = client.attachmentDownloadHandles.single()

        viewModel.onCancelDownload(attachment.fileId)

        val after = viewModel.state.value
        val item = after.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.IDLE, item.transfer)
        assertNull(item.downloadProgress)
        assertNull(item.error)
        assertNull(after.notice)
        assertNull(after.fileActions)
        assertEquals(1, handle.cancelCalls)
        assertTrue(client.attachmentDownloadCancelCalls.contains(attachment.fileId))
        assertFalse(File(cacheDir, attachment.fileId).exists(), "取消后不落盘")

        gate.complete(Unit)
        delay(30)
        assertFalse(File(cacheDir, attachment.fileId).exists(), "旧等待被取消后仍不得写盘")
        assertEquals(AttachmentTransfer.IDLE, viewModel.state.value.stateOf(attachment.fileId).transfer)
        assertNull(viewModel.state.value.notice)

        // 取消后恢复可下载态：再次点击是新的尝试，正常成功并弹既有动作弹窗。
        viewModel.onAttachmentClick(attachment)
        val ready = awaitAttachmentState(viewModel) {
            it.stateOf(attachment.fileId).transfer == AttachmentTransfer.READY
        }
        assertEquals(attachment, ready.fileActions)
        assertEquals(2, client.attachmentDownloadHandles.size)
        assertEquals(2, client.attachmentDownloadCalls.size)
        assertTrue(File(cacheDir, attachment.fileId).isFile)
    }

    @Test
    fun cancelledFailureFromBridgeIsSilentAndResetsToIdle() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = fileAttachment()
        viewModel.onAttachmentClick(attachment)
        client.failNextAttachmentDownload = CoreFailure.Cancelled

        gate.complete(Unit)

        val idle = awaitAttachmentState(viewModel) {
            it.stateOf(attachment.fileId).transfer == AttachmentTransfer.IDLE
        }
        val item = idle.stateOf(attachment.fileId)
        assertNull(item.error)
        assertNull(item.downloadProgress)
        assertNull(idle.notice, "Cancelled/旧代次静默，不弹下载失败")
        assertNull(idle.fileActions)
        assertFalse(File(cacheDir, attachment.fileId).exists())
    }

    @Test
    fun cancelThenImmediateRedownloadIgnoresLateOldSuccess() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = fileAttachment()
        viewModel.onAttachmentClick(attachment)
        val firstHandle = client.attachmentDownloadHandles.single()
        // 模拟取消晚到（已进入写盘提交）：旧 waitResult 最终仍成功。VM 必须按 attempt 身份丢弃它。
        firstHandle.ignoreCancelForTest = true
        viewModel.onCancelDownload(attachment.fileId)
        assertEquals(AttachmentTransfer.IDLE, viewModel.state.value.stateOf(attachment.fileId).transfer)

        viewModel.onAttachmentClick(attachment)
        assertEquals(2, client.attachmentDownloadHandles.size)
        assertEquals(AttachmentTransfer.DOWNLOADING, viewModel.state.value.stateOf(attachment.fileId).transfer)
        val secondHandle = client.attachmentDownloadHandles[1]
        secondHandle.setProgress(received = 5L, total = 48L)
        awaitAttachmentState(viewModel) {
            it.stateOf(attachment.fileId).downloadProgress == AttachmentDownloadProgress(5L, 48L)
        }

        gate.complete(Unit)
        val ready = awaitAttachmentState(viewModel) {
            it.stateOf(attachment.fileId).transfer == AttachmentTransfer.READY
        }
        assertEquals(attachment, ready.fileActions)
        assertEquals(2, client.attachmentDownloadCalls.size)
        delay(30)
        assertEquals(AttachmentTransfer.READY, viewModel.state.value.stateOf(attachment.fileId).transfer)
        assertTrue(File(cacheDir, attachment.fileId).isFile)
        // 旧尝试的成功不得打开第二次动作弹窗/覆盖新状态（文件动作仍指向同一条附件，集合只一次）。
        assertEquals(attachment, viewModel.state.value.fileActions)
    }

    @Test
    fun leavingPageCancelsInFlightDownloadSilentlyAndPreventsWrite() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = fileAttachment()
        viewModel.onAttachmentClick(attachment)
        val handle = client.attachmentDownloadHandles.single()
        assertEquals(AttachmentTransfer.DOWNLOADING, viewModel.state.value.stateOf(attachment.fileId).transfer)

        val onCleared = AttachmentViewModel::class.java.getDeclaredMethod("onCleared")
        onCleared.isAccessible = true
        onCleared.invoke(viewModel)

        assertEquals(AttachmentTransfer.IDLE, viewModel.state.value.stateOf(attachment.fileId).transfer)
        assertEquals(1, handle.cancelCalls)
        assertTrue(client.attachmentDownloadCancelCalls.contains(attachment.fileId))
        assertNull(viewModel.state.value.notice)
        gate.complete(Unit)
        delay(30)
        assertFalse(File(cacheDir, attachment.fileId).exists(), "离页取消后旧下载不得落盘")
        assertEquals(AttachmentTransfer.IDLE, viewModel.state.value.stateOf(attachment.fileId).transfer)
    }

    @Test
    fun repeatedClicksForSameFileShareOneInFlightAttempt() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = fileAttachment()
        viewModel.onAttachmentClick(attachment)
        viewModel.onAttachmentClick(attachment)
        viewModel.onAttachmentClick(attachment)
        assertEquals(1, client.attachmentDownloadHandles.size, "同 fileId 并发只发一个句柄")
        assertEquals(1, client.attachmentDownloadCalls.size)

        gate.complete(Unit)
        val ready = awaitAttachmentState(viewModel) {
            it.stateOf(attachment.fileId).transfer == AttachmentTransfer.READY
        }
        assertEquals(attachment, ready.fileActions)
        assertEquals(1, client.attachmentDownloadHandles.size)
    }

    @Test
    fun cancelOnlyAffectsRequestedFileAndNotOtherInFlightDownload() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val first = fileAttachment(fileId = "3".repeat(32), name = "first.pdf")
        val second = fileAttachment(fileId = "4".repeat(32), name = "second.pdf")
        viewModel.onAttachmentClick(first)
        viewModel.onAttachmentClick(second)
        val firstHandle = client.attachmentDownloadHandles[0]
        val secondHandle = client.attachmentDownloadHandles[1]

        viewModel.onCancelDownload(first.fileId)
        assertEquals(1, firstHandle.cancelCalls)
        assertEquals(0, secondHandle.cancelCalls, "取消只作用于目标 fileId")
        assertEquals(AttachmentTransfer.IDLE, viewModel.state.value.stateOf(first.fileId).transfer)
        assertEquals(AttachmentTransfer.DOWNLOADING, viewModel.state.value.stateOf(second.fileId).transfer)

        gate.complete(Unit)
        val ready = awaitAttachmentState(viewModel) {
            it.stateOf(second.fileId).transfer == AttachmentTransfer.READY
        }
        assertEquals(second, ready.fileActions)
        assertFalse(File(cacheDir, first.fileId).exists())
        assertTrue(File(cacheDir, second.fileId).isFile)
    }
}
