package com.pod.app.feature.attachments

/** 保存附件副本到下载位置的结果（Android 平台实现返回；VM 映射为一次性 notice）。 */
enum class AttachmentSaveResult {
    /** 已写入：默认图片→相册 `Pictures/Pod`，默认非图片→`下载/Pod`；自定义 SAF 目录→所选目录。 */
    SAVED,

    /** API<29 且未授予 `WRITE_EXTERNAL_STORAGE`（M3 不弹权限请求，提示用户授权/升级系统）。 */
    PERMISSION_DENIED,

    /** 自定义 SAF 下载位置已失效/授权被撤销/非法（提示去设置重新选择或恢复默认）。 */
    LOCATION_UNAVAILABLE,

    /** IO/权限/MediaStore/SAF 写入失败。 */
    FAILED,
}

/** 非图片附件的动作弹窗选项（对应 ATT-1：用其他应用打开 / 分享 / 取消）。 */
enum class AttachmentFileAction {
    OPEN,
    SHARE,
}

/**
 * 附件平台能力端口（ATT-1）：
 * - 生产实现：`com.pod.app.platform.attachments.AndroidAttachmentExporter`（MediaStore / FileProvider /
 *   ACTION_VIEW / ACTION_SEND）；
 * - JVM 单测：记录型 fake（不依赖 Android），验证 VM 的状态机与失败 notice。
 *
 * 约定：方法**不抛异常**（平台异常在实现内转为 false / [AttachmentSaveResult.FAILED]），
 * 调用方据返回值给提示；`path` 只来自 [AttachmentCache]，不接受任意 URL/外部路径。
 */
interface AttachmentExporter {
    /**
     * 保存附件副本：
     * - `treeUri != null`：写入用户选择的 SAF 目录（权限被撤销/目录失效返回
     *   [AttachmentSaveResult.LOCATION_UNAVAILABLE]，不删除缓存）；
     * - `treeUri == null`：图片写相册 `Pictures/Pod`（API 29+ MediaStore.Images 无需权限），
     *   非图片写 `下载/Pod`（API 29+ MediaStore.Downloads）；API<29 在已授予
     *   `WRITE_EXTERNAL_STORAGE` 时写公共目录并触发媒体扫描，否则返回
     *   [AttachmentSaveResult.PERMISSION_DENIED]。
     *
     * @param sourcePath 已缓存的附件文件路径（只读）。
     * @param suggestedName 净化后的建议文件名（调用方已 sanitize；实现不得再拼路径）。
     * @param mime 规范化后的 MIME。
     * @param treeUri 自定义 SAF 目录 tree URI 字符串；null = 默认目的地。
     */
    suspend fun saveAttachment(
        sourcePath: String,
        suggestedName: String,
        mime: String,
        treeUri: String?,
    ): AttachmentSaveResult

    /**
     * 用系统其他应用打开缓存文件（`FileProvider` content URI + `ACTION_VIEW` +
     * `FLAG_GRANT_READ_URI_PERMISSION`）。
     *
     * @return true=已成功启动；false=没有可处理的应用/URI 或权限异常（调用方提示，不崩溃）。
     */
    fun openExternally(path: String, mime: String, displayName: String): Boolean

    /**
     * 分享缓存文件（`FileProvider` content URI + `ACTION_SEND` chooser）。
     *
     * @return true=已拉起选择器；false=失败（调用方提示，不崩溃）。
     */
    fun share(path: String, mime: String, displayName: String): Boolean
}
