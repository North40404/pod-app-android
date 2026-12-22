package com.pod.app.feature.attachments

import com.pod.app.bridge.AttachmentDownloadClass
import com.pod.app.bridge.AttachmentDownloadOrigin
import com.pod.app.bridge.CoreErrorCodes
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * 附件状态机单测（ATT-1）：自动下载/缓存命中/并发去重/失败重试/大小校验/AuthRequired 静默/
 * drive 不下载/保存到下载位置/打开分享失败 notice/图片解码失败重试/查看器开关。
 *
 * 用 FakePodCoreClient + [FakeAttachmentExporter] + 临时缓存目录；`Dispatchers.Unconfined` 让
 * 无门控的下载在同一调用栈内完成。
 */
class AttachmentViewModelTest {

    private lateinit var tempRoot: File
    private lateinit var cacheDir: File
    private lateinit var client: FakePodCoreClient
    private lateinit var exporter: FakeAttachmentExporter
    private lateinit var scope: CoroutineScope
    private lateinit var viewModel: AttachmentViewModel
    private var currentDownloadTreeUri: String? = null

    @BeforeTest
    fun setUp() {
        tempRoot = tempCacheDir()
        cacheDir = File(tempRoot, "cache/attachments")
        client = FakePodCoreClient(FakePodCoreConfig())
        runBlocking { client.start() }
        exporter = FakeAttachmentExporter()
        scope = attachmentTestScope()
        currentDownloadTreeUri = null
        viewModel = AttachmentViewModel(
            client = client,
            cacheDir = cacheDir,
            exporter = exporter,
            externalScope = scope,
            downloadTreeUri = { currentDownloadTreeUri },
            // 既有用例靠 Unconfined 做同步断言；真实默认是 Dispatchers.IO（新用例单独验证线程）。
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    @AfterTest
    fun tearDown() {
        client.attachmentDownloadGate = null
        scope.cancel()
        runBlocking { client.stop() }
        tempRoot.deleteRecursively()
    }

    // -----------------------------------------------------------------
    // 自动下载 / 缓存命中 / 去重 / 大小校验
    // -----------------------------------------------------------------

    @Test
    fun imageVisibleAutoDownloadsAndReachesReady() = runBlocking {
        val attachment = imageAttachment()

        viewModel.onAttachmentVisible(attachment)

        val state = viewModel.state.value
        val item = state.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.READY, item.transfer)
        val path = item.path
        assertNotNull(path)
        assertEquals(File(cacheDir, attachment.fileId).absolutePath, path)
        assertFalse(item.fromCache)
        assertFalse(item.imageDecodeFailed)
        assertNull(item.error)
        assertNull(state.viewer, "自动下载不打开查看器")
        assertEquals(listOf(attachment.fileId to path), client.attachmentDownloadCalls.toList())
        assertEquals(FAKE_DOWNLOAD_SIZE, File(path).length())
    }

    @Test
    fun cachedFileIsReusedWithoutCallingCore() = runBlocking {
        cacheDir.mkdirs()
        val cached = File(cacheDir, TEST_IMAGE_FILE_ID)
        cached.writeBytes(ByteArray(FAKE_DOWNLOAD_SIZE.toInt()) { 1 })
        val attachment = imageAttachment()

        viewModel.onAttachmentClick(attachment)

        val state = viewModel.state.value
        assertEquals(AttachmentViewer(attachment), state.viewer)
        val item = state.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.READY, item.transfer)
        assertTrue(item.fromCache)
        assertEquals(cached.absolutePath, item.path)
        assertTrue(client.attachmentDownloadCalls.isEmpty(), "缓存命中不应调 core 下载")
    }

    @Test
    fun autoDownloadIsSkippedForFilesLargeImagesAndUnknownSize() = runBlocking {
        val large = imageAttachment(
            fileId = "1".repeat(32),
            size = AttachmentLogic.AUTO_DOWNLOAD_MAX_BYTES + 1L,
        )
        val zero = imageAttachment(fileId = "2".repeat(32), size = 0L)
        val file = fileAttachment(fileId = "3".repeat(32))

        viewModel.onAttachmentVisible(large)
        viewModel.onAttachmentVisible(zero)
        viewModel.onAttachmentVisible(file)

        assertTrue(client.attachmentDownloadCalls.isEmpty())
        assertEquals(AttachmentTransfer.IDLE, viewModel.state.value.stateOf(large.fileId).transfer)
        assertEquals(AttachmentTransfer.IDLE, viewModel.state.value.stateOf(zero.fileId).transfer)
        assertEquals(AttachmentTransfer.IDLE, viewModel.state.value.stateOf(file.fileId).transfer)
    }

