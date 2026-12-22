package com.pod.app.feature.attachments

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pod.app.R
import com.pod.app.bridge.AttachmentDownload
import com.pod.app.bridge.AttachmentDownloadClass
import com.pod.app.bridge.AttachmentDownloadOrigin
import com.pod.app.bridge.AttachmentDownloadProgress
import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.PodCoreClient
import com.pod.app.feature.conversations.UiError
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 附件/图片状态持有者（ATT-1，1.0 只收不发）。
 *
 * # 为什么独立于 [com.pod.app.feature.conversations.ChatViewModel]
 * 状态按 `fileId` 归并（同一文件可被多条消息引用、跨分页/窗口），且下载/解码/保存/查看与消息合并、
 * 发送、分页无关；独立 VM 避免下载状态变化触发聊天消息列表重组。两者共享 `ChatOverlay` 的
 * per-conversation `ViewModelStoreOwner`（关闭聊天一起清空），生命周期一致。
 *
 * # 状态机与关键约定
 * - 图片**进入可见**时自动下载：仅 `kind=="chat"` 且 `size in 1..5MiB`（[AttachmentLogic.autoDownloadEligible]）；
 *   更大的图片或 `size<=0` 由用户点击下载；文件卡主体点击走 [onAttachmentPreviewClick]，右侧下载/重试入口仍走下载；
 * - 多订阅 UI 聚合（task-71 / FFI16）：同 `fileId` 只有一份 [inFlight] 尝试（状态/outcome 聚合），
 *   但**每个 purpose/class/origin 都向 core 登记自己的 subscription/handle**（不再由 VM 做网络 single-flight）；
 *   core DownloadManager 负责同 key join/promote（origin 固定首次来源，不升级）。同 (purpose, class, origin)
 *   活跃订阅去重；预览单独发起不写 [AttachmentState]；若已有下载则仍登记自己的 Interactive 订阅并共享 outcome。
 *   文件点击下载时记入 [pendingFileActions]，就绪后自动弹动作。
 * - 来源/class：可见图片自动加载 = INTERACTIVE + AUTO_PREFETCH（best-effort，超水位/Backpressure 静默不 Failed）；
 *   点击 Preview/Download/Save/重试 = EXPLICIT；文件卡下载 = CHAT_ATTACH，预览/图片 = INTERACTIVE。
 *   显式 QueueFull → 可重试「下载队列已满，请稍后再试」。
 * - FFI16 ack：成功订阅在 READY/fanout（CARD）或文本 decode/Reader Ready（PREVIEW）后 ackProcessed；
 *   失败/取消不 ack。取消整 attempt 取消其全部存活订阅；关 reader 只取消 preview 订阅、不误伤文件卡订阅。
 * - 进度/取消：DOWNLOADING 的 [AttachmentState.downloadProgress] 由 [startProgressPolling] 按
 *   [progressPollIntervalMs] 节流读取 bridge 快照，只替换该 `fileId` 的状态；[onCancelDownload] 调
 *   bridge `cancel()` 并立即静默回 IDLE；取消/离页/代次变化后的旧尝试结果按 attempt 身份丢弃，
 *   不会覆盖同 `fileId` 的新任务或弹失败；
 * - 缓存命中：`<cacheDir>/<fileId>` 存在、长度 > 0 且已知期望大小时相等 → 直接 READY（`fromCache=true`，
 *   不调 core）；`expectedSize` 未知（0）只要求非空；
 * - 下载结果校验：core 返回字节数、落盘长度、期望大小必须一致（[AttachmentLogic.isValidDownloadedSize]），
 *   否则删缓存并置 FAILED（可重试，`attachment_error_size_mismatch`）；
 * - 失败：404 → 「附件不存在或已被删除」不可重试；`Local(STORAGE)` → 可重试；其它 → `CoreFailure` 通用映射；
 *   `AuthRequired`/`Cancelled` **静默回到 IDLE**（登录失效由根路由切登录，不弹「下载失败」盖过登录）；
 * - 图片解码失败（Coil error）：置 `READY + imageDecodeFailed`；卡片/查看器显示「图片无法显示」+ 重试；
 *   重试删除缓存文件后重新下载（缓存 mtime 变化使 Coil 重新解码）；
 * - 查看器：点图片即打开（下载中显示 spinner、失败显示原因+重试），`onCloseViewer` 关闭；
 *   保存/分享只在 `READY 且未解码失败` 时可用；保存跟随「下载位置」：默认图片→相册，非图片→下载/Pod；
 *   选择自定义 SAF 目录后两者都进该目录；保存失败/分享失败 → 一次性 `notice`；
 * - 非图片：右侧下载/重试入口 = 下载（若需要）→ 就绪后弹动作弹窗（用其他应用打开 / 分享 / 保存到下载位置 / 取消）；
 *   无应用/异常 → `notice`（不崩溃）；缓存文件被清理后动作/保存/分享会先失效并提示重新下载；
 * - 文本预览：主体点击 → [onAttachmentPreviewClick]。`text/plain` / `text/markdown`（含参数）或
 *   `.txt`/`.md`/`.markdown` 且 ≤2 MiB → 全屏 [AttachmentReader]；未缓存先 Loading 并加入该 fileId 的共享传输
 *   （单独预览只占 reader 归属，不写 [AttachmentState] 下载状态/进度；关闭且无文件卡订阅才取消传输）；
 *   关闭/离页/旧代次静默取消且不落盘；>2 MiB / 不可预览类型只 notice、不联网。已缓存直接读。
 * - 模态：打开 reader/viewer 清空 [pendingFileActions]；下载完成时若有 reader/viewer 绝不弹 fileActions。
 *   清空聊天（ChatViewModel clearRevision）经 ChatScreen 调 [onConversationCleared] 取消该会话附件传输并清全部状态。
 *   阅读器正文 ≤256 KiB 走 RichMarkdown，超预算退回纯文本；UTF-8 lossy + 去 BOM。
 * - `kind=="drive"`/未知 kind：只展示、不下载、不打开查看器；点击给一次性 notice（1.1 支持网盘）。
 *
 * @param cacheDir 缓存目录（生产 `<filesDir>/cache/attachments`；JVM 测试用临时目录）。
 * @param exporter 平台能力端口（Android 实现见 `platform/attachments`；测试用记录型 fake）。
 * @param externalScope 单测注入 `CoroutineScope(Dispatchers.Unconfined)`；生产传 `null` 用
 *   `viewModelScope`。注入 scope 时由调用方负责 cancel。
 * @param progressPollIntervalMs 进度快照轮询间隔（FFI 快照式读取，无回调；默认 100ms）。
 * @param downloadTreeUri 当前自定义 SAF 下载目录的 tree URI 提供器（保存时现读以支持热生效；
 *   null = 默认目的地）。JVM 测试注入 fake；生产由 ChatScreen 读取 AppPrefs 注入。
 */
