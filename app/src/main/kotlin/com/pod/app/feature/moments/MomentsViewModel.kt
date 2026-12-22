package com.pod.app.feature.moments

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.pod.app.R
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.Moment
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.PodCoreLimits
import com.pod.app.ui.text.uiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 动态页 ViewModel：本地动态列表（分页）、发布/编辑/删除。
 *
 * 1.0 动态是本地 SQLite（core 侧），不联网、不传图；本页只做纯文本 CRUD。
 *
 * 约束：
 * - 所有 core 调用都在协程里（默认 `viewModelScope`），Compose 只读 [uiState]；
 * - 错误按 `CoreFailure.code` 映射中文文案（[toMomentsMessage]），不静默；
 * - 先订阅 `events` 再加载首屏：`MomentCreated/Updated/Deleted` 幂等合并，避免与其他入口重复行。
 *
 * @param scope 单测/预览可注入 `CoroutineScope`；生产传 `null` 使用 `viewModelScope`。
 * @param pageSize 每页条数（默认 [PodCoreLimits.MOMENT_PAGE_SIZE]，单测可注入小页验证分页）。
 */
class MomentsViewModel(
    private val podCore: PodCoreClient,
    private val scope: CoroutineScope? = null,
    private val pageSize: Int = PodCoreLimits.MOMENT_PAGE_SIZE,
) : ViewModel() {

    private val workScope: CoroutineScope get() = scope ?: viewModelScope

    private val _uiState = MutableStateFlow(MomentsUiState())
    val uiState: StateFlow<MomentsUiState> = _uiState.asStateFlow()

    /** 下一页游标（不透明字符串，原样回传；`null` 表示没有更多）。 */
    private var nextCursor: String? = null

    init {
        observeMomentEvents()
        _uiState.update { it.copy(loading = true, loadError = null) }
        fetchPage(cursor = null, replace = true)
    }

    // -----------------------------------------------------------------
    // 列表与分页
    // -----------------------------------------------------------------

    /** 刷新第一页（保留已加载列表，失败时给横幅）。 */
    fun refresh() {
        val state = _uiState.value
        if (state.isBusy) return
        if (state.items.isEmpty()) {
            _uiState.update {
                it.copy(loading = true, loadError = null, loadErrorRetryable = false, banner = null)
            }
        } else {
            _uiState.update {
                it.copy(refreshing = true, loadError = null, loadErrorRetryable = false, banner = null)
            }
        }
        fetchPage(cursor = null, replace = true)
    }

    /** 加载下一页（`hasMore == false` 时忽略）。 */
    fun loadMore() {
        val state = _uiState.value
        if (state.isBusy || !state.hasMore) return
        val cursor = nextCursor ?: return
        _uiState.update { it.copy(loadingMore = true) }
        fetchPage(cursor = cursor, replace = false)
    }

    private fun fetchPage(cursor: String?, replace: Boolean) {
        workScope.launch {
            try {
                val page = podCore.moments(limit = pageSize, cursor = cursor)
                nextCursor = page.cursor
                _uiState.update { state ->
                    val merged = if (replace) {
                        (page.items + state.items).distinctBy { it.momentId }
                    } else {
                        (state.items + page.items).distinctBy { it.momentId }
                    }
                    state.copy(
                        items = merged,
                        loading = false,
                        refreshing = false,
                        loadingMore = false,
                        hasMore = page.hasMore,
                        loadError = null,
                        loadErrorRetryable = false,
                    )
                }
            } catch (e: CoreException) {
                val message = e.failure.toMomentsMessage()
                _uiState.update { state ->
                    when {
                        message == null -> state.copy(
                            loading = false,
                            refreshing = false,
                            loadingMore = false,
                        )
                        state.items.isNotEmpty() -> state.copy(
                            loading = false,
                            refreshing = false,
                            loadingMore = false,
                            banner = message,
                        )
                        else -> state.copy(
                            loading = false,
                            refreshing = false,
                            loadingMore = false,
                            loadError = message,
                            loadErrorRetryable = e.failure.retryable,
                        )
                    }
                }
            }
        }
    }

    private fun observeMomentEvents() {
        workScope.launch {
            podCore.events.collect { event ->
                when (event) {
                    is CoreEvent.MomentCreated -> upsertMoment(event.moment)
                    is CoreEvent.MomentUpdated -> upsertMoment(event.moment)
                    is CoreEvent.MomentDeleted -> removeMoment(event.momentId)
                    // FFI19：pin/mute 偏好与动态页无关（显式 no-op）。
                    is CoreEvent.ConversationPreferenceChanged -> Unit
                    else -> Unit
                }
            }
        }
    }

    /** 按 `momentId` 合并：已存在则原位更新，不存在则插到列表头（最新在前）。 */
    private fun upsertMoment(moment: Moment) {
        _uiState.update { state ->
            val index = state.items.indexOfFirst { it.momentId == moment.momentId }
            val items = if (index >= 0) {
                state.items.toMutableList().also { it[index] = moment }
            } else {
                (listOf(moment) + state.items).distinctBy { it.momentId }
            }
            state.copy(items = items)
        }
    }

    private fun removeMoment(momentId: String) {
        _uiState.update { state ->
            state.copy(items = state.items.filterNot { it.momentId == momentId })
        }
    }

    // -----------------------------------------------------------------
    // 发布 / 编辑
    // -----------------------------------------------------------------

    /** 打开编辑器；[moment] 为 `null` 时是发布新动态。 */
    fun openEditor(moment: Moment? = null) {
        if (_uiState.value.editor != null) return
        _uiState.update {
            it.copy(
                editor = MomentEditorState(
                    momentId = moment?.momentId,
                    text = moment?.text.orEmpty(),
                ),
                banner = null,
            )
        }
    }

    fun updateEditorText(text: String) {
        _uiState.update { state ->
            val editor = state.editor ?: return@update state
            if (editor.saving) return@update state
            state.copy(editor = editor.copy(text = text, error = null))
        }
    }

    fun dismissEditor() {
        val editor = _uiState.value.editor ?: return
        if (editor.saving) return
        _uiState.update { it.copy(editor = null) }
    }

    /** 保存：先本地校验（非空、≤4000），再调用 `createMoment` / `updateMoment`。 */
    fun saveEditor() {
        val editor = _uiState.value.editor ?: return
        if (editor.saving) return
        val validationError = MomentsInputRules.validate(editor.text)
        if (validationError != null) {
            _uiState.update { state ->
                val current = state.editor ?: editor
                state.copy(editor = current.copy(error = validationError))
            }
            return
        }
        val text = editor.text.trim()
        _uiState.update { it.copy(editor = editor.copy(saving = true, error = null)) }
        workScope.launch {
            try {
                val saved = if (editor.momentId == null) {
                    podCore.createMoment(text)
                } else {
                    podCore.updateMoment(momentId = editor.momentId, text = text)
                }
                upsertMoment(saved)
                _uiState.update { it.copy(editor = null) }
            } catch (e: CoreException) {
                val message = e.failure.toMomentsMessage()
                    ?: uiText(R.string.moments_error_cancelled)
                _uiState.update { state ->
                    val current = state.editor ?: return@update state
                    state.copy(editor = current.copy(saving = false, error = message))
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // 删除（二次确认）
    // -----------------------------------------------------------------

    fun requestDelete(moment: Moment) {
        if (_uiState.value.deleting) return
        _uiState.update { it.copy(deleteCandidate = moment, banner = null) }
    }

    fun dismissDelete() {
        if (_uiState.value.deleting) return
        _uiState.update { it.copy(deleteCandidate = null) }
    }

    fun confirmDelete() {
        val moment = _uiState.value.deleteCandidate ?: return
        if (_uiState.value.deleting) return
        _uiState.update { it.copy(deleting = true) }
        workScope.launch {
            try {
                podCore.deleteMoment(moment.momentId)
                removeMoment(moment.momentId)
                _uiState.update { it.copy(deleteCandidate = null, deleting = false) }
            } catch (e: CoreException) {
                val message = e.failure.toMomentsMessage()
                _uiState.update {
                    it.copy(deleteCandidate = null, deleting = false, banner = message)
                }
            }
        }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(banner = null) }
    }

    companion object {
        /** 供 `viewModel(factory = ...)` 使用；只接收调用方注入的 `AppContainer.podCore`。 */
        fun factory(podCore: PodCoreClient): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(MomentsViewModel::class.java)) {
                        "Unknown ViewModel class: ${modelClass.name}"
                    }
                    return MomentsViewModel(podCore) as T
                }
            }
    }
}
