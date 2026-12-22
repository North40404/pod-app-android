package com.pod.app.bridge

/** H1 / FFI17：同步维护调度器（backfill + warm-start）的 bridge 域模型。 */
enum class SyncSchedulerKind { BACKFILL, WARM_START }

enum class SyncSchedulerTrigger { ONLINE, OFFLINE, SYNC_STATE_CHANGED, REFRESH_SUCCEEDED, AUTH_SUCCEEDED }

enum class SyncFailureKind { TRANSPORT, PROTOCOL, BACKPRESSURE, AUTH_REQUIRED, NOT_READY, CANCELLED, OTHER }

data class SyncFailureFacts(
    val kind: SyncFailureKind,
    val httpStatus: Int? = null,
    val retryable: Boolean? = null,
    val code: String? = null,
)

data class SyncSchedulerAction(
    val jobId: Long,
    val kind: SyncSchedulerKind,
    val conversationId: String,
    val afterSeq: Long,
    val untilSeq: Long,
    val limit: Int,
    val round: Int,
    val attempt: Int,
    val generation: Long? = null,
)

data class SyncSchedulerPoll(
    val action: SyncSchedulerAction? = null,
    val wakeAtMs: Long? = null,
)

enum class SyncBackfillDeferReason { RETRY_EXHAUSTED, INCOMPLETE, NO_PROGRESS, NOT_READY, CANCELLED }

enum class SyncBackfillFailReason { NOT_FOUND, FATAL }

/** 与 Rust `SyncEffect` 同字段的只读结论；不含文案。 */
sealed interface SyncSchedulerEffect {
    data class BackfillCompleted(
        val conversationId: String,
        val rounds: Int,
        val fetched: Int,
        val applied: Int,
        val lastSeq: Long,
    ) : SyncSchedulerEffect

    data class BackfillDeferred(
        val conversationId: String,
        val reason: SyncBackfillDeferReason,
        val code: String? = null,
    ) : SyncSchedulerEffect

    data class BackfillFailed(
        val conversationId: String,
        val reason: SyncBackfillFailReason,
        val code: String? = null,
    ) : SyncSchedulerEffect

    data class WarmCompleted(
        val conversationId: String,
        val fetched: Int,
        val applied: Int,
        val lastSeq: Long,
    ) : SyncSchedulerEffect

    data class WarmStale(
        val conversationId: String,
        val generation: Long,
    ) : SyncSchedulerEffect

    data class WarmFailed(
        val conversationId: String,
        val generation: Long,
        val attempt: Int,
        val retryAfterMs: Long,
        val code: String? = null,
    ) : SyncSchedulerEffect

    data class WarmTerminal(
        val conversationId: String,
        val generation: Long,
        val code: String? = null,
    ) : SyncSchedulerEffect

    data class AuthRequired(val conversationId: String) : SyncSchedulerEffect
}

/** CoreFailure → FFI17 SyncFailureFacts（纯字段投影；分类/重试决定全在 core）。 */
fun CoreFailure.toSyncFailureFacts(): SyncFailureFacts = when (this) {
    is CoreFailure.Transport -> SyncFailureFacts(
        kind = SyncFailureKind.TRANSPORT,
        retryable = retryable,
        code = null,
    )
    is CoreFailure.Protocol -> SyncFailureFacts(
        kind = SyncFailureKind.PROTOCOL,
        httpStatus = httpStatus,
        retryable = retryable,
        code = code,
    )
    is CoreFailure.Backpressure -> SyncFailureFacts(
        kind = SyncFailureKind.BACKPRESSURE,
        retryable = retryable,
        code = code,
    )
    is CoreFailure.AuthRequired -> SyncFailureFacts(
        kind = SyncFailureKind.AUTH_REQUIRED,
        retryable = retryable,
        code = code,
    )
    is CoreFailure.NotReady -> SyncFailureFacts(
        kind = SyncFailureKind.NOT_READY,
        retryable = retryable,
        code = code,
    )
    CoreFailure.Cancelled -> SyncFailureFacts(
        kind = SyncFailureKind.CANCELLED,
        retryable = retryable,
        code = code,
    )
    else -> SyncFailureFacts(
        kind = SyncFailureKind.OTHER,
        httpStatus = status,
        retryable = retryable,
        code = code,
    )
}
