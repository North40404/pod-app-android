package com.pod.app.bridge

import com.pod.core.FfiBackfillDeferReason
import com.pod.core.FfiBackfillFailReason
import com.pod.core.FfiBackfillResult
import com.pod.core.FfiSyncAction
import com.pod.core.FfiSyncEffect
import com.pod.core.FfiSyncFailure
import com.pod.core.FfiSyncFailureKind
import com.pod.core.FfiSyncJobKind
import com.pod.core.FfiSyncPoll
import com.pod.core.FfiSyncTrigger
import com.pod.core.FfiWarmStartOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** H1 / FFI17 bridge contract：生成 DTO ↔ bridge DTO ↔ report 反向映射全字段。 */
class SyncSchedulerBridgeContractTest {

    @Test
    fun bridgeBackfillResultToFfiPreservesAllFieldsAndUIntTypes() {
        val ffi = BackfillResult(fetched = 7, applied = 5, lastSeq = 123L, complete = false).toFfiBackfillResult()
        assertEquals(FfiBackfillResult(7u, 5u, 123L, false), ffi)
    }

    @Test
    fun bridgeWarmStartOutcomeToFfiPreservesLastSeqStaleAndAllFields() {
        val outcome = WarmStartOutcome(
            conversationId = "c9",
            fetched = 11,
            applied = 7,
            headSeq = 5L,
            lastSeq = 55L,
            recvSeq = 54L,
            syncedSeq = 53L,
            localFloorSeq = 4L,
            stale = true,
        )
        val ffi = outcome.toFfiWarmStartOutcome()
        assertEquals(
            FfiWarmStartOutcome("c9", 11u, 7u, 5L, 55L, 54L, 53L, 4L, true),
            ffi,
        )
        assertEquals(outcome, ffi.toBridge())
    }

    @Test
    fun bridgePendingWarmToFfiPreservesAllCandidateFields() {
        val pending = PendingWarm("c1", 45L, 7L, 10L, true, 1234L)
        val ffi = pending.toFfiPendingWarm()
        assertEquals("c1", ffi.conversationId)
        assertEquals(45L, ffi.targetSeq)
        assertEquals(7L, ffi.generation)
        assertEquals(10L, ffi.serverRetainedFromSeq)
        assertEquals(true, ffi.remoteHasMore)
        assertEquals(1234L, ffi.updatedAt)
        assertEquals(pending, ffi.toBridge())
        assertEquals(PendingWarm("c2", 0L, 2L, null, null, 0L), PendingWarm("c2", 0L, 2L).toFfiPendingWarm().toBridge())
    }

    @Test
    fun ffiSyncActionAndPollMapNumericTypesAndNullableGeneration() {
        val action = FfiSyncAction(
            jobId = 42uL,
            kind = FfiSyncJobKind.WARM_START,
            conversationId = "c1",
            afterSeq = 3L,
            untilSeq = 9L,
            limit = 100u,
            round = 2u,
            attempt = 3u,
            generation = 7L,
        )
        val poll = FfiSyncPoll(action = action, wakeAtMs = 1_234uL).toBridge()
        assertEquals(42L, poll.action!!.jobId)
        assertEquals(SyncSchedulerKind.WARM_START, poll.action!!.kind)
        assertEquals("c1", poll.action!!.conversationId)
        assertEquals(3L, poll.action!!.afterSeq)
        assertEquals(9L, poll.action!!.untilSeq)
        assertEquals(100, poll.action!!.limit)
        assertEquals(2, poll.action!!.round)
        assertEquals(3, poll.action!!.attempt)
        assertEquals(7L, poll.action!!.generation)
        assertEquals(1_234L, poll.wakeAtMs)

        val backfill = FfiSyncPoll(
            action = action.copy(jobId = 1uL, kind = FfiSyncJobKind.BACKFILL, generation = null),
            wakeAtMs = null,
        ).toBridge()
        assertEquals(SyncSchedulerKind.BACKFILL, backfill.action!!.kind)
        assertNull(backfill.action!!.generation)
        assertNull(backfill.wakeAtMs)
        assertNull(FfiSyncPoll(null, null).toBridge().action)
    }

    @Test
    fun allSyncTriggersMapBothDirections() {
        val pairs = listOf(
            SyncSchedulerTrigger.ONLINE to FfiSyncTrigger.ONLINE,
            SyncSchedulerTrigger.OFFLINE to FfiSyncTrigger.OFFLINE,
            SyncSchedulerTrigger.SYNC_STATE_CHANGED to FfiSyncTrigger.SYNC_STATE_CHANGED,
            SyncSchedulerTrigger.REFRESH_SUCCEEDED to FfiSyncTrigger.REFRESH_SUCCEEDED,
            SyncSchedulerTrigger.AUTH_SUCCEEDED to FfiSyncTrigger.AUTH_SUCCEEDED,
        )
        for ((bridge, ffi) in pairs) assertEquals(ffi, bridge.toFfi())
    }

