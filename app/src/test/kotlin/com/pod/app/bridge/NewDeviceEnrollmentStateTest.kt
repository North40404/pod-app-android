package com.pod.app.bridge

import com.pod.app.feature.auth.PendingApprovalUi
import com.pod.app.ui.text.resolveForTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * F14：`NewDeviceEnrollment` 的 pending / approved / terminal 分类。
 * `approved` 仍需 `complete`，不是终态；pending 归一化与 PodSystem 的 `isPending` 同口径。
 */
class NewDeviceEnrollmentStateTest {
    private fun enrollment(state: String) = NewDeviceEnrollment(
        requestId = "req-1",
        deviceId = "d1",
        deviceName = "Pod移动端",
        fingerprint = "0123456789abcdef",
        state = state,
    )

    @Test
    fun approvedIsStillCompletableAndNotTerminal() {
        val approved = enrollment(NewDeviceEnrollmentState.APPROVED)
        assertTrue(approved.isApproved)
        assertFalse(approved.isPending)
        assertFalse(approved.isTerminal, "approved 还需 complete，不是终态")
    }

    @Test
    fun pendingAndTerminalStatesAreClassifiedWithNormalizedState() {
        val pending = enrollment("  PeNdInG ")
        assertTrue(pending.isPending, "trim + 忽略大小写，与 PodSystem 一致")
        assertFalse(pending.isApproved)
        assertFalse(pending.isTerminal)

        val terminalStates = listOf(
            NewDeviceEnrollmentState.REJECTED,
            NewDeviceEnrollmentState.EXPIRED,
            NewDeviceEnrollmentState.INVALIDATED,
            " future_state ",
        )
        for (state in terminalStates) {
            val snapshot = enrollment(state)
            assertFalse(snapshot.isPending, state)
            assertFalse(snapshot.isApproved, state)
            assertTrue(snapshot.isTerminal, "$state 应停止轮询并进入终态")
        }

        val approved = enrollment(" APPROVED ")
        assertTrue(approved.isApproved, "approved 同样 trim + 忽略大小写")
        assertFalse(approved.isTerminal)
    }

    @Test
    fun pendingApprovalUiUsesSameNormalizedClassification() {
        val pending = PendingApprovalUi(
            fingerprint = "0123456789abcdef",
            deviceName = "Pod移动端",
            state = " PENDING ",
        )
        assertTrue(pending.isWaiting)
        assertFalse(pending.isTerminal)
        assertNull(pending.terminalStateText)

        val approved = PendingApprovalUi(
            fingerprint = "0123456789abcdef",
            deviceName = "Pod移动端",
            state = " approved ",
        )
        assertTrue(approved.isApproved)
        assertFalse(approved.isWaiting)
        assertFalse(approved.isTerminal)
        assertNull(approved.terminalStateText)

        val rejected = PendingApprovalUi(
            fingerprint = "0123456789abcdef",
            deviceName = "Pod移动端",
            state = " REJECTED ",
        )
        assertTrue(rejected.isTerminal)
        val text = assertNotNull(rejected.terminalStateText).resolveForTest()
        assertTrue(text.contains("拒绝"), "归一化后仍应命中原终态文案：$text")
    }
}
