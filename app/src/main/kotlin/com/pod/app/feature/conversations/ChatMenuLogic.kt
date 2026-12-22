package com.pod.app.feature.conversations

import com.pod.app.R

/**
 * 聊天页 `…` 菜单按会话类型/owner/本地偏好派生（单一 UI 状态源）：
 * - DM：置顶/免打扰、隐藏会话、清空聊天记录；
 * - 群聊：群聊信息、置顶/免打扰、隐藏会话、清空聊天记录；仅 owner 追加解散群聊；
 * - PodSystem：无 pin/mute（永不置顶/未免打扰），整体不提供本菜单。
 * 标签按 pinnedAt/muted 在 UI 层切换；in-flight 由 [ChatUiState.menuActionsEnabled] 统一禁用。
 */
object ChatMenuLogic {
    fun actions(state: ChatUiState): List<ChatMenuAction> = if (state.isPodSystem) {
        emptyList()
    } else {
        buildList {
            if (state.isGroup) add(ChatMenuAction.GROUP_INFO)
            add(ChatMenuAction.PIN)
            add(ChatMenuAction.MUTE)
            add(ChatMenuAction.HIDE_CONVERSATION)
            add(ChatMenuAction.CLEAR_MESSAGES)
            if (state.isGroupOwner) add(ChatMenuAction.DISSOLVE_GROUP)
        }
    }

    /** 菜单文案资源：PIN/MUTE 按当前状态切换（置顶/取消置顶、消息免打扰/取消消息免打扰）。 */
    fun labelRes(action: ChatMenuAction, state: ChatUiState): Int = when (action) {
        ChatMenuAction.GROUP_INFO -> R.string.chat_menu_group_info
        ChatMenuAction.PIN -> if (state.pinnedAt != null) R.string.chat_menu_unpin else R.string.chat_menu_pin
        ChatMenuAction.MUTE -> if (state.muted) R.string.chat_menu_unmute else R.string.chat_menu_mute
        ChatMenuAction.HIDE_CONVERSATION -> R.string.chat_menu_hide_conversation
        ChatMenuAction.CLEAR_MESSAGES -> R.string.chat_menu_clear_messages
        ChatMenuAction.DISSOLVE_GROUP -> R.string.chat_menu_dissolve_group
    }
}
