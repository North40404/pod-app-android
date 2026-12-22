package com.pod.app.bridge

/**
 * 待 warm-start 的会话窗口状态（FFI interface 12 `FfiPendingWarm` 的 bridge 投影）。
 * 字段只是 core window_state 的只读快照；host 不重算 target/generation/水位。
 */
data class PendingWarm(
    val conversationId: String,
    val targetSeq: Long,
    val generation: Long,
    val serverRetainedFromSeq: Long? = null,
    val remoteHasMore: Boolean? = null,
    val updatedAt: Long = 0L,
)

/** 可选别名：更直白的 bridge 名。 */
typealias PendingWarmStart = PendingWarm

/**
 * `warmStartConversation` 的结果（1:1 投影 core `WarmStartOutcome`；不在这里推导 W/gap）。
 * [stale] 为 true 时其余字段是占位值，不能用它们更新任何显示水位。
 */
data class WarmStartOutcome(
    val conversationId: String,
    val fetched: Int,
    val applied: Int,
    val headSeq: Long?,
    val lastSeq: Long,
    val recvSeq: Long,
    val syncedSeq: Long,
    val localFloorSeq: Long,
    val stale: Boolean = false,
)

/**
 * `loadOlderMessages` 的显式远端回源结果（OlderHistoryOutcome）。
 * [serverHasMore]/[retainedFromSeq] 是 server 方向独立状态，不能写回本地 `MessagePage.hasMore`。
 */
data class OlderHistoryOutcome(
    val conversationId: String,
    val fetched: Int,
    val applied: Int,
    val headSeq: Long?,
    val tailSeq: Long?,
    val localFloorSeq: Long,
    val serverHasMore: Boolean,
    val retainedFromSeq: Long? = null,
)
