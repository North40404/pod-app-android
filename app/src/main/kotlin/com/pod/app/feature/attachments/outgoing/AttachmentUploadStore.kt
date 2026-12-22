package com.pod.app.feature.attachments.outgoing

import com.pod.app.R
import com.pod.app.bridge.AttachmentLimits
import com.pod.app.bridge.AttachmentUploadError
import com.pod.app.bridge.AttachmentUploadRequest
import com.pod.app.bridge.AttachmentUploadView
import com.pod.app.bridge.AttachmentUsage
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.feature.attachments.AttachmentLogic
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 账号级待发附件快照（conversationId → 有序 items；notice 也是按会话）。 */
data class AttachmentUploadStoreState(
    val conversations: Map<String, List<PendingAttachment>> = emptyMap(),
    val notices: Map<String, UiMessage> = emptyMap(),
    val limits: AttachmentLimits = AttachmentLimits.Defaults,
    val usage: AttachmentUsage? = null,
) {
    fun itemsFor(conversationId: String): List<PendingAttachment> = conversations[conversationId].orEmpty()
    fun noticeFor(conversationId: String): UiMessage? = notices[conversationId]
    fun pendingCount(conversationId: String): Int = itemsFor(conversationId).size
}

/**
 * 账号级待发附件/上传状态协调器（T6 Android）。
 *
 * - 状态不绑定单个 ChatViewModel：按 conversationId 保存在此，切换会话后上传继续、切回仍可见；
 * - 由 Activity 级 [AttachmentUploadHostViewModel] 持有（旋转保留；进程死丢失，不落盘恢复）；
 * - 订阅 `AttachmentUploadUpdated` 更新进度/Queued/Failed/Expired；订阅 sessionState 在登出/换号时清空
 *   所有会话与 staging（依赖 core upload manager 的 epoch dispose，不拿旧 token 发 DELETE）；
 * - H3：5xx/transport/429 自动重试（共享 attempt 预算、429 pause、5xx 尾插）全在 core UploadManager；
 *   本 store 只消费 queued(attempt+1,error 保留)/最终 failed 事件与用户手动 retry，不做任何自动 retry；
 * - 负责 SAF staging 入队、文件大小/≤10/最新 usage quota 预检、整批拒绝、TTL 本地兜底与取消/重试/移除。
 */
