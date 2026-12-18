package com.pod.app.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class FakePodCoreClientEnrollmentTest {

    @Test
    fun newDeviceEnrollmentPendingApprovedThenCompleteAuthenticates() = runBlocking {
        val client = FakePodCoreClient(
            FakePodCoreConfig(
                startAuthenticated = false,
                autoResolveEnrollmentPolls = 2,
            ),
        )
        client.start()
        assertTrue(client.sessionState.value is SessionState.LoggedOut)

        val enrollment = client.beginNewDeviceEnrollment(
            accountId = "acc0000000001",
            password = "fake-password",
        )
        assertEquals(NewDeviceEnrollmentState.PENDING, enrollment.state)
        assertTrue(enrollment.isPending)
        // 认证/入网不再上送设备名：Fake 按服务端 Android 默认名回填。
        assertEquals("Pod移动端", enrollment.deviceName)
        assertTrue(Regex("[0-9a-f]{16}").matches(enrollment.fingerprint))
        assertTrue(enrollment.expiresAt > enrollment.createdAt)

        val firstPoll = client.pollNewDeviceEnrollment(enrollment.requestId)
        assertEquals(NewDeviceEnrollmentState.PENDING, firstPoll.state)
        val secondPoll = client.pollNewDeviceEnrollment(enrollment.requestId)
        assertEquals(NewDeviceEnrollmentState.APPROVED, secondPoll.state)
        assertTrue(secondPoll.isApproved)

        val recorder = CoreEventRecorder(client)
        val session = client.completeNewDeviceEnrollment(enrollment.requestId)

        assertEquals(enrollment.deviceId, session.deviceId)
        assertEquals("acc0000000001", session.account.accountId)
        val authenticated = requireNotNull(
            client.sessionState.value as? SessionState.Authenticated,
        ) { "complete 后 sessionState 应为 Authenticated" }
        assertEquals(enrollment.deviceId, authenticated.deviceId)

        val sessionEvent = recorder.events.ofType<CoreEvent.SessionStateChanged>().single()
        assertTrue(sessionEvent.state is SessionState.Authenticated)
        assertTrue(
            recorder.events.ofType<CoreEvent.ConnectionChanged>()
                .any { it.phase == ConnectionPhase.ONLINE },
        )
        val currentDevice = client.devices().single { it.deviceId == enrollment.deviceId }
        assertTrue(currentDevice.current)
        assertEquals("Pod移动端", currentDevice.name)

        recorder.close()
        client.stop()
    }

    @Test
    fun rejectedAndExpiredEnrollmentAreTerminalForUi() = runBlocking {
        val rejectedClient = FakePodCoreClient(
            FakePodCoreConfig(
                startAuthenticated = false,
                autoResolveEnrollmentPolls = 1,
                enrollmentOutcome = NewDeviceEnrollmentState.REJECTED,
            ),
        )
        rejectedClient.start()
        val rejected = rejectedClient.beginNewDeviceEnrollment(
            accountId = "acc0000000001",
            password = "fake-password",
        )
        val rejectedPoll = rejectedClient.pollNewDeviceEnrollment(rejected.requestId)
        assertEquals(NewDeviceEnrollmentState.REJECTED, rejectedPoll.state)
        assertFalse(rejectedPoll.isPending)
        assertTrue(rejectedPoll.isTerminal)
        val rejectedFailure = assertFailsWith<CoreException> {
            rejectedClient.completeNewDeviceEnrollment(rejected.requestId)
        }.failure
        assertEquals(CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED, rejectedFailure.code)
        assertEquals(409, rejectedFailure.status)
        rejectedClient.stop()

        val expiredClient = FakePodCoreClient(
            FakePodCoreConfig(
                startAuthenticated = false,
                autoResolveEnrollmentPolls = 1,
                enrollmentOutcome = NewDeviceEnrollmentState.EXPIRED,
            ),
        )
        expiredClient.start()
        val expired = expiredClient.beginNewDeviceEnrollment(
            accountId = "acc0000000001",
            password = "fake-password",
        )
        val expiredPoll = expiredClient.pollNewDeviceEnrollment(expired.requestId)
        assertEquals(NewDeviceEnrollmentState.EXPIRED, expiredPoll.state)
        assertTrue(expiredPoll.isTerminal)
        val expiredFailure = assertFailsWith<CoreException> {
            expiredClient.completeNewDeviceEnrollment(expired.requestId)
        }.failure
        assertEquals(CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED, expiredFailure.code)
        assertEquals(409, expiredFailure.status)
        expiredClient.stop()
    }

    @Test
    fun enrollmentEventsStateAndFailureInjectionStayOnContract() = runBlocking {
        val client = FakePodCoreClient(FakePodCoreConfig(startAuthenticated = false))
        client.start()
        val recorder = CoreEventRecorder(client)

        val enrollment = client.beginNewDeviceEnrollment(
            accountId = "acc0000000001",
            password = "fake-password",
        )
        assertTrue(recorder.events.isEmpty(), "begin/poll 阶段不应投递会话事件")
        assertTrue(client.sessionState.value is SessionState.LoggedOut)

        val pendingFailure = assertFailsWith<CoreException> {
            client.completeNewDeviceEnrollment(enrollment.requestId)
        }.failure
        assertEquals(CoreErrorCodes.REQUEST_NOT_PENDING, pendingFailure.code)
        assertEquals(409, pendingFailure.status)

        client.failNextEnrollment = CoreFailure.Transport(
            kind = TransportKind.TIMEOUT,
            detail = "fake enrollment timeout",
            retryable = true,
        )
        val injected = assertFailsWith<CoreException> {
            client.beginNewDeviceEnrollment("acc0000000001", "pw")
        }.failure
        assertTrue(injected is CoreFailure.Transport)
        assertTrue(injected.retryable)
        assertEquals("transport.timeout", injected.code)

        client.cancelNewDeviceEnrollment(enrollment.requestId)
        val cancelled = client.pollNewDeviceEnrollment(enrollment.requestId)
        assertEquals(NewDeviceEnrollmentState.INVALIDATED, cancelled.state)
        assertTrue(cancelled.isTerminal)
        assertTrue(client.sessionState.value is SessionState.LoggedOut)

        val cancelledFailure = assertFailsWith<CoreException> {
            client.completeNewDeviceEnrollment(enrollment.requestId)
        }.failure
        assertEquals(CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED, cancelledFailure.code)

        val loggedInClient = FakePodCoreClient()
        loggedInClient.start()
        val alreadyAuthenticated = assertFailsWith<CoreException> {
            loggedInClient.beginNewDeviceEnrollment("acc0000000001", "pw")
        }.failure
        assertTrue(alreadyAuthenticated is CoreFailure.NotReady)
        assertEquals("not_ready", alreadyAuthenticated.code)
        loggedInClient.stop()

        recorder.close()
        client.stop()
    }
}
