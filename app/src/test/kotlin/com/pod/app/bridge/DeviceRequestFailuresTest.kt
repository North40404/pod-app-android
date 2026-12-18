package com.pod.app.bridge

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** F05：设备请求已结束错误码共享分类（终态与 request_not_pending 语义分开）。 */
class DeviceRequestFailuresTest {
    private fun protocol(code: String): CoreFailure = CoreFailure.Protocol(
        code = code,
        httpStatus = 409,
        serverMessage = "test",
        retryable = false,
    )

    @Test
    fun resolvedCodesAreTerminalAndStale() {
        for (code in listOf(
            CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND,
            CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED,
        )) {
            val failure = protocol(code)
            assertTrue(DeviceRequestFailures.isResolved(failure), code)
            assertFalse(DeviceRequestFailures.isNotPending(failure), code)
            assertTrue(DeviceRequestFailures.isStale(failure), code)
        }
    }

    @Test
    fun requestNotPendingIsStaleButNotResolvedTerminal() {
        val failure = protocol(CoreErrorCodes.REQUEST_NOT_PENDING)
        assertFalse(DeviceRequestFailures.isResolved(failure))
        assertTrue(DeviceRequestFailures.isNotPending(failure))
        assertTrue(DeviceRequestFailures.isStale(failure))
    }

    @Test
    fun otherFailuresDoNotMatchDeviceRequestClassification() {
        for (failure in listOf(
            protocol("unknown_code"),
            CoreFailure.Cancelled,
            CoreFailure.Transport(TransportKind.TIMEOUT, "timeout", retryable = true),
        )) {
            assertFalse(DeviceRequestFailures.isResolved(failure))
            assertFalse(DeviceRequestFailures.isNotPending(failure))
            assertFalse(DeviceRequestFailures.isStale(failure))
        }
    }
}
