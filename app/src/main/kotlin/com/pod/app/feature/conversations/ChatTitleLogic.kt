package com.pod.app.feature.conversations

/**
 * 聊天页顶栏标题解析（task-104）：
 * - 已有 title（列表/联系人打开时的 titleHint 预填，或 core meta 已到）→ 直接显示；
 * - 无 hint 且真实 title 尚未解析 → 中性占位 `…`，**不能把 `R.string.conversations_title`（“会话”）
 *   当作加载占位**（旧实现导致进入聊天先闪“会话”再变真名）；
 * - 真实 meta 已解析完但 title 仍为空 → 才沿用现状的 `conversations_title` 兜底。
 */
object ChatTitleLogic {
    /** 无 hint 加载期间的中性占位（非“会话”文案）。 */
    const val LOADING_PLACEHOLDER: String = "…"

    /** [fallbackTitle] 由调用方传入 `stringResource(R.string.conversations_title)`（纯逻辑可单测）。 */
    fun displayTitle(state: ChatUiState, fallbackTitle: String): String = when {
        state.title.isNotBlank() -> state.title
        state.titleResolved -> fallbackTitle
        else -> LOADING_PLACEHOLDER
    }
}
