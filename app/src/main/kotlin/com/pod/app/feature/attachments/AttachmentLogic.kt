package com.pod.app.feature.attachments

import com.pod.app.bridge.AttachmentInfo
import java.util.Locale

/**
 * 附件纯逻辑（无 Android / Compose / 协程依赖，JVM 单测直接覆盖）。
 *
 * 边界（`docs/pod-app-android/11-M2收尾与M3契约.md` §3 ATT-1）：
 * - 图片判定**只看 MIME**（`image/` 前缀，忽略大小写），不按文件名/扩展名猜；
 * - 只有 `kind == "chat"` 的附件允许下载；`kind == "drive"`（网盘分享到会话）与未知 kind
 *   只展示、不下载（网盘下载属 1.1）；
 * - 缓存/保存的磁盘路径**只用 32 位小写 hex 的 fileId**，附件名只用于展示与建议保存名；
 * - 缓存命中与下载结果都做大小校验（期望大小未知时只要求落盘长度与 core 返回一致）。
 */
object AttachmentLogic {

    /** 可下载的附件 kind（协议 `MessageAttachment.kind`：`chat` / `drive`）。 */
    const val KIND_CHAT: String = "chat"

    /** 可预览文本附件的字节上限（2 MiB；与桌面 `PREVIEW_MAX_BYTES` 同口径）。 */
    const val PREVIEW_MAX_BYTES: Long = 2L * 1024L * 1024L

    /** 预览正文走 RichMarkdown 的字节预算（256 KiB；超过退回纯文本，与桌面一致）。 */
    const val PREVIEW_RICH_MAX_BYTES: Int = 256 * 1024

    /** 图片进入可见时自动下载的大小上限（1..5 MiB；大于上限或大小未知 → 用户点击才下载）。 */
    const val AUTO_DOWNLOAD_MAX_BYTES: Long = 5L * 1024L * 1024L

    /** 保存/展示文件名最长字符数（保留扩展名，扩展名最多 [MAX_EXTENSION_CHARS] 字符）。 */
    const val MAX_FILE_NAME_CHARS: Int = 120

    /** 扩展名保留的最大字符数。 */
    const val MAX_EXTENSION_CHARS: Int = 16

    /** MIME 缺失/非法时的回退（ACTION_VIEW / ACTION_SEND / MediaStore 需要合法 MIME）。 */
    const val MIME_FALLBACK: String = "application/octet-stream"

    private val FILE_ID_REGEX = Regex("^[0-9a-f]{32}$")

    private const val IMAGE_MIME_PREFIX = "image/"
    private const val FORBIDDEN_NAME_CHARS = "/\\:*?\"<>|"

    /** `fileId` 必须为 32 位小写 hex（协议文件 id；也防止路径拼接/穿越）。 */
    fun isValidFileId(fileId: String): Boolean = FILE_ID_REGEX.matches(fileId)

    /** 图片判定：只看 MIME 前缀 `image/`（大小写不敏感），不信任文件名/扩展名。 */
    fun isImageMime(mime: String?): Boolean =
        mime?.trim()?.startsWith(IMAGE_MIME_PREFIX, ignoreCase = true) == true

    /** 只有聊天附件可下载；网盘分享（`drive`）/未知 kind 一律不可下载。 */
    fun isDownloadableKind(kind: String?): Boolean = kind == KIND_CHAT

    /**
     * 是否走应用内只读文本预览（与桌面 `is_previewable` 同口径）：
     * MIME 去 `;` 参数后为 `text/plain` / `text/markdown`（大小写不敏感），
     * 或文件名扩展名为 `.txt` / `.md` / `.markdown`（大小写不敏感）。
     */
    fun isPreviewable(mime: String?, name: String?): Boolean {
        val baseMime = mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (baseMime == "text/plain" || baseMime == "text/markdown") return true
        val extension = name
            ?.substringAfterLast('.', missingDelimiterValue = "")
            ?.lowercase(Locale.ROOT)
            .orEmpty()
        return extension == "txt" || extension == "md" || extension == "markdown"
    }

    fun isPreviewable(attachment: AttachmentInfo): Boolean =
        isPreviewable(attachment.mime, attachment.name)

