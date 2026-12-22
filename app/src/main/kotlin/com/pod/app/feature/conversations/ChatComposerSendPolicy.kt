package com.pod.app.feature.conversations

import com.pod.app.feature.attachments.outgoing.AttachmentSendGate

/**
 * 聊天发送键 UI 策略（task-59，与 Windows task-58 对齐）。
 *
 * - 发送 Button **始终 enabled**（默认 Material Primary 主色，无 disabled 外观）；
 * - 点击/IME/硬件 Enter **总是** 调 [onSend] → ChatViewModel.send 统一守卫：
 *   readOnly / gate 未 open / 空文本且无附件 / ready 快照不齐 都 return null（不改 state、不插 PENDING）；
 * - 合法发送（有文本或全部附件 Ready 且 gate open）后仍与既有行为一样重新请求输入框焦点；
 *   空文本/未 Ready 点击不请求焦点（避免额外改变键盘）。
 */
internal data class ChatComposerSendUiState(
    val buttonEnabled: Boolean,
    val dispatchOnClick: Boolean,
    val requestFocusAfterValidSend: Boolean,
)

internal fun chatComposerSendUiState(
    draft: String,
    attachmentGate: AttachmentSendGate,
    hasReadyAttachments: Boolean,
): ChatComposerSendUiState {
    val canSendNow = (draft.isNotBlank() || hasReadyAttachments) && attachmentGate.isOpen
    return ChatComposerSendUiState(
        // 不使用 canSendNow 作为 enabled：发送键不出现禁用态；安全性由 ChatViewModel.send。
        buttonEnabled = true,
        dispatchOnClick = true,
        requestFocusAfterValidSend = canSendNow,
    )
}
