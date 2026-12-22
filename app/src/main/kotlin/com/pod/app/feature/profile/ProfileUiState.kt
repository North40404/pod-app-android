package com.pod.app.feature.profile

import com.pod.app.bridge.AccountInfo
import com.pod.app.ui.text.UiMessage

/** 用户资料页状态；昵称/头像草稿与最近一次服务端基准 [account] 并存。 */
data class ProfileUiState(
    val account: AccountInfo? = null,
    val nicknameInput: String = "",
    val avatar: String? = null,
    val nicknameError: UiMessage? = null,
    val banner: UiMessage? = null,
    val notice: UiMessage? = null,
    val saving: Boolean = false,
) {
    val hasChanges: Boolean
        get() {
            val current = account ?: return false
            return nicknameInput.trim() != current.nickname || avatar != current.avatar
        }

    val canSave: Boolean get() = account != null && !saving && hasChanges
}