class AttachmentUploadStore(
    private val client: PodCoreClient,
    private val staging: AttachmentStaging?,
    private val scope: CoroutineScope,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val newLocalId: () -> String = { "att-" + UUID.randomUUID().toString() },
) {
    private val _state = MutableStateFlow(AttachmentUploadStoreState())
    val state: StateFlow<AttachmentUploadStoreState> = _state.asStateFlow()

    private val addMutex = Mutex()
    private var expiryJob: Job? = null

    @Volatile
    private var scopeAccountId: String? = null

    /** start 返回前可能已有 upload event 到达：按 uploadId 暂存，映射 uploadId 后重放（避免竞态丢首条事件）。 */
    private val orphanUploadViews = ConcurrentHashMap<Long, AttachmentUploadView>()

    @Volatile
    private var awaitingStartViews: Boolean = false

    init {
        // 先注册事件收集，再进行首次 session 状态处理（StateFlow 会同步给出当前值）。
        scope.launch {
            client.events.collect { event ->
                if (event is CoreEvent.AttachmentUploadUpdated) {
                    onUploadUpdated(event.upload)
                }
            }
        }
        scope.launch { client.sessionState.collect(::onSessionState) }
    }

    // -----------------------------------------------------------------
    // session 作用域
    // -----------------------------------------------------------------

    private fun onSessionState(session: SessionState) {
        val nextAccountId = (session as? SessionState.Authenticated)?.account?.accountId
        if (nextAccountId == scopeAccountId) return
        scopeAccountId = nextAccountId
        clearScope()
    }

    /** 登出/换号：立即清所有会话 items/notices、删 staging；旧上传由 core epoch dispose 终止。 */
    private fun clearScope() {
        val old = _state.value.conversations.values.flatten()
        expiryJob?.cancel()
        expiryJob = null
        awaitingStartViews = false
        orphanUploadViews.clear()
        _state.value = AttachmentUploadStoreState()
        val paths = old.mapNotNull { it.stagedPath }
        if (paths.isNotEmpty()) {
            scope.launch {
                for (path in paths) {
                    try {
                        staging?.delete(path)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // staging 清理 best-effort；失败不影响账号状态清空。
                    }
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // 添加入口（SAF 选中 URI 列表 → staging → start task）
    // -----------------------------------------------------------------

    /**
     * 选择器返回后调用；整批原子准入：existing items + selected > maxAttachments → 整批拒绝。
     * 内部在 store scope 执行（旋转/切换会话不会取消）；state 立即出现 Preparing 占位。
     */
    fun addAttachments(conversationId: String, locators: List<String>) {
        if (locators.isEmpty()) return
        scope.launch {
            addMutex.withLock { addAttachmentsLocked(conversationId, locators) }
        }
    }

    private suspend fun addAttachmentsLocked(conversationId: String, locators: List<String>) {
        val scopeAtStart = scopeAccountId ?: return
        val stage = staging
        if (stage == null) {
            setNotice(conversationId, uiText(R.string.attachment_upload_error_staging))
            return
        }
        val localIds = locators.map { newLocalId() }
        val placeholders = localIds.mapIndexed { index, localId ->
            PendingAttachment(
                localId = localId,
                conversationId = conversationId,
                displayName = fallbackDisplayName(locators[index]),
                state = PendingAttachmentState.PREPARING,
            )
        }
        _state.update { state ->
            state.copy(
                conversations = state.conversations + (conversationId to (state.itemsFor(conversationId) + placeholders)),
                notices = state.notices - conversationId,
            )
        }

        // 最新 limits/usage：只有 refresh 成功得到的 usage 才用于本地 quota 拦截（Q10）。
        val fresh = refreshLimitsAndUsage() ?: return
        if (scopeAccountId != scopeAtStart) {
            // session 已变：state 已 clearScope；staged 文件若在 clear 后才产生会在下面删除。
            return
        }
        // 本地 ≤N 计数：按「当前 state」重算（refresh 期间移除旧项也正确），且 EXPIRED 不占名额
        // （契约 §2.3 明列 Preparing/Queued/Uploading/Ready/Failed；TTL 过期后应可重新选择）。
        val newIdSet = localIds.toSet()
        val currentItems = _state.value.itemsFor(conversationId)
        val existingCount = currentItems.count {
            it.localId !in newIdSet && it.state != PendingAttachmentState.EXPIRED &&
                it.state != PendingAttachmentState.CANCELLED
        }
        // refresh 是 suspend：等 limits 时用户可能移除了刚插入的 Preparing 占位；只按仍存在的计。
        val liveNewCount = currentItems.count { it.localId in newIdSet }
        if (existingCount + liveNewCount > fresh.limits.maxAttachmentsPerMessage) {
            removeItems(conversationId, newIdSet)
            setNotice(
                conversationId,
                uiText(R.string.attachment_upload_notice_too_many, fresh.limits.maxAttachmentsPerMessage),
            )
            return
        }

        val maxBytes = fresh.limits.fileMaxBytes
        val accepted = mutableListOf<PendingAttachment>()
        val rejected = mutableListOf<UiMessage>()
        for ((index, locator) in locators.withIndex()) {
            val localId = localIds[index]
            if (!hasItem(conversationId, localId)) continue
            val info = try {
                stage.inspect(locator)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                removeItems(conversationId, setOf(localId))
                rejected += uiText(R.string.attachment_upload_notice_file_read, fallbackDisplayName(locator))
                continue
            }
            updateItem(conversationId, localId) {
                it.copy(
                    displayName = info.displayName,
                    mimeType = info.mimeType,
                    sizeBytes = info.declaredSize ?: 0L,
                )
            }
            if (info.declaredSize != null && info.declaredSize > maxBytes) {
                removeItems(conversationId, setOf(localId))
                rejected += uiText(
                    R.string.attachment_upload_notice_too_large,
                    info.displayName,
                    displaySize(maxBytes),
                )
                continue
            }
            val result = try {
                stage.stage(info, localId, maxBytes)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                AttachmentStageResult.Rejected("staging_failed", info.displayName)
            }
            when (result) {
                is AttachmentStageResult.Success -> {
                    if (!hasItem(conversationId, localId) || scopeAccountId != scopeAtStart) {
                        stage.delete(result.path)
                        continue
                    }
                    updateItem(conversationId, localId) {
                        it.copy(
                            sizeBytes = result.sizeBytes,
                            mimeType = result.mimeType ?: it.mimeType,
                            stagedPath = result.path,
                        )
                    }
                    _state.value.itemsFor(conversationId)
                        .firstOrNull { it.localId == localId }
                        ?.let { accepted += it }
                }
                is AttachmentStageResult.Rejected -> {
                    removeItems(conversationId, setOf(localId))
                    rejected += if (result.code == "too_large") {
                        uiText(
                            R.string.attachment_upload_notice_too_large,
                            result.displayName,
                            displaySize(maxBytes),
                        )
                    } else {
                        uiText(R.string.attachment_upload_notice_file_read, result.displayName)
                    }
                }
            }
        }

        val liveAccepted = accepted.mapNotNull { item ->
            _state.value.itemsFor(conversationId).firstOrNull { it.localId == item.localId }
        }
        val dropped = accepted.filter { item -> liveAccepted.none { it.localId == item.localId } }
        for (item in dropped) item.stagedPath?.let { stage.delete(it) }
        if (liveAccepted.isEmpty()) {
            rejected.firstOrNull()?.let { setNotice(conversationId, it) }
            return
        }
        if (scopeAccountId != scopeAtStart) {
            for (item in liveAccepted) item.stagedPath?.let { stage.delete(it) }
            return
        }

        // quota：仅基于本次刚 refresh 成功的 usage 明确超才本地拦；不因旧缓存拦。
        val freshUsage = fresh.usage
        if (freshUsage != null) {
            val quota = when {
                freshUsage.quotaBytes > 0L -> freshUsage.quotaBytes
                fresh.limits.attachmentQuotaBytes > 0L -> fresh.limits.attachmentQuotaBytes
                else -> 0L
            }
            val total = liveAccepted.sumOf { it.sizeBytes }
            if (quota > 0L && freshUsage.usedBytes >= 0L && total > quota - freshUsage.usedBytes) {
                for (item in liveAccepted) item.stagedPath?.let { stage.delete(it) }
                removeItems(conversationId, liveAccepted.map { it.localId }.toSet())
                setNotice(
                    conversationId,
                    uiText(
                        R.string.attachment_upload_notice_quota,
                        displaySize(freshUsage.usedBytes),
                        displaySize(quota),
                    ),
                )
                return
            }
        }

        val requests = liveAccepted.map { item ->
            AttachmentUploadRequest(
                conversationId = conversationId,
                sourcePath = requireNotNull(item.stagedPath),
                displayName = item.displayName,
                declaredSize = item.sizeBytes.takeIf { it > 0L },
            )
        }
        awaitingStartViews = true
        val views = try {
            client.startAttachmentUploads(requests)
        } catch (e: CoreException) {
            awaitingStartViews = false
            orphanUploadViews.clear()
            for (item in liveAccepted) item.stagedPath?.let { stage.delete(it) }
            removeItems(conversationId, liveAccepted.map { it.localId }.toSet())
            val message = if (e.failure is CoreFailure.Backpressure) {
                uiText(R.string.attachment_upload_notice_queue_full)
            } else {
                e.failure.toAttachmentUploadMessage()
            }
            setNotice(conversationId, message)
            return
        }
        if (views.size != liveAccepted.size || scopeAccountId != scopeAtStart) {
            awaitingStartViews = false
            orphanUploadViews.clear()
            // start 往返期间会话已清/账号已变/返回数量异常：这些 view 已无本地 item，必须 cancel 掉，
            // 否则它们会在 FFI UploadManager 里成为无人跟踪的孤儿并占 per-conv ≤N。
            for (view in views) cancelOrphanStartedUpload(view.uploadId)
            for (item in liveAccepted) item.stagedPath?.let { stage.delete(it) }
            if (views.size != liveAccepted.size) {
                removeItems(conversationId, liveAccepted.map { it.localId }.toSet())
                setNotice(conversationId, uiText(R.string.attachment_upload_notice_start_failed))
            }
            return
        }
        for ((index, view) in views.withIndex()) {
            val localId = liveAccepted[index].localId
            // start 是 suspend：等待期间用户可移除 PREPARING 项（uploadId 还是 null，remove 时无法 cancel）；
            // 返回后若 localId 已不存在/账号已切，取消刚建的 upload，避免孤儿。
            if (scopeAccountId != scopeAtStart || !hasItem(conversationId, localId)) {
                cancelOrphanStartedUpload(view.uploadId)
                continue
            }
            applyUploadView(conversationId, localId, view)
            // 若 start 返回前已有该 uploadId 的事件被暂存，则映射 uploadId 后立即重放（可能比初始 queued 更新）。
            orphanUploadViews.remove(view.uploadId)?.let { buffered ->
                applyUploadView(conversationId, localId, buffered)
            }
        }
        awaitingStartViews = false
        orphanUploadViews.clear()
        rejected.firstOrNull()?.let { setNotice(conversationId, it) }
        rescheduleExpiry()
    }

    // -----------------------------------------------------------------
    // 取消 / 重试 / 移除 / 发送消费
    // -----------------------------------------------------------------

    /**
     * 取消或移除项：本地先移除（事件迟到按 uploadId 找不到即忽略），
     * 然后删 staging（若有）并 best-effort 调用 cancel（Ready 由 core best-effort DELETE）。
     */
    fun removeAttachment(conversationId: String, localId: String) {
        val item = _state.value.itemsFor(conversationId).firstOrNull { it.localId == localId } ?: return
        removeItems(conversationId, setOf(localId))
        rescheduleExpiry()
        scope.launch {
            try {
                item.stagedPath?.let { staging?.delete(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // staging 删除 best-effort。
            }
            item.uploadId?.let { uploadId ->
                try {
                    client.cancelAttachmentUpload(uploadId)
                } catch (_: CoreException) {
                    // 取消失败不恢复 UI 项；核心 TTL/GC 兜底。
                }
            }
        }
    }

    fun retryAttachment(conversationId: String, localId: String) {
        val item = _state.value.itemsFor(conversationId).firstOrNull { it.localId == localId } ?: return
        val uploadId = item.uploadId ?: return
        if (!item.canRetry) return
        scope.launch {
            try {
                val view = client.retryAttachmentUpload(uploadId)
                if (hasItem(conversationId, localId)) {
                    applyUploadView(conversationId, localId, view)
                }
            } catch (e: CoreException) {
                setNotice(conversationId, e.failure.toAttachmentUploadMessage())
            }
        }
    }

    /** 发送入口成功建立乐观行并准备提交时调用：按选择顺序的 Ready 项从待发区移除，不 cancel。 */
    fun consumeForSend(conversationId: String, localIds: List<String>) {
        if (localIds.isEmpty()) return
        removeItems(conversationId, localIds.toSet())
        rescheduleExpiry()
    }

    fun dismissNotice(conversationId: String) {
        _state.update { it.copy(notices = it.notices - conversationId) }
    }

    // -----------------------------------------------------------------
    // 上传事件 / TTL
    // -----------------------------------------------------------------

    private fun onUploadUpdated(view: AttachmentUploadView) {
        val item = _state.value.conversations.values.asSequence().flatten()
            .firstOrNull { it.uploadId == view.uploadId }
        if (item == null) {
            if (awaitingStartViews && orphanUploadViews.size < 128) {
                orphanUploadViews[view.uploadId] = view
            }
            return
        }
        applyUploadView(item.conversationId, item.localId, view)
    }

    private fun applyUploadView(conversationId: String, localId: String, view: AttachmentUploadView) {
        val current = _state.value.itemsFor(conversationId).firstOrNull { it.localId == localId } ?: return
        val mapped = view.state.toPendingAttachmentState()
        if (mapped == null) {
            // core 侧 cancelled：本地移除 + 删 staging。
            removeItems(conversationId, setOf(localId))
            current.stagedPath?.let { path ->
                scope.launch {
                    try { staging?.delete(path) } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                }
            }
            rescheduleExpiry()
            return
        }
        val safeState = if (mapped == PendingAttachmentState.READY && view.attachment == null) {
            PendingAttachmentState.FAILED
        } else {
            mapped
        }
        val safeError = if (safeState == PendingAttachmentState.FAILED && view.error == null && mapped == PendingAttachmentState.READY) {
            AttachmentUploadError("invalid", "ready without attachment", retryable = false, retryAfterMs = null)
        } else {
            view.error
        }
        val next = current.copy(
            state = safeState,
            progressBytes = view.bytesSent,
            sizeBytes = if (view.totalBytes > 0L) view.totalBytes else current.sizeBytes,
            uploadId = view.uploadId,
            attachment = view.attachment ?: current.attachment,
            expiresAtMs = view.expiresAtMs ?: current.expiresAtMs,
            error = safeError,
            attempt = view.attempt,
        )
        val stagedToDelete: String? = if (safeState == PendingAttachmentState.READY) {
            current.stagedPath
        } else {
            null
        }
        updateItem(conversationId, localId) {
            if (stagedToDelete != null) next.copy(stagedPath = null) else next
        }
        if (stagedToDelete != null) {
            scope.launch {
                try { staging?.delete(stagedToDelete) } catch (e: CancellationException) { throw e } catch (_: Exception) { }
            }
        }
        // H3：5xx/transport/429 自动重试完全归 core UploadManager。这里只消费 queued（attempt 已是下一次、
        // error 保留最近错误）与最终 failed（retryable 仅表示可手动重试）事件；不得再调 retry API 自动重试。
        if (safeState == PendingAttachmentState.READY) {
            // upload 200 已更新 core 的 usage 缓存；异步同步到 store（不影响发送门）。
            scope.launch {
                try {
                    val usage = client.attachmentUsage()
                    _state.update { it.copy(usage = usage) }
                } catch (_: CoreException) {
                    // usage 仅为展示/quota 预检辅助；下一次 add 重新 refresh。
                }
            }
        }
        rescheduleExpiry()
    }

    /** 测试/内部 TTL 到点处理：READY 且有 expiresAt <= now → EXPIRED。 */
    internal fun expireDueAt(nowMs: Long = now()) {
        var changed = false
        _state.update { state ->
            val next = state.conversations.mapValues { (_, list) ->
                val (newList, didChange) = AttachmentSendLogic.expireDue(list, nowMs)
                changed = changed || didChange
                newList
            }
            if (changed) state.copy(conversations = next) else state
        }
        rescheduleExpiry()
    }

    private fun rescheduleExpiry() {
        expiryJob?.cancel()
        expiryJob = null
        val nowMs = now()
        val nextExpiry = _state.value.conversations.values.asSequence().flatten()
            .filter { it.state == PendingAttachmentState.READY && it.expiresAtMs != null }
            .mapNotNull { it.expiresAtMs }
            .minOrNull() ?: return
        expiryJob = scope.launch {
            val waitMs = (nextExpiry - now()).coerceAtLeast(0L)
            if (waitMs > 0L) delay(waitMs)
            expireDueAt(maxOf(nextExpiry, now()))
        }
    }

    // -----------------------------------------------------------------
    // limits / usage
    // -----------------------------------------------------------------

    private data class LimitsUsage(val limits: AttachmentLimits, val usage: AttachmentUsage?)

    private suspend fun refreshLimitsAndUsage(): LimitsUsage? {
        val account = scopeAccountId ?: return null
        val limits = try {
            client.refreshAttachmentLimits()
        } catch (e: CoreException) {
            try {
                client.attachmentLimits()
            } catch (_: CoreException) {
                _state.value.limits
            }
        }
        if (scopeAccountId != account) return null
        _state.update { it.copy(limits = limits) }
        val usage = try {
            client.refreshAttachmentUsage()
        } catch (_: CoreException) {
            // 只有「最新 refresh 成功」的 usage 才允许用于本地 quota 拦截（Q10）。
            null
        }
        if (scopeAccountId != account) return null
        if (usage != null) _state.update { it.copy(usage = usage) }
        return LimitsUsage(limits, usage)
    }

    // -----------------------------------------------------------------
    // 小工具
    // -----------------------------------------------------------------

    private fun hasItem(conversationId: String, localId: String): Boolean =
        _state.value.itemsFor(conversationId).any { it.localId == localId }

    private fun updateItem(
        conversationId: String,
        localId: String,
        transform: (PendingAttachment) -> PendingAttachment,
    ) {
        _state.update { state ->
            val list = state.itemsFor(conversationId)
            if (list.none { it.localId == localId }) return@update state
            state.copy(
                conversations = state.conversations + (conversationId to list.map {
                    if (it.localId == localId) transform(it) else it
                }),
            )
        }
    }

    private fun removeItems(conversationId: String, ids: Set<String>) {
        if (ids.isEmpty()) return
        _state.update { state ->
            val remaining = state.itemsFor(conversationId).filterNot { it.localId in ids }
            val conversations = if (remaining.isEmpty()) {
                state.conversations - conversationId
            } else {
                state.conversations + (conversationId to remaining)
            }
            state.copy(conversations = conversations)
        }
    }

    private fun setNotice(conversationId: String, message: UiMessage) {
        _state.update { it.copy(notices = it.notices + (conversationId to message)) }
    }

    private fun fallbackDisplayName(locator: String): String {
        val raw = locator.substringAfterLast('/').substringAfterLast(':').trim()
        return raw.ifBlank { "附件" }.take(120)
    }

    private fun displaySize(bytes: Long): String = AttachmentLogic.formatFileSize(bytes) ?: "$bytes B"

    /**
     * start 已建立但本地 item 已消失（往返中移除/切号）：best-effort cancel。
     * queued/uploading 取消只停止上传；Ready 的 cancel 会 best-effort DELETE（此时从未发送，应被清理）。
     */
    private suspend fun cancelOrphanStartedUpload(uploadId: Long) {
        try {
            client.cancelAttachmentUpload(uploadId)
        } catch (_: CoreException) {
            // 孤儿清理 best-effort；core 的 TTL/epoch 兜底。
        }
    }

}
