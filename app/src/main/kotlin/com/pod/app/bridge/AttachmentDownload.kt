package com.pod.app.bridge

/**
 * 下载调度类（FFI16 `FfiDownloadClass` 的 bridge 域镜像；不向 feature 暴露生成类型）。
 *
 * 预算（core 权威）：Interactive waiting 16 / ChatAttach 32 / DriveBulk 16；每类 in-flight 1、reserved 1；
 * Interactive 的 AutoPrefetch waiting 水位 8（不含 in-flight）。v1 不借位、不抢占。
 */
enum class AttachmentDownloadClass {
    /** 图片/文本预览等交互式读取（用户点击 Preview / 可见图片自动加载）。 */
    INTERACTIVE,

    /** 聊天附件文件卡下载/保存。 */
    CHAT_ATTACH,

    /** 网盘批量下载（1.1 预留；v1 Android 不发起）。 */
    DRIVE_BULK,
}

/** 下载订阅来源（FFI16 `FfiDownloadOrigin`）：仅 AutoPrefetch 允许 Interactive；其它 class → InvalidOrigin。 */
enum class AttachmentDownloadOrigin {
    /** 用户点击下载/预览/保存/重试：受 class waiting cap 约束，满 → 可重试 QueueFull（Backpressure）。 */
    EXPLICIT,

    /** 可见图片自动加载：受 Interactive auto waiting 水位 8 约束；超水位 deferred/skip，不报错、不 Failed。 */
    AUTO_PREFETCH,
}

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

    /**
     * FFI16：成功订阅的宿主处理（cache 校验/LRU/fanout，以及 preview 解码等）完成后必须调用；
     * 最后一个订阅者 ack 后 core 才 on_finished 释放 permit。失败/取消不调用。
     *
     * 幂等（只 ack 一次）；旧调用方忘调时由 FFI handle drop 兜底（不挂，但可能提前释放）。
     */
    fun ackProcessed()
}
