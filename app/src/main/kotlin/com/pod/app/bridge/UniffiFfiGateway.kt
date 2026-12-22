package com.pod.app.bridge

import com.pod.core.FfiAccountInfo
import com.pod.core.FfiAgentSummary
import com.pod.core.FfiAttachmentDownload
import com.pod.core.FfiAttachmentCleanupPreview
import com.pod.core.FfiAttachmentCleanupResult
import com.pod.core.FfiAttachmentLimits
import com.pod.core.FfiAttachmentProgress
import com.pod.core.FfiAttachmentUploadRequest
import com.pod.core.FfiAttachmentUploadView
import com.pod.core.FfiAttachmentUsage
import com.pod.core.FfiAuthSession
import com.pod.core.FfiConversationSummary
import com.pod.core.FfiCore
import com.pod.core.FfiCoreConfig
import com.pod.core.FfiDeviceInfo
import com.pod.core.FfiDownloadClass
import com.pod.core.FfiDownloadOrigin
import com.pod.core.FfiEvent
import com.pod.core.FfiGroupSettings
import com.pod.core.FfiGroupSettingsPatch
import com.pod.core.FfiKeyStore
import com.pod.core.FfiLoginResult
import com.pod.core.FfiMessage
import com.pod.core.FfiMessageContextWindow
import com.pod.core.FfiMessagePage
import com.pod.core.FfiMoment
import com.pod.core.FfiMomentPage
import com.pod.core.FfiNewDeviceEnrollment
import com.pod.core.FfiOlderHistoryOutcome
import com.pod.core.FfiPendingRequest
import com.pod.core.FfiPendingWarm
import com.pod.core.FfiWarmStartOutcome
import com.pod.core.FfiSecretStore
import com.pod.core.FfiStoredIdentity

/**
 * 生产 [FfiGateway]：直接包装生成的 `com.pod.core.FfiCore`。
 *
 * 不做任何业务判断/重试/事件处理；异常原样抛出（`FfiException`/JNA 加载错误）由
 * [UniffiPodCoreClient] 映射。线程安全由调用方 `ffiGate` 保证。
 */
class UniffiFfiGateway : FfiGateway {
    override fun startWithStores(
        config: FfiCoreConfig,
        keyStore: FfiKeyStore,
        secretStore: FfiSecretStore,
    ): FfiCoreHandle = UniffiFfiCoreHandle(
        FfiCore.startWithStores(config, keyStore, secretStore),
    )
}

