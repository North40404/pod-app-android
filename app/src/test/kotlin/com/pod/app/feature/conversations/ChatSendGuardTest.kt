package com.pod.app.feature.conversations

import com.pod.app.bridge.MessageState
import com.pod.app.bridge.awaitUntil
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** task-59：发送键 always clickable 后，空文本点击必须走 ChatViewModel.send 守卫且不改 state。 */
class ChatSendGuardTest {

    @Test
    fun emptyDraftClickIsNoopAndDoesNotCreatePendingRow() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            awaitUntil(description = "chat content") { viewModel.state.value.phase == ChatPhase.CONTENT }
            val before = viewModel.state.value
            assertEquals(0, before.messages.count { it.state == MessageState.PENDING })

            assertNull(viewModel.send(""))
            assertNull(viewModel.send("   "))
            val after = viewModel.state.value
            assertEquals(before.messages, after.messages, "空文本点击不产生 PENDING/不改消息")
            assertEquals(before.pendingAttachments, after.pendingAttachments)
            assertEquals(before.attachmentGate, after.attachmentGate)
            assertEquals(before.phase, after.phase)
            assertEquals(before.error, after.error)
            assertTrue(after.messages.none { it.state == MessageState.PENDING })
            assertTrue(client.attachmentSendWithAttachmentsCalls.isEmpty())

            // 守卫只拦无效点击，不把发送键永久封死：随后有文本仍可正常发送。
            val sent = assertNotNull(viewModel.send("hello again"))
            awaitUntil(description = "valid text still sends") {
                viewModel.state.value.messages.any { it.clientMsgId == sent && it.state == MessageState.SYNCED }
            }
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun readOnlyClickStillReturnsNullWithoutStateChange() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            client.deleteAgent("a1")
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            assertTrue(viewModel.state.value.readOnly)
            val before = viewModel.state.value
            assertNull(viewModel.send(""))
            assertNull(viewModel.send("readonly click"))
            val after = viewModel.state.value
            assertEquals(before.messages, after.messages)
            assertEquals(before.readOnly, after.readOnly)
            assertTrue(after.messages.none { it.state == MessageState.PENDING })
        } finally {
            scope.cancel()
            client.stop()
        }
    }
}
