package com.pod.app.bridge

/**
 * 附件下载进度快照（bridge 域；不暴露 FFI 类型）。
 *
 * @property received 已接收字节数（单调不减；成功时等于 [AttachmentDownload.awaitResult] 的返回值）。
 * @property total 响应 `Content-Length`；未知（缺失/不可解析）为 null。
 */
data class AttachmentDownloadProgress(
    val received: Long,
    val total: Long? = null,
) {
    /**
     * 0..1 的确定进度；[total] 未知（null）或 <= 0 时返回 null（UI 画不确定进度），
     * 不用布尔值表达「是否确定」。
     */
    val fraction: Float?
        get() {
            val total = total ?: return null
            if (total <= 0L) return null
            return (received.toDouble() / total.toDouble()).coerceIn(0.0, 1.0).toFloat()
        }
}

/**
 * 一次已开始的附件下载：可读进度、可取消。
 *
 * - [progress]：最新快照，线程安全（FFI `progress()` 不持 Core 锁）；`total == null` 表示未知；
 *   成功收尾后的最终 `received` 与 [awaitResult] 的返回值一致；
 * - [cancel]：幂等、任意线程可调，仅请求取消；若在写盘提交前生效，不写目标/不留半成品，
 *   [awaitResult] 抛 `CoreFailure.Cancelled`；已进入写盘提交时以 [awaitResult] 的最终结果为准；
 * - [awaitResult]：挂起等待最终写入字节数（不阻塞调用线程）；失败抛 [CoreException]；同一句柄可重复等待。
 *
 * 生命周期：由 [PodCoreClient.startAttachmentDownload] 创建，后台任务在取消/失败/成功后必然收口。
 */
interface AttachmentDownload {
    fun progress(): AttachmentDownloadProgress

    fun cancel()

    suspend fun awaitResult(): Long
}
