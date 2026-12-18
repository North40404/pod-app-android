package com.pod.app.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class FakePodCoreClientEventTest {

    @Test
    fun startEmitsSessionAndConnectionEvents() = runBlocking {
        val client = FakePodCoreClient()
        val recorder = CoreEventRecorder(client)

        client.start()

        assertEquals(1, recorder.events.ofType<CoreEvent.SessionStarted>().size)
        val session = recorder.events.ofType<CoreEvent.SessionStateChanged>().single()
        assertTrue(session.state is SessionState.Authenticated)
        assertTrue(
            recorder.events.ofType<CoreEvent.ConnectionChanged>()
                .any { it.phase == ConnectionPhase.ONLINE },
        )
        assertEquals(ConnectionPhase.ONLINE, client.connectionPhase.value)

        recorder.close()
        client.stop()
    }

    @Test
    fun readCursorAndIncomingMessageDriveUnreadAndEvents() = runBlocking {
        val client = FakePodCoreClient()
        val recorder = CoreEventRecorder(client)
        client.start()

        val seeded = client.conversations().single { it.conversationId == "c1" }
        assertEquals(2, seeded.unreadCount)
        assertEquals(43L, seeded.readSeq)

        recorder.clear()
        client.markRead("c1", 45L)

        val readEvent = recorder.events.ofType<CoreEvent.ReadUpdated>().last()
        assertEquals(45L, readEvent.readSeq)
        assertEquals(0, readEvent.unread)
        assertEquals(0, client.conversations().single { it.conversationId == "c1" }.unreadCount)

        recorder.clear()
        val incoming = client.simulateIncomingMessage("c1", "新消息来了")
        assertEquals(46L, incoming.seq)
        assertTrue(!incoming.isMine)

        val appended = recorder.events.ofType<CoreEvent.MessageAppended>().single()
        assertEquals(incoming.rowId, appended.message.rowId)
        assertEquals("新消息来了", appended.message.text)

        val changed = recorder.events.ofType<CoreEvent.ConversationChanged>().last()
        assertEquals(1, changed.conversation.unreadCount)
        assertEquals("新消息来了", changed.conversation.lastPreview)
        assertEquals(46L, changed.conversation.lastSeq)

        recorder.close()
        client.stop()
    }

    @Test
    fun peerTypingEventCarriesMemberAndExpiry() = runBlocking {
        val client = FakePodCoreClient()
        client.start()
        val recorder = CoreEventRecorder(client)

        client.simulatePeerTyping("c1", typing = true, durationMs = 3_000L)
        val typing = recorder.events.ofType<CoreEvent.TypingChanged>().single()
        assertEquals("c1", typing.conversationId)
        assertEquals(MemberKind.AGENT, typing.member.kind)
        assertEquals("a1", typing.member.id)
        assertTrue(typing.typing)
        assertTrue(typing.expiresAt > 0L)

        client.simulatePeerTyping("c1", typing = false, durationMs = 3_000L)
        val stopped = recorder.events.ofType<CoreEvent.TypingChanged>().last()
        assertTrue(!stopped.typing)

        recorder.close()
        client.stop()
    }
}
