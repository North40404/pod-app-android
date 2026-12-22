package com.pod.app.feature.conversations

import com.pod.app.feature.attachments.outgoing.AttachmentSendBlockReason
import com.pod.app.feature.attachments.outgoing.AttachmentSendGate
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** task-59：发送键始终 enabled/可点（无 disabled 外观）；只有合法发送才保留既有 requestFocus。 */
class ChatComposerSendPolicyTest {

    private val blockedGates = listOf(
        AttachmentSendBlockReason.WAITING_UPLOAD,
        AttachmentSendBlockReason.UPLOAD_FAILED,
        AttachmentSendBlockReason.EXPIRED,
        AttachmentSendBlockReason.NOT_READY,
    ).map { AttachmentSendGate(it) }

    @Test
    fun sendButtonIsAlwaysEnabledAndAlwaysDispatchesEvenAtEmptyDraftOrBlockedGate() {
        val cases = buildList {
            add(Triple("", AttachmentSendGate.Open, false))
            add(Triple("   ", AttachmentSendGate.Open, false))
            add(Triple("hello", AttachmentSendGate.Open, false))
            add(Triple("", AttachmentSendGate.Open, true))
            for (gate in blockedGates) {
                add(Triple("", gate, false))
                add(Triple("hello", gate, false))
                add(Triple("", gate, true))
                add(Triple("hello", gate, true))
            }
        }
        for ((draft, gate, ready) in cases) {
            val state = chatComposerSendUiState(draft, gate, ready)
            assertTrue(state.buttonEnabled, "发送键必须始终 enabled: draft='$draft' gate=${gate.blockedReason}")
            assertTrue(state.dispatchOnClick, "点击必须总走 onSend → ChatViewModel.send 守卫")
        }
    }

    @Test
    fun focusIsRequestedOnlyForValidSendableContentLikeBefore() {
        assertFalse(chatComposerSendUiState("", AttachmentSendGate.Open, false).requestFocusAfterValidSend)
        assertFalse(chatComposerSendUiState("   ", AttachmentSendGate.Open, false).requestFocusAfterValidSend)
        for (gate in blockedGates) {
            assertFalse(chatComposerSendUiState("hello", gate, false).requestFocusAfterValidSend)
            assertFalse(chatComposerSendUiState("", gate, true).requestFocusAfterValidSend)
        }
        assertTrue(chatComposerSendUiState("hello", AttachmentSendGate.Open, false).requestFocusAfterValidSend)
        assertTrue(chatComposerSendUiState("", AttachmentSendGate.Open, true).requestFocusAfterValidSend)
        assertTrue(chatComposerSendUiState("hello", AttachmentSendGate.Open, true).requestFocusAfterValidSend)
    }
}
