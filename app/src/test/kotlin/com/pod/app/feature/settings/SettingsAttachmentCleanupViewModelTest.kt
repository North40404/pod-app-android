package com.pod.app.feature.settings

import com.pod.app.bridge.AttachmentCleanupBucket
import com.pod.app.bridge.AttachmentCleanupPreview
import com.pod.app.bridge.AttachmentCleanupResult
import com.pod.app.bridge.AttachmentCleanupScope
import com.pod.app.bridge.AttachmentUsage
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.TransportKind
import com.pod.app.bridge.awaitUntil
import com.pod.app.ui.text.resolveForTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

private val QUOTA = 1_073_741_824L

private fun cleanupPreview(
    olderCount: Long,
    olderBytes: Long,
    withinCount: Long,
    withinBytes: Long,
    allCount: Long,
    allBytes: Long,
    usage: AttachmentUsage,
): AttachmentCleanupPreview = AttachmentCleanupPreview(
    cutoffAt = 1_797_000_000_000L,
    buckets = listOf(
        AttachmentCleanupBucket("older_than_7d", olderCount, olderBytes),
        AttachmentCleanupBucket("within_7d", withinCount, withinBytes),
        AttachmentCleanupBucket("all", allCount, allBytes),
    ),
    usage = usage,
)

/** task-64 设置→服务器附件清理：preview/下拉/二次确认/防双击/success usage/失败重试/取消。 */
class SettingsAttachmentCleanupViewModelTest {

    private class Harness {
        val core = FakePodCoreClient()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val client = CleanupFlowClient(core)
        lateinit var viewModel: SettingsViewModel

        suspend fun start(initialUsage: AttachmentUsage = AttachmentUsage(9_000L, QUOTA, 4L)) {
            core.attachmentUsageForTest = initialUsage
            core.start()
            viewModel = SettingsViewModel(client, scope)
            awaitUntil(description = "settings session ready") {
                viewModel.uiState.value.account != null
            }
        }

        fun close() {
            scope.cancel()
            runBlocking { runCatching { core.stop() } }
        }
    }

    @Test
    fun previewDefaultsToOlderThan7dAndScopeSwitchUsesBucketsWithoutRefetchOrDateMath() = runBlocking {
        val h = Harness()
        h.start()
        try {
            val usage = AttachmentUsage(15_000L, QUOTA, 7L)
            h.core.attachmentCleanupPreviewForTest = cleanupPreview(2, 12_345, 1, 678, 3, 13_023, usage)
            h.viewModel.openAttachmentCleanupDialog()
            awaitUntil(description = "preview loaded") {
                h.viewModel.uiState.value.attachmentCleanupDialog?.let { it.preview != null && !it.loading } == true
            }
            var dialog = assertNotNull(h.viewModel.uiState.value.attachmentCleanupDialog)
            assertEquals(AttachmentCleanupScope.OLDER_THAN_7D, dialog.scope, "default 7 天外")
            assertEquals(2L, dialog.selectedFileCount)
            assertEquals(12_345L, dialog.selectedBytes)
            assertTrue(dialog.canRequestCleanup)
            assertTrue(dialog.preview?.cutoffAt == 1_797_000_000_000L, "cutoff 原样来自 server，不本地算日期")
            // preview 的 usage 校准卡片；usage 可大于 all bucket（含 pending），不做相等假设。
            assertEquals(usage, h.viewModel.uiState.value.attachmentUsage)
            assertEquals(1, h.client.previewCalls)

            h.viewModel.selectAttachmentCleanupScope(AttachmentCleanupScope.WITHIN_7D)
            dialog = assertNotNull(h.viewModel.uiState.value.attachmentCleanupDialog)
            assertEquals(1L, dialog.selectedFileCount)
            assertEquals(678L, dialog.selectedBytes)
            h.viewModel.selectAttachmentCleanupScope(AttachmentCleanupScope.ALL)
            dialog = assertNotNull(h.viewModel.uiState.value.attachmentCleanupDialog)
            assertEquals(3L, dialog.selectedFileCount)
            assertEquals(13_023L, dialog.selectedBytes)
            h.viewModel.selectAttachmentCleanupScope(AttachmentCleanupScope.OLDER_THAN_7D)
            dialog = assertNotNull(h.viewModel.uiState.value.attachmentCleanupDialog)
            assertEquals(2L, dialog.selectedFileCount)
            assertEquals(1, h.client.previewCalls, "scope 切换不发新 preview")
            assertTrue(h.client.cleanupCalls.isEmpty(), "scope 切换不自动清理")

            h.viewModel.dismissAttachmentCleanupDialog()
            assertNull(h.viewModel.uiState.value.attachmentCleanupDialog)
            assertTrue(h.client.cleanupCalls.isEmpty())
            assertEquals(usage, h.viewModel.uiState.value.attachmentUsage)
        } finally {
            h.close()
        }
    }

