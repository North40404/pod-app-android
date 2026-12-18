package com.pod.app.platform.attachments

import android.Manifest
import android.content.ClipData
import android.content.ContentValues
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import com.pod.app.R
import com.pod.app.feature.attachments.AttachmentExporter
import com.pod.app.feature.attachments.AttachmentSaveResult
import com.pod.app.feature.attachments.AttachmentLogic
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Android 侧附件平台能力（ATT-1）：
 * - **保存附件副本**：未选自定义目录时，图片走相册 `Pictures/Pod`（MediaStore.Images），其它文件走
 *   `下载/Pod`（MediaStore.Downloads）；API 29+ 无需权限。自定义 SAF tree URI 时两者都写入选定目录。
 *   API 26–28 在已授予 `WRITE_EXTERNAL_STORAGE`（manifest `maxSdkVersion=28`）时写公共目录并触发媒体扫描，
 *   否则返回 [AttachmentSaveResult.PERMISSION_DENIED]（不弹运行时权限请求，文案提示）；
 * - **自定义目录**：用 `DocumentsContract` 创建新文档（先列目录名称去重，不覆盖已有文件），写失败删新文档；
 *   授权被撤销/目录失效 → [AttachmentSaveResult.LOCATION_UNAVAILABLE]，不删缓存；
 * - **打开/分享**：`FileProvider.getUriForFile(context, "<packageName>.fileprovider", File(path))`
 *   （authority 与 manifest 的 `${applicationId}.fileprovider` 一致；仅映射 `filesDir/cache/attachments`），
 *   `ACTION_VIEW` / `ACTION_SEND` + `FLAG_GRANT_READ_URI_PERMISSION` + `ClipData`；
 * - 所有系统交互失败（无应用/权限/URI 异常）都返回 false / FAILED，由 VM 显示 notice，**不崩溃**；
 * - 不接收 URL/外部路径；`path` 只来自附件缓存（`<filesDir>/cache/attachments/<32hex>`）。
 *
 * 使用 `applicationContext`（避免 ViewModel 持有 Activity 泄漏）→ 启动 Activity 统一加
 * `FLAG_ACTIVITY_NEW_TASK`。
 */
class AndroidAttachmentExporter(context: Context) : AttachmentExporter {

    private val appContext: Context = context.applicationContext

    /** 未选自定义目录时的默认 MediaStore 目标：图片→相册，其它→系统下载。 */
    private enum class DefaultTarget { GALLERY, DOWNLOADS }

    override suspend fun saveAttachment(
        sourcePath: String,
        suggestedName: String,
        mime: String,
        treeUri: String?,
    ): AttachmentSaveResult = withContext(Dispatchers.IO) {
        val source = File(sourcePath)
        if (!source.isFile) return@withContext AttachmentSaveResult.FAILED
        if (treeUri != null) {
            saveToTree(source, suggestedName, mime, treeUri)
        } else {
            val target = if (AttachmentLogic.isImageMime(mime)) {
                DefaultTarget.GALLERY
            } else {
                DefaultTarget.DOWNLOADS
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveModern(source, suggestedName, mime, target)
            } else {
                saveLegacy(source, suggestedName, mime, target)
            }
        }
    }

