package com.pod.app.platform.attachments

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.pod.app.feature.attachments.outgoing.AttachmentSource
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/**
 * SAF content URI 元数据/内容流端口。OpenMultipleDocuments（任意 MIME）返回的临时可读 URI 在这里读取；
 * 仅复制到 app 私有 staging，**绝不把 content:// 传给 Rust**。
 */
class AndroidAttachmentSource(context: Context) : AttachmentSource {

    private val resolver: ContentResolver = context.applicationContext.contentResolver

    override fun displayName(locator: String): String? =
        queryColumn(locator, OpenableColumns.DISPLAY_NAME)

    override fun sizeBytes(locator: String): Long? =
        queryColumn(locator, OpenableColumns.SIZE)?.toLongOrNull()

    override fun mimeType(locator: String): String? =
        try {
            resolver.getType(Uri.parse(locator))
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    override fun fallbackName(locator: String): String? =
        try {
            Uri.parse(locator).lastPathSegment?.substringAfterLast(':')
        } catch (_: IllegalArgumentException) {
            null
        }

    override fun openInput(locator: String): InputStream? =
        try {
            resolver.openInputStream(Uri.parse(locator))
        } catch (_: SecurityException) {
            null
        } catch (_: FileNotFoundException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun queryColumn(locator: String, column: String): String? {
        val uri = try { Uri.parse(locator) } catch (_: IllegalArgumentException) { return null }
        var cursor: android.database.Cursor? = null
        return try {
            cursor = resolver.query(uri, arrayOf(column), null, null, null)
            val c = cursor ?: return null
            if (!c.moveToFirst()) return null
            val index = c.getColumnIndex(column)
            if (index < 0 || c.isNull(index)) null else c.getString(index)
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } finally {
            try { cursor?.close() } catch (_: Exception) { /* best-effort */ }
        }
    }
}
