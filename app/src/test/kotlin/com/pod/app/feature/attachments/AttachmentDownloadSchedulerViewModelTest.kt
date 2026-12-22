package com.pod.app.feature.attachments

import com.pod.app.bridge.AttachmentDownloadClass
import com.pod.app.bridge.AttachmentDownloadOrigin
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.FakePodCoreConfig
import com.pod.app.bridge.awaitUntil
import com.pod.app.ui.text.resolveForTest
import java.io.File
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/** task-71 Android 下载调度适配：class/origin、auto 静默、显式 QueueFull、10 图、ackProcessed。 */
class AttachmentDownloadSchedulerViewModelTest {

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
    fun tenVisibleImagesAutoPrefetchAreInteractiveAutoPrefetchAndAllSucceed() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachments = (1..10).map { i ->
            imageAttachment(fileId = "%032x".format(i), name = "img-$i.png")
        }

        for (attachment in attachments) viewModel.onAttachmentVisible(attachment)

        assertEquals(10, client.attachmentDownloadCalls.size)
        assertEquals(10, client.attachmentDownloadStartCalls.size)
        assertTrue(client.attachmentDownloadStartCalls.all { it.downloadClass == AttachmentDownloadClass.INTERACTIVE })
        assertTrue(client.attachmentDownloadStartCalls.all { it.origin == AttachmentDownloadOrigin.AUTO_PREFETCH })
        assertEquals(10, client.attachmentDownloadHandles.size)
        assertTrue(attachments.all { viewModel.state.value.stateOf(it.fileId).transfer == AttachmentTransfer.DOWNLOADING })
        assertTrue(client.attachmentDownloadAckCalls.isEmpty(), "download 未完成前不 ack")

