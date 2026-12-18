package com.pod.app.feature.attachments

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
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * A-01/A-02/A-03 附件共享资源仲裁回归。
 *
 * 覆盖同一 fileId 的文件卡下载与文本预览共享一个传输、模态守卫、共享取消/订阅归属，以及清空聊天
 * 后取消并清空附件状态；预览单独加载仍不写 files 下载状态的旧契约也在此确认。
 */
class AttachmentArbitrationViewModelTest {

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

    private fun seedCache(fileId: String, text: String) {
        cacheDir.mkdirs()
        File(cacheDir, fileId).writeBytes(text.toByteArray(Charsets.UTF_8))
    }

    @Test
    fun fileCardDownloadThenPreviewSameFileReusesOneTransferAndKeepsReaderUnobstructed() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = textAttachment(fileId = "4".repeat(32), name = "notes.md")

        viewModel.onAttachmentClick(attachment)
        assertEquals(1, client.attachmentDownloadHandles.size)
        assertEquals(AttachmentTransfer.DOWNLOADING, viewModel.state.value.stateOf(attachment.fileId).transfer)

        viewModel.onAttachmentPreviewClick(attachment)
        assertTrue(viewModel.state.value.reader?.content is AttachmentReaderContent.Loading)
        assertEquals(1, client.attachmentDownloadHandles.size, "预览必须复用文件卡正在进行的同一传输")
        assertEquals(1, client.attachmentDownloadCalls.size, "不得为同 fileId 再下一份")

        gate.complete(Unit)
        val state = awaitAttachmentState(viewModel) { it.reader?.content is AttachmentReaderContent.Ready }
        assertEquals(AttachmentTransfer.READY, state.stateOf(attachment.fileId).transfer)
        assertTrue((state.reader?.content as AttachmentReaderContent.Ready).text.contains(attachment.fileId))
        assertNull(state.fileActions, "文件卡下载完成不得把动作弹窗压到已打开的阅读器上")
        assertEquals(1, client.attachmentDownloadHandles.size)
        assertEquals(1, client.attachmentDownloadHandles.single().awaitResultCalls)
        assertEquals(0, client.attachmentDownloadHandles.single().cancelCalls)
        assertTrue(File(cacheDir, attachment.fileId).isFile)