    @Test
    fun driveAndUnknownKindsAreNeverDownloaded() = runBlocking {
        val driveImage = imageAttachment(fileId = "4".repeat(32), kind = "drive")
        val driveFile = fileAttachment(fileId = "5".repeat(32), kind = "drive")
        val unknownKind = imageAttachment(fileId = "6".repeat(32), kind = "future")

        viewModel.onAttachmentVisible(driveImage)
        viewModel.onAttachmentClick(driveImage)
        assertEquals("该附件暂不支持下载（网盘文件将在 1.1 支持）", viewModel.state.value.notice?.resolveForTest())
        assertNull(viewModel.state.value.viewer, "drive 图片不打开查看器")
        viewModel.dismissNotice()

        viewModel.onAttachmentClick(driveFile)
        assertEquals("该附件暂不支持下载（网盘文件将在 1.1 支持）", viewModel.state.value.notice?.resolveForTest())
        assertNull(viewModel.state.value.fileActions)
        viewModel.dismissNotice()

        viewModel.onAttachmentClick(unknownKind)
        assertEquals("该附件暂不支持下载（网盘文件将在 1.1 支持）", viewModel.state.value.notice?.resolveForTest())

        assertTrue(client.attachmentDownloadCalls.isEmpty(), "drive/未知 kind 不下载")
        assertEquals(AttachmentTransfer.IDLE, viewModel.state.value.stateOf(driveImage.fileId).transfer)
        assertEquals(AttachmentTransfer.IDLE, viewModel.state.value.stateOf(driveFile.fileId).transfer)
        assertNull(viewModel.state.value.viewer)
        assertNull(viewModel.state.value.fileActions)
    }

    @Test
    fun invalidFileIdIsRejectedWithoutDownload() = runBlocking {
        val attachment = imageAttachment(fileId = "not-a-valid-id")

        viewModel.onAttachmentClick(attachment)

        assertEquals("附件不可用（标识无效）", viewModel.state.value.notice?.resolveForTest())
        assertNull(viewModel.state.value.viewer)
        assertTrue(client.attachmentDownloadCalls.isEmpty())
        assertEquals(AttachmentTransfer.IDLE, viewModel.state.value.stateOf(attachment.fileId).transfer)
    }

    @Test
    fun concurrentVisibleAndClickForSameFileRegistersExplicitSecondSubscriptionWithoutOriginUpgrade() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = imageAttachment()

        viewModel.onAttachmentVisible(attachment)
        assertEquals(AttachmentTransfer.DOWNLOADING, viewModel.state.value.stateOf(attachment.fileId).transfer)
        assertEquals(1, client.attachmentDownloadCalls.size)
        assertEquals(
            AttachmentDownloadClass.INTERACTIVE,
            client.attachmentDownloadStartCalls.single().downloadClass,
        )
        assertEquals(AttachmentDownloadOrigin.AUTO_PREFETCH, client.attachmentDownloadStartCalls.single().origin)

        // 下载途中点击：打开查看器；**仍向 core 登记同 key Interactive+Explicit 订阅**（B9：origin 固定
        // 首次来源 AUTO_PREFETCH，不升级）；不能再因 VM inFlight 命中就跳过 class/origin；core join 同一 transfer。
        viewModel.onAttachmentClick(attachment)
        val during = viewModel.state.value
        assertEquals(AttachmentViewer(attachment), during.viewer)
        assertEquals(AttachmentTransfer.DOWNLOADING, during.stateOf(attachment.fileId).transfer)
        assertEquals(2, client.attachmentDownloadCalls.size, "第二次订阅仍登记给 core，不改由 VM 做单飞")
        assertEquals(2, client.attachmentDownloadHandles.size)
        assertEquals(
            AttachmentDownloadOrigin.EXPLICIT,
            client.attachmentDownloadStartCalls[1].origin,
        )
        assertEquals(
            AttachmentDownloadClass.INTERACTIVE,
            client.attachmentDownloadStartCalls[1].downloadClass,
        )

        // 再来一次点击命中已有 (class,origin) → 同 purpose 活跃=join，不重复登记。
        viewModel.onAttachmentClick(attachment)
        assertEquals(2, client.attachmentDownloadCalls.size, "同 key 同 class/origin 活跃订阅去重")