    /** 预览字节 → 文本：UTF-8 lossy（非法序列替换 U+FFFD）+ 去掉开头 BOM（与桌面同口径）。 */
    fun decodePreviewText(bytes: ByteArray): String =
        String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")

    /** 预览正文渲染方式：UTF-8 字节数 ≤ [PREVIEW_RICH_MAX_BYTES] → RichMarkdown，超预算退回纯文本。 */
    fun previewRenderMode(text: String): AttachmentReaderRender =
        if (text.toByteArray(Charsets.UTF_8).size > PREVIEW_RICH_MAX_BYTES) {
            AttachmentReaderRender.PLAIN_TEXT
        } else {
            AttachmentReaderRender.RICH_MARKDOWN
        }

    fun isDownloadable(attachment: AttachmentInfo): Boolean = isDownloadableKind(attachment.kind)

    fun isImageAttachment(attachment: AttachmentInfo): Boolean = isImageMime(attachment.mime)

    /** 进入可见时是否自动下载：聊天+图片+大小在 `1..AUTO_DOWNLOAD_MAX_BYTES` 闭区间。 */
    fun autoDownloadEligible(attachment: AttachmentInfo): Boolean =
        isDownloadable(attachment) &&
            isImageAttachment(attachment) &&
            attachment.size in 1L..AUTO_DOWNLOAD_MAX_BYTES

    /**
     * 缓存文件能否直接复用（不发网络）：存在、长度 > 0，且已知期望大小时必须相等。
     * 期望大小未知（`<= 0`）时不校验相等，只要求非空。
     */
    fun cacheUsable(fileExists: Boolean, fileLength: Long, expectedSize: Long): Boolean =
        fileExists && fileLength > 0L && (expectedSize <= 0L || fileLength == expectedSize)

    /**
     * 下载结果校验：
     * - core 返回字节数 > 0 且落盘长度 > 0；
     * - core 返回字节数 == 落盘长度；
     * - 消息元数据给出期望大小（>0）时，落盘长度必须等于期望大小（协议 §4.4 C2）。
     */
    fun isValidDownloadedSize(reportedBytes: Long, fileLength: Long, expectedSize: Long): Boolean {
        if (reportedBytes <= 0L || fileLength <= 0L) return false
        if (reportedBytes != fileLength) return false
        if (expectedSize > 0L && fileLength != expectedSize) return false
        return true
    }

