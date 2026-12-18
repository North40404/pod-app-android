package com.pod.app.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class FakePodCoreClientSendTest {

    @Test
    fun sendAppendsOptimisticMessageThenSettles() = runBlocking {
        val client = FakePodCoreClient()
        client.start()
        val recorder = CoreEventRecorder(client)

        val sent = client.sendText("c1", "你好", clientMsgId = "cmid-send-1")

        assertEquals(MessageState.SYNCED, sent.state)
        assertEquals("cmid-send-1", sent.clientMsgId)
        assertEquals(46L, sent.seq)
        assertNotNull(sent.messageId)
        assertTrue(sent.isMine)

        val appended = recorder.events.ofType<CoreEvent.MessageAppended>()
        assertEquals(1, appended.size)
        assertEquals(MessageState.PENDING, appended.single().message.state)
        assertEquals(0L, appended.single().message.seq)
        assertEquals("cmid-send-1", appended.single().message.clientMsgId)

        val updated = recorder.events.ofType<CoreEvent.MessageUpdated>()
        assertEquals(1, updated.size)
        assertEquals(MessageState.SYNCED, updated.single().message.state)
        assertEquals(46L, updated.single().message.seq)

        assertTrue(
            recorder.events.ofType<CoreEvent.ConversationChanged>()
                .any { it.conversation.conversationId == "c1" && it.conversation.lastPreview == "你好" },
            "会话最后消息预览应随发送更新",
        )

        val page = client.messagesLatest("c1", limit = 50)
        assertEquals(1, page.messages.count { it.clientMsgId == "cmid-send-1" })

        recorder.close()
        client.stop()
    }

    @Test
    fun failedSendKeepsRowAndRetryReusesClientMsgId() = runBlocking {
        val client = FakePodCoreClient()
        client.start()
        client.failNextSend = CoreFailure.Transport(
            kind = TransportKind.CONNECT,
            detail = "fake network down",
            retryable = true,
        )

        val failure = assertFailsWith<CoreException> {
            client.sendText("c1", "会失败的消息", clientMsgId = "cmid-retry-1")
        }.failure
        assertTrue(failure is CoreFailure.Transport)
        assertEquals("transport.connect", failure.code)
        assertTrue(failure.retryable)

        val failed = client.messagesLatest("c1", limit = 50)
            .messages
            .single { it.clientMsgId == "cmid-retry-1" }
        assertEquals(MessageState.FAILED, failed.state)
        assertEquals(0L, failed.seq)
        assertEquals("会失败的消息", failed.text)

        val retried = client.retrySend("cmid-retry-1")
        assertEquals(MessageState.SYNCED, retried.state)
        assertEquals("cmid-retry-1", retried.clientMsgId)
        assertEquals(46L, retried.seq)
        assertEquals(failed.rowId, retried.rowId, "重试不能新增消息行")

        val page = client.messagesLatest("c1", limit = 50)
        assertEquals(1, page.messages.count { it.clientMsgId == "cmid-retry-1" })

        client.stop()
    }
}