/** `FfiCore` 句柄适配；方法逐一转发（同步）。 */
internal class UniffiFfiCoreHandle(
    private val core: FfiCore,
) : FfiCoreHandle {
    override fun configureServer(baseUrl: String) = core.configureServer(baseUrl)

    override fun setDevicePlatform(platform: String?) = core.setDevicePlatform(platform)

    override fun storedIdentity(): FfiStoredIdentity? = core.storedIdentity()

    override fun pollEvents(max: UInt): List<FfiEvent> = core.pollEvents(max)

    override fun shutdown() = core.shutdown()

    override fun isRunning(): Boolean = core.isRunning()

    override fun loginPassword(accountId: String, password: String): FfiLoginResult =
        core.loginPassword(accountId, password)

    override fun autoLogin(): FfiLoginResult = core.autoLogin()

    override fun register(
        password: String,
        nickname: String?,
        inviteCode: String?,
    ): FfiAuthSession = core.register(password, nickname, inviteCode)

    override fun recover(recoverySeed: String, newPassword: String): FfiAuthSession =
        core.recover(recoverySeed, newPassword)

    override fun logout() = core.logout()

    override fun wipe() = core.wipe()

    override fun listDeviceRequests(): List<FfiPendingRequest> = core.listDeviceRequests()

    override fun approveDeviceRequest(requestId: String) = core.approveDeviceRequest(requestId)

    override fun rejectDeviceRequest(requestId: String) = core.rejectDeviceRequest(requestId)

    override fun listDevices(): List<FfiDeviceInfo> = core.listDevices()

    override fun revokeDevice(deviceId: String) = core.revokeDevice(deviceId)

    override fun purgeDevice(deviceId: String) = core.purgeDevice(deviceId)

    override fun renameDevice(deviceId: String, name: String): FfiDeviceInfo =
        core.renameDevice(deviceId, name)

    override fun updateProfile(nickname: String?, avatar: String?): FfiAccountInfo =
        core.updateProfile(nickname, avatar)

    override fun beginDeviceEnrollment(
        accountId: String,
        password: String,
    ): FfiNewDeviceEnrollment = core.beginDeviceEnrollment(accountId, password)

    override fun pollDeviceEnrollment(requestId: String): FfiNewDeviceEnrollment =
        core.pollDeviceEnrollment(requestId)

    override fun completeDeviceEnrollment(requestId: String): FfiAuthSession =
        core.completeDeviceEnrollment(requestId)

    override fun cancelDeviceEnrollment(requestId: String) = core.cancelDeviceEnrollment(requestId)

    override fun refreshSync(): Long = core.refreshSync()

    override fun refreshConversations(limit: UInt): List<FfiConversationSummary> =
        core.refreshConversations(limit)

    override fun conversations(limit: UInt): List<FfiConversationSummary> = core.conversations(limit)

    override fun conversationsIncludingHidden(limit: UInt): List<FfiConversationSummary> =
        core.conversationsIncludingHidden(limit)

    override fun hideConversation(conversationId: String, atMs: Long) =
        core.hideConversation(conversationId, atMs)

    override fun unhideConversation(conversationId: String) = core.unhideConversation(conversationId)

    override fun setConversationPinned(conversationId: String, pinned: Boolean, atMs: Long) =
        core.setConversationPinned(conversationId, pinned, atMs)

    override fun setConversationMuted(conversationId: String, muted: Boolean) =
        core.setConversationMuted(conversationId, muted)

    override fun readMessageContext(
        conversationId: String,
        targetMessageId: String,
        targetSeq: Long,
        limit: UInt,
    ): FfiMessageContextWindow = core.readMessageContext(
        conversationId,
        targetMessageId,
        targetSeq,
        limit,
    )

    override fun clearConversationMessages(conversationId: String): UInt =
        core.clearConversationMessages(conversationId)

    override fun clearAllConversationMessages(): UInt = core.clearAllConversationMessages()

    override fun messagesLatest(conversationId: String, limit: UInt): FfiMessagePage =
        core.messagesLatest(conversationId, limit)

    override fun messagesBefore(
        conversationId: String,
        beforeSeq: Long,
        limit: UInt,
    ): FfiMessagePage = core.messagesBefore(conversationId, beforeSeq, limit)

    override fun pendingWarmStarts(): List<FfiPendingWarm> = core.pendingWarmStarts()

    override fun warmStartConversation(conversationId: String): FfiWarmStartOutcome =
        core.warmStartConversation(conversationId)

    override fun loadOlderMessages(
        conversationId: String,
        beforeSeq: Long,
        limit: UInt,
    ): FfiOlderHistoryOutcome = core.loadOlderMessages(conversationId, beforeSeq, limit)

    override fun sendText(
        conversationId: String,
        text: String,
        clientMsgId: String,
        replyToMessageId: String?,
    ): FfiMessage = core.sendText(conversationId, text, clientMsgId, replyToMessageId)

    override fun retrySend(clientMsgId: String): FfiMessage = core.retrySend(clientMsgId)

    override fun markRead(conversationId: String, readSeq: Long) = core.markRead(conversationId, readSeq)

    override fun setTyping(conversationId: String, typing: Boolean) = core.setTyping(conversationId, typing)

    override fun downloadAttachmentToPath(fileId: String, destPath: String): Long =
        core.downloadAttachmentToPath(fileId, destPath).toLong()

    override fun startAttachmentDownloadToPath(
        fileId: String,
        destPath: String,
    ): FfiAttachmentDownloadHandle =
        UniffiFfiAttachmentDownloadHandle(core.startAttachmentDownloadToPath(fileId, destPath))

    override fun startAttachmentDownloadWithClass(
        fileId: String,
        destPath: String,
        downloadClass: FfiDownloadClass,
        downloadOrigin: FfiDownloadOrigin,
    ): FfiAttachmentDownloadHandle = UniffiFfiAttachmentDownloadHandle(
        core.startAttachmentDownloadWithClass(fileId, destPath, downloadClass, downloadOrigin),
    )

    // ---- H1 / FFI17 sync maintenance scheduler ----

    override fun syncSchedulerEnqueueBackfill(conversationId: String, afterSeq: Long, untilSeq: Long) =
        core.syncSchedulerEnqueueBackfill(conversationId, afterSeq, untilSeq)

    override fun syncSchedulerUpdateWarmCandidates(candidates: List<PendingWarm>) =
        core.syncSchedulerUpdateWarmCandidates(candidates.map { it.toFfiPendingWarm() })

    override fun syncSchedulerHintWarmStart(conversationId: String, foreground: Boolean) =
        core.syncSchedulerHintWarmStart(conversationId, foreground)

    override fun syncSchedulerOnTrigger(trigger: SyncSchedulerTrigger) =
        core.syncSchedulerOnTrigger(trigger.toFfi())

    override fun syncSchedulerNext(nowMs: Long): SyncSchedulerPoll =
        core.syncSchedulerNext(nowMs.toULong()).toBridge()

    override fun syncSchedulerReportBackfill(
        jobId: Long,
        nowMs: Long,
        result: BackfillResult,
    ): List<SyncSchedulerEffect> = core.syncSchedulerReportBackfill(
        jobId.toULong(),
        nowMs.toULong(),
        result.toFfiBackfillResult(),
    ).map { it.toBridge() }

    override fun syncSchedulerReportBackfillError(
        jobId: Long,
        nowMs: Long,
        failure: SyncFailureFacts,
    ): List<SyncSchedulerEffect> = core.syncSchedulerReportBackfillError(
        jobId.toULong(),
        nowMs.toULong(),
        failure.toFfi(),
    ).map { it.toBridge() }

    override fun syncSchedulerReportWarm(
        jobId: Long,
        nowMs: Long,
        result: WarmStartOutcome,
    ): List<SyncSchedulerEffect> = core.syncSchedulerReportWarm(
        jobId.toULong(),
        nowMs.toULong(),
        result.toFfiWarmStartOutcome(),
    ).map { it.toBridge() }

    override fun syncSchedulerReportWarmError(
        jobId: Long,
        nowMs: Long,
        failure: SyncFailureFacts,
    ): List<SyncSchedulerEffect> = core.syncSchedulerReportWarmError(
        jobId.toULong(),
        nowMs.toULong(),
        failure.toFfi(),
    ).map { it.toBridge() }

    override fun syncSchedulerReset() = core.syncSchedulerReset()

    override fun backfillConversation(
        conversationId: String,
        afterSeq: Long,
        untilSeq: Long,
        limit: UInt,
    ): BackfillResult {
        val result = core.backfillConversation(conversationId, afterSeq, untilSeq, limit)
        return BackfillResult(
            fetched = result.fetched.toInt(),
            applied = result.applied.toInt(),
            lastSeq = result.lastSeq,
            complete = result.complete,
        )
    }

    override fun listAgents(): List<FfiAgentSummary> = core.listAgents()

    override fun createAgent(name: String, visibility: String): FfiAgentSummary =
        core.createAgent(name, visibility)

    override fun updateAgent(
        agentId: String,
        name: String?,
        avatar: String?,
        visibility: String?,
    ): FfiAgentSummary = core.updateAgent(agentId, name, avatar, visibility)

    override fun deleteAgent(agentId: String) = core.deleteAgent(agentId)

    override fun ensureDmAgentConversation(agentId: String): String =
        core.ensureDmAgentConversation(agentId)

    override fun createGroup(
        name: String,
        agentIds: List<String>,
        settings: FfiGroupSettingsPatch?,
    ): FfiConversationSummary = core.createGroup(name, agentIds, settings)

    override fun renameGroup(groupId: String, name: String): FfiConversationSummary =
        core.renameGroup(groupId, name)

    override fun updateGroupSettings(groupId: String, patch: FfiGroupSettingsPatch): FfiGroupSettings =
        core.updateGroupSettings(groupId, patch)

    override fun addGroupAgent(groupId: String, agentId: String): FfiConversationSummary =
        core.addGroupAgent(groupId, agentId)

    override fun removeGroupMember(
        groupId: String,
        memberKind: String,
        memberId: String,
    ): FfiConversationSummary = core.removeGroupMember(groupId, memberKind, memberId)

    override fun dissolveGroup(groupId: String) = core.dissolveGroup(groupId)

    override fun listMoments(limit: UInt, cursor: String?): FfiMomentPage = core.listMoments(limit, cursor)

    override fun createMoment(text: String, agentId: String?): FfiMoment = core.createMoment(text, agentId)

    override fun updateMoment(momentId: String, text: String): FfiMoment =
        core.updateMoment(momentId, text)

    override fun deleteMoment(momentId: String) = core.deleteMoment(momentId)

    override fun startAttachmentUploads(
        requests: List<FfiAttachmentUploadRequest>,
    ): List<FfiAttachmentUploadView> = core.startAttachmentUploads(requests)

    override fun cancelAttachmentUpload(uploadId: ULong) = core.cancelAttachmentUpload(uploadId)

    override fun releaseAttachmentUploadDrafts(conversationId: String, uploadIds: List<ULong>) =
        core.releaseAttachmentUploadDrafts(conversationId, uploadIds)

    override fun retryAttachmentUpload(uploadId: ULong): FfiAttachmentUploadView =
        core.retryAttachmentUpload(uploadId)

    override fun sendTextWithAttachments(
        conversationId: String,
        text: String,
        clientMsgId: String,
        replyToMessageId: String?,
        attachments: List<com.pod.core.FfiAttachmentInfo>,
    ): FfiMessage = core.sendTextWithAttachments(
        conversationId,
        text,
        clientMsgId,
        replyToMessageId,
        attachments,
    )

    override fun attachmentLimits(): FfiAttachmentLimits = core.attachmentLimits()

    override fun refreshAttachmentLimits(): FfiAttachmentLimits = core.refreshAttachmentLimits()

    override fun attachmentUsage(): FfiAttachmentUsage = core.attachmentUsage()

    override fun refreshAttachmentUsage(): FfiAttachmentUsage = core.refreshAttachmentUsage()

    override fun attachmentCleanupPreview(): FfiAttachmentCleanupPreview = core.attachmentCleanupPreview()

    override fun cleanupAttachments(scope: String): FfiAttachmentCleanupResult =
        core.cleanupAttachments(scope)

    // ---- H2 / FFI18 NotificationGate ----
    override fun notificationDispatch(
        input: NotificationGateInput,
        host: NotificationGateHost,
        nowMs: Long,
    ): NotificationGateAction = core.notificationDispatch(
        input.toFfi(),
        host.toFfi(),
        nowMs.toULong(),
    ).toBridge()

    override fun destroy() = core.destroy()
}

/** `FfiAttachmentDownload` 句柄适配；不把生成类型泄露到 bridge 以上。 */
internal class UniffiFfiAttachmentDownloadHandle(
    private val handle: FfiAttachmentDownload,
) : FfiAttachmentDownloadHandle {
    override fun progress(): FfiAttachmentProgress = handle.progress()

    override fun cancel() = handle.cancel()

    override fun waitResult(): ULong = handle.waitResult()

    override fun ackProcessed() = handle.ackProcessed()

    override fun destroy() = handle.destroy()
}
