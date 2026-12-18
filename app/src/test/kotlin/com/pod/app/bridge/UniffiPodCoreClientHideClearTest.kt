package com.pod.app.bridge

import com.pod.core.FfiException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** UniffiPodCoreClient 对 interface 8 新方法的转发/计数映射（JVM FakeFfiGateway 边界）。 */
class UniffiPodCoreClientHideClearTest {

    @Test
    fun forwardsHiddenConversationAndClearCallsAndMapsCounts() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.conversationsIncludingHiddenResult = listOf(
                conversationSummary(conversationId = "c-hidden", lastSeq = 12L, readSeq = 9L),
            )

            val includingHidden = h.client.conversationsIncludingHidden(77)
            assertEquals("c-hidden", includingHidden.single().conversationId)
            assertEquals(12L, includingHidden.single().lastSeq)
            assertEquals(9L, includingHidden.single().readSeq)
            assertEquals(listOf(77u), h.handle.conversationsIncludingHiddenQueries)

            h.client.hideConversation("c1", 1_234L)
            assertEquals(listOf("c1" to 1_234L), h.handle.hideConversationCalls)
            h.client.unhideConversation("c1")
            assertEquals(listOf("c1"), h.handle.unhideConversationCalls)

            h.handle.clearConversationMessagesResult = 3u
            assertEquals(3, h.client.clearConversationMessages("c1"))
            assertEquals(listOf("c1"), h.handle.clearConversationMessagesCalls)
            h.handle.clearAllConversationMessagesResult = 9u
            assertEquals(9, h.client.clearAllConversationMessages())
            assertEquals(1, h.handle.clearAllConversationMessagesCalls.size)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun mapsNewMethodFailuresThroughCoreException() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.hideConversationFailure = FfiException.Protocol(
                code = CoreErrorCodes.NOT_FOUND,
                status = 404,
                serverMessage = "会话不存在",
                retryable = false,
                details = null,
            )
            val failure = try {
                h.client.hideConversation("c404", 1L)
                throw AssertionError("expected CoreException")
            } catch (e: CoreException) {
                e.failure
            }
            assertTrue(failure is CoreFailure.Protocol)
            assertEquals(404, failure.status)
            assertEquals(CoreErrorCodes.NOT_FOUND, failure.code)
        } finally {
            h.client.stop()
            h.close()
        }
    }
}
