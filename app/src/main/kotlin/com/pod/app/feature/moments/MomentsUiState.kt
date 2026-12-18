package com.pod.app.feature.moments

import com.pod.app.R
import com.pod.app.bridge.Moment
import com.pod.app.bridge.PodCoreLimits
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText

/**
 * 动态编辑器状态。
 *
 * @property momentId `null` 表示发布新动态；非空表示编辑已有动态（`momentId` 不变）。
 * @property text 纯文本正文（1.0 不接富文本），上限 [MomentsInputRules.MAX_TEXT_CHARS]。
 * @property saving 提交中（按钮禁用，避免重复提交）。
 * @property error 最近一次提交失败的文案（已按 CoreFailure.code 映射为本地资源文案）。
 */
data class MomentEditorState(
    val momentId: String? = null,
    val text: String = "",
    val saving: Boolean = false,
    val error: UiMessage? = null,
) {
    val isCreate: Boolean get() = momentId == null

    val isTextTooLong: Boolean get() = text.length > MomentsInputRules.MAX_TEXT_CHARS
}

/** 动态正文的本地校验规则（与 pod-core 实现对齐）。 */
object MomentsInputRules {
    const val MAX_TEXT_CHARS: Int = PodCoreLimits.MAX_MOMENT_TEXT_CHARS

    /** 返回第一条错误文案（资源见 `strings_moments.xml`）；`null` 表示通过。 */
    fun validate(raw: String): UiMessage? = when {
        raw.trim().isEmpty() -> uiText(R.string.moments_validation_text_empty)
        raw.length > MAX_TEXT_CHARS ->
            uiText(R.string.moments_validation_text_too_long, MAX_TEXT_CHARS)
        else -> null
    }
}

/**
 * 动态页 UiState。
 *
 * 分页：首屏 `moments(limit, cursor = null)`，之后用上一页返回的**不透明** cursor 继续；
 * `hasMore == false` 停止加载。刷新失败时保留旧列表并给 [banner]；首屏失败给 [loadError]。
 *
 * @property loading 首屏/空列表下的加载中（展示整页进度）。
 * @property refreshing 下拉/按钮刷新（保留旧列表）。
 * @property loadingMore 加载下一页中（列表尾部进度）。
 * @property deleteCandidate 非空时展示删除二次确认弹窗。
 */
data class MomentsUiState(
    val items: List<Moment> = emptyList(),
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val loadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val loadError: UiMessage? = null,
    val loadErrorRetryable: Boolean = false,
    val editor: MomentEditorState? = null,
    val deleteCandidate: Moment? = null,
    val deleting: Boolean = false,
    val banner: UiMessage? = null,
) {
    val isEmpty: Boolean get() = !loading && loadError == null && items.isEmpty()

    val isBusy: Boolean get() = loading || refreshing || loadingMore
}
