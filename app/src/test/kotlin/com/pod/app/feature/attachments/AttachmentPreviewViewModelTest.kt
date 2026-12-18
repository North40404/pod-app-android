package com.pod.app.feature.attachments

import com.pod.app.bridge.AttachmentDownloadProgress
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.FakePodCoreConfig
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.resolveForTest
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
 * 文本附件预览（桌面同口径）VM 测试：类型/大小预检不联网、未缓存 loading→ready、缓存直接 ready、
 * 关闭取消不落盘、失败状态、实际字节超限、旧尝试不串新 reader、离页清理，以及不污染文件卡下载状态/进度。
 */
class AttachmentPreviewViewModelTest {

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

    private fun seedCache(fileId: String, bytes: ByteArray) {
        cacheDir.mkdirs()
        File(cacheDir, fileId).writeBytes(bytes)
    }

    @Test
    fun nonPreviewableTypeOnlyShowsNoticeWithoutNetwork() = runBlocking {
        val attachment = fileAttachment(name = "report.pdf", mime = "application/pdf")

        viewModel.onAttachmentPreviewClick(attachment)

        val state = viewModel.state.value
        assertEquals("此类型暂不支持预览，请点击下载按钮", state.notice?.resolveForTest())
        assertNull(state.reader)
        assertNull(state.fileActions)
        assertTrue(client.attachmentDownloadCalls.isEmpty(), "不可预览类型不得联网")
        assertTrue(client.attachmentDownloadHandles.isEmpty())
        assertFalse(File(cacheDir, attachment.fileId).exists(), "不可预览类型不得保存")
    }

    @Test
    fun oversizedTextOnlyShowsNoticeWithoutNetwork() = runBlocking {
        val attachment = textAttachment(
            name = "huge.md",
            mime = "text/markdown",
            size = AttachmentLogic.PREVIEW_MAX_BYTES + 1L,
        )

        viewModel.onAttachmentPreviewClick(attachment)

        val state = viewModel.state.value
        assertEquals("文件过大，请下载后查看", state.notice?.resolveForTest())
        assertNull(state.reader)
        assertTrue(client.attachmentDownloadCalls.isEmpty(), ">2 MiB 不得下载")
        assertTrue(client.attachmentDownloadHandles.isEmpty())
        assertFalse(File(cacheDir, attachment.fileId).exists())
    }

    @Test
    fun atSizeLimitStillStartsPreviewLoading() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = textAttachment(
            fileId = "3".repeat(32),
            name = "limit.md",
            size = AttachmentLogic.PREVIEW_MAX_BYTES,
        )

        viewModel.onAttachmentPreviewClick(attachment)