    override fun openExternally(path: String, mime: String, displayName: String): Boolean {
        val uri = shareableUri(path, displayName) ?: return false
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newUri(appContext.contentResolver, displayName, uri)
        }
        return startSafely(view)
    }

    override fun share(path: String, mime: String, displayName: String): Boolean {
        val uri = shareableUri(path, displayName) ?: return false
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(appContext.contentResolver, displayName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(
            send,
            appContext.getString(R.string.attachment_share_chooser_title),
        ).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return startSafely(chooser)
    }

    // -----------------------------------------------------------------
    // 保存：API 29+ MediaStore（默认：图片相册 / 其它文件下载）
    // -----------------------------------------------------------------

    private fun saveModern(
        source: File,
        suggestedName: String,
        mime: String,
        target: DefaultTarget,
    ): AttachmentSaveResult {
        val resolver = appContext.contentResolver
        val collection: Uri
        val relativePath: String
        when (target) {
            DefaultTarget.GALLERY -> {
                collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                relativePath = "${Environment.DIRECTORY_PICTURES}${File.separator}Pod"
            }
            DefaultTarget.DOWNLOADS -> {
                collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                relativePath = "${Environment.DIRECTORY_DOWNLOADS}${File.separator}Pod"
            }
        }
        val uniqueName = AttachmentLogic.uniqueFileName(
            suggestedName,
            existingMediaNames(resolver, collection, relativePath),
        )
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, uniqueName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri: Uri = try {
            resolver.insert(collection, values)
        } catch (e: RuntimeException) {
            // IllegalArgumentException / SecurityException / SQLite 异常：按保存失败处理。
            null
        } ?: return AttachmentSaveResult.FAILED
        return try {
            val output = resolver.openOutputStream(uri)
                ?: run {
                    deleteQuietly(uri)
                    return AttachmentSaveResult.FAILED
                }
            output.use { out ->
                source.inputStream().use { input -> input.copyTo(out) }
            }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            AttachmentSaveResult.SAVED
        } catch (e: IOException) {
            deleteQuietly(uri)
            AttachmentSaveResult.FAILED
        } catch (e: SecurityException) {
            deleteQuietly(uri)
            AttachmentSaveResult.FAILED
        } catch (e: IllegalStateException) {
            deleteQuietly(uri)
            AttachmentSaveResult.FAILED
        }
    }

    /** MediaStore 同目录可见同名（best effort；最终不覆盖已有文件，系统也可能自动改名）。 */
    private fun existingMediaNames(
        resolver: ContentResolver,
        collection: Uri,
        relativePath: String,
    ): Set<String> {
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} IN (?, ?)"
        val args = arrayOf(relativePath, "$relativePath/")
        return try {
            val names = HashSet<String>()
            resolver.query(collection, projection, selection, args, null)?.use { cursor ->
                val column = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (column >= 0) {
                    while (cursor.moveToNext()) {
                        cursor.getString(column)?.let { names += it }
                    }
                }
            }
            names
        } catch (e: RuntimeException) {
            // 查询失败不阻断保存；仍用净化后的名字，最终 insert 不覆盖已有文件。
            emptySet()
        }
    }

    private fun deleteQuietly(uri: Uri) {
        // 清理半成品：尽力删除；失败不影响返回结果（不向用户展示内部异常）。
        try {
            appContext.contentResolver.delete(uri, null, null)
        } catch (e: RuntimeException) {
            // 清理失败无可补救动作（MediaStore 行可能残留为 pending，系统会回收）。
        }
    }

    // -----------------------------------------------------------------
    // 保存：自定义 SAF 目录（DocumentsContract / ContentResolver）
    // -----------------------------------------------------------------

    private fun saveToTree(
        source: File,
        suggestedName: String,
        mime: String,
        treeUri: String,
    ): AttachmentSaveResult {
        val resolver = appContext.contentResolver
        val uri = try {
            Uri.parse(treeUri)
        } catch (e: RuntimeException) {
            return AttachmentSaveResult.LOCATION_UNAVAILABLE
        }
        val hasWriteAccess = try {
            AndroidAttachmentDownloadLocation.hasWritePermission(appContext, uri)
        } catch (e: RuntimeException) {
            false
        }
        if (!hasWriteAccess) {
            return AttachmentSaveResult.LOCATION_UNAVAILABLE
        }
        val treeDocumentId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (e: RuntimeException) {
            return AttachmentSaveResult.LOCATION_UNAVAILABLE
        }
        if (treeDocumentId.isNullOrBlank()) return AttachmentSaveResult.LOCATION_UNAVAILABLE
        return try {
            val parentDocumentUri = DocumentsContract.buildDocumentUriUsingTree(uri, treeDocumentId)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(uri, treeDocumentId)
            val existingNames = queryTreeChildNames(resolver, childrenUri)
            val uniqueName = AttachmentLogic.uniqueFileName(suggestedName, existingNames)
            val documentUri = DocumentsContract.createDocument(
                resolver,
                parentDocumentUri,
                mime,
                uniqueName,
            ) ?: return AttachmentSaveResult.FAILED
            try {
                val output = resolver.openOutputStream(documentUri, "w")
                    ?: run {
                        deleteDocumentQuietly(resolver, documentUri)
                        return AttachmentSaveResult.FAILED
                    }
                output.use { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                }
                AttachmentSaveResult.SAVED
            } catch (e: IOException) {
                deleteDocumentQuietly(resolver, documentUri)
                AttachmentSaveResult.FAILED
            } catch (e: SecurityException) {
                deleteDocumentQuietly(resolver, documentUri)
                AttachmentSaveResult.LOCATION_UNAVAILABLE
            } catch (e: IllegalStateException) {
                deleteDocumentQuietly(resolver, documentUri)
                AttachmentSaveResult.FAILED
            }
        } catch (e: SecurityException) {
            AttachmentSaveResult.LOCATION_UNAVAILABLE
        } catch (e: IllegalArgumentException) {
            AttachmentSaveResult.LOCATION_UNAVAILABLE
        } catch (e: FileNotFoundException) {
            AttachmentSaveResult.LOCATION_UNAVAILABLE
        } catch (e: IOException) {
            AttachmentSaveResult.FAILED
        } catch (e: RuntimeException) {
            AttachmentSaveResult.FAILED
        }
    }

    private fun queryTreeChildNames(resolver: ContentResolver, childrenUri: Uri): Set<String> {
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val names = HashSet<String>()
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (column >= 0) {
                while (cursor.moveToNext()) {
                    cursor.getString(column)?.let { names += it }
                }
            }
        }
        return names
    }

    private fun deleteDocumentQuietly(resolver: ContentResolver, uri: Uri) {
        try {
            DocumentsContract.deleteDocument(resolver, uri)
        } catch (e: RuntimeException) {
            // 清理失败无可补救动作；未完成的文档不影响已存在文件。
        }
    }

    // -----------------------------------------------------------------
    // 保存：API 26–28（WRITE_EXTERNAL_STORAGE 已授权时写公共 Pictures/Pod 或 Download/Pod）
    // -----------------------------------------------------------------

    private fun saveLegacy(
        source: File,
        suggestedName: String,
        mime: String,
        target: DefaultTarget,
    ): AttachmentSaveResult {
        val granted = appContext.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return AttachmentSaveResult.PERMISSION_DENIED
        val baseDir = when (target) {
            DefaultTarget.GALLERY ->
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            DefaultTarget.DOWNLOADS ->
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }
        val dir = File(baseDir, "Pod")
        if (!dir.isDirectory && !dir.mkdirs()) return AttachmentSaveResult.FAILED
        val uniqueName = AttachmentLogic.uniqueFileName(
            suggestedName,
            dir.list()?.toSet().orEmpty(),
        )
        val targetFile = File(dir, uniqueName)
        return try {
            targetFile.outputStream().use { out ->
                source.inputStream().use { input -> input.copyTo(out) }
            }
            MediaScannerConnection.scanFile(
                appContext,
                arrayOf(targetFile.absolutePath),
                arrayOf(mime),
                null,
            )
            AttachmentSaveResult.SAVED
        } catch (e: IOException) {
            AttachmentSaveResult.FAILED
        } catch (e: SecurityException) {
            AttachmentSaveResult.FAILED
        }
    }

    // -----------------------------------------------------------------
    // FileProvider / Intent
    // -----------------------------------------------------------------

    /** 仅当文件存在且位于 FileProvider 映射根（`cache/attachments`）内时返回 content URI。 */
    private fun fileUri(path: String): Uri? {
        val file = File(path)
        if (!file.isFile) return null
        return try {
            FileProvider.getUriForFile(
                appContext,
                appContext.packageName + ".fileprovider",
                file,
            )
        } catch (e: IllegalArgumentException) {
            // 路径不在 `res/xml/file_paths.xml` 映射根内（防御性；正常不会发生）：按不可用处理。
            null
        }
    }

    /**
     * 分享/打开时给外部应用一个带**原始（净化后）文件名**的只读副本：
     * 缓存本体按 fileId 命名（`cache/attachments/<fileId>`），直接暴露时系统分享面板/接收应用
     * 只能看到无意义的 fileId。这里在映射根内的 `share/<fileId>/<合法文件名>` 放一份同名副本，
     * FileProvider 暴露的 URI 末段即真实文件名。失败时回退原文件 URI（功能仍可用）。
     */
    private fun shareableUri(path: String, displayName: String): Uri? {
        val source = File(path)
        if (!source.isFile) return null
        val safe = try {
            AttachmentLogic.sanitizeFileName(displayName)
        } catch (e: RuntimeException) {
            ""
        }
        if (safe.isEmpty() || safe == source.name) return fileUri(path)
        return try {
            val dir = File(source.parentFile, "share/${source.name}")
            if (!dir.isDirectory && !dir.mkdirs()) return fileUri(path)
            val target = File(dir, safe)
            if (!target.isFile || target.length() != source.length()) {
                source.inputStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
            fileUri(target.absolutePath) ?: fileUri(path)
        } catch (e: IOException) {
            fileUri(path)
        } catch (e: SecurityException) {
            fileUri(path)
        }
    }

    /**
     * 启动系统组件：统一加 `FLAG_ACTIVITY_NEW_TASK`（applicationContext 启动 Activity 必需）；
     * 无处理器/权限/系统拒绝时返回 false（VM 提示 notice），不崩溃。
     */
    private fun startSafely(intent: Intent): Boolean {
        val launch = Intent(intent).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return try {
            appContext.startActivity(launch)
            true
        } catch (e: RuntimeException) {
            // ActivityNotFoundException（无应用可处理）/ SecurityException / 其它系统拒绝。
            false
        }
    }
}
