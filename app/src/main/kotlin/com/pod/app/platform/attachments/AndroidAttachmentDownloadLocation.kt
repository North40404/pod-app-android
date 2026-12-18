package com.pod.app.platform.attachments

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract

/**
 * SAF 自定义下载位置的 Android 平台小助手（下载位置设置 + 保存前权限检查）。
 *
 * - 选择目录后持久化读/写授权；恢复默认/换目录时释放旧授权（尽力而为）；
 * - 保存前检查 `persistedUriPermissions` 的写权限；失效由导出侧返回 LOCATION_UNAVAILABLE；
 * - 设置页只显示 tree document id 的末段名称，不伪造真实文件路径。
 *
 * 仅接收 `ActivityResultContracts.OpenDocumentTree()` 返回的 tree URI，不接受普通文件 URI。
 */
object AndroidAttachmentDownloadLocation {
    private const val PERSISTABLE_FLAGS: Int =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    /** 持久化选择器刚授予的读/写权限；再次确认 persistedUriPermissions 确有写权限才返回 true。 */
    fun takePersistablePermission(context: Context, treeUri: Uri): Boolean {
        val resolver = context.applicationContext.contentResolver
        return try {
            resolver.takePersistableUriPermission(treeUri, PERSISTABLE_FLAGS)
            hasWritePermission(context, treeUri)
        } catch (e: SecurityException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    /** 释放旧目录的持久授权（尽力而为；未持有/已失效时忽略）。 */
    fun releasePersistablePermission(context: Context, treeUri: Uri) {
        try {
            context.applicationContext.contentResolver
                .releasePersistableUriPermission(treeUri, PERSISTABLE_FLAGS)
        } catch (e: SecurityException) {
            // 未持有或已释放：无需处理。
        } catch (e: IllegalArgumentException) {
            // 非可持久授权 URI：无需处理。
        }
    }

    /** 当前是否仍持有该 tree URI 的持久写权限。 */
    fun hasWritePermission(context: Context, treeUri: Uri): Boolean =
        context.applicationContext.contentResolver.persistedUriPermissions.any { permission ->
            permission.uri == treeUri && permission.isWritePermission
        }

    /** 设置页显示用：tree document id 的末段名称；无法解析返回 null（由调用方走资源兜底）。 */
    fun displayLabel(treeUri: Uri): String? =
        try {
            downloadLocationLabel(DocumentsContract.getTreeDocumentId(treeUri))
        } catch (e: RuntimeException) {
            null
        }
}

/** 纯字符串解析：tree document id（如 `primary:Download/Pod`）→ 最后一段目录名；不伪造绝对路径。 */
internal fun downloadLocationLabel(treeDocumentId: String): String? {
    val trimmed = treeDocumentId.trim()
    if (trimmed.isEmpty()) return null
    val afterVolume = trimmed.substringAfter(':', trimmed)
    val name = afterVolume.trimEnd('/').substringAfterLast('/').trim()
    return name.ifEmpty { null }
}
