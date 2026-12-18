package com.pod.app.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.runBlocking

class FakePodCoreClientPagingTest {

    @Test
    fun latestPageAndBeforeSeqPagingFollowCoreSemantics() = runBlocking {
        val client = FakePodCoreClient()
        client.start()

        val latest = client.messagesLatest("c1", limit = 20)
        assertEquals(20, latest.messages.size)
        assertEquals((26L..45L).toList(), latest.messages.map { it.seq })
        assertEquals(26L, latest.headSeq)
        assertEquals(45L, latest.tailSeq)
        assertEquals(45L, latest.lastSeq)
        assertTrue(latest.hasMore, "45 条历史、一页 20 条，应该还能继续上滑")

        val head = assertNotNull(latest.headSeq)
        val earlier = client.messagesBefore("c1", beforeSeq = head, limit = 20)
        assertEquals((6L..25L).toList(), earlier.messages.map { it.seq })
        assertEquals(6L, earlier.headSeq)
        assertTrue(earlier.hasMore, "6..25 之前还有 1..5")

        val oldest = client.messagesBefore("c1", beforeSeq = 6L, limit = 20)
        assertEquals((1L..5L).toList(), oldest.messages.map { it.seq })
        assertFalse(oldest.hasMore, "已到本地最早一页")
        assertEquals(45L, oldest.lastSeq)

        client.stop()
    }

    @Test
    fun invalidPagingArgumentsMapToProtocolFailure() = runBlocking {
        val client = FakePodCoreClient()
        client.start()

        try {
            client.messagesLatest("c1", limit = 0)
            fail("limit=0 应该抛 CoreException")
        } catch (error: CoreException) {
            val failure = error.failure
            assertTrue(failure is CoreFailure.Protocol)
            assertEquals(CoreErrorCodes.INVALID_LIMIT, failure.code)
            assertEquals(400, failure.status)
            assertFalse(failure.retryable)
        }

        try {
            client.messagesBefore("c1", beforeSeq = 0L, limit = 20)
            fail("beforeSeq=0 应该抛 CoreException")
        } catch (error: CoreException) {
            assertEquals(CoreErrorCodes.INVALID_REQUEST, error.failure.code)
            assertEquals(400, error.failure.status)
        }

        client.stop()
    }
}