        viewModel.onCloseReader()
        assertNull(viewModel.state.value.reader)
        assertNull(viewModel.state.value.fileActions)
    }

    @Test
    fun previewThenFileCardDownloadSameFileSharesTransferWithoutStackedDialog() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = textAttachment(fileId = "5".repeat(32), name = "preview.md")

        viewModel.onAttachmentPreviewClick(attachment)
        assertTrue(viewModel.state.value.reader?.content is AttachmentReaderContent.Loading)
        assertTrue(viewModel.state.value.files.isEmpty(), "预览单独加载仍不得写文件卡状态")
        val handle = client.attachmentDownloadHandles.single()

        viewModel.onAttachmentClick(attachment)
        assertEquals(AttachmentTransfer.DOWNLOADING, viewModel.state.value.stateOf(attachment.fileId).transfer)
        assertEquals(1, client.attachmentDownloadHandles.size, "点下载只能订阅预览已发起的传输")

        gate.complete(Unit)
        val state = awaitAttachmentState(viewModel) {
            it.stateOf(attachment.fileId).transfer == AttachmentTransfer.READY &&
                it.reader?.content is AttachmentReaderContent.Ready
        }
        assertNull(state.fileActions, "阅读器还开着时完成后不能弹动作弹窗")
        assertEquals(1, client.attachmentDownloadHandles.size)
        assertEquals(0, handle.cancelCalls)

        viewModel.onCloseReader()
        assertNull(viewModel.state.value.reader)
        assertNull(viewModel.state.value.fileActions, "退出阅读器也不应凭旧 pending 自动弹窗")
        viewModel.onAttachmentClick(attachment)
        assertEquals(attachment, viewModel.state.value.fileActions, "READY 后用户再次点击可正常弹动作")
    }

    @Test
    fun closingReaderWhileSharedCardDownloadIsInFlightKeepsTransferAlive() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = textAttachment(fileId = "f".repeat(32), name = "keep-going.md")
        viewModel.onAttachmentPreviewClick(attachment)
        viewModel.onAttachmentClick(attachment)
        val handle = client.attachmentDownloadHandles.single()

        viewModel.onCloseReader()
        assertNull(viewModel.state.value.reader)
        assertEquals(0, handle.cancelCalls, "预览关闭不能取消文件卡仍在等待的同一传输")
        assertEquals(AttachmentTransfer.DOWNLOADING, viewModel.state.value.stateOf(attachment.fileId).transfer)

        gate.complete(Unit)
        val state = awaitAttachmentState(viewModel) {
            it.stateOf(attachment.fileId).transfer == AttachmentTransfer.READY
        }
        assertEquals(1, client.attachmentDownloadHandles.size)
        assertTrue(File(cacheDir, attachment.fileId).isFile)
        assertNull(state.reader)
        assertEquals(attachment, state.fileActions, "用户在下载进行中关掉阅读器，完成后可按原下载请求弹动作")
    }

    @Test
    fun closingPreviewOnlyLoadCancelsTheSharedTransferAndLeavesNoCache() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = textAttachment(fileId = "6".repeat(32), name = "cancel.md")

        viewModel.onAttachmentPreviewClick(attachment)
        val handle = client.attachmentDownloadHandles.single()
        viewModel.onCloseReader()

        assertNull(viewModel.state.value.reader)
        assertEquals(1, handle.cancelCalls)
        assertTrue(client.attachmentDownloadCancelCalls.contains(attachment.fileId))
        gate.complete(Unit)
        delay(20)
        assertFalse(File(cacheDir, attachment.fileId).exists(), "取消的预览共享传输不得落盘")
        assertTrue(viewModel.state.value.files.isEmpty())
    }

    @Test
    fun cancellingSharedDownloadClosesPreviewWaiterAndResetsFileState() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = textAttachment(fileId = "7".repeat(32), name = "shared-cancel.md")

        viewModel.onAttachmentPreviewClick(attachment)
        viewModel.onAttachmentClick(attachment)
        val handle = client.attachmentDownloadHandles.single()
        assertTrue(viewModel.state.value.reader?.content is AttachmentReaderContent.Loading)

        viewModel.onCancelDownload(attachment.fileId)

        assertNull(viewModel.state.value.reader, "共享传输取消后预览等待者不能永远 Loading")
        assertEquals(AttachmentTransfer.IDLE, viewModel.state.value.stateOf(attachment.fileId).transfer)
        assertEquals(1, handle.cancelCalls)
        assertEquals(0, viewModel.state.value.files.values.count { it.transfer == AttachmentTransfer.FAILED })
        gate.complete(Unit)
        delay(20)
        assertFalse(File(cacheDir, attachment.fileId).exists())
        assertNull(viewModel.state.value.fileActions)
    }

    @Test
    fun readyCacheHitClickWhileReaderOrViewerOpenDoesNotOpenFileActions() = runBlocking {
        val textBody = "# 已经缓存"
        val text = textAttachment(
            fileId = "1".repeat(32),
            name = "cached.md",
            size = textBody.toByteArray(Charsets.UTF_8).size.toLong(),
        )
        seedCache(text.fileId, textBody)
        // 先让文件卡进入 READY（缓存命中）；随后打开阅读器，再模拟遮罩点透到下层卡片的下载按钮。
        viewModel.onAttachmentClick(text)
        assertEquals(AttachmentTransfer.READY, viewModel.state.value.stateOf(text.fileId).transfer)
        assertEquals(text, viewModel.state.value.fileActions)
        viewModel.dismissFileActions()
        viewModel.onAttachmentPreviewClick(text)
        assertTrue(viewModel.state.value.reader?.content is AttachmentReaderContent.Ready)

        viewModel.onAttachmentClick(text)
        assertNull(viewModel.state.value.fileActions, "READY 缓存命中的快捷分支也必须受模态守卫，不能把动作弹窗叠在阅读器上")
        assertTrue(viewModel.state.value.reader?.content is AttachmentReaderContent.Ready)

        viewModel.onCloseReader()
        viewModel.onAttachmentClick(text)
        assertEquals(text, viewModel.state.value.fileActions, "关闭阅读器后正常点击仍可弹动作")
    }

    @Test
    fun pendingFileActionFromEarlierDownloadIsDroppedWhenReaderOpens() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val pdf = fileAttachment(fileId = "9".repeat(32), name = "report.pdf")
        viewModel.onAttachmentClick(pdf)
        assertTrue(viewModel.state.value.fileActions == null)

        val textBody = "# 正在阅读"
        val text = textAttachment(
            fileId = "8".repeat(32),
            name = "reading.md",
            size = textBody.toByteArray(Charsets.UTF_8).size.toLong(),
        )
        seedCache(text.fileId, textBody)
        viewModel.onAttachmentPreviewClick(text)
        assertTrue(viewModel.state.value.reader?.content is AttachmentReaderContent.Ready)
        assertTrue(viewModel.state.value.stateOf(pdf.fileId).transfer == AttachmentTransfer.DOWNLOADING)

        gate.complete(Unit)
        val after = awaitAttachmentState(viewModel) { it.stateOf(pdf.fileId).transfer == AttachmentTransfer.READY }
        assertNull(after.fileActions, "打开阅读器时已清掉旧下载的 pending 动作，完成后不得压到阅读器上")
        assertEquals(text, after.reader?.attachment)
    }

    @Test
    fun fileCardDownloadCompletedWhileReaderIsOpenDoesNotStealFocus() = runBlocking {
        val textBody = "# 正在阅读"
        val text = textAttachment(
            fileId = "d".repeat(32),
            name = "reading.md",
            size = textBody.toByteArray(Charsets.UTF_8).size.toLong(),
        )
        seedCache(text.fileId, textBody)
        viewModel.onAttachmentPreviewClick(text)
        assertTrue(viewModel.state.value.reader?.content is AttachmentReaderContent.Ready)

        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val pdf = fileAttachment(fileId = "e".repeat(32), name = "report.pdf")
        viewModel.onAttachmentClick(pdf)
        gate.complete(Unit)
        val after = awaitAttachmentState(viewModel) {
            it.stateOf(pdf.fileId).transfer == AttachmentTransfer.READY
        }
        assertNull(after.fileActions, "阅读器仍开着时，下载完成不能弹动作弹窗")
        assertEquals(text, after.reader?.attachment)
        assertTrue(after.reader?.content is AttachmentReaderContent.Ready)
    }

    @Test
    fun conversationClearedCancelsSharedTransferAndClearsAllAttachmentState() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = textAttachment(fileId = "b".repeat(32), name = "cleared.md")
        viewModel.onAttachmentClick(attachment)
        viewModel.onAttachmentPreviewClick(attachment)
        assertTrue(viewModel.state.value.reader?.content is AttachmentReaderContent.Loading)
        val handle = client.attachmentDownloadHandles.single()

        viewModel.onConversationCleared()

        assertEquals(AttachmentUiState(), viewModel.state.value)
        assertEquals(1, handle.cancelCalls)
        gate.complete(Unit)
        delay(20)
        assertEquals(AttachmentUiState(), viewModel.state.value, "清空后迟到的成功/失败都不能回写或弹窗")
        assertFalse(File(cacheDir, attachment.fileId).exists())
    }

    @Test
    fun previewFailureOutcomeReachesReaderWithoutAnyDownloadState() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        client.failNextAttachmentDownload = CoreFailure.Local(com.pod.app.bridge.LocalFailureKind.STORAGE, "x")
        val attachment = textAttachment(fileId = "c".repeat(32), name = "fail.md")

        viewModel.onAttachmentPreviewClick(attachment)
        gate.complete(Unit)
        val state = awaitAttachmentState(viewModel) {
            it.reader?.content is AttachmentReaderContent.Failed
        }
        assertTrue(state.files.isEmpty(), "预览失败不得写文件卡状态")
        assertNull(state.fileActions)
    }
}