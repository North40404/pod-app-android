package com.pod.app.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class FakePodCoreClientErrorTest {

    @Test
    fun notStartedMapsToNotReady() = runBlocking {
        val client = FakePodCoreClient()

        val failure = assertFailsWith<CoreException> { client.conversations() }.failure

        assertTrue(failure is CoreFailure.NotReady)
        assertEquals("not_ready", failure.code)
        assertNull(failure.status)
        assertTrue(failure.retryable)
        client.stop()
    }

    @Test
    fun protocolFailureKeepsCodeStatusRetryableAndDetails() = runBlocking {
        val client = FakePodCoreClient()
        client.start()

        val revokeFailure = assertFailsWith<CoreException> { client.revokeDevice("d1") }.failure
        assertTrue(revokeFailure is CoreFailure.Protocol)
        assertEquals(CoreErrorCodes.FORBIDDEN_DEVICE, revokeFailure.code)
        assertEquals(403, revokeFailure.status)
        assertFalse(revokeFailure.retryable)
        assertNull(revokeFailure.details)

        val conversationFailure = assertFailsWith<CoreException> {
            client.messagesLatest("c404", limit = 20)
        }.failure
        assertEquals(CoreErrorCodes.CONVERSATION_NOT_FOUND, conversationFailure.code)
        assertEquals(404, conversationFailure.status)

        client.stop()
    }

    @Test
    fun injectedLoginFailurePreservesServerEnvelope() = runBlocking {
        val client = FakePodCoreClient()
        client.start()
        client.failNextLogin = CoreFailure.Protocol(
            code = CoreErrorCodes.INVALID_CREDENTIALS,
            httpStatus = 401,
            serverMessage = "账号或密码错误",
            retryable = false,
            details = """{"attempts":3}""",
        )

        val failure = assertFailsWith<CoreException> {
            client.login("acc0000000001", "wrong-password")
        }.failure

        assertTrue(failure is CoreFailure.Protocol)
        assertEquals(CoreErrorCodes.INVALID_CREDENTIALS, failure.code)
        assertEquals(401, failure.status)
        assertFalse(failure.retryable)
        assertEquals("""{"attempts":3}""", failure.details)

        client.stop()
    }

    @Test
    fun injectedTransportFailureStaysRetryable() = runBlocking {
        val client = FakePodCoreClient()
        client.start()
        client.failNextSend = CoreFailure.Transport(
            kind = TransportKind.TIMEOUT,
            detail = "fake timeout",
            retryable = true,
        )

        val failure = assertFailsWith<CoreException> {
            client.sendText("c2", "timeout", clientMsgId = "cmid-timeout")
        }.failure

        assertTrue(failure is CoreFailure.Transport)
        assertEquals("transport.timeout", failure.code)
        assertNull(failure.status)
        assertTrue(failure.retryable)

        client.stop()
    }
}
