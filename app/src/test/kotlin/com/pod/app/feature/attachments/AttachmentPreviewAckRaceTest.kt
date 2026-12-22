package com.pod.app.feature.attachments

import com.pod.app.bridge.FakeAttachmentDownloadHandle
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.FakePodCoreConfig
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * 手动调度的 dispatcher：让 task 只在我们显式 pump 时运行，从而确定停在
 * 「FFI 已成功、outcome=Success 已置、PREVIEW 尚未 decode/ack」的窗口。
 */
private class ManualDispatcher : CoroutineDispatcher() {
    private val queue = LinkedBlockingQueue<Runnable>()

    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
        queue.add(block)
    }

    fun runUntil(limit: Int = 200, predicate: () -> Boolean) {
        var steps = 0
        while (!predicate() && steps < limit) {
            val next = queue.poll() ?: break
            next.run()
            steps += 1
        }
    }

    fun drain(limit: Int = 1000) {
        var steps = 0
        while (steps < limit) {
            val next = queue.poll() ?: break
            next.run()
            steps += 1
        }
    }
}

/**
 * task-74：PREVIEW 成功 ack 竞态回归。
 *
 * 真实窗口：FFI `waitResult` 成功 → `completeAttemptSuccess` 将 outcome 置 Success（files READY）、
 * PREVIEW 订阅 succeeded=true，但 `performPreviewLoad` 尚未 resume 完成 decode/ack。此时用户关 reader
 * （或 clear/onCleared）必须仍 ack，否则 core finish_success 永远等 ack，Interactive permit 卡死。
 */
class AttachmentPreviewAckRaceTest {

    private lateinit var tempRoot: File
    private lateinit var cacheDir: File
    private lateinit var client: FakePodCoreClient
    private lateinit var exporter: FakeAttachmentExporter
    private lateinit var dispatcher: ManualDispatcher
    private lateinit var scope: CoroutineScope
    private lateinit var viewModel: AttachmentViewModel
    private lateinit var attachment: com.pod.app.bridge.AttachmentInfo

    @BeforeTest
    fun setUp() {
        tempRoot = tempCacheDir()
        cacheDir = File(tempRoot, "cache/attachments")
        client = FakePodCoreClient(FakePodCoreConfig())
        runBlocking { client.start() }
        exporter = FakeAttachmentExporter()
        dispatcher = ManualDispatcher()
        scope = CoroutineScope(SupervisorJob() + dispatcher)
        viewModel = AttachmentViewModel(
            client = client,
            cacheDir = cacheDir,
            exporter = exporter,
            externalScope = scope,
            progressPollIntervalMs = 5L,
        )
        attachment = textAttachment(fileId = "e".repeat(32), name = "notes.md")
    }

    @AfterTest
    fun tearDown() {
        client.attachmentDownloadGate = null
        scope.cancel()
        runBlocking { client.stop() }
        tempRoot.deleteRecursively()
    }

    /**
     * 驱动到「outcome Success 已置，但 performPreviewLoad 尚未 resume、未 ack」：
     * preview-only 不写 files READY（只等待 Reader），所以以句柄完成 awaitResult 的窗口为准。
     */
    private fun drivePreviewOnlyToUnackedSuccess(): FakeAttachmentDownloadHandle {
        viewModel.onAttachmentPreviewClick(attachment)
        // 任务 1 = performPreviewLoad 启动；任务 2 = runSubscription await 成功、completeAttemptSuccess
        // 并将 performPreviewLoad continuation 入队（尚未运行）。handle 出现即任务 2 已完成。
        dispatcher.runUntil { client.attachmentDownloadHandles.size == 1 }
        val handle = client.attachmentDownloadHandles.single()
        assertTrue(viewModel.state.value.reader?.content is AttachmentReaderContent.Loading)
        assertTrue(viewModel.state.value.files.isEmpty(), "preview-only 不写 files 下载状态") 
        assertEquals(0, handle.ackCalls, "成功已置但 preview decode/ack 尚未发生")
        assertTrue(client.attachmentDownloadAckCalls.isEmpty())
        return handle
    }

    @Test
    fun closeReaderAfterPreviewOnlySuccessBeforeDecodeStillAcks() = runBlocking {
        val handle = drivePreviewOnlyToUnackedSuccess()

        viewModel.onCloseReader()

        assertEquals(1, handle.ackCalls, "task-74：releasePreviewLoad 要对已成功 PREVIEW 调 tryAckProcessed")
        assertEquals(1, client.attachmentDownloadAckCalls.size)
        dispatcher.drain()
        assertEquals(1, handle.ackCalls, "后续 finally 幂等，不重复 ack")
        assertEquals(1, client.attachmentDownloadAckCalls.size)
        assertNull(viewModel.state.value.reader)
    }

    @Test
    fun closeReaderAfterPreviewAndCardSharedSuccessStillAcksPreview() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        viewModel.onAttachmentPreviewClick(attachment)
        dispatcher.runUntil { client.attachmentDownloadHandles.size == 1 }
        assertTrue(viewModel.state.value.reader?.content is AttachmentReaderContent.Loading)

        viewModel.onAttachmentClick(attachment)
        dispatcher.runUntil { client.attachmentDownloadHandles.size == 2 }
        assertEquals(2, client.attachmentDownloadHandles.size)
        val previewHandle = client.attachmentDownloadHandles[0]
        val cardHandle = client.attachmentDownloadHandles[1]
        assertEquals(AttachmentTransfer.DOWNLOADING, viewModel.state.value.stateOf(attachment.fileId).transfer)
        assertTrue(client.attachmentDownloadAckCalls.isEmpty())

        gate.complete(Unit)
        dispatcher.runUntil {
            viewModel.state.value.stateOf(attachment.fileId).transfer == AttachmentTransfer.READY
        }
        assertEquals(0, previewHandle.ackCalls, "共享成功已置、PREVIEW 尚未 ack")

        viewModel.onCloseReader()
        assertEquals(1, previewHandle.ackCalls, "preview+card 同 transfer 关 reader 也必须 ack PREVIEW")
        dispatcher.drain()
        assertEquals(1, previewHandle.ackCalls)
        assertEquals(1, cardHandle.ackCalls, "CARD 订阅在 READY/fanout 后 ack")
        assertEquals(2, client.attachmentDownloadAckCalls.size)
        assertNull(viewModel.state.value.reader)
    }

    @Test
    fun conversationClearedAfterPreviewSuccessBeforeDecodeStillAcks() = runBlocking {
        val handle = drivePreviewOnlyToUnackedSuccess()

        viewModel.onConversationCleared()

        assertEquals(1, handle.ackCalls, "clear 路径必须 releasePreviewLoad → completeAckGate + tryAck")
        assertEquals(1, client.attachmentDownloadAckCalls.size)
        dispatcher.drain()
        assertEquals(1, handle.ackCalls)
        assertEquals(AttachmentUiState(), viewModel.state.value)
    }

    @Test
    fun onClearedAfterPreviewSuccessBeforeDecodeStillAcks() = runBlocking {
        val handle = drivePreviewOnlyToUnackedSuccess()

        val onCleared = AttachmentViewModel::class.java.getDeclaredMethod("onCleared")
        onCleared.isAccessible = true
        onCleared.invoke(viewModel)

        assertEquals(1, handle.ackCalls, "onCleared 路径必须 releasePreviewLoad → completeAckGate + tryAck")
        assertEquals(1, client.attachmentDownloadAckCalls.size)
        dispatcher.drain()
        assertEquals(1, handle.ackCalls)
        assertNull(viewModel.state.value.reader)
    }
}
