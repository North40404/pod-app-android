package com.pod.app.feature.attachments.outgoing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pod.app.bridge.PodCoreClient

/**
 * Activity 级上传状态宿主（MainShell 的 `viewModel(key=...)`）：
 * - 旋转/配置变更保留（不随 ChatOverlay 的每会话 ViewModelStore 清理）；
 * - 切换会话不取消/不清空 items（由 [AttachmentUploadStore] 按 conversationId 保存）；
 * - 进程被杀不恢复（纯内存；staging 残留由 Application 启动清 >24h）；
 * - 登出/换服/换号由 store 的 sessionState 观察者清空。
 */
class AttachmentUploadHostViewModel(
    client: PodCoreClient,
    staging: AttachmentStaging,
    now: () -> Long = { System.currentTimeMillis() },
) : ViewModel() {
    val store: AttachmentUploadStore = AttachmentUploadStore(
        client = client,
        staging = staging,
        scope = viewModelScope,
        now = now,
    )
}