        gate.complete(Unit)
        val ready = awaitAttachmentState(viewModel) {
            it.stateOf(attachment.fileId).transfer == AttachmentTransfer.READY
        }
        assertEquals(AttachmentTransfer.READY, ready.stateOf(attachment.fileId).transfer)
        assertEquals(2, client.attachmentDownloadCalls.size)
    }

    @Test
    fun sizeMismatchDeletesPartialFileAndCanRetry() = runBlocking {
        val wrongSize = imageAttachment(size = 100L)

        viewModel.onAttachmentClick(wrongSize)

        val failed = viewModel.state.value.stateOf(wrongSize.fileId)
        assertEquals(AttachmentTransfer.FAILED, failed.transfer)
        val error = failed.error
        assertNotNull(error)
        assertEquals("附件大小校验失败，请重试", error.message.resolveForTest())
        assertEquals("attachment.size_mismatch", error.code)
        assertTrue(error.retryable)
        assertFalse(File(cacheDir, wrongSize.fileId).exists(), "大小不符的半成品必须删除")
        assertEquals(1, client.attachmentDownloadCalls.size)

        // 重试用正确的元数据大小 → 成功。
        viewModel.onRetryDownload(imageAttachment(size = FAKE_DOWNLOAD_SIZE))
        val ready = viewModel.state.value.stateOf(wrongSize.fileId)
        assertEquals(AttachmentTransfer.READY, ready.transfer)
        assertNull(ready.error)
        assertEquals(2, client.attachmentDownloadCalls.size)
    }

    // -----------------------------------------------------------------
    // 失败 / 重试 / 错误映射
    // -----------------------------------------------------------------

    @Test
    fun transportFailureIsRetryableAndRetrySucceeds() = runBlocking {
        client.failNextAttachmentDownload = CoreFailure.Transport(
            TransportKind.CONNECT,
            "fake network down",
            retryable = true,
        )
        val attachment = imageAttachment()

        viewModel.onAttachmentClick(attachment)

        assertNotNull(viewModel.state.value.viewer, "点击图片先打开查看器，失败态在查看器/卡片内展示")
        val failed = viewModel.state.value.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.FAILED, failed.transfer)
        assertNull(failed.path)
        val error = failed.error
        assertNotNull(error)
        assertEquals("transport.connect", error.code)
        assertEquals("网络连接失败，请检查网络后重试", error.message.resolveForTest())
        assertTrue(error.retryable)
        assertNull(viewModel.state.value.notice, "下载失败不弹额外 notice")
        assertEquals(1, client.attachmentDownloadCalls.size)

        viewModel.onRetryDownload(attachment)
        val ready = viewModel.state.value.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.READY, ready.transfer)
        assertNull(ready.error)
        val path = ready.path
        assertNotNull(path)
        assertEquals(FAKE_DOWNLOAD_SIZE, File(path).length())
        assertEquals(2, client.attachmentDownloadCalls.size)
    }

    @Test
    fun notFoundIsNonRetryableWithAttachmentSpecificCopy() = runBlocking {
        client.failNextAttachmentDownload = CoreFailure.Protocol(
            code = CoreErrorCodes.NOT_FOUND,
            httpStatus = 404,
            serverMessage = "not found",
            retryable = false,
        )
        val attachment = imageAttachment()

        viewModel.onAttachmentClick(attachment)

        val failed = viewModel.state.value.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.FAILED, failed.transfer)
        val error = failed.error
        assertNotNull(error)
        assertEquals("附件不存在或已被删除", error.message.resolveForTest())
        assertEquals("not_found", error.code)
        assertFalse(error.retryable)
        assertFalse(File(cacheDir, attachment.fileId).exists(), "失败不留半成品")
    }

    @Test
    fun authRequiredIsSilentAndResetsToIdle() = runBlocking {
        client.failNextAttachmentDownload = CoreFailure.AuthRequired("token_expired")
        val attachment = imageAttachment()

        viewModel.onAttachmentClick(attachment)

        val state = viewModel.state.value
        val item = state.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.IDLE, item.transfer, "登录失效静默回 IDLE，等根路由切登录")
        assertNull(item.error)
        assertNull(state.notice, "不弹「下载失败」盖过登录提示")
        assertFalse(File(cacheDir, attachment.fileId).exists())
    }

    @Test
    fun autoDownloadFailureIsNotRetriedAutomatically() = runBlocking {
        client.failNextAttachmentDownload = CoreFailure.Transport(
            TransportKind.TIMEOUT,
            "slow",
            retryable = true,
        )
        val attachment = imageAttachment()

        viewModel.onAttachmentVisible(attachment)
        assertEquals(AttachmentTransfer.FAILED, viewModel.state.value.stateOf(attachment.fileId).transfer)
        assertEquals(1, client.attachmentDownloadCalls.size)

        // 再次进入可见：不自动重试（等用户点重试）。
        viewModel.onAttachmentVisible(attachment)
        assertEquals(1, client.attachmentDownloadCalls.size)

        // 点击失败项：打开查看器展示错误，不自动重下。
        viewModel.onAttachmentClick(attachment)
        assertEquals(AttachmentViewer(attachment), viewModel.state.value.viewer)
        assertEquals(1, client.attachmentDownloadCalls.size)

        viewModel.onRetryDownload(attachment)
        assertEquals(AttachmentTransfer.READY, viewModel.state.value.stateOf(attachment.fileId).transfer)
        assertEquals(2, client.attachmentDownloadCalls.size)
    }

    // -----------------------------------------------------------------
    // 图片解码失败
    // -----------------------------------------------------------------

    @Test
    fun imageDecodeFailureIsRetriedByDeletingCacheAndRedownloading() = runBlocking {
        val attachment = imageAttachment()
        viewModel.onAttachmentVisible(attachment)
        val ready = viewModel.state.value.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.READY, ready.transfer)
        val path = ready.path
        assertNotNull(path)
        assertEquals(1, client.attachmentDownloadCalls.size)

        // Coil error 回调：READY 保持，标记解码失败（卡片/查看器显示「图片无法显示」+ 重试）。
        viewModel.onImageDecodeFailed(attachment.fileId)
        val decodeFailed = viewModel.state.value.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.READY, decodeFailed.transfer)
        assertTrue(decodeFailed.imageDecodeFailed)
        assertNull(decodeFailed.error)

        // 解码失败后再次可见：不自动重试。
        viewModel.onAttachmentVisible(attachment)
        assertEquals(1, client.attachmentDownloadCalls.size)

        // 重试：删缓存 → 重新下载 → 清 decodeFailed 标记。
        viewModel.onRetryDownload(attachment)
        val retried = viewModel.state.value.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.READY, retried.transfer)
        assertFalse(retried.imageDecodeFailed)
        assertEquals(2, client.attachmentDownloadCalls.size)
        assertTrue(File(path).isFile)
    }

    @Test
    fun cachedFileRemovedIsRedownloadedOnClick() = runBlocking {
        val attachment = imageAttachment()
        viewModel.onAttachmentVisible(attachment)
        val first = viewModel.state.value.stateOf(attachment.fileId)
        val path = first.path
        assertNotNull(path)
        assertTrue(File(path).delete(), "模拟缓存文件被外部清理")
        assertEquals(1, client.attachmentDownloadCalls.size)

        viewModel.onAttachmentClick(attachment)

        val state = viewModel.state.value
        assertEquals(AttachmentViewer(attachment), state.viewer)
        val second = state.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.READY, second.transfer)
        assertFalse(second.fromCache)
        assertEquals(2, client.attachmentDownloadCalls.size)
        assertTrue(File(path).isFile)
    }

    // -----------------------------------------------------------------
    // 查看器 / 保存 / 分享
    // -----------------------------------------------------------------

    @Test
    fun viewerCloseKeepsReadyAndReopenUsesCache() = runBlocking {
        val attachment = imageAttachment()
        viewModel.onAttachmentClick(attachment)
        assertEquals(AttachmentViewer(attachment), viewModel.state.value.viewer)
        assertEquals(1, client.attachmentDownloadCalls.size)

        viewModel.onCloseViewer()
        assertNull(viewModel.state.value.viewer)
        assertEquals(AttachmentTransfer.READY, viewModel.state.value.stateOf(attachment.fileId).transfer)

        viewModel.onAttachmentClick(attachment)
        assertEquals(AttachmentViewer(attachment), viewModel.state.value.viewer)
        assertEquals(1, client.attachmentDownloadCalls.size, "重开查看器走缓存命中，不重新下载")
        val reopened = viewModel.state.value.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.READY, reopened.transfer)
        // fromCache 只表示「READY 是由缓存命中直接产生的」；重开查看器没有状态迁移，保持首次下载结果。
        assertFalse(reopened.fromCache)
        val path = reopened.path
        assertNotNull(path)
        assertEquals(FAKE_DOWNLOAD_SIZE, File(path).length())
    }

    @Test
    fun saveViewerImageReportsSavedFailedAndPermissionDenied() = runBlocking {
        val attachment = imageAttachment(name = "../../猫 图.png")
        viewModel.onAttachmentClick(attachment)
        val ready = viewModel.state.value.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.READY, ready.transfer)
        val path = ready.path
        assertNotNull(path)

        exporter.saveResult = AttachmentSaveResult.SAVED
        viewModel.onSaveViewerImage()
        assertEquals("已保存到相册", viewModel.state.value.notice?.resolveForTest())
        assertEquals(
            listOf(FakeAttachmentExporter.SaveCall(path, "猫 图.png", "image/png", null)),
            exporter.saveCalls,
            "保存名经净化（去路径）、MIME 规范化",
        )
        viewModel.dismissNotice()
        assertNull(viewModel.state.value.notice)

        exporter.saveResult = AttachmentSaveResult.FAILED
        viewModel.onSaveViewerImage()
        assertEquals("保存失败，请重试", viewModel.state.value.notice?.resolveForTest())
        viewModel.dismissNotice()

        exporter.saveResult = AttachmentSaveResult.PERMISSION_DENIED
        viewModel.onSaveViewerImage()
        assertEquals("需要存储权限才能保存（Android 9 及以下）", viewModel.state.value.notice?.resolveForTest())
        viewModel.dismissNotice()

        exporter.saveResult = AttachmentSaveResult.LOCATION_UNAVAILABLE
        viewModel.onSaveViewerImage()
        assertEquals(
            "下载位置不可用，请在设置 → 文件与缓存中重新选择或恢复默认",
            viewModel.state.value.notice?.resolveForTest(),
        )
        assertEquals(4, exporter.saveCalls.size)
    }

    @Test
    fun saveViewerAndFileFollowCurrentDownloadLocationAndNotifyCustom() = runBlocking {
        val image = imageAttachment()
        viewModel.onAttachmentClick(image)
        val readyImagePath = viewModel.state.value.stateOf(image.fileId).path
        assertNotNull(readyImagePath)
        currentDownloadTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ADownload%2FPod"
        viewModel.onSaveViewerImage()
        assertEquals("已保存到所选文件夹", viewModel.state.value.notice?.resolveForTest())
        assertEquals(
            listOf(FakeAttachmentExporter.SaveCall(readyImagePath, "cat.png", "image/png", currentDownloadTreeUri)),
            exporter.saveCalls,
        )
        viewModel.dismissNotice()

        // 设置热生效：同一个 VM 下一次保存现读 provider 的新值（null = 默认相册）。
        currentDownloadTreeUri = null
        viewModel.onSaveViewerImage()
        assertEquals("已保存到相册", viewModel.state.value.notice?.resolveForTest())
        assertNull(exporter.saveCalls.last().treeUri)
        viewModel.dismissNotice()
        viewModel.onCloseViewer()

        // 非图片默认 → 下载/Pod；保存不删缓存、不改 READY 状态。
        val file = fileAttachment()
        viewModel.onAttachmentClick(file)
        val readyFile = viewModel.state.value.stateOf(file.fileId)
        val readyFilePath = readyFile.path
        assertNotNull(readyFilePath)
        assertEquals(file, viewModel.state.value.fileActions)
        viewModel.onSaveFile()
        assertNull(viewModel.state.value.fileActions)
        assertEquals("已保存到下载/Pod", viewModel.state.value.notice?.resolveForTest())
        assertEquals(
            FakeAttachmentExporter.SaveCall(readyFilePath, "report.pdf", "application/pdf", null),
            exporter.saveCalls.last(),
        )
        assertEquals(AttachmentTransfer.READY, viewModel.state.value.stateOf(file.fileId).transfer)
        assertTrue(File(readyFilePath).isFile, "保存副本不删缓存")
        viewModel.dismissNotice()

        // 自定义目录：非图片走同一 treeUri。
        currentDownloadTreeUri = "content://tree/custom"
        viewModel.onAttachmentClick(file)
        viewModel.onSaveFile()
        assertEquals("已保存到所选文件夹", viewModel.state.value.notice?.resolveForTest())
        assertEquals(currentDownloadTreeUri, exporter.saveCalls.last().treeUri)
        assertTrue(File(readyFilePath).isFile)
    }

    @Test
    fun saveFileHandlesLocationUnavailableFailureAndRetryWithoutDroppingCache() = runBlocking {
        val attachment = fileAttachment()
        viewModel.onAttachmentClick(attachment)
        val state = viewModel.state.value
        val path = state.stateOf(attachment.fileId).path
        assertNotNull(path)
        assertEquals(attachment, state.fileActions)

        currentDownloadTreeUri = "content://tree/gone"
        exporter.saveResult = AttachmentSaveResult.LOCATION_UNAVAILABLE
        viewModel.onSaveFile()
        val failed = viewModel.state.value
        assertEquals(
            "下载位置不可用，请在设置 → 文件与缓存中重新选择或恢复默认",
            failed.notice?.resolveForTest(),
        )
        assertNull(failed.fileActions)
        assertEquals(AttachmentTransfer.READY, failed.stateOf(attachment.fileId).transfer)
        assertEquals(path, failed.stateOf(attachment.fileId).path)
        assertTrue(File(path).isFile, "位置失效不能删缓存")

        // 恢复默认/位置可用后重试：再次点开动作弹窗 → 保存成功。
        exporter.saveResult = AttachmentSaveResult.SAVED
        currentDownloadTreeUri = null
        viewModel.onAttachmentClick(attachment)
        assertNotNull(viewModel.state.value.fileActions)
        viewModel.onSaveFile()
        assertEquals("已保存到下载/Pod", viewModel.state.value.notice?.resolveForTest())
        assertTrue(File(path).isFile)

        // 缓存被清掉后点保存：不发保存、关闭弹窗、回 IDLE 并提示。
        viewModel.onAttachmentClick(attachment)
        assertNotNull(viewModel.state.value.fileActions)
        val currentPath = viewModel.state.value.stateOf(attachment.fileId).path
        assertNotNull(currentPath)
        assertTrue(File(currentPath).delete())
        val saveCallsBefore = exporter.saveCalls.size
        viewModel.onSaveFile()
        assertEquals("附件文件不可用，请重新下载", viewModel.state.value.notice?.resolveForTest())
        assertEquals(AttachmentTransfer.IDLE, viewModel.state.value.stateOf(attachment.fileId).transfer)
        assertEquals(saveCallsBefore, exporter.saveCalls.size)
    }

    @Test
    fun saveViewerImageIgnoresRepeatedSubmitWhileSaving() = runBlocking {
        val attachment = imageAttachment()
        viewModel.onAttachmentClick(attachment)
        val gate = CompletableDeferred<Unit>()
        exporter.saveGate = gate
        exporter.saveResult = AttachmentSaveResult.SAVED

        viewModel.onSaveViewerImage()
        assertEquals(1, exporter.saveCalls.size)
        viewModel.onSaveViewerImage()
        assertEquals(1, exporter.saveCalls.size, "保存中重复点击被忽略")

        gate.complete(Unit)
        assertEquals("已保存到相册", viewModel.state.value.notice?.resolveForTest())
        viewModel.onSaveViewerImage()
        assertEquals(2, exporter.saveCalls.size, "保存完成后可再次保存")
    }

    @Test
    fun saveAndShareAreIgnoredUntilReady() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        // size=0（未知）→ 不自动下载；点击打开查看器并开始下载。
        val attachment = imageAttachment(size = 0L)

        viewModel.onAttachmentClick(attachment)
        assertEquals(AttachmentTransfer.DOWNLOADING, viewModel.state.value.stateOf(attachment.fileId).transfer)

        viewModel.onSaveViewerImage()
        viewModel.onShareViewerImage()
        assertTrue(exporter.saveCalls.isEmpty(), "下载中不可保存")
        assertTrue(exporter.shareCalls.isEmpty(), "下载中不可分享")
        assertNull(viewModel.state.value.notice)

        gate.complete(Unit)
        val ready = awaitAttachmentState(viewModel) {
            it.stateOf(attachment.fileId).transfer == AttachmentTransfer.READY
        }
        assertEquals(AttachmentTransfer.READY, ready.stateOf(attachment.fileId).transfer)

        viewModel.onSaveViewerImage()
        assertEquals(1, exporter.saveCalls.size)
        assertEquals("已保存到相册", viewModel.state.value.notice?.resolveForTest())
    }

    @Test
    fun shareViewerImageFailureGivesNoticeAndSuccessClearsIt() = runBlocking {
        val attachment = imageAttachment()
        viewModel.onAttachmentClick(attachment)
        val ready = viewModel.state.value.stateOf(attachment.fileId)
        val path = ready.path
        assertNotNull(path)

        exporter.shareResult = false
        viewModel.onShareViewerImage()
        assertEquals("分享失败", viewModel.state.value.notice?.resolveForTest())
        assertEquals(
            listOf(FakeAttachmentExporter.FileCall(path, "image/png", "cat.png")),
            exporter.shareCalls,
        )
        viewModel.dismissNotice()

        exporter.shareResult = true
        viewModel.onShareViewerImage()
        assertNull(viewModel.state.value.notice)
        assertEquals(2, exporter.shareCalls.size)
    }

    // -----------------------------------------------------------------
    // 文件卡 / 动作弹窗
    // -----------------------------------------------------------------

    @Test
    fun shareAndOpenExporterWorkRunsOffCallerThreadAndUpdatesNotice() = runBlocking {
        val attachment = fileAttachment()
        val ioViewModel = AttachmentViewModel(
            client = client,
            cacheDir = cacheDir,
            exporter = exporter,
            externalScope = scope,
            progressPollIntervalMs = 5L,
            downloadTreeUri = { currentDownloadTreeUri },
        )
        ioViewModel.onAttachmentClick(attachment)
        assertEquals(attachment, ioViewModel.state.value.fileActions)
        val callerThread = Thread.currentThread().name

        exporter.shareResult = true
        ioViewModel.onFileAction(AttachmentFileAction.SHARE)
        assertNull(ioViewModel.state.value.fileActions, "动作弹窗先关闭")
        withTimeout(3_000L) { while (exporter.shareCalls.isEmpty()) yield() }
        assertTrue(exporter.shareThreads.single() != callerThread, "分享的整文件复制必须在后台线程")
        assertEquals(1, exporter.shareCalls.size)

        exporter.openResult = false
        ioViewModel.onAttachmentClick(attachment)
        ioViewModel.onFileAction(AttachmentFileAction.OPEN)
        awaitAttachmentState(ioViewModel) { it.notice?.resolveForTest() == "没有可打开该文件的应用" }
        assertTrue(exporter.openThreads.single() != callerThread, "打开前的复制也必须在后台线程")
    }

    @Test
    fun fileClickDownloadsThenOpensActionsAndHandlesOpenShareFailures() = runBlocking {
        val attachment = fileAttachment()

        viewModel.onAttachmentClick(attachment)

        var state = viewModel.state.value
        val ready = state.stateOf(attachment.fileId)
        assertEquals(AttachmentTransfer.READY, ready.transfer)
        assertEquals(attachment, state.fileActions, "文件就绪后自动弹动作弹窗")
        val path = ready.path
        assertNotNull(path)
        assertEquals(1, client.attachmentDownloadCalls.size)

        // 打开失败 → notice「没有可打开该文件的应用」，弹窗关闭，状态保持 READY。
        exporter.openResult = false
        viewModel.onFileAction(AttachmentFileAction.OPEN)
        state = viewModel.state.value
        assertNull(state.fileActions)
        assertEquals("没有可打开该文件的应用", state.notice?.resolveForTest())
        assertEquals(AttachmentTransfer.READY, state.stateOf(attachment.fileId).transfer)
        assertEquals(
            listOf(FakeAttachmentExporter.FileCall(path, "application/pdf", "report.pdf")),
            exporter.openCalls,
        )
        viewModel.dismissNotice()

        // 再次点击 → 缓存命中直接弹动作（不再下载）；分享失败 → notice「分享失败」。
        viewModel.onAttachmentClick(attachment)
        state = viewModel.state.value
        assertEquals(attachment, state.fileActions)
        assertEquals(1, client.attachmentDownloadCalls.size)
        exporter.shareResult = false
        viewModel.onFileAction(AttachmentFileAction.SHARE)
        state = viewModel.state.value
        assertNull(state.fileActions)
        assertEquals("分享失败", state.notice?.resolveForTest())
        assertEquals(1, exporter.shareCalls.size)
        viewModel.dismissNotice()

        // 分享成功 / 打开成功 → 无 notice。
        viewModel.onAttachmentClick(attachment)
        exporter.shareResult = true
        viewModel.onFileAction(AttachmentFileAction.SHARE)
        assertNull(viewModel.state.value.notice)
        viewModel.onAttachmentClick(attachment)
        exporter.openResult = true
        viewModel.onFileAction(AttachmentFileAction.OPEN)
        assertNull(viewModel.state.value.notice)
        assertNull(viewModel.state.value.fileActions)
        assertEquals(2, exporter.openCalls.size)
        assertEquals(2, exporter.shareCalls.size)
    }

    @Test
    fun fileClickWhileDownloadingOpensActionsWhenReady() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        client.attachmentDownloadGate = gate
        val attachment = fileAttachment()

        viewModel.onAttachmentClick(attachment)
        var state = viewModel.state.value
        assertEquals(AttachmentTransfer.DOWNLOADING, state.stateOf(attachment.fileId).transfer)
        assertNull(state.fileActions)

        gate.complete(Unit)
        val ready = awaitAttachmentState(viewModel) { it.fileActions != null }
        assertEquals(attachment, ready.fileActions)
        assertEquals(AttachmentTransfer.READY, ready.stateOf(attachment.fileId).transfer)
        assertEquals(1, client.attachmentDownloadCalls.size, "并发去重：只下载一次")
    }

    @Test
    fun failedFileClickOnlyRetriesWhenErrorIsRetryable() = runBlocking {
        client.failNextAttachmentDownload = CoreFailure.Protocol(
            code = CoreErrorCodes.NOT_FOUND,
            httpStatus = 404,
            serverMessage = "gone",
            retryable = false,
        )
        val attachment = fileAttachment()

        viewModel.onAttachmentClick(attachment)
        val failed = viewModel.state.value
        assertEquals(AttachmentTransfer.FAILED, failed.stateOf(attachment.fileId).transfer)
        assertNull(failed.fileActions, "失败不弹动作弹窗")
        assertEquals(
            "附件不存在或已被删除",
            failed.stateOf(attachment.fileId).error?.message?.resolveForTest(),
        )
        assertEquals(1, client.attachmentDownloadCalls.size)

        // 不可重试失败：再次点击不重下（等「重试」入口只在 retryable 时出现）。
        viewModel.onAttachmentClick(attachment)
        assertEquals(1, client.attachmentDownloadCalls.size)
        assertEquals(AttachmentTransfer.FAILED, viewModel.state.value.stateOf(attachment.fileId).transfer)
    }

    @Test
    fun retryFileAfterRetryableFailureOpensExistingActionDialog() = runBlocking {
        client.failNextAttachmentDownload = CoreFailure.Transport(
            TransportKind.CONNECT,
            "fake network down",
            retryable = true,
        )
        val attachment = fileAttachment()
        viewModel.onAttachmentClick(attachment)
        assertEquals(AttachmentTransfer.FAILED, viewModel.state.value.stateOf(attachment.fileId).transfer)
        assertNull(viewModel.state.value.fileActions)

        viewModel.onRetryDownload(attachment)

        val after = viewModel.state.value
        assertEquals(AttachmentTransfer.READY, after.stateOf(attachment.fileId).transfer)
        assertEquals(attachment, after.fileActions, "非图片文件卡重试成功后应弹打开/分享/保存动作弹窗")
        assertEquals(2, client.attachmentDownloadCalls.size)
        assertNull(after.notice)
    }

    @Test
    fun fileActionOnEvictedCacheNotifiesUnavailable() = runBlocking {
        val attachment = fileAttachment()
        viewModel.onAttachmentClick(attachment)
        val state = viewModel.state.value
        assertEquals(attachment, state.fileActions)
        val path = state.stateOf(attachment.fileId).path
        assertNotNull(path)
        assertTrue(File(path).delete(), "模拟缓存被清理")

        viewModel.onFileAction(AttachmentFileAction.OPEN)

        val after = viewModel.state.value
        assertNull(after.fileActions)
        assertEquals("附件文件不可用，请重新下载", after.notice?.resolveForTest())
        assertEquals(AttachmentTransfer.IDLE, after.stateOf(attachment.fileId).transfer)
        assertTrue(exporter.openCalls.isEmpty())
        assertNull(after.viewer)
    }

    @Test
    fun dismissFileActionsLeavesReadyState() = runBlocking {
        val attachment = fileAttachment()
        viewModel.onAttachmentClick(attachment)
        assertEquals(attachment, viewModel.state.value.fileActions)

        viewModel.dismissFileActions()

        assertNull(viewModel.state.value.fileActions)
        assertEquals(AttachmentTransfer.READY, viewModel.state.value.stateOf(attachment.fileId).transfer)
        assertTrue(exporter.openCalls.isEmpty())
        assertTrue(exporter.shareCalls.isEmpty())
    }
}