    @Test
    fun previewShowsLoadingThenErrorAndRetrySucceeds() = runBlocking {
        val h = Harness()
        h.start()
        try {
            val gate = CompletableDeferred<Unit>()
            h.client.previewGate = gate
            h.viewModel.openAttachmentCleanupDialog()
            awaitUntil(description = "preview loading") {
                h.viewModel.uiState.value.attachmentCleanupDialog?.loading == true
            }
            var dialog = assertNotNull(h.viewModel.uiState.value.attachmentCleanupDialog)
            assertTrue(dialog.loading)
            assertNull(dialog.preview)
            assertEquals(1, h.client.previewCalls)

            gate.complete(Unit)
            h.client.previewGate = null
            awaitUntil(description = "preview loaded") {
                h.viewModel.uiState.value.attachmentCleanupDialog?.preview != null
            }
            h.viewModel.dismissAttachmentCleanupDialog()

            h.client.previewFailure = CoreFailure.Transport(TransportKind.CONNECT, "offline", retryable = true)
            h.viewModel.openAttachmentCleanupDialog()
            awaitUntil(description = "preview error") {
                h.viewModel.uiState.value.attachmentCleanupDialog?.let { it.error != null && !it.loading } == true
            }
            dialog = assertNotNull(h.viewModel.uiState.value.attachmentCleanupDialog)
            assertNull(dialog.preview)
            assertNotNull(dialog.error)
            assertFalse(dialog.canRequestCleanup)
            h.client.previewFailure = null

            h.viewModel.retryAttachmentCleanupPreview()
            awaitUntil(description = "preview retry success") {
                h.viewModel.uiState.value.attachmentCleanupDialog?.let { it.preview != null && !it.loading && it.error == null } == true
            }
            dialog = assertNotNull(h.viewModel.uiState.value.attachmentCleanupDialog)
            assertNotNull(dialog.preview)
            assertNull(dialog.error)
            assertEquals(3, h.client.previewCalls)
        } finally {
            h.close()
        }
    }

    @Test
    fun zeroCountDisablesPrimaryAndScopeWithCountEnablesIt() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.core.attachmentCleanupPreviewForTest = cleanupPreview(
                0, 0, 1, 10, 1, 10,
                AttachmentUsage(10L, QUOTA, 1L),
            )
            h.viewModel.openAttachmentCleanupDialog()
            awaitUntil(description = "preview loaded") { h.viewModel.uiState.value.attachmentCleanupDialog?.preview != null }
            var dialog = assertNotNull(h.viewModel.uiState.value.attachmentCleanupDialog)
            assertFalse(dialog.canRequestCleanup, "older_than_7d count=0 → 主按钮禁用")
            h.viewModel.requestAttachmentCleanupConfirm()
            assertFalse(h.viewModel.uiState.value.attachmentCleanupDialog!!.confirmVisible)
            assertTrue(h.client.cleanupCalls.isEmpty())