    /**
     * 人类可读大小（1024 进制、1 位小数，对齐桌面端 `format_size`）；`<= 0` 视为未知返回 null，
     * 由 UI 用 `attachment_size_unknown` 资源文案兜底。
     */
    fun formatFileSize(bytes: Long): String? {
        if (bytes <= 0L) return null
        val value = bytes.toDouble()
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            value < kb -> "$bytes B"
            value < mb -> String.format(Locale.ROOT, "%.1f KB", value / kb)
            value < gb -> String.format(Locale.ROOT, "%.1f MB", value / mb)
            else -> String.format(Locale.ROOT, "%.1f GB", value / gb)
        }
    }

    /** MIME 规范化：去空白 + 小写；空或缺少 `/` 时回退 `application/octet-stream`。 */
    fun normalizeMime(mime: String?): String {
        val normalized = mime?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return if (normalized.isNotEmpty() && normalized.contains('/')) normalized else MIME_FALLBACK
    }

    /**
     * 文件名净化（只用于展示与建议保存名，绝不用于磁盘路径）：
     * 1. 只取最后一段（去路径）；2. 控制字符与 `\/:*?"<>|` 替换为 `_`；
     * 3. 去首尾空白与末尾点；4. 拒绝 `.` / `..`；5. 保留扩展名并截断到 [MAX_FILE_NAME_CHARS] 字符。
     *
     * 净化后为空字符串时返回 `""`，由调用方按场景回退（展示用 `attachment_untitled`，
     * 保存名用 `pod_<fileId>.png`，见 [suggestedSaveName]）。
     */
    fun sanitizeFileName(raw: String): String {
        val leaf = raw.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = buildString(leaf.length) {
            for (char in leaf) {
                if (char.isISOControl() || char in FORBIDDEN_NAME_CHARS) append('_') else append(char)
            }
        }
        val trimmed = cleaned.trim().trimEnd('.').trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return ""
        val dot = trimmed.lastIndexOf('.')
        val hasExtension = dot > 0 && dot < trimmed.length - 1
        if (!hasExtension) {
            return if (trimmed.length <= MAX_FILE_NAME_CHARS) trimmed else trimmed.take(MAX_FILE_NAME_CHARS)
        }
        val extension = trimmed.substring(dot + 1).take(MAX_EXTENSION_CHARS)
        val stemRaw = trimmed.substring(0, dot).trimEnd()
        val stem = stemRaw.ifEmpty { trimmed.take(1) }
        val budget = (MAX_FILE_NAME_CHARS - extension.length - 1).coerceAtLeast(1)
        val truncatedStem = if (stem.length <= budget) stem else stem.take(budget)
        return "$truncatedStem.$extension"
    }

    /**
     * 保存/分享建议文件名：
     * - 附件名净化后非空 → 直接用（保留扩展名）；
     * - 否则回退：图片 `pod_<fileId>.png`；其它 `pod_<fileId>`。
     */
    fun suggestedSaveName(attachment: AttachmentInfo): String {
        val sanitized = sanitizeFileName(attachment.name)
        if (sanitized.isNotEmpty()) return sanitized
        return if (isImageAttachment(attachment)) {
            "pod_${attachment.fileId}.png"
        } else {
            "pod_${attachment.fileId}"
        }
    }

    /**
     * 生成不与 [existingNames] 冲突的保存文件名（同名不覆盖）：
     * - 先按 [sanitizeFileName] 净化；空名回退 `pod_file`；
     * - 冲突时按桌面 `name (1).ext` 规则追加序号（按最后一个点拆扩展名）；
     * - 大小写不敏感比较（兼容常见大小写不敏感存储）；
     * - 结果长度不超过 [MAX_FILE_NAME_CHARS]（截断 stem，保留扩展名和序号）。
     */
    fun uniqueFileName(desiredName: String, existingNames: Collection<String>): String {
        val safeName = sanitizeFileName(desiredName).ifEmpty { "pod_file" }
        val taken = HashSet<String>(existingNames.size * 2 + 1)
        for (name in existingNames) {
            taken += name.lowercase(Locale.ROOT)
        }
        if (safeName.lowercase(Locale.ROOT) !in taken) return safeName
        val dot = safeName.lastIndexOf('.')
        val hasExtension = dot > 0 && dot < safeName.length - 1
        val stem = if (hasExtension) safeName.substring(0, dot) else safeName
        val extension = if (hasExtension) safeName.substring(dot) else ""
        var index = 1
        while (true) {
            val suffix = " ($index)"
            val budget = (MAX_FILE_NAME_CHARS - suffix.length - extension.length).coerceAtLeast(1)
            val candidateStem = stem.take(budget).trimEnd().ifEmpty { "pod" }
            val candidate = candidateStem + suffix + extension
            if (candidate.lowercase(Locale.ROOT) !in taken) return candidate
            index += 1
        }
    }

    /** 打开/分享时给系统组件的展示标签（净化后的文件名；为空时退回 `fileId`，不留空标签）。 */
    fun exportName(attachment: AttachmentInfo): String {
        val sanitized = sanitizeFileName(attachment.name)
        return sanitized.ifEmpty { attachment.fileId }
    }

    /**
     * 文件卡片类型图标（按 MIME 家族粗略选择；不做 magic 嗅探，不参与安全判定）。
     * 工程未引入 material-icons，沿用现有 emoji 图标风格。
     */
    fun fileGlyph(mime: String?): String {
        val normalized = normalizeMime(mime)
        return when {
            normalized == "application/pdf" -> "📕"
            normalized.startsWith("audio/") -> "🎵"
            normalized.startsWith("video/") -> "🎬"
            normalized.startsWith("image/") -> "🖼"
            normalized.startsWith("text/") -> "📝"
            normalized.contains("zip") || normalized.contains("compressed") || normalized.contains("tar") -> "🗜"
            else -> "📄"
        }
    }
}