        assertTrue(viewModel.state.value.reader?.content is AttachmentReaderContent.Loading)
        assertNull(viewModel.state.value.notice)
        viewModel.onCloseReader()
        gate.complete(Unit)
        Unit
    }

    @Test
    fun cachedTextOpensReadyDirectlyAndDoesNotCallCore() = runBlocking {
        val text = "# 标题\n\n**粗体** 与 `code`\n\n- 列表"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val attachment = textAttachment(
            fileId = "a".repeat(32),
            name = "notes.MD",
            mime = "application/octet-stream",
            size = bytes.size.toLong(),
        )
        seedCache(attachment.fileId, bytes)

        viewModel.onAttachmentPreviewClick(attachment)

        val state = viewModel.state.value
        assertEquals(attachment, state.reader?.attachment)
        val content = state.reader?.content as AttachmentReaderContent.Ready
        assertEquals(text, content.text)
        assertEquals(AttachmentReaderRender.RICH_MARKDOWN, content.render)
        assertTrue(client.attachmentDownloadCalls.isEmpty(), "缓存命中不得调 core 下载")
        assertTrue(state.files.isEmpty(), "预览不得写入文件卡下载状态")
        assertNull(state.fileActions)

        // 关闭后重开仍直接走缓存；reader 清理后重新按当前打开的附件建立。
        viewModel.onCloseReader()
        assertNull(viewModel.state.value.reader)
        viewModel.onAttachmentPreviewClick(attachment)
        assertTrue(viewModel.state.value.reader?.content is AttachmentReaderContent.Ready)
        assertTrue(client.attachmentDownloadCalls.isEmpty())
    }

    @Test
    fun uncachedTextShowsLoadingThenReadyWithoutDownloadState() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = textAttachment(
            fileId = "b".repeat(32),
            name = "notes.txt",
            size = FAKE_DOWNLOAD_SIZE,
            mime = "text/plain; charset=utf-8",
        )

        viewModel.onAttachmentPreviewClick(attachment)

        val loading = viewModel.state.value
        assertEquals(attachment, loading.reader?.attachment)
        assertEquals(AttachmentReaderContent.Loading, loading.reader?.content)
        assertEquals(1, client.attachmentDownloadHandles.size)
        assertEquals(
            listOf(attachment.fileId to File(cacheDir, attachment.fileId).absolutePath),
            client.attachmentDownloadCalls,
        )
        assertTrue(loading.files.isEmpty(), "预览加载不得写入文件卡状态/进度")
        assertEquals(AttachmentTransfer.IDLE, loading.stateOf(attachment.fileId).transfer)
        assertNull(loading.stateOf(attachment.fileId).downloadProgress)
        assertNull(loading.fileActions)
        val handle = client.attachmentDownloadHandles.single()
        assertEquals(0, handle.cancelCalls)

        gate.complete(Unit)
        val ready = awaitAttachmentState(viewModel) {
            it.reader?.content is AttachmentReaderContent.Ready
        }
        val content = ready.reader?.content as AttachmentReaderContent.Ready
        assertEquals("fake-attachment:${attachment.fileId}", content.text)
        assertEquals(AttachmentReaderRender.RICH_MARKDOWN, content.render)
        assertTrue(File(cacheDir, attachment.fileId).isFile, "预览成功应写入附件缓存")
        assertTrue(ready.files.isEmpty(), "预览成功后文件卡下载状态仍不被污染")
        assertNull(ready.fileActions)
    }

    @Test
    fun closingLoadingReaderCancelsAndLeavesNoCache() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = textAttachment(fileId = "c".repeat(32), name = "notes.md")
        viewModel.onAttachmentPreviewClick(attachment)
        val handle = client.attachmentDownloadHandles.single()
        assertEquals(AttachmentReaderContent.Loading, viewModel.state.value.reader?.content)

        viewModel.onCloseReader()

        assertNull(viewModel.state.value.reader)
        assertEquals(1, handle.cancelCalls)
        assertTrue(client.attachmentDownloadCancelCalls.contains(attachment.fileId))
        gate.complete(Unit)
        delay(30)
        assertFalse(File(cacheDir, attachment.fileId).exists(), "关闭加载中的阅读器不得落盘/缓存")
        assertNull(viewModel.state.value.reader)
        assertTrue(viewModel.state.value.files.isEmpty())
        assertNull(viewModel.state.value.notice)
    }

    @Test
    fun previewFailureShowsReaderErrorAndKeepsFileStateClean() = runBlocking {
        client.failNextAttachmentDownload = CoreFailure.Transport(
            TransportKind.CONNECT,
            "fake network down",
            retryable = true,
        )
        val attachment = textAttachment(fileId = "d".repeat(32), name = "notes.md")

        viewModel.onAttachmentPreviewClick(attachment)

        val state = viewModel.state.value
        val content = state.reader?.content
        assertTrue(content is AttachmentReaderContent.Failed)
        assertEquals("网络连接失败，请检查网络后重试", content.error.message.resolveForTest())
        assertEquals("transport.connect", content.error.code)
        assertTrue(content.error.retryable)
        assertTrue(state.files.isEmpty())
        assertNull(state.notice)
        assertFalse(File(cacheDir, attachment.fileId).exists())

        viewModel.onCloseReader()
        assertNull(viewModel.state.value.reader)
    }

    @Test
    fun cachedFileOver2MiBIsRejectedWithoutNetwork() = runBlocking {
        val attachment = textAttachment(
            fileId = "e".repeat(32),
            name = "huge.txt",
            size = 0L,
            mime = "text/plain",
        )
        seedCache(
            attachment.fileId,
            ByteArray((AttachmentLogic.PREVIEW_MAX_BYTES + 1L).toInt()) { 'a'.code.toByte() },
        )

        viewModel.onAttachmentPreviewClick(attachment)

        val content = viewModel.state.value.reader?.content
        assertTrue(content is AttachmentReaderContent.Failed)
        assertEquals("文件过大，请下载后查看", content.error.message.resolveForTest())
        assertTrue(client.attachmentDownloadCalls.isEmpty(), "已缓存但超限也不得重新下载")
    }

    @Test
    fun closingLoadingReaderThenReopeningIgnoresLateOldSuccess() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = textAttachment(fileId = "f".repeat(32), name = "notes.md")
        viewModel.onAttachmentPreviewClick(attachment)
        val firstHandle = client.attachmentDownloadHandles.single()
        // 模拟取消晚到（已进入写盘提交）：旧加载最终成功，但必须被新 reader 的身份挡住。
        firstHandle.ignoreCancelForTest = true
        viewModel.onCloseReader()
        assertNull(viewModel.state.value.reader)

        viewModel.onAttachmentPreviewClick(attachment)
        assertEquals(2, client.attachmentDownloadHandles.size)
        assertEquals(AttachmentReaderContent.Loading, viewModel.state.value.reader?.content)

        gate.complete(Unit)
        val ready = awaitAttachmentState(viewModel) {
            it.reader?.content is AttachmentReaderContent.Ready
        }
        assertEquals(attachment, ready.reader?.attachment)
        assertTrue(File(cacheDir, attachment.fileId).isFile)
        assertNull(ready.notice)
    }

    @Test
    fun leavingPageCancelsPreviewLoadingAndClearsReader() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = textAttachment(fileId = "1".repeat(32), name = "notes.md")
        viewModel.onAttachmentPreviewClick(attachment)
        val handle = client.attachmentDownloadHandles.single()

        val onCleared = AttachmentViewModel::class.java.getDeclaredMethod("onCleared")
        onCleared.isAccessible = true
        onCleared.invoke(viewModel)

        assertNull(viewModel.state.value.reader)
        assertEquals(1, handle.cancelCalls)
        gate.complete(Unit)
        delay(30)
        assertFalse(File(cacheDir, attachment.fileId).exists(), "离页取消后旧预览不得落盘")
        assertNull(viewModel.state.value.reader)
    }

    @Test
    fun previewLoadingDoesNotAffectActiveFileDownloadStateOrProgress() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val download = fileAttachment(fileId = "2".repeat(32), name = "report.pdf")
        viewModel.onAttachmentClick(download)
        val downloadHandle = client.attachmentDownloadHandles.single()
        downloadHandle.setProgress(received = 12L, total = 48L)
        awaitAttachmentState(viewModel) {
            it.stateOf(download.fileId).downloadProgress == AttachmentDownloadProgress(12L, 48L)
        }
        val before = viewModel.state.value.stateOf(download.fileId)

        val preview = textAttachment(fileId = "3".repeat(32), name = "note.md")
        viewModel.onAttachmentPreviewClick(preview)
        val during = viewModel.state.value
        assertEquals(AttachmentReaderContent.Loading, during.reader?.content)
        assertSame(before, during.stateOf(download.fileId), "预览不得改写文件卡下载状态对象")
        val previewHandle = client.attachmentDownloadHandles[1]

        viewModel.onCloseReader()
        assertNull(viewModel.state.value.reader)
        assertEquals(1, previewHandle.cancelCalls)
        assertEquals(0, downloadHandle.cancelCalls)
        assertSame(before, viewModel.state.value.stateOf(download.fileId))

        gate.complete(Unit)
        val ready = awaitAttachmentState(viewModel) {
            it.stateOf(download.fileId).transfer == AttachmentTransfer.READY
        }
        // 打开预览时已清掉原下载的 pending 动作（A-02）：阅读器关闭后不凭旧 pending 弹窗，再点一次即可。
        assertNull(ready.fileActions, "预览打开/关闭过程中清掉的 pending 不得在旧下载完成时补弹")
        assertTrue(File(cacheDir, download.fileId).isFile)
        assertFalse(File(cacheDir, preview.fileId).exists())
        viewModel.onAttachmentClick(download)
        assertEquals(download, viewModel.state.value.fileActions, "READY 后再次点击可正常弹动作")
    }

    @Test
    fun invalidFileIdPreviewIsRejectedWithoutNetwork() = runBlocking {
        val attachment = textAttachment(fileId = "not-a-valid-id", name = "notes.md")
        viewModel.onAttachmentPreviewClick(attachment)
        assertEquals("附件不可用（标识无效）", viewModel.state.value.notice?.resolveForTest())
        assertNull(viewModel.state.value.reader)
        assertTrue(client.attachmentDownloadCalls.isEmpty())
    }
}