            h.viewModel.selectAttachmentCleanupScope(AttachmentCleanupScope.WITHIN_7D)
            dialog = assertNotNull(h.viewModel.uiState.value.attachmentCleanupDialog)
            assertEquals(1L, dialog.selectedFileCount)
            assertTrue(dialog.canRequestCleanup)
            h.viewModel.requestAttachmentCleanupConfirm()
            assertTrue(h.viewModel.uiState.value.attachmentCleanupDialog!!.confirmVisible)
            assertTrue(h.client.cleanupCalls.isEmpty(), "打开二次确认本身不提交")
        } finally {
            h.close()
        }
    }

    @Test
    fun cancelConfirmAndDialogHaveNoCleanupSideEffect() = runBlocking {
        val h = Harness()
        h.start()
        try {
            h.core.attachmentCleanupPreviewForTest = cleanupPreview(
                2, 12_345, 1, 678, 3, 13_023,
                AttachmentUsage(15_000L, QUOTA, 7L),
            )
            h.viewModel.openAttachmentCleanupDialog()
            awaitUntil(description = "preview loaded") { h.viewModel.uiState.value.attachmentCleanupDialog?.preview != null }
            var state = h.viewModel.uiState.value
            val usageAfterPreview = state.attachmentUsage
            val noticeBefore = state.notice
            val preview = state.attachmentCleanupDialog!!.preview
            h.viewModel.requestAttachmentCleanupConfirm()
            assertTrue(h.viewModel.uiState.value.attachmentCleanupDialog!!.confirmVisible)
            h.viewModel.dismissAttachmentCleanupConfirm()
            assertFalse(h.viewModel.uiState.value.attachmentCleanupDialog!!.confirmVisible)
            assertEquals(AttachmentCleanupScope.OLDER_THAN_7D, h.viewModel.uiState.value.attachmentCleanupDialog!!.scope)
            assertEquals(preview, h.viewModel.uiState.value.attachmentCleanupDialog!!.preview)
            h.viewModel.dismissAttachmentCleanupDialog()
            assertNull(h.viewModel.uiState.value.attachmentCleanupDialog)
            assertTrue(h.client.cleanupCalls.isEmpty(), "取消/关闭不得提交 cleanup")
            state = h.viewModel.uiState.value
            assertEquals(noticeBefore, state.notice)
            assertEquals(usageAfterPreview, state.attachmentUsage)
        } finally {
            h.close()
        }
    }

    @Test
    fun confirmPreventsDoubleSubmitAndSuccessUsesResponseRemovedValuesAndUsage() = runBlocking {
        val h = Harness()
        h.start()
        try {
            val resultUsage = AttachmentUsage(usedBytes = 678L, quotaBytes = QUOTA, fileCount = 1L)
            h.core.attachmentCleanupPreviewForTest = cleanupPreview(
                3, 1_000, 0, 0, 3, 1_000,
                AttachmentUsage(1_000L, QUOTA, 3L),
            )
            h.core.attachmentCleanupResultForTest = AttachmentCleanupResult(
                scope = "older_than_7d",
                removedFiles = 2L,
                removedBytes = 2_048L,
                usage = resultUsage,
            )
            h.viewModel.openAttachmentCleanupDialog()
            awaitUntil(description = "preview loaded") { h.viewModel.uiState.value.attachmentCleanupDialog?.preview != null }
            h.viewModel.requestAttachmentCleanupConfirm()
            assertEquals(3L, h.viewModel.uiState.value.attachmentCleanupDialog!!.selectedFileCount)
            val gate = CompletableDeferred<Unit>()
            h.client.cleanupGate = gate
            h.viewModel.confirmAttachmentCleanup()
            awaitUntil(description = "cleaning state") { h.viewModel.uiState.value.attachmentCleanupDialog?.cleaning == true }
            assertEquals(listOf("older_than_7d"), h.client.cleanupCalls.toList())

            // 提交中再次确认/重试/关闭/取消二次确认都被 VM 忽略（防双击）。
            h.viewModel.confirmAttachmentCleanup()
            h.viewModel.retryAttachmentCleanup()
            h.viewModel.dismissAttachmentCleanupDialog()
            h.viewModel.dismissAttachmentCleanupConfirm()
            assertEquals(1, h.client.cleanupCalls.size)
            assertNotNull(h.viewModel.uiState.value.attachmentCleanupDialog)
            assertTrue(h.viewModel.uiState.value.attachmentCleanupDialog!!.confirmVisible)

            gate.complete(Unit)
            h.client.cleanupGate = null
            awaitUntil(description = "cleanup success closes dialog") {
                h.viewModel.uiState.value.attachmentCleanupDialog == null &&
                    h.viewModel.uiState.value.notice != null
            }
            val state = h.viewModel.uiState.value
            assertEquals("已清理 2 个附件，释放 2.0 KB", state.notice?.resolveForTest(), "success 用响应 removed 值")
            assertEquals(resultUsage, state.attachmentUsage, "usage 用响应 usage 更新")
            assertNull(state.attachmentUsageError)
            assertTrue(h.client.cleanupCalls == listOf("older_than_7d"))
        } finally {
            h.close()
        }
    }

    @Test
    fun cleanupFailureShowsErrorInDialogAndRetrySucceeds() = runBlocking {
        val h = Harness()
        h.start()
        try {
            val resultUsage = AttachmentUsage(usedBytes = 678L, quotaBytes = QUOTA, fileCount = 1L)
            h.core.attachmentCleanupPreviewForTest = cleanupPreview(
                2, 12_345, 1, 678, 3, 13_023,
                AttachmentUsage(15_000L, QUOTA, 7L),
            )
            h.core.attachmentCleanupResultForTest = AttachmentCleanupResult(
                scope = "older_than_7d",
                removedFiles = 2L,
                removedBytes = 12_345L,
                usage = resultUsage,
            )
            h.client.cleanupFailure = CoreFailure.Transport(TransportKind.HTTP, "server down", retryable = true)
            h.viewModel.openAttachmentCleanupDialog()
            awaitUntil(description = "preview loaded") { h.viewModel.uiState.value.attachmentCleanupDialog?.preview != null }
            h.viewModel.requestAttachmentCleanupConfirm()
            h.viewModel.confirmAttachmentCleanup()
            awaitUntil(description = "cleanup failure surfaced") {
                h.viewModel.uiState.value.attachmentCleanupDialog?.let { it.error != null && !it.cleaning && !it.confirmVisible } == true
            }
            var dialog = assertNotNull(h.viewModel.uiState.value.attachmentCleanupDialog)
            assertNotNull(dialog.error, "失败必须显示在弹窗内")
            assertEquals(AttachmentCleanupScope.OLDER_THAN_7D, dialog.scope)
            assertNotNull(dialog.preview, "失败保留 preview 供重试")
            assertEquals(2L, dialog.selectedFileCount)
            assertNull(h.viewModel.uiState.value.notice)
            assertEquals(listOf("older_than_7d"), h.client.cleanupCalls.toList())

            h.client.cleanupFailure = null
            h.viewModel.retryAttachmentCleanup()
            awaitUntil(description = "retry success") {
                h.viewModel.uiState.value.attachmentCleanupDialog == null && h.viewModel.uiState.value.notice != null
            }
            assertEquals(2, h.client.cleanupCalls.size)
            assertEquals("已清理 2 个附件，释放 12.1 KB", h.viewModel.uiState.value.notice?.resolveForTest())
            assertEquals(resultUsage, h.viewModel.uiState.value.attachmentUsage)
        } finally {
            h.close()
        }
    }

    @Test
    fun usageReadFailureShowsErrorAndRetryLoadsUsage() = runBlocking {
        val h = Harness()
        h.core.failNextAttachmentUsageRefresh = CoreFailure.Transport(TransportKind.CONNECT, "offline", retryable = true)
        h.core.start()
        val usage = AttachmentUsage(usedBytes = 5_000L, quotaBytes = QUOTA, fileCount = 2L)
        h.core.attachmentUsageForTest = usage
        h.viewModel = SettingsViewModel(h.client, h.scope)
        try {
            awaitUntil(description = "usage error") {
                val state = h.viewModel.uiState.value
                state.account != null && !state.attachmentUsageLoading && state.attachmentUsageError != null
            }
            assertNull(h.viewModel.uiState.value.attachmentUsage)
            h.viewModel.refreshServerAttachmentUsage()
            awaitUntil(description = "usage retry success") {
                h.viewModel.uiState.value.attachmentUsage != null && h.viewModel.uiState.value.attachmentUsageError == null
            }
            assertEquals(usage, h.viewModel.uiState.value.attachmentUsage)
        } finally {
            h.close()
        }
    }
}

/** 可 gate/注入失败的 cleanup 高层客户端（其余读接口仍委托 Fake）。 */
private class CleanupFlowClient(private val delegate: FakePodCoreClient) : PodCoreClient by delegate {
    var previewCalls: Int = 0
        private set
    val cleanupCalls = mutableListOf<String>()
    var previewGate: CompletableDeferred<Unit>? = null
    var cleanupGate: CompletableDeferred<Unit>? = null
    var previewFailure: CoreFailure? = null
    var cleanupFailure: CoreFailure? = null

    override suspend fun attachmentCleanupPreview(): AttachmentCleanupPreview {
        previewCalls += 1
        previewGate?.await()
        previewFailure?.let { failure ->
            previewFailure = null
            throw CoreException(failure)
        }
        return delegate.attachmentCleanupPreview()
    }

    override suspend fun cleanupAttachments(scope: String): AttachmentCleanupResult {
        cleanupCalls += scope
        cleanupGate?.await()
        cleanupFailure?.let { failure ->
            cleanupFailure = null
            throw CoreException(failure)
        }
        return delegate.cleanupAttachments(scope)
    }
}
