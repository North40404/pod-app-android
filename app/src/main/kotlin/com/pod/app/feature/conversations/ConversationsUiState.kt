package com.pod.app.feature.conversations

import com.pod.app.bridge.ConversationSummary

/** 会话列表阶段（Loading / Content / Empty / Error，`docs/pod-app-android/02-UI与页面.md` §6）。 */
enum class ConversationsPhase {
    LOADING,
    CONTENT,
    EMPTY,
    ERROR,
}

/**
 * 会话列表唯一 UiState。
 *
 * @property conversations core 快照或增量更新后的行（顺序沿用 core，UI 不重排）。
 * @property refreshing 下拉刷新/手动刷新在途（用于 `PullToRefreshBox` 与刷新按钮状态）。
 * @property error 最近一次加载错误；`phase == CONTENT` 时以横幅展示，不覆盖已有内容。
 *   `UiError.message` 是资源文案（[com.pod.app.ui.text.UiMessage]），`code` / `retryable` 保留。
 */
data class ConversationsUiState(
    val phase: ConversationsPhase = ConversationsPhase.LOADING,
    val conversations: List<ConversationSummary> = emptyList(),
    val refreshing: Boolean = false,
    val error: UiError? = null,
    /** 非空时展示「发起群聊」对话框（名字 + 自己的 agent 多选，可空）。 */
    val groupCreate: GroupCreateUiState? = null,
) {
    /** 列表总未读（标题角标）。 */
    val totalUnread: Int get() = ConversationsLogic.totalUnread(conversations)
}

/** 会话页一次性事件（导航由 Route/Screen 处理，ViewModel 不持有 NavController）。 */
sealed interface ConversationsEvent {
    /**
     * 建群成功：打开 core 返回的新群聊/已有群聊 id。
     * [titleHint] 来自返回的 ConversationSummary.title（首帧预填），可为 null。
     */
    data class OpenConversation(
        val conversationId: String,
        val titleHint: String? = null,
    ) : ConversationsEvent
}