        gate.complete(Unit)
        val ready = awaitAttachmentState(viewModel) { state ->
            attachments.all { state.stateOf(it.fileId).transfer == AttachmentTransfer.READY }
        }
        assertTrue(attachments.all { ready.stateOf(it.fileId).error == null })
        assertNull(ready.notice, "10 图自动加载不得出现错误 notice")
        assertTrue(ready.files.values.none { it.transfer == AttachmentTransfer.FAILED })
        assertEquals(10, client.attachmentDownloadAckCalls.size, "10 个成功 CARD 订阅各 ack 一次")
        assertTrue(client.attachmentDownloadHandles.all { it.ackCalls == 1 })
        assertEquals(10, client.attachmentDownloadHandles.size, "无额外订阅/无自动重试")
        assertTrue(attachments.all { File(cacheDir, it.fileId).isFile })
    }

    @Test
    fun autoPrefetchBackpressureIsSilentSkipWhileExplicitQueueFullIsRetryableCopy() = runBlocking {
        val attachment = imageAttachment(fileId = "a".repeat(32), name = "auto.png")
        client.failNextAttachmentDownload = CoreFailure.Backpressure("auto deferred queue full")

        viewModel.onAttachmentVisible(attachment)

        // AutoPrefetch 超水位/溢出：不 Failed、不 notice、不 error、不 ack（静默 skip → IDLE）。
        val afterAutoSkip = viewModel.state.value
        assertEquals(AttachmentTransfer.IDLE, afterAutoSkip.stateOf(attachment.fileId).transfer)
        assertNull(afterAutoSkip.stateOf(attachment.fileId).error)
        assertNull(afterAutoSkip.notice)
        assertTrue(client.attachmentDownloadAckCalls.isEmpty())
        assertEquals(1, client.attachmentDownloadCalls.size)
        assertEquals(AttachmentDownloadOrigin.AUTO_PREFETCH, client.attachmentDownloadStartCalls.single().origin)

        // 同一 auto 之后用户点击 = Explicit 订阅；显式 QueueFull 才显示固定可重试文案。
        client.failNextAttachmentDownload = CoreFailure.Backpressure("explicit queue full")
        viewModel.onAttachmentClick(attachment)
        val failed = viewModel.state.value.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.FAILED, failed.transfer)
        assertNotNull(failed.error)
        assertEquals("下载队列已满，请稍后再试", failed.error?.message?.resolveForTest())
        assertTrue(failed.error!!.retryable)
        assertNull(viewModel.state.value.notice, "下载失败不弹额外 notice")
        assertEquals(2, client.attachmentDownloadCalls.size)
        assertEquals(AttachmentDownloadOrigin.EXPLICIT, client.attachmentDownloadStartCalls[1].origin)
        assertEquals(AttachmentDownloadClass.INTERACTIVE, client.attachmentDownloadStartCalls[1].downloadClass)
        assertTrue(client.attachmentDownloadAckCalls.isEmpty(), "失败不 ack")

        viewModel.onRetryDownload(attachment)
        val ready = viewModel.state.value.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.READY, ready.transfer)
        assertNull(ready.error)
        assertEquals(3, client.attachmentDownloadCalls.size)
        assertEquals(1, client.attachmentDownloadAckCalls.size, "重试成功后在 READY 后 ack")
        assertEquals(1, client.attachmentDownloadHandles.last().ackCalls)
    }

    @Test
    fun explicitFileDownloadQueueFullIsRetryableWithSameCopy() = runBlocking {
        val attachment = fileAttachment(fileId = "b".repeat(32), name = "report.pdf")
        client.failNextAttachmentDownload = CoreFailure.Backpressure("chat attach queue full")

        viewModel.onAttachmentClick(attachment)

        val failed = viewModel.state.value.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.FAILED, failed.transfer)
        assertEquals("下载队列已满，请稍后再试", failed.error?.message?.resolveForTest())
        assertTrue(failed.error?.retryable == true)
        assertEquals(AttachmentDownloadClass.CHAT_ATTACH, client.attachmentDownloadStartCalls.single().downloadClass)
        assertEquals(AttachmentDownloadOrigin.EXPLICIT, client.attachmentDownloadStartCalls.single().origin)
        assertNull(viewModel.state.value.fileActions)
        assertTrue(client.attachmentDownloadAckCalls.isEmpty())

        viewModel.onRetryDownload(attachment)
        val ready = viewModel.state.value
        assertEquals(AttachmentTransfer.READY, ready.stateOf(attachment.fileId).transfer)
        assertEquals(attachment, ready.fileActions)
        assertEquals(2, client.attachmentDownloadCalls.size)
        assertEquals(1, client.attachmentDownloadAckCalls.size)
    }

    @Test
    fun previewAndCardSubscriptionsEachAckAfterDecodeAndReady() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = textAttachment(fileId = "c".repeat(32), name = "notes.md")

        viewModel.onAttachmentPreviewClick(attachment)
        viewModel.onAttachmentClick(attachment)
        assertEquals(2, client.attachmentDownloadHandles.size)
        assertEquals(AttachmentDownloadClass.INTERACTIVE, client.attachmentDownloadHandles[0].downloadClass)
        assertEquals(AttachmentDownloadClass.CHAT_ATTACH, client.attachmentDownloadHandles[1].downloadClass)
        assertTrue(client.attachmentDownloadAckCalls.isEmpty())

        gate.complete(Unit)
        awaitAttachmentState(viewModel) { state ->
            state.reader?.content is AttachmentReaderContent.Ready &&
                state.stateOf(attachment.fileId).transfer == AttachmentTransfer.READY
        }
        awaitUntil(description = "two successful subscriptions acked") {
            client.attachmentDownloadAckCalls.size == 2
        }
        assertEquals(1, client.attachmentDownloadHandles[0].ackCalls, "preview 订阅在 decode/Reader Ready 后 ack")
        assertEquals(1, client.attachmentDownloadHandles[1].ackCalls, "card 订阅在 READY/fanout 后 ack")
        assertTrue(client.attachmentDownloadAckCalls.all { it == attachment.fileId })
    }

    @Test
    fun cacheHitDoesNotCreateSubscriptionOrAck() = runBlocking {
        val attachment = imageAttachment(fileId = "d".repeat(32), name = "cached.png")
        cacheDir.mkdirs()
        File(cacheDir, attachment.fileId).writeBytes(ByteArray(FAKE_DOWNLOAD_SIZE.toInt()) { 1 })

        viewModel.onAttachmentVisible(attachment)

        assertEquals(AttachmentTransfer.READY, viewModel.state.value.stateOf(attachment.fileId).transfer)
        assertTrue(client.attachmentDownloadStartCalls.isEmpty(), "cache hit 不调 core start/不占队列")
        assertTrue(client.attachmentDownloadHandles.isEmpty())
        assertTrue(client.attachmentDownloadAckCalls.isEmpty(), "无订阅不 ack")
    }
}