class AttachmentViewModel(
    client: PodCoreClient,
    cacheDir: File,
    private val exporter: AttachmentExporter,
    private val externalScope: CoroutineScope? = null,
    private val progressPollIntervalMs: Long = PROGRESS_POLL_INTERVAL_MS,
    private val downloadTreeUri: () -> String? = { null },
    /** 分享/打开前的复制等平台阻塞工作放在此调度器，结果回到调用方 scope（生产为 Main）。 */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    companion object {
        /** 下载进度快照轮询间隔：足够顺滑，又避免逐块回调导致过频重组。 */
        const val PROGRESS_POLL_INTERVAL_MS: Long = 100L
    }

    private val scope: CoroutineScope get() = externalScope ?: viewModelScope
    private val cache = AttachmentCache(cacheDir, client)

    private val _state = MutableStateFlow(AttachmentUiState())

    /** 附件域唯一状态源（Compose 用 `collectAsStateWithLifecycle` / `derivedStateOf` 订阅）。 */
    val state: StateFlow<AttachmentUiState> = _state.asStateFlow()

    /** 共享传输的最终结果：文件卡下载和预览都只从这里得知 ready/失败/取消。 */
    private sealed interface TransferOutcome {
        data object Success : TransferOutcome
        data object Cancelled : TransferOutcome
        data class Failed(val error: UiError) : TransferOutcome
    }

    /** UI 消费目的：Card = 文件卡/查看器/自动图片（成功→READY）；Preview = 文本阅读器（成功→decode→Reader Ready）。 */
    private enum class DownloadPurpose { CARD, PREVIEW }

    /**
     * 一个 FFI subscription（同 key 可多条，purpose/class/origin 不同）：每个订阅有自己的句柄/await。
     * `DownloadAttempt` 是它们在本会话 UI 层的聚合（单 fileId 一份状态+outcome），不是网络单飞权威。
     *
     * ack：FFI16 成功订阅须在宿主处理完成后 ackProcessed；本类用 [succeeded]+[ackGate] 控制时机：
     * CARD 在 READY/fanout 后，PREVIEW 在 decode/+Reader Ready 后。
     */
    private class DownloadSubscription(
        val purpose: DownloadPurpose,
        val downloadClass: AttachmentDownloadClass,
        val origin: AttachmentDownloadOrigin,
    ) {
        @Volatile
        var handle: AttachmentDownload? = null

        @Volatile
        var job: Job? = null

        @Volatile
        var cancelRequested: Boolean = false

        @Volatile
        var done: Boolean = false

        @Volatile
        var succeeded: Boolean = false

        @Volatile
        var acked: Boolean = false

        /** CARD：共享成功处理完成后 complete；PREVIEW：decode/Reader Ready（或提前关闭）后 complete。 */
        val ackGate = CompletableDeferred<Unit>()
    }

    /**
     * UI 聚合尝试（同 fileId 一份）：可包含多个 core scheduler 订阅（如 auto 可见 + 后续 Explicit、
     * ChatAttach 文件卡 + Interactive 预览）。**不再作为网络 single-flight 的闸门**——同 key 新用途
     * 仍必须向 core 登记（否则跨类 promotion / join 语义不生效；**origin 固定首次来源，不升级**）；
     * 是否合并网络由 FFI DownloadManager 决定。
     */
    private class DownloadAttempt(val fileId: String) {
        @Volatile
        var pollJob: Job? = null

        @Volatile
        var cancelRequested: Boolean = false

        /** 有文件卡下载/图片查看器等消费者，需要 [files] 状态与进度；预览单独加载时为 false。 */
        @Volatile
        var cardSubscribed: Boolean = false

        @Volatile
        var finished: Boolean = false

        /** 成功完成共享处理（READY/fanout）后置 true，用于迟到成功的订阅 ack。 */
        @Volatile
        var succeededProcessed: Boolean = false

        /** 只完成一次；由实际驱动传输的协程、取消者或 finally 补上 Cancelled。 */
        val outcome = CompletableDeferred<TransferOutcome>()

        private val lock = Any()
        private val subscriptions = ArrayList<DownloadSubscription>()

        /** 同 (class, origin) 且有活跃订阅 → 复用；否则登记新订阅。 */
        fun addIfAbsent(sub: DownloadSubscription): Pair<DownloadSubscription, Boolean> = synchronized(lock) {
            if (finished || outcome.isCompleted) {
                sub to false
            } else {
                val existing = subscriptions.firstOrNull {
                    !it.done && !it.cancelRequested &&
                        it.purpose == sub.purpose &&
                        it.downloadClass == sub.downloadClass && it.origin == sub.origin
                }
                if (existing != null) existing to false else {
                    subscriptions += sub
                    sub to true
                }
            }
        }

        fun snapshot(): List<DownloadSubscription> = synchronized(lock) { subscriptions.toList() }

        fun hasActiveSubscriptions(): Boolean = synchronized(lock) {
            subscriptions.any { !it.done && !it.cancelRequested }
        }
    }

    /** 同一 fileId 的共享传输（下载与预览共用；并发去重；轮询协程会并发读取，用 CHM）。 */
    private val inFlight = ConcurrentHashMap<String, DownloadAttempt>()

    /** 当前文本预览加载（只服务当前打开的 reader；关闭/被替换即释放它的传输需求）。 */
    private class PreviewLoad {
        @Volatile
        var attempt: DownloadAttempt? = null

        /** 本预览专属 subscription（Interactive + Explicit）；关 reader 只取消它，不误伤文件卡订阅。 */
        @Volatile
        var subscription: DownloadSubscription? = null

        @Volatile
        var cancelRequested: Boolean = false
    }

    @Volatile
    private var previewLoad: PreviewLoad? = null

    /** 文件点击后等待下载完成再弹动作弹窗的 `fileId`。 */
    private val pendingFileActions = mutableSetOf<String>()

    private var saveJob: Job? = null

    // -----------------------------------------------------------------
    // 可见触发 / 点击 / 重试
    // -----------------------------------------------------------------

    /**
     * 图片卡片进入可见时调用（卡片 `LaunchedEffect`）：仅当可自动下载（聊天图片且大小在 1..5MiB）
     * 且当前 IDLE（或 READY 但缓存已失效）时开始下载；失败/下载中/解码失败不自动重试。
     */
    fun onAttachmentVisible(attachment: AttachmentInfo) {
        if (!AttachmentLogic.autoDownloadEligible(attachment)) return
        if (!AttachmentLogic.isValidFileId(attachment.fileId)) return
        val current = stateOf(attachment.fileId)
        when (current.transfer) {
            AttachmentTransfer.DOWNLOADING, AttachmentTransfer.FAILED -> return
            AttachmentTransfer.READY -> {
                if (current.imageDecodeFailed) return
                if (cache.isValidCopy(attachment.fileId, attachment.size)) return
                ensureLocal(
                    attachment,
                    openActionsWhenReady = false,
                    retryFailed = false,
                    downloadClass = AttachmentDownloadClass.INTERACTIVE,
                    origin = AttachmentDownloadOrigin.AUTO_PREFETCH,
                )
            }
            AttachmentTransfer.IDLE -> ensureLocal(
                attachment,
                openActionsWhenReady = false,
                retryFailed = false,
                downloadClass = AttachmentDownloadClass.INTERACTIVE,
                origin = AttachmentDownloadOrigin.AUTO_PREFETCH,
            )
        }
    }

    /**
     * 图片卡点击 / 文件卡右侧「下载」按钮（既有下载语义，保持不变）：
     * - 不可下载（`kind=drive`/未知）→ notice「暂不支持下载」；非法 `fileId` → notice「附件不可用」；
     * - 图片 → 打开全屏查看器并确保已下载（下载中显示 spinner；失败显示原因+重试）；
     * - 非图片 → 确保已下载后就绪即弹动作弹窗（下载失败可重试；非可重试失败不再重下）。
     *
     * 文件卡**主体**点击走 [onAttachmentPreviewClick]（文本预览或不可预览 notice）。
     */
    fun onAttachmentClick(attachment: AttachmentInfo) {
        if (!ensureDownloadable(attachment)) return
        if (AttachmentLogic.isImageAttachment(attachment)) {
            if (_state.value.reader != null) onCloseReader()
            // 查看器与动作弹窗互斥：打开查看器后，之前下载完成留下的 pending 动作不再适用。
            pendingFileActions.clear()
            _state.update { it.copy(viewer = AttachmentViewer(attachment), fileActions = null) }
            ensureLocal(
                attachment,
                openActionsWhenReady = false,
                retryFailed = false,
                downloadClass = AttachmentDownloadClass.INTERACTIVE,
                origin = AttachmentDownloadOrigin.EXPLICIT,
            )
            return
        }
        val current = stateOf(attachment.fileId)
        val retryAllowed = current.transfer != AttachmentTransfer.FAILED || current.error?.retryable == true
        ensureLocal(
            attachment,
            openActionsWhenReady = true,
            retryFailed = retryAllowed,
            downloadClass = AttachmentDownloadClass.CHAT_ATTACH,
            origin = AttachmentDownloadOrigin.EXPLICIT,
        )
    }

    /**
     * 卡片/查看器的「重试」：重新下载（失败行、或图片解码失败时先清缓存再重下）。
     * 非图片文件卡的重试成功后仍要弹既有动作弹窗（打开/分享/保存）；图片重试不弹。
     */
    fun onRetryDownload(attachment: AttachmentInfo) {
        if (!ensureDownloadable(attachment)) return
        ensureLocal(
            attachment,
            openActionsWhenReady = !AttachmentLogic.isImageAttachment(attachment),
            retryFailed = true,
            downloadClass = if (AttachmentLogic.isImageAttachment(attachment)) {
                AttachmentDownloadClass.INTERACTIVE
            } else {
                AttachmentDownloadClass.CHAT_ATTACH
            },
            origin = AttachmentDownloadOrigin.EXPLICIT,
        )
    }

    /**
     * 取消该 `fileId` 的共享传输（文件卡「取消」按钮）：调用 bridge `cancel()`（FFI 取消在写盘提交前
     * 生效则不落盘），并立即静默回 IDLE（恢复可下载态），不弹失败；所有预览等待者收到同一个取消结果，
     * 旧尝试之后的结果一律丢弃。没有活跃传输时无操作（幂等）。
     */
    fun onCancelDownload(fileId: String) {
        val attempt = inFlight[fileId] ?: return
        cancelAttempt(attempt)
        pendingFileActions.remove(fileId)
        _state.update { state ->
            if (state.stateOf(fileId).transfer != AttachmentTransfer.DOWNLOADING) state
            else state.copy(files = state.files + (fileId to AttachmentState(fileId)))
        }
    }

    // -----------------------------------------------------------------
    // 文本预览阅读器
    // -----------------------------------------------------------------

    /**
     * 文件卡片**主体**点击：文本可预览 → 打开全屏阅读器（未缓存先显示 loading，走可取消的现有
     * 下载句柄加载）；不可预览 → 一次性 notice「此类型暂不支持预览，请点击下载按钮」，不联网、不保存。
     * 预览加载不写 [AttachmentState] 的下载状态/进度，不弹文件动作弹窗；其它 kind 仍走既有可下载校验。
     */
    fun onAttachmentPreviewClick(attachment: AttachmentInfo) {
        if (!ensureDownloadable(attachment)) return
        if (!AttachmentLogic.isPreviewable(attachment)) {
            _state.update { it.copy(notice = uiText(R.string.attachment_preview_unsupported)) }
            return
        }
        if (attachment.size > AttachmentLogic.PREVIEW_MAX_BYTES) {
            _state.update { it.copy(notice = uiText(R.string.attachment_preview_too_large)) }
            return
        }
        openReader(attachment)
    }

    /** 关闭文本预览阅读器：清空 reader，仍在加载的预览立即 cancel（不落盘/不缓存），静默。 */
    fun onCloseReader() {
        val load = previewLoad
        previewLoad = null
        if (load != null) releasePreviewLoad(load)
        _state.update { it.copy(reader = null) }
    }

    /**
     * 释放一个预览需求：有文件卡订阅时只取消本预览的 Interactive subscription（其他订阅继续）；
     * 无文件卡订阅时取消整个 UI attempt（对应 core 最后一个订阅者取消才中止 transfer）。
     */
    private fun releasePreviewLoad(load: PreviewLoad) {
        load.cancelRequested = true
        val attempt = load.attempt ?: return
        val sub = load.subscription
        if (sub != null) {
            if (!sub.done && !sub.cancelRequested) {
                sub.cancelRequested = true
                sub.handle?.cancel()
            }
            // 关键（task-74）：即使预览订阅已经成功/done，关闭 reader 也仍必须 completeAckGate + tryAck。
            // 否则「outcome 已 Success、PREVIEW succeeded=true、performPreviewLoad 尚未 resume」时关 reader
            // 会永远无人 ack → core finish_success 等 ack，Interactive permit/队列卡死。
            sub.completeAckGate()
            sub.tryAckProcessed()
        }
        if (!attempt.cardSubscribed) cancelAttempt(attempt)
    }

    private fun openReader(attachment: AttachmentInfo) {
        val previous = previewLoad
        previewLoad = null
        if (previous != null) releasePreviewLoad(previous)
        val load = PreviewLoad()
        previewLoad = load
        // 阅读器是模态：打开后文件卡下载完成也不得把动作弹窗压到阅读器上。
        pendingFileActions.clear()
        _state.update { current ->
            current.copy(
                reader = AttachmentReader(attachment, AttachmentReaderContent.Loading),
                viewer = null,
                fileActions = null,
            )
        }
        scope.launch { performPreviewLoad(load, attachment) }
    }

    private suspend fun performPreviewLoad(load: PreviewLoad, attachment: AttachmentInfo) {
        val fileId = attachment.fileId
        var networkSucceeded = false
        try {
            if (load.cancelRequested || previewLoad !== load) return
            // 已缓存直接读；未缓存加入同一个 fileId 的共享传输（不新建第二个 handle、不写 files 状态）。
            if (!cache.isValidCopy(fileId, attachment.size)) {
                val outcome = acquirePreviewTransfer(load, attachment).outcome.await()
                if (previewLoad !== load) return
                when (outcome) {
                    TransferOutcome.Success -> networkSucceeded = true
                    TransferOutcome.Cancelled -> {
                        handlePreviewFailure(load, attachment, CoreFailure.Cancelled)
                        return
                    }
                    is TransferOutcome.Failed -> {
                        failPreview(load, attachment, outcome.error)
                        return
                    }
                }
            }
            if (previewLoad !== load) return
            val fileLength = cache.length(fileId)
            if (fileLength > AttachmentLogic.PREVIEW_MAX_BYTES) {
                failPreview(load, attachment, AttachmentErrors.previewTooLarge())
                return
            }
            val bytes = cache.readBytes(fileId)
            if (bytes == null) {
                failPreview(load, attachment, AttachmentErrors.previewReadFailed())
                return
            }
            if (bytes.size.toLong() > AttachmentLogic.PREVIEW_MAX_BYTES) {
                failPreview(load, attachment, AttachmentErrors.previewTooLarge())
                return
            }
            val text = AttachmentLogic.decodePreviewText(bytes)
            val render = AttachmentLogic.previewRenderMode(text)
            if (previewLoad !== load) return
            _state.update { current ->
                if (previewLoad !== load) current
                else current.copy(
                    reader = AttachmentReader(
                        attachment,
                        AttachmentReaderContent.Ready(text, render),
                    ),
                )
            }
        } catch (e: CoreException) {
            handlePreviewFailure(load, attachment, e.failure)
        } catch (e: CancellationException) {
            load.cancelRequested = true
            val attempt = load.attempt
            if (attempt != null && !attempt.cardSubscribed) cancelAttempt(attempt)
            throw e
        } catch (e: IOException) {
            failPreview(load, attachment, AttachmentErrors.previewReadFailed())
        } catch (e: SecurityException) {
            failPreview(load, attachment, AttachmentErrors.previewReadFailed())
        } finally {
            if (previewLoad === load) previewLoad = null
            if (networkSucceeded) {
                // FFI16：预览订阅的网络成功之后，等 decode/preview 渲染完成（或 reader 已关闭）再 ack。
                load.subscription?.let { sub ->
                    sub.completeAckGate()
                    sub.tryAckProcessed()
                }
            }
        }
    }

    /**
     * 预览取共享 UI attempt：已有 fileId（文件卡/其它加载）也**仍向 core 登记** Interactive + Explicit
     * 订阅（同 class/origin 去重），让 core 做 join/promote；**origin 固定首次来源，不做升级**；
     * 只有 UI outcome 由 attempt 聚合。
     */
    private fun acquirePreviewTransfer(load: PreviewLoad, attachment: AttachmentInfo): DownloadAttempt {
        val fileId = attachment.fileId
        while (true) {
            val existing = inFlight[fileId]
            if (existing != null) {
                load.attempt = existing
                load.subscription = addSubscription(
                    existing,
                    attachment,
                    DownloadPurpose.PREVIEW,
                    AttachmentDownloadClass.INTERACTIVE,
                    AttachmentDownloadOrigin.EXPLICIT,
                )
                return existing
            }
            val attempt = DownloadAttempt(fileId)
            if (inFlight.putIfAbsent(fileId, attempt) == null) {
                load.attempt = attempt
                load.subscription = addSubscription(
                    attempt,
                    attachment,
                    DownloadPurpose.PREVIEW,
                    AttachmentDownloadClass.INTERACTIVE,
                    AttachmentDownloadOrigin.EXPLICIT,
                )
                return attempt
            }
        }
    }

    private fun handlePreviewFailure(load: PreviewLoad, attachment: AttachmentInfo, failure: CoreFailure) {
        if (previewLoad !== load) return
        when (failure) {
            is CoreFailure.AuthRequired, CoreFailure.Cancelled -> {
                // 登录失效由根路由切登录；取消（关闭/离页/旧代次）静默清理当前 reader。
                previewLoad = null
                _state.update { current ->
                    if (current.reader?.attachment?.fileId == attachment.fileId) {
                        current.copy(reader = null)
                    } else {
                        current
                    }
                }
            }
            else -> failPreview(load, attachment, failure.toAttachmentUiError())
        }
    }

    private fun failPreview(load: PreviewLoad, attachment: AttachmentInfo, error: UiError) {
        if (previewLoad !== load) return
        previewLoad = null
        _state.update { current ->
            if (current.reader?.attachment?.fileId == attachment.fileId) {
                current.copy(
                    reader = AttachmentReader(attachment, AttachmentReaderContent.Failed(error)),
                )
            } else {
                current
            }
        }
    }

    /** 图片解码失败（Coil error）：保留该行状态为 READY + `imageDecodeFailed`，等待用户重试。 */
    fun onImageDecodeFailed(fileId: String) {
        val current = stateOf(fileId)
        if (current.transfer != AttachmentTransfer.READY || current.imageDecodeFailed) return
        _state.update { state ->
            state.copy(files = state.files + (fileId to current.copy(imageDecodeFailed = true)))
        }
    }

    // -----------------------------------------------------------------
    // 查看器
    // -----------------------------------------------------------------

    /** 关闭全屏查看器（系统返回/关闭按钮）；聊天仍保持打开。 */
    fun onCloseViewer() {
        _state.update { it.copy(viewer = null) }
    }

    /**
     * 保存当前查看器图片到下载位置（默认相册 `Pictures/Pod`；选了自定义 SAF 目录则写该目录）。
     * 仅在 READY 且未解码失败时执行；结果映射为一次性 notice（已保存/无权限/位置失效/失败）。
     */
    fun onSaveViewerImage() {
        val viewer = _state.value.viewer ?: return
        val attachment = viewer.attachment
        val readyPath = readyPathOrInvalidate(attachment) ?: return
        if (saveJob?.isActive == true) return
        val treeUri = downloadTreeUri()
        val suggestedName = AttachmentLogic.suggestedSaveName(attachment)
        val mime = AttachmentLogic.normalizeMime(attachment.mime)
        saveJob = scope.launch {
            val result = exporter.saveAttachment(
                sourcePath = readyPath,
                suggestedName = suggestedName,
                mime = mime,
                treeUri = treeUri,
            )
            _state.update { it.copy(notice = saveResultNotice(result, attachment, treeUri)) }
        }
    }

    /** 分享当前查看器图片（FileProvider + ACTION_SEND chooser）；失败 → notice「分享失败」。 */
    fun onShareViewerImage() {
        val viewer = _state.value.viewer ?: return
        val attachment = viewer.attachment
        val readyPath = readyPathOrInvalidate(attachment) ?: return
        val mime = AttachmentLogic.normalizeMime(attachment.mime)
        val displayName = AttachmentLogic.exportName(attachment)
        scope.launch {
            // 平台实现会在 FileProvider 映射根内复制一份原始文件名的副本；不得在主线程做整文件 IO。
            val ok = withContext(ioDispatcher) { exporter.share(readyPath, mime, displayName) }
            if (!ok) {
                _state.update { it.copy(notice = uiText(R.string.attachment_error_share_failed)) }
            }
        }
    }

    // -----------------------------------------------------------------
    // 非图片动作弹窗
    // -----------------------------------------------------------------

    /** 执行动作弹窗里的「用其他应用打开」/「分享」；失败给一次性 notice 并关闭弹窗。 */
    fun onFileAction(action: AttachmentFileAction) {
        val attachment = _state.value.fileActions ?: return
        val current = stateOf(attachment.fileId)
        val path = current.path
        if (current.transfer != AttachmentTransfer.READY ||
            path == null ||
            !cache.isValidCopy(attachment.fileId, attachment.size)
        ) {
            // 缓存文件已被清理（外部删除/wipe/LRU 未来策略）：关闭弹窗、回到 IDLE 并提示可重新下载。
            _state.update { state ->
                state.copy(
                    fileActions = null,
                    files = state.files + (attachment.fileId to AttachmentState(attachment.fileId)),
                    notice = AttachmentErrors.unavailable().message,
                )
            }
            return
        }
        val mime = AttachmentLogic.normalizeMime(attachment.mime)
        val displayName = AttachmentLogic.exportName(attachment)
        val failureNotice = when (action) {
            AttachmentFileAction.OPEN -> R.string.attachment_error_no_app
            AttachmentFileAction.SHARE -> R.string.attachment_error_share_failed
        }
        // 先关弹窗，再在 IO 上做平台打开/分享（可能复制整文件）；结果回到 scope 的线程再写 notice。
        _state.update { state -> state.copy(fileActions = null, notice = null) }
        scope.launch {
            val ok = withContext(ioDispatcher) {
                when (action) {
                    AttachmentFileAction.OPEN -> exporter.openExternally(path, mime, displayName)
                    AttachmentFileAction.SHARE -> exporter.share(path, mime, displayName)
                }
            }
            if (!ok) {
                _state.update { state -> state.copy(notice = uiText(failureNotice)) }
            }
        }
    }

    /**
     * 动作弹窗里的「保存到下载位置」：把 READY 缓存副本导出到当前「下载位置」
     * （默认非图片→`下载/Pod`；自定义 SAF→所选目录），不删除缓存、不改 READY 状态。
     * 仅在弹窗目标 READY 且缓存有效时执行；保存中忽略重复调用；失败给一次性 notice 可重试。
     */
    fun onSaveFile() {
        val attachment = _state.value.fileActions ?: return
        val current = stateOf(attachment.fileId)
        val path = current.path
        if (current.transfer != AttachmentTransfer.READY ||
            path == null ||
            !cache.isValidCopy(attachment.fileId, attachment.size)
        ) {
            _state.update { state ->
                state.copy(
                    fileActions = null,
                    files = state.files + (attachment.fileId to AttachmentState(attachment.fileId)),
                    notice = AttachmentErrors.unavailable().message,
                )
            }
            return
        }
        if (saveJob?.isActive == true) return
        val treeUri = downloadTreeUri()
        val suggestedName = AttachmentLogic.suggestedSaveName(attachment)
        val mime = AttachmentLogic.normalizeMime(attachment.mime)
        _state.update { it.copy(fileActions = null) }
        saveJob = scope.launch {
            val result = exporter.saveAttachment(
                sourcePath = path,
                suggestedName = suggestedName,
                mime = mime,
                treeUri = treeUri,
            )
            _state.update { it.copy(notice = saveResultNotice(result, attachment, treeUri)) }
        }
    }

    /** 保存结果的一次性提示；SAVED 文案按自定义目录 / 图片相册 / 非图片下载区分。 */
    private fun saveResultNotice(
        result: AttachmentSaveResult,
        attachment: AttachmentInfo,
        treeUri: String?,
    ): UiMessage = when (result) {
        AttachmentSaveResult.SAVED -> when {
            treeUri != null -> uiText(R.string.attachment_saved_custom)
            AttachmentLogic.isImageAttachment(attachment) -> uiText(R.string.attachment_saved)
            else -> uiText(R.string.attachment_saved_downloads)
        }
        AttachmentSaveResult.PERMISSION_DENIED -> uiText(R.string.attachment_save_permission_denied)
        AttachmentSaveResult.LOCATION_UNAVAILABLE -> uiText(R.string.attachment_save_location_unavailable)
        AttachmentSaveResult.FAILED -> uiText(R.string.attachment_save_failed)
    }

    /** 取消动作弹窗（点外部/返回/取消按钮）。 */
    fun dismissFileActions() {
        _state.update { it.copy(fileActions = null) }
    }

    /** 关闭一次性提示横幅。 */
    fun dismissNotice() {
        _state.update { it.copy(notice = null) }
    }

    // -----------------------------------------------------------------
    // 内部：下载状态机
    // -----------------------------------------------------------------

    private fun stateOf(fileId: String): AttachmentState = _state.value.stateOf(fileId)

    /** 校验可下载性/文件 id；不满足时给一次性 notice 并返回 false。 */
    private fun ensureDownloadable(attachment: AttachmentInfo): Boolean {
        if (!AttachmentLogic.isDownloadable(attachment)) {
            _state.update { it.copy(notice = uiText(R.string.attachment_error_unsupported)) }
            return false
        }
        if (!AttachmentLogic.isValidFileId(attachment.fileId)) {
            _state.update { it.copy(notice = uiText(R.string.attachment_error_invalid)) }
            return false
        }
        return true
    }

    /**
     * 确保附件在本地可用（缓存命中 → 直接 READY；否则下载并校验）。
     *
     * @param openActionsWhenReady 仅非图片点击时 true：就绪后弹动作弹窗（并发中先登记 pending）。
     * @param retryFailed FAILED 时是否允许重试；查看器/图片卡片点击（false）只展示错误，等用户点重试。
     * @param downloadClass core scheduler 类：可见图片自动/预览 Interactive，文件卡下载 ChatAttach。
     * @param origin 自动可见图片 AUTO_PREFETCH；点击/重试/缓存恢复等用户操作 EXPLICIT。
     */
    private fun ensureLocal(
        attachment: AttachmentInfo,
        openActionsWhenReady: Boolean,
        retryFailed: Boolean,
        downloadClass: AttachmentDownloadClass,
        origin: AttachmentDownloadOrigin,
    ) {
        val fileId = attachment.fileId
        val active = inFlight[fileId]
        if (active != null) {
            if (openActionsWhenReady) pendingFileActions += fileId
            attachCardConsumer(active, attachment, downloadClass, origin)
            return
        }
        val current = stateOf(fileId)
        when (current.transfer) {
            AttachmentTransfer.READY -> {
                if (current.imageDecodeFailed) {
                    if (!retryFailed) return
                    cache.delete(fileId)
                    startDownload(attachment, openActionsWhenReady, downloadClass, origin)
                } else if (cache.isValidCopy(fileId, attachment.size)) {
                    if (openActionsWhenReady) {
                        _state.update { current ->
                            // 缓存命中的直接弹窗也必须受同一模态守卫约束（遮罩未消费触摸时仍可能点透下层卡片）。
                            if (current.reader != null || current.viewer != null) current
                            else current.copy(fileActions = attachment)
                        }
                    }
                } else {
                    // READY 但缓存文件丢失/长度不符（外部清理/LRU）：重新下载（按本次入口的 class/origin）。
                    startDownload(attachment, openActionsWhenReady, downloadClass, origin)
                }
            }
            AttachmentTransfer.DOWNLOADING -> {
                if (openActionsWhenReady) pendingFileActions += fileId
            }
            AttachmentTransfer.FAILED -> {
                if (retryFailed) startDownload(attachment, openActionsWhenReady, downloadClass, origin)
            }
            AttachmentTransfer.IDLE -> startDownload(attachment, openActionsWhenReady, downloadClass, origin)
        }
    }

    /** 文件卡入口：创建 UI attempt + 本入口的 class/origin subscription；已有 attempt 也仍向 core 登记。 */
    private fun startDownload(
        attachment: AttachmentInfo,
        openActionsWhenReady: Boolean,
        downloadClass: AttachmentDownloadClass,
        origin: AttachmentDownloadOrigin,
    ) {
        val fileId = attachment.fileId
        if (openActionsWhenReady) pendingFileActions += fileId
        val existing = inFlight[fileId]
        if (existing != null) {
            attachCardConsumer(existing, attachment, downloadClass, origin)
            return
        }
        val attempt = DownloadAttempt(fileId).also { it.cardSubscribed = true }
        if (inFlight.putIfAbsent(fileId, attempt) != null) {
            attachCardConsumer(inFlight[fileId]!!, attachment, downloadClass, origin)
            return
        }
        _state.update { current ->
            current.copy(
                files = current.files + (
                    fileId to AttachmentState(
                        fileId = fileId,
                        transfer = AttachmentTransfer.DOWNLOADING,
                        downloadProgress = AttachmentDownloadProgress(received = 0L, total = null),
                    )
                    ),
            )
        }
        addSubscription(attempt, attachment, DownloadPurpose.CARD, downloadClass, origin)
        startProgressPollingIfNeeded(attempt)
    }

    /**
     * 预览先发起时文件卡加入：补 DOWNLOADING 状态/进度/轮询，并且**仍向 core 登记文件卡 class**
     * （ChatAttach + Explicit）；若 attempt 已有同 class/origin 订阅则去重。
     * auto 已下载的图片被点击时也走这里：新增 Interactive + Explicit 订阅 join 同一 transfer
     * （B9：origin 固定首次来源=AUTO_PREFETCH，不升级）。
     */
    private fun attachCardConsumer(
        attempt: DownloadAttempt,
        attachment: AttachmentInfo,
        downloadClass: AttachmentDownloadClass,
        origin: AttachmentDownloadOrigin,
    ) {
        if (attempt.cardSubscribed) {
            addSubscription(attempt, attachment, DownloadPurpose.CARD, downloadClass, origin)
            return
        }
        attempt.cardSubscribed = true
        val initialProgress = attempt.bestProgress()
        _state.update { current ->
            if (inFlight[attempt.fileId] !== attempt) current
            else current.copy(
                files = current.files + (
                    attempt.fileId to AttachmentState(
                        fileId = attempt.fileId,
                        transfer = AttachmentTransfer.DOWNLOADING,
                        downloadProgress = initialProgress,
                    )
                    ),
            )
        }
        addSubscription(attempt, attachment, DownloadPurpose.CARD, downloadClass, origin)
        startProgressPollingIfNeeded(attempt)
    }

    /**
     * 向 core 登记一个订阅；同 attempt 内 (class, origin) 活跃重复则去重。
     * 只有拿到该订阅自己的 [AttachmentDownload] 句柄后才 await；多个订阅共享 attempt.outcome。
     */
    private fun addSubscription(
        attempt: DownloadAttempt,
        attachment: AttachmentInfo,
        purpose: DownloadPurpose,
        downloadClass: AttachmentDownloadClass,
        origin: AttachmentDownloadOrigin,
    ): DownloadSubscription? {
        if (attempt.finished || attempt.cancelRequested) return null
        val candidate = DownloadSubscription(purpose, downloadClass, origin)
        val (subscription, added) = attempt.addIfAbsent(candidate)
        if (added) {
            subscription.job = scope.launch { runSubscription(attempt, attachment, subscription) }
        }
        return subscription
    }

    private fun DownloadSubscription.completeAckGate() {
        ackGate.complete(Unit)
    }

    /** FFI16：成功订阅在宿主处理完成后只 ack 一次（失败/取消不调用）。 */
    private fun DownloadSubscription.tryAckProcessed() {
        if (acked || !succeeded || !ackGate.isCompleted) return
        synchronized(this) {
            if (acked || !succeeded || !ackGate.isCompleted) return
            acked = true
        }
        try {
            handle?.ackProcessed()
        } catch (_: RuntimeException) {
            // 结果已经交付；ack 失败不改变 UI 状态（core 的 handle drop 兜底）。
        }
    }

    /** 一条 FFI subscription 的等待流程；成功/失败都只通过 attempt 聚合一次。 */
    private suspend fun runSubscription(
        attempt: DownloadAttempt,
        attachment: AttachmentInfo,
        subscription: DownloadSubscription,
    ) {
        val fileId = attempt.fileId
        try {
            if (attempt.finished || attempt.cancelRequested || subscription.cancelRequested) return
            if (cache.isValidCopy(fileId, attachment.size)) {
                subscription.done = true
                completeAttemptSuccess(attempt, attachment, fromCache = true)
                return
            }
            // 每个 subscription 单独向 core 登记（FFI16）：同 key 是否 single-flight 由 DownloadManager 决定。
            val handle = cache.startDownload(attachment, subscription.downloadClass, subscription.origin)
            subscription.handle = handle
            if (subscription.cancelRequested || attempt.cancelRequested || attempt.finished) {
                handle.cancel()
                return
            }
            if (attempt.cardSubscribed) startProgressPollingIfNeeded(attempt)
            val reportedBytes = handle.awaitResult()
            subscription.succeeded = true
            subscription.done = true
            if (attempt.outcome.isCompleted) {
                // 共享结果已先被其它订阅处理：CARD 的 READY/fanout 已完成；PREVIEW 等 decode finally；
                // 若整个 attempt 已失败/取消，这个成功返回的订阅也必须 ack（不挂 permit）。
                if (subscription.purpose == DownloadPurpose.CARD || !attempt.succeededProcessed) {
                    subscription.completeAckGate()
                }
                subscription.tryAckProcessed()
                return
            }
            if (inFlight[fileId] !== attempt) return
            val fileLength = cache.length(fileId)
            if (!AttachmentLogic.isValidDownloadedSize(reportedBytes, fileLength, attachment.size)) {
                cache.delete(fileId)
                // 网络/句柄成功但宿主校验失败：已成功的订阅仍需 ack 以释放 permit（preview 也不再 decode）。
                subscription.completeAckGate()
                subscription.tryAckProcessed()
                failWith(attempt, attachment, AttachmentErrors.sizeMismatch())
                return
            }
            // 每次新写入成功后执行 64MiB/256 文件 LRU；刚写好的当前文件受保护。
            cache.evictToBudget(preserveFileId = fileId)
            completeAttemptSuccess(attempt, attachment, fromCache = false)
        } catch (e: CoreException) {
            subscription.done = true
            onSubscriptionFailure(attempt, attachment, subscription, e.failure)
        } catch (e: CancellationException) {
            subscription.done = true
            subscription.handle?.cancel()
            if (!attempt.outcome.isCompleted) completeCancelled(attempt)
            throw e
        } finally {
            subscription.done = true
            // 没有其它活跃订阅时补一个静默 Cancelled：如 auto Backpressure skip、关闭唯一预览等。
            if (!attempt.outcome.isCompleted && !attempt.hasActiveSubscriptions()) {
                completeCancelled(attempt)
            }
        }
    }

    /** 单订阅失败：auto Backpressure 仅静默 skip；显式 QueueFull 走可重试文案；其它共享失败。 */
    private fun onSubscriptionFailure(
        attempt: DownloadAttempt,
        attachment: AttachmentInfo,
        subscription: DownloadSubscription,
        failure: CoreFailure,
    ) {
        if (attempt.outcome.isCompleted) return
        if (subscription.cancelRequested) return
        if (subscription.origin == AttachmentDownloadOrigin.AUTO_PREFETCH && failure is CoreFailure.Backpressure) {
            // 自动加载 best-effort：不 Failed/不 notice；finally 在无其它订阅时静默回 IDLE。
            return
        }
        when (failure) {
            is CoreFailure.AuthRequired, CoreFailure.Cancelled -> completeCancelled(attempt)
            else -> failWith(attempt, attachment, failure.toAttachmentUiError())
        }
    }

    private fun startProgressPollingIfNeeded(attempt: DownloadAttempt) {
        if (attempt.pollJob != null || !attempt.cardSubscribed || attempt.finished) return
        attempt.pollJob = scope.launch {
            while (isActive) {
                updateDownloadProgress(attempt, attempt.bestProgress())
                delay(progressPollIntervalMs)
            }
        }
    }

    /** 多订阅共享 transfer 进度：取当前所有句柄快照中 received 最大的一个（无句柄时 0/null）。 */
    private fun DownloadAttempt.bestProgress(): AttachmentDownloadProgress {
        var best = AttachmentDownloadProgress(received = 0L, total = null)
        for (sub in snapshot()) {
            val handle = sub.handle ?: continue
            try {
                val snapshot = handle.progress()
                if (snapshot.received > best.received ||
                    (snapshot.received == best.received && best.total == null && snapshot.total != null)
                ) {
                    best = snapshot
                }
            } catch (_: RuntimeException) {
                // 进度快照读取失败不打断状态机；保留此前最好的快照。
            }
        }
        return best
    }

    private fun updateDownloadProgress(attempt: DownloadAttempt, progress: AttachmentDownloadProgress) {
        val fileId = attempt.fileId
        if (inFlight[fileId] !== attempt) return
        _state.update { current ->
            val existing = current.files[fileId] ?: return@update current
            if (existing.transfer != AttachmentTransfer.DOWNLOADING) return@update current
            if (existing.downloadProgress == progress) return@update current
            current.copy(
                files = current.files + (fileId to existing.copy(downloadProgress = progress)),
            )
        }
    }

    private fun completeAttemptSuccess(attempt: DownloadAttempt, attachment: AttachmentInfo, fromCache: Boolean) {
        if (attempt.outcome.isCompleted) return
        if (inFlight[attachment.fileId] !== attempt) return
        // 仅预览的传输不写 files 状态/进度，保留原有 UI 语义。
        if (attempt.cardSubscribed) finishReady(attempt, attachment, fromCache)
        attempt.succeededProcessed = true
        // 成功共享结果已发布：同 transfer 的其它订阅各自等 FFI 完成（不再额外 cancel；permit 覆盖到结果发布）。
        finishAttempt(attempt, TransferOutcome.Success, cancelRemaining = false)
        // FFI16：CARD 成功订阅的宿主处理（cache 校验/LRU/READY/fanout）已完成，现在才 ack。
        for (sub in attempt.snapshot()) {
            when (sub.purpose) {
                DownloadPurpose.CARD -> {
                    sub.completeAckGate()
                    sub.tryAckProcessed()
                }
                // task-74：提前关 reader/clear 可能已 completeAckGate；成功处理完成后补 tryAck（幂等）。
                DownloadPurpose.PREVIEW -> if (sub.ackGate.isCompleted) sub.tryAckProcessed()
            }
        }
    }

    private fun finishReady(attempt: DownloadAttempt, attachment: AttachmentInfo, fromCache: Boolean) {
        val fileId = attachment.fileId
        if (inFlight[fileId] !== attempt) return
        val path = cache.pathFor(fileId)
        val shouldOpenActions = pendingFileActions.remove(fileId)
        _state.update { current ->
            val modalOpen = current.reader != null || current.viewer != null
            current.copy(
                files = current.files + (
                    fileId to AttachmentState(
                        fileId = fileId,
                        transfer = AttachmentTransfer.READY,
                        path = path,
                        fromCache = fromCache,
                    )
                    ),
                // 阅读器/查看器是模态：文件下载完成不能把动作弹窗压上去；未被消费的 pending 也丢弃。
                fileActions = if (shouldOpenActions && !modalOpen) attachment else current.fileActions,
            )
        }
    }

    private fun failWith(attempt: DownloadAttempt, attachment: AttachmentInfo, error: UiError) {
        if (attempt.outcome.isCompleted) return
        if (inFlight[attachment.fileId] !== attempt) return
        pendingFileActions.remove(attachment.fileId)
        if (attempt.cardSubscribed) {
            _state.update { current ->
                current.copy(
                    files = current.files + (
                        attachment.fileId to AttachmentState(
                            fileId = attachment.fileId,
                            transfer = AttachmentTransfer.FAILED,
                            error = error,
                        )
                        ),
                )
            }
        }
        finishAttempt(attempt, TransferOutcome.Failed(error))
    }

    /** 取消/静默回 IDLE（AuthRequired、Cancelled、auto skip）；不弹错误。 */
    private fun completeCancelled(attempt: DownloadAttempt) {
        if (attempt.outcome.isCompleted) return
        pendingFileActions.remove(attempt.fileId)
        if (attempt.cardSubscribed) {
            _state.update { current ->
                if (inFlight[attempt.fileId] !== attempt) current
                else current.copy(
                    files = current.files + (attempt.fileId to AttachmentState(attempt.fileId)),
                )
            }
        }
        finishAttempt(attempt, TransferOutcome.Cancelled)
    }

    /**
     * 完成一个 UI attempt：从 inFlight 移除（允许立即重试）并完成 outcome 只一次。
     * [cancelRemaining] 仅用于失败/取消清理；成功时其它订阅等待同一 FFI transfer 自然完成（不误发取消）。
     */
    private fun finishAttempt(
        attempt: DownloadAttempt,
        outcome: TransferOutcome,
        cancelRemaining: Boolean = true,
    ) {
        if (attempt.outcome.isCompleted) return
        attempt.finished = true
        inFlight.remove(attempt.fileId, attempt)
        attempt.pollJob?.cancel()
        attempt.pollJob = null
        attempt.outcome.complete(outcome)
        if (cancelRemaining) {
            for (sub in attempt.snapshot()) {
                if (!sub.done) {
                    sub.cancelRequested = true
                    sub.handle?.cancel()
                }
            }
        }
    }

    /** 立即取消一个共享尝试（取消文件卡/关闭唯一预览/清空会话）；所有等待者收到同一个 Cancelled。 */
    private fun cancelAttempt(attempt: DownloadAttempt) {
        if (attempt.outcome.isCompleted) {
            inFlight.remove(attempt.fileId, attempt)
            return
        }
        attempt.cancelRequested = true
        attempt.finished = true
        inFlight.remove(attempt.fileId, attempt)
        attempt.pollJob?.cancel()
        attempt.pollJob = null
        for (sub in attempt.snapshot()) {
            if (!sub.done) {
                sub.cancelRequested = true
                sub.handle?.cancel()
            }
            // task-74：取消/清空路径同样关闭 ack gate 并尝试 ack 已成功但尚未 ack 的订阅。
            sub.completeAckGate()
            sub.tryAckProcessed()
        }
        attempt.outcome.complete(TransferOutcome.Cancelled)
    }

    /**
     * 聊天记录清空成功（ChatScreen 在 state.clearRevision 变化后调用）：取消该会话全部附件传输、
     * 保存和覆盖层状态。清空消息不等于清空缓存，磁盘缓存仍按原策略保留；迟到的传输结果由
     * `inFlight` 身份/reader 身份丢弃，不能再弹动作弹窗或把旧 fileId 状态写回。
     */
    fun onConversationCleared() {
        // task-74：先走 releasePreviewLoad（completeAckGate + tryAckProcessed），避免已成功 preview 漏 ack。
        val load = previewLoad
        previewLoad = null
        if (load != null) releasePreviewLoad(load)
        pendingFileActions.clear()
        saveJob?.cancel()
        saveJob = null
        cancelAllTransfers()
        _state.value = AttachmentUiState()
    }

    private fun cancelAllTransfers() {
        val attempts = inFlight.values.toList()
        inFlight.clear()
        for (attempt in attempts) {
            if (attempt.outcome.isCompleted) continue
            attempt.cancelRequested = true
            attempt.finished = true
            attempt.pollJob?.cancel()
            attempt.pollJob = null
            for (sub in attempt.snapshot()) {
                if (!sub.done) {
                    sub.cancelRequested = true
                    sub.handle?.cancel()
                }
                // task-74：清空/离页取消路径也 completeAckGate + tryAckProcessed（已成功未 ack 的订阅）。
                sub.completeAckGate()
                sub.tryAckProcessed()
            }
            attempt.outcome.complete(TransferOutcome.Cancelled)
        }
    }

    /**
     * 离页（ViewModel 清理）：取消全部在途下载与预览 loading（bridge cancel），不把旧结果写盘；
     * 下载状态静默回 IDLE，reader 清空。
     */
    override fun onCleared() {
        // task-74：先走 releasePreviewLoad（completeAckGate + tryAckProcessed），避免已成功 preview 漏 ack。
        val load = previewLoad
        previewLoad = null
        if (load != null) releasePreviewLoad(load)
        pendingFileActions.clear()
        saveJob?.cancel()
        saveJob = null
        cancelAllTransfers()
        _state.update { state ->
            state.copy(
                reader = null,
                files = state.files.mapValues { (_, item) ->
                    if (item.transfer == AttachmentTransfer.DOWNLOADING) AttachmentState(item.fileId) else item
                },
            )
        }
        super.onCleared()
    }

    /**
     * 取当前可用的缓存路径；若查看器图片尚未 READY / 已解码失败 / 缓存失效：
     * - READY 但缓存失效 → 删缓存、回 IDLE、重新 ensure；
     * - 其它状态 → 返回 null（按钮本应禁用；防御性直接忽略）。
     */
    private fun readyPathOrInvalidate(attachment: AttachmentInfo): String? {
        val fileId = attachment.fileId
        if (!AttachmentLogic.isValidFileId(fileId)) return null
        val current = stateOf(fileId)
        val path = current.path
        if (current.transfer != AttachmentTransfer.READY || current.imageDecodeFailed || path == null) return null
        if (cache.isValidCopy(fileId, attachment.size)) return path
        cache.delete(fileId)
        _state.update { state ->
            state.copy(files = state.files + (fileId to AttachmentState(fileId)))
        }
        ensureLocal(
            attachment,
            openActionsWhenReady = false,
            retryFailed = false,
            downloadClass = if (AttachmentLogic.isImageAttachment(attachment)) {
                AttachmentDownloadClass.INTERACTIVE
            } else {
                AttachmentDownloadClass.CHAT_ATTACH
            },
            origin = AttachmentDownloadOrigin.EXPLICIT,
        )
        return null
    }
}
