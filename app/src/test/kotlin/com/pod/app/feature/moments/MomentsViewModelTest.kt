package com.pod.app.feature.moments

import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.MomentAuthorKind
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.resolveForTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * 动态 ViewModel 的 JVM 单测：首屏/分页、发布/编辑/删除、本地校验与错误映射。
 *
 * 用 [FakePodCoreClient]（`commandDelayMs = 0`）+ 注入 `Unconfined` Scope，
 * 不依赖 `kotlinx-coroutines-test`。
 */
class MomentsViewModelTest {

    private lateinit var core: FakePodCoreClient
    private lateinit var scope: CoroutineScope

    @BeforeTest
    fun setUp() {
        core = FakePodCoreClient()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() = runBlocking {
        scope.cancel()
        core.stop()
    }

    @Test
    fun `首屏加载后发布编辑删除动态`() = runBlocking {
        core.start()
        val viewModel = MomentsViewModel(core, scope)

        var state = viewModel.uiState.awaitWhere { !it.loading }
        assertEquals(listOf("mo1", "mo2"), state.items.map { it.momentId })
        assertFalse(state.hasMore)

        // 超长正文：本地拦截（不超过 4000）。
        viewModel.openEditor()
        viewModel.updateEditorText("字".repeat(MomentsInputRules.MAX_TEXT_CHARS + 1))
        viewModel.saveEditor()
        assertEquals(
            "正文最多 ${MomentsInputRules.MAX_TEXT_CHARS} 个字符",
            viewModel.uiState.value.editor?.error?.resolveForTest(),
        )

        // 空正文：本地拦截，不调用 createMoment。
        viewModel.updateEditorText("   ")
        viewModel.saveEditor()
        assertEquals(
            "正文不能为空",
            viewModel.uiState.value.editor?.error?.resolveForTest(),
        )
        assertEquals(2, core.moments().items.size)

        // 发布：createMoment + 事件合并后列表恰好 3 条，不重复。
        viewModel.updateEditorText("新的动态")
        viewModel.saveEditor()
        state = viewModel.uiState.awaitWhere { it.editor == null && it.items.any { m -> m.text == "新的动态" } }
        assertEquals(3, state.items.size)
        val created = state.items.single { it.text == "新的动态" }
        assertEquals(MomentAuthorKind.ACCOUNT, created.author.kind)

        // 编辑：updateMoment 保持 momentId 不变、列表不新增行。
        viewModel.openEditor(created)
        viewModel.updateEditorText("已编辑的动态")
        viewModel.saveEditor()
        state = viewModel.uiState.awaitWhere { it.items.any { m -> m.text == "已编辑的动态" } }
        assertEquals(3, state.items.size)
        assertEquals(
            "已编辑的动态",
            state.items.single { it.momentId == created.momentId }.text,
        )

        // 删除：先弹二次确认，确认后删除并移除列表行。
        val edited = state.items.single { it.momentId == created.momentId }
        viewModel.requestDelete(edited)
        assertNotNull(viewModel.uiState.value.deleteCandidate)
        assertEquals(created.momentId, viewModel.uiState.value.deleteCandidate?.momentId)
        viewModel.confirmDelete()
        state = viewModel.uiState.awaitWhere {
            it.deleteCandidate == null && it.items.none { m -> m.momentId == created.momentId }
        }
        assertEquals(2, state.items.size)
        assertEquals(2, core.moments().items.size)
    }

    @Test
    fun `分页按 cursor 追加并在 hasMore 为 false 时停止`() = runBlocking {
        core.start()
        repeat(21) { index -> core.createMoment("历史动态 $index") }

        val viewModel = MomentsViewModel(core, scope, pageSize = 5)
        var state = viewModel.uiState.awaitWhere { !it.loading }
        assertEquals(5, state.items.size)
        assertTrue(state.hasMore)

        var pages = 1
        while (viewModel.uiState.value.hasMore) {
            val before = viewModel.uiState.value.items.size
            viewModel.loadMore()
            state = viewModel.uiState.awaitWhere { !it.loadingMore && it.items.size > before }
            pages += 1
            assertTrue(pages <= 6, "分页应在有限次数内结束，实际已翻 $pages 页")
        }

        assertEquals(23, state.items.size, "2 条种子 + 21 条新建应全部加载")
        assertEquals(23, state.items.distinctBy { it.momentId }.size, "分页不得产生重复行")
        assertFalse(state.hasMore)

        // hasMore=false 后再点加载更多：不再请求、列表不变。
        viewModel.loadMore()
        assertEquals(23, viewModel.uiState.value.items.size)
    }

    @Test
    fun `首屏失败展示中文错误并可重试恢复`() = runBlocking {
        // core 未 start：moments() 抛 CoreFailure.NotReady。
        val viewModel = MomentsViewModel(core, scope)

        val failed = viewModel.uiState.awaitWhere { it.loadError != null }
        val loadErrorText = failed.loadError?.resolveForTest().orEmpty()
        assertTrue(
            loadErrorText.contains("服务尚未就绪"),
            "错误应按 CoreFailure.code 映射中文，实际：$loadErrorText",
        )
        assertTrue(failed.loadErrorRetryable, "NotReady 应可重试")
        assertTrue(failed.items.isEmpty())

        core.start()
        viewModel.refresh()
        val recovered = viewModel.uiState.awaitWhere { it.loadError == null && it.items.isNotEmpty() }
        assertEquals(2, recovered.items.size)
    }

    @Test
    fun `错误映射与正文校验文案从资源解析`() {
        // 已知错误码走对应资源文案（保留按 code / TransportKind 分支）。
        assertEquals(
            "服务尚未就绪，请稍后重试",
            CoreFailure.NotReady("not_started").toMomentsMessage()?.resolveForTest(),
        )
        assertEquals(
            "正文超过 ${MomentsInputRules.MAX_TEXT_CHARS} 个字符上限",
            CoreFailure.Protocol(
                code = CoreErrorCodes.TEXT_TOO_LONG,
                httpStatus = 400,
                serverMessage = "server text",
                retryable = false,
            ).toMomentsMessage()?.resolveForTest(),
        )
        assertEquals(
            "分页游标已失效，请刷新后重试",
            CoreFailure.Protocol(
                code = CoreErrorCodes.INVALID_CURSOR,
                httpStatus = 400,
                serverMessage = "server text",
                retryable = false,
            ).toMomentsMessage()?.resolveForTest(),
        )
        assertEquals(
            "网络请求超时，请稍后重试",
            CoreFailure.Transport(
                kind = TransportKind.TIMEOUT,
                detail = "timeout",
                retryable = true,
            ).toMomentsMessage()?.resolveForTest(),
        )
        // 未知错误码：默认文案 + 机读 code（位置参数）。
        assertEquals(
            "操作失败，请稍后重试（some_new_code）",
            CoreFailure.Protocol(
                code = "some_new_code",
                httpStatus = 500,
                serverMessage = "server text",
                retryable = false,
            ).toMomentsMessage()?.resolveForTest(),
        )
        // 取消静默。
        assertNull(CoreFailure.Cancelled.toMomentsMessage())

        // 正文本地校验从资源解析：空 / 超长。
        assertEquals("正文不能为空", MomentsInputRules.validate("   ")?.resolveForTest())
        assertEquals(
            "正文最多 ${MomentsInputRules.MAX_TEXT_CHARS} 个字符",
            MomentsInputRules.validate("字".repeat(MomentsInputRules.MAX_TEXT_CHARS + 1))
                ?.resolveForTest(),
        )
        assertNull(MomentsInputRules.validate("新的动态"))
    }
}

/** 等待 UiState 满足条件（2s 超时；`Unconfined` 下通常已同步就绪）。 */
private suspend fun <T> StateFlow<T>.awaitWhere(predicate: (T) -> Boolean): T =
    withTimeout(2_000) { first(predicate) }
