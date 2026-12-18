package com.pod.app.bridge

import com.pod.core.FfiAgentSummary
import com.pod.core.FfiAttachmentDownload
import com.pod.core.FfiAttachmentProgress
import com.pod.core.FfiAuthSession
import com.pod.core.FfiConversationSummary
import com.pod.core.FfiCore
import com.pod.core.FfiCoreConfig
import com.pod.core.FfiDeviceInfo
import com.pod.core.FfiEvent
import com.pod.core.FfiKeyStore
import com.pod.core.FfiLoginResult
import com.pod.core.FfiMessage
import com.pod.core.FfiMessagePage
import com.pod.core.FfiMoment
import com.pod.core.FfiMomentPage
import com.pod.core.FfiNewDeviceEnrollment
import com.pod.core.FfiPendingRequest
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

    override fun updateAgent(agentId: String, name: String?, visibility: String?): FfiAgentSummary =
        core.updateAgent(agentId, name, visibility)

    override fun deleteAgent(agentId: String) = core.deleteAgent(agentId)

    override fun ensureDmAgentConversation(agentId: String): String =
        core.ensureDmAgentConversation(agentId)

    override fun listMoments(limit: UInt, cursor: String?): FfiMomentPage = core.listMoments(limit, cursor)

    override fun createMoment(text: String, agentId: String?): FfiMoment = core.createMoment(text, agentId)

    override fun updateMoment(momentId: String, text: String): FfiMoment =
        core.updateMoment(momentId, text)

    override fun deleteMoment(momentId: String) = core.deleteMoment(momentId)

    override fun destroy() = core.destroy()
}

/** `FfiAttachmentDownload` 句柄适配；不把生成类型泄露到 bridge 以上。 */
internal class UniffiFfiAttachmentDownloadHandle(
    private val handle: FfiAttachmentDownload,
) : FfiAttachmentDownloadHandle {
    override fun progress(): FfiAttachmentProgress = handle.progress()

    override fun cancel() = handle.cancel()

    override fun waitResult(): ULong = handle.waitResult()

    override fun destroy() = handle.destroy()
}
