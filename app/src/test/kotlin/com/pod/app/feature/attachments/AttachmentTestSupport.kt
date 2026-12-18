package com.pod.app.feature.attachments

import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.FakePodCoreConfig
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/**
 * 附件单测脚手架（JVM；不引入 Robolectric / kotlinx-coroutines-test）。
 *
 * 用 `Dispatchers.Unconfined` + Fake 的零延迟：`scope.launch` 同步执行到第一次挂起，
 * 绝大多数下载/重试/保存可在调用返回后直接断言；需要观察 DOWNLOADING 的用例用
 * `FakePodCoreClient.attachmentDownloadGate` 挂起。
 */
internal const val TEST_IMAGE_FILE_ID: String = "0123456789abcdef0123456789abcdef"
internal const val TEST_FILE_FILE_ID: String = "fedcba9876543210fedcba9876543210"

/** Fake `downloadAttachment` 写入的约定小字节：`"fake-attachment:<32hex>"`（16 + 32 = 48 字节）。 */
internal const val FAKE_DOWNLOAD_SIZE: Long = 48L

internal fun attachmentTestScope(): CoroutineScope =
    CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

internal suspend fun startedFakeClient(): FakePodCoreClient {
    val client = FakePodCoreClient(FakePodCoreConfig())
    client.start()
    return client
}

/** 临时缓存目录（每个用例独立；用完 `deleteRecursively`）。 */
internal fun tempCacheDir(): File = Files.createTempDirectory("pod-attachments-test").toFile()

internal fun imageAttachment(
    fileId: String = TEST_IMAGE_FILE_ID,
    name: String = "cat.png",
    size: Long = FAKE_DOWNLOAD_SIZE,
    mime: String = "image/png",
    kind: String = "chat",
): AttachmentInfo = AttachmentInfo(
    fileId = fileId,
    kind = kind,
    name = name,
    mime = mime,
    size = size,
)

internal fun fileAttachment(
    fileId: String = TEST_FILE_FILE_ID,
    name: String = "report.pdf",
    size: Long = FAKE_DOWNLOAD_SIZE,
    mime: String = "application/pdf",
    kind: String = "chat",
): AttachmentInfo = AttachmentInfo(
    fileId = fileId,
    kind = kind,
    name = name,
    mime = mime,
    size = size,
)

/** 可预览文本附件（默认 `.md` / text/markdown；用于阅读器测试）。 */
internal fun textAttachment(
    fileId: String = TEST_FILE_FILE_ID,
    name: String = "notes.md",
    size: Long = FAKE_DOWNLOAD_SIZE,
    mime: String = "text/markdown",
    kind: String = "chat",
): AttachmentInfo = AttachmentInfo(
    fileId = fileId,
    kind = kind,
    name = name,
    mime = mime,
    size = size,
)

/** 记录型平台 helper：不触碰 MediaStore/FileProvider/Intent；返回预设结果。 */
internal class FakeAttachmentExporter : AttachmentExporter {
    data class SaveCall(
        val sourcePath: String,
        val suggestedName: String,
        val mime: String,
        val treeUri: String?,
    )
    data class FileCall(val path: String, val mime: String, val displayName: String)

    var saveResult: AttachmentSaveResult = AttachmentSaveResult.SAVED
    /** 非空时本次 save 先挂起等待；用于验证保存中防重复提交。 */
    var saveGate: CompletableDeferred<Unit>? = null
    var openResult: Boolean = true
    var shareResult: Boolean = true

    val saveCalls: MutableList<SaveCall> = mutableListOf()
    val openCalls: MutableList<FileCall> = mutableListOf()
    val shareCalls: MutableList<FileCall> = mutableListOf()
    /** 记录实际执行平台调用的线程名（AND-05：不能是调用 onShare/onFileAction 的主线程）。 */
    val openThreads: MutableList<String> = mutableListOf()
    val shareThreads: MutableList<String> = mutableListOf()

    override suspend fun saveAttachment(
        sourcePath: String,
        suggestedName: String,
        mime: String,
        treeUri: String?,
    ): AttachmentSaveResult {
        saveCalls += SaveCall(sourcePath, suggestedName, mime, treeUri)
        saveGate?.let { gate ->
            saveGate = null
            gate.await()
        }
        return saveResult
    }

    override fun openExternally(path: String, mime: String, displayName: String): Boolean {
        openThreads += Thread.currentThread().name
        openCalls += FileCall(path, mime, displayName)
        return openResult
    }

    override fun share(path: String, mime: String, displayName: String): Boolean {
        shareThreads += Thread.currentThread().name
        shareCalls += FileCall(path, mime, displayName)
        return shareResult
    }
}

/** 等待附件状态满足条件（gate 挂起后 `complete` 在 Unconfined 下可能延后执行，用 first 等收敛）。 */
internal suspend fun awaitAttachmentState(
    viewModel: AttachmentViewModel,
    timeoutMs: Long = 3_000L,
    predicate: (AttachmentUiState) -> Boolean,
): AttachmentUiState = withTimeout(timeoutMs) {
    viewModel.state.first(predicate)
}
