package com.pod.app.bridge

import com.pod.app.feature.podsystem.PodSystemContract
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** F07：设备请求 state wire 归一化与 isPending 单一来源。 */
class DeviceRequestStateTest {
    @Test
    fun fromWireTrimsAndIgnoresCase() {
        assertEquals(DeviceRequestState.PENDING, DeviceRequestState.fromWire("  PeNdInG "))
        assertEquals(DeviceRequestState.APPROVED, DeviceRequestState.fromWire(" APPROVED "))
        assertEquals(DeviceRequestState.REJECTED, DeviceRequestState.fromWire("rejected"))
        assertEquals(DeviceRequestState.EXPIRED, DeviceRequestState.fromWire("Expired"))
        assertEquals(DeviceRequestState.INVALIDATED, DeviceRequestState.fromWire(" invalidated "))
    }

    @Test
    fun unknownOrMissingWireIsNull() {
        for (raw in listOf(null, "", "  ", "ended", "future_state")) {
            assertNull(DeviceRequestState.fromWire(raw), "raw=$raw")
            assertFalse(DeviceRequestState.isPending(raw), "raw=$raw")
        }
    }

    @Test
    fun pendingSemanticsAgreeAcrossCallers() {
        for (raw in listOf("pending", " PENDING ", "approved", "rejected", "ended", "", null)) {
            val expected = DeviceRequestState.fromWire(raw) == DeviceRequestState.PENDING
            assertEquals(expected, DeviceRequestState.isPending(raw), "shared $raw")
            assertEquals(expected, PodSystemContract.isPending(raw), "podsystem $raw")
            if (raw != null) {
                assertEquals(expected, NewDeviceEnrollmentState.isPending(raw), "enrollment $raw")
            }
        }
    }

    @Test
    fun legacyAliasesPointAtSharedWireValues() {
        assertEquals(DeviceRequestState.PENDING.wire, PodSystemContract.STATE_PENDING)
        assertEquals(DeviceRequestState.APPROVED.wire, NewDeviceEnrollmentState.APPROVED)
        assertTrue(NewDeviceEnrollmentState.isPending(" PENDING "))
    }
}