    @Test
    fun allFailureFactsKindsMapToGeneratedFailureWithHttpStatusUShort() {
        val pairs = listOf(
            SyncFailureFacts(SyncFailureKind.TRANSPORT, retryable = true) to FfiSyncFailureKind.TRANSPORT,
            SyncFailureFacts(SyncFailureKind.PROTOCOL, 429, true, "rate_limit") to FfiSyncFailureKind.PROTOCOL,
            SyncFailureFacts(SyncFailureKind.BACKPRESSURE) to FfiSyncFailureKind.BACKPRESSURE,
            SyncFailureFacts(SyncFailureKind.AUTH_REQUIRED) to FfiSyncFailureKind.AUTH_REQUIRED,
            SyncFailureFacts(SyncFailureKind.NOT_READY) to FfiSyncFailureKind.NOT_READY,
            SyncFailureFacts(SyncFailureKind.CANCELLED) to FfiSyncFailureKind.CANCELLED,
            SyncFailureFacts(SyncFailureKind.OTHER) to FfiSyncFailureKind.OTHER,
        )
        for ((bridge, expectedKind) in pairs) {
            val ffi: FfiSyncFailure = bridge.toFfi()
            assertEquals(expectedKind, ffi.kind)
            assertEquals(bridge.httpStatus?.toUShort(), ffi.httpStatus)
            assertEquals(bridge.retryable, ffi.retryable)
            assertEquals(bridge.code, ffi.code)
        }
        assertEquals(429u.toUShort(), SyncFailureFacts(SyncFailureKind.PROTOCOL, 429).toFfi().httpStatus)
        assertNull(SyncFailureFacts(SyncFailureKind.TRANSPORT).toFfi().httpStatus)
    }

    @Test
    fun allEightSyncEffectsMapToBridgeIncludingWarmTerminalAndAuthRequired() {
        assertEquals(
            SyncSchedulerEffect.BackfillCompleted("c1", 2, 3, 2, 9L),
            FfiSyncEffect.BackfillCompleted("c1", 2u, 3u, 2u, 9L).toBridge(),
        )
        assertEquals(
            SyncSchedulerEffect.BackfillDeferred("c1", SyncBackfillDeferReason.RETRY_EXHAUSTED, "transport.timeout"),
            FfiSyncEffect.BackfillDeferred("c1", FfiBackfillDeferReason.RETRY_EXHAUSTED, "transport.timeout").toBridge(),
        )
        assertEquals(
            SyncSchedulerEffect.BackfillDeferred("c1", SyncBackfillDeferReason.NOT_READY, null),
            FfiSyncEffect.BackfillDeferred("c1", FfiBackfillDeferReason.NOT_READY, null).toBridge(),
        )
        assertEquals(
            SyncSchedulerEffect.BackfillFailed("c2", SyncBackfillFailReason.FATAL, "invalid_request"),
            FfiSyncEffect.BackfillFailed("c2", FfiBackfillFailReason.FATAL, "invalid_request").toBridge(),
        )
        assertEquals(
            SyncSchedulerEffect.WarmCompleted("c1", 11, 7, 55L),
            FfiSyncEffect.WarmCompleted("c1", 11u, 7u, 55L).toBridge(),
        )
        assertEquals(
            SyncSchedulerEffect.WarmStale("c1", 7L),
            FfiSyncEffect.WarmStale("c1", 7L).toBridge(),
        )
        assertEquals(
            SyncSchedulerEffect.WarmFailed("c1", 7L, 2, 1_000L, "transport.timeout"),
            FfiSyncEffect.WarmFailed("c1", 7L, 2u, 1_000uL, "transport.timeout").toBridge(),
        )
        assertEquals(
            SyncSchedulerEffect.WarmTerminal("c1", 7L, "invalid_request"),
            FfiSyncEffect.WarmTerminal("c1", 7L, "invalid_request").toBridge(),
        )
        assertEquals(SyncSchedulerEffect.AuthRequired("c1"), FfiSyncEffect.AuthRequired("c1").toBridge())
    }

    @Test
    fun allBackfillDeferAndFailReasonsMap() {
        val deferPairs = listOf(
            FfiBackfillDeferReason.RETRY_EXHAUSTED to SyncBackfillDeferReason.RETRY_EXHAUSTED,
            FfiBackfillDeferReason.INCOMPLETE to SyncBackfillDeferReason.INCOMPLETE,
            FfiBackfillDeferReason.NO_PROGRESS to SyncBackfillDeferReason.NO_PROGRESS,
            FfiBackfillDeferReason.NOT_READY to SyncBackfillDeferReason.NOT_READY,
            FfiBackfillDeferReason.CANCELLED to SyncBackfillDeferReason.CANCELLED,
        )
        for ((ffi, expected) in deferPairs) {
            val bridge = FfiSyncEffect.BackfillDeferred("c1", ffi, null).toBridge() as SyncSchedulerEffect.BackfillDeferred
            assertEquals(expected, bridge.reason)
        }
        assertEquals(SyncBackfillFailReason.NOT_FOUND, (FfiSyncEffect.BackfillFailed("c1", FfiBackfillFailReason.NOT_FOUND, null).toBridge() as SyncSchedulerEffect.BackfillFailed).reason)
        assertEquals(SyncBackfillFailReason.FATAL, (FfiSyncEffect.BackfillFailed("c1", FfiBackfillFailReason.FATAL, null).toBridge() as SyncSchedulerEffect.BackfillFailed).reason)
    }
}
