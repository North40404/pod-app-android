package com.pod.app.feature.attachments

import com.pod.app.bridge.AttachmentDownloadProgress
import com.pod.app.bridge.AttachmentInfo
import com.pod.app.feature.conversations.UiError
import com.pod.app.ui.text.UiMessage

/**
 * 单个附件的下载状态机（按 `fileId` 归并；同一文件被多条消息引用时共享状态）。
 *
 * `IDLE → DOWNLOADING → READY`（结算）/ `DOWNLOADING → FAILED`（可重试）；
 * `FAILED → DOWNLOADING`（重试，复用同 `fileId`/缓存路径）；
 * `READY → IDLE`（缓存被清理/大小不符/解码失败后重试）。
 */
enum class AttachmentTransfer {
    IDLE,
    DOWNLOADING,
    READY,
    FAILED,
}

/**
 * 单个附件的 UI 状态。
 *
 * @property fileId 32 位小写 hex（缓存路径只用它，不拼附件名）。
 * @property transfer 下载状态机。
 * @property path READY 时的本地缓存绝对路径（由 [AttachmentCache] 生成；只给 Coil/FileProvider/
 *   ContentResolver 使用，UI 不自行拼接）。
 * @property fromCache READY 是否直接命中本地缓存（未发起下载）。
 * @property imageDecodeFailed READY 但 Coil 解码失败（字节存在但无法作为图片显示）；重试会删缓存重下。
 * @property error FAILED 时的用户可见错误（`UiError`：资源文案 + `code` + `retryable`）。
 * @property downloadProgress 仅 DOWNLOADING 时的字节进度快照（received 单调；`total == null` 表示未知，
 *   用 [AttachmentDownloadProgress.fraction] == null 进入不确定进度）；其它状态为 null。
 */
data class AttachmentState(
    val fileId: String,
    val transfer: AttachmentTransfer = AttachmentTransfer.IDLE,
    val path: String? = null,
    val fromCache: Boolean = false,
    val imageDecodeFailed: Boolean = false,
    val error: UiError? = null,
    val downloadProgress: AttachmentDownloadProgress? = null,
)

/** 全屏查看的图片附件（一次只看被点击的那张；不做多图切换）。 */
data class AttachmentViewer(
    val attachment: AttachmentInfo,
)

/** 文本预览正文的渲染方式：256 KiB 预算内走 RichMarkdown，超预算退回纯文本。 */
enum class AttachmentReaderRender {
    RICH_MARKDOWN,
    PLAIN_TEXT,
}

/** 文本预览阅读器的内容状态（封闭类型：loading / ready / error）。 */
sealed interface AttachmentReaderContent {
    /** 正在读取缓存或加载中（关闭阅读器即取消，不落盘）。 */
    data object Loading : AttachmentReaderContent

    /** 已解码文本；[render] 决定走 RichMarkdown 还是纯文本。 */
    data class Ready(
        val text: String,
        val render: AttachmentReaderRender,
    ) : AttachmentReaderContent

    /** 加载失败（资源化 [UiError]）；阅读器保持打开显示原因，关闭即清理。 */
    data class Failed(
        val error: UiError,
    ) : AttachmentReaderContent
}

/** 当前打开的文本附件预览阅读器（一次只开一个；关闭/取消即清空）。 */
data class AttachmentReader(
    val attachment: AttachmentInfo,
    val content: AttachmentReaderContent,
)

/**
 * 附件域唯一 UiState（由 [AttachmentViewModel] 持有；与聊天消息状态 [com.pod.app.feature.conversations.ChatUiState]
 * 分离，避免下载状态变化触发消息列表重组）。
 *
 * @property files 按 `fileId` 归并的下载/解码状态；未出现的 `fileId` 视为 [AttachmentTransfer.IDLE]。
 * @property viewer 当前全屏查看的图片；null = 未打开查看器。
 * @property reader 当前打开的文本预览阅读器（只挂当前 reader；null = 未打开/已关闭/已取消）。
 * @property fileActions 非图片附件下载完成后的动作弹窗目标（打开/分享/取消）；null = 未打开。
 * @property notice 一次性提示（已保存/保存失败/无应用可打开/分享失败/不支持的 kind）；可关闭。
 */
data class AttachmentUiState(
    val files: Map<String, AttachmentState> = emptyMap(),
    val viewer: AttachmentViewer? = null,
    val reader: AttachmentReader? = null,
    val fileActions: AttachmentInfo? = null,
    val notice: UiMessage? = null,
) {
    /** 某附件的状态；未记录过时返回 IDLE（不写回 map）。 */
    fun stateOf(fileId: String): AttachmentState = files[fileId] ?: AttachmentState(fileId)
}
