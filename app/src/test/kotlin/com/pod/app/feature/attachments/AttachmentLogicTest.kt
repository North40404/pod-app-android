package com.pod.app.feature.attachments

import com.pod.app.R
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LocalFailureKind
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.resolveForTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 附件纯逻辑单测：分类、大小格式化、文件名净化、缓存/下载大小校验、错误映射。 */
class AttachmentLogicTest {

    @Test
    fun imageClassificationUsesMimePrefixOnly() {
        assertTrue(AttachmentLogic.isImageMime("image/png"))
        assertTrue(AttachmentLogic.isImageMime("IMAGE/JPEG"))
        assertTrue(AttachmentLogic.isImageMime(" image/webp "))
        assertFalse(AttachmentLogic.isImageMime("image"), "没有斜杠不算图片")
        assertFalse(AttachmentLogic.isImageMime("application/pdf"))
        assertFalse(AttachmentLogic.isImageMime(null))
        assertFalse(AttachmentLogic.isImageMime(""))

        // 不按文件名/扩展名猜图片：mime 非 image 时即使名字是 .png 也按文件处理。
        assertFalse(AttachmentLogic.isImageAttachment(fileAttachment(name = "fake.png", mime = "application/pdf")))
        assertTrue(AttachmentLogic.isImageAttachment(imageAttachment(mime = "image/gif")))
    }

    @Test
    fun onlyChatKindIsDownloadable() {
        assertTrue(AttachmentLogic.isDownloadableKind("chat"))
        assertFalse(AttachmentLogic.isDownloadableKind("drive"))
        assertFalse(AttachmentLogic.isDownloadableKind("CHAT"))
        assertFalse(AttachmentLogic.isDownloadableKind(null))
        assertFalse(AttachmentLogic.isDownloadableKind(""))

        assertTrue(AttachmentLogic.isDownloadable(imageAttachment()))
        assertFalse(AttachmentLogic.isDownloadable(imageAttachment(kind = "drive")))
        assertFalse(AttachmentLogic.isDownloadable(fileAttachment(kind = "future")))
    }

    @Test
    fun autoDownloadEligibilityBoundaries() {
        val max = AttachmentLogic.AUTO_DOWNLOAD_MAX_BYTES
        assertEquals(5L * 1024L * 1024L, max)

        assertTrue(AttachmentLogic.autoDownloadEligible(imageAttachment(size = 1L)))
        assertTrue(AttachmentLogic.autoDownloadEligible(imageAttachment(size = max)))
        assertFalse(AttachmentLogic.autoDownloadEligible(imageAttachment(size = max + 1L)), ">5MiB 需点击下载")
        assertFalse(AttachmentLogic.autoDownloadEligible(imageAttachment(size = 0L)), "size 未知不自动下载")
        assertFalse(AttachmentLogic.autoDownloadEligible(imageAttachment(size = -1L)))
        assertFalse(AttachmentLogic.autoDownloadEligible(fileAttachment(size = 100L)), "文件一律点击下载")
        assertFalse(AttachmentLogic.autoDownloadEligible(imageAttachment(kind = "drive", size = 100L)))
        assertFalse(AttachmentLogic.autoDownloadEligible(imageAttachment(mime = "application/pdf", size = 100L)))
    }

    @Test
    fun cacheUsableRules() {
        assertFalse(AttachmentLogic.cacheUsable(fileExists = false, fileLength = 48L, expectedSize = 48L))
        assertFalse(AttachmentLogic.cacheUsable(fileExists = true, fileLength = 0L, expectedSize = 0L), "空文件不算命中")
        assertTrue(AttachmentLogic.cacheUsable(fileExists = true, fileLength = 48L, expectedSize = 48L))
        assertFalse(AttachmentLogic.cacheUsable(fileExists = true, fileLength = 47L, expectedSize = 48L))
        assertTrue(AttachmentLogic.cacheUsable(fileExists = true, fileLength = 48L, expectedSize = 0L), "期望未知只要求非空")
        assertTrue(AttachmentLogic.cacheUsable(fileExists = true, fileLength = 7L, expectedSize = -1L))
    }

    @Test
    fun downloadedSizeMustMatchReportedAndExpected() {
        assertTrue(AttachmentLogic.isValidDownloadedSize(reportedBytes = 48L, fileLength = 48L, expectedSize = 48L))
        assertTrue(AttachmentLogic.isValidDownloadedSize(reportedBytes = 48L, fileLength = 48L, expectedSize = 0L))
        assertFalse(
            AttachmentLogic.isValidDownloadedSize(reportedBytes = 48L, fileLength = 48L, expectedSize = 100L),
            "与消息元数据大小不一致 → 校验失败",
        )
        assertFalse(AttachmentLogic.isValidDownloadedSize(reportedBytes = 48L, fileLength = 47L, expectedSize = 48L))
        assertFalse(AttachmentLogic.isValidDownloadedSize(reportedBytes = 48L, fileLength = 0L, expectedSize = 0L))
        assertFalse(AttachmentLogic.isValidDownloadedSize(reportedBytes = 0L, fileLength = 0L, expectedSize = 0L))
        assertFalse(AttachmentLogic.isValidDownloadedSize(reportedBytes = 48L, fileLength = 48L, expectedSize = 49L))
    }

    @Test
    fun formatFileSizeBranches() {
        assertNull(AttachmentLogic.formatFileSize(0L))
        assertNull(AttachmentLogic.formatFileSize(-5L))
        assertEquals("1 B", AttachmentLogic.formatFileSize(1L))
        assertEquals("1023 B", AttachmentLogic.formatFileSize(1023L))
        assertEquals("1.0 KB", AttachmentLogic.formatFileSize(1024L))
        assertEquals("1.5 KB", AttachmentLogic.formatFileSize(1536L))
        assertEquals("1.0 MB", AttachmentLogic.formatFileSize(1024L * 1024L))
        assertEquals("5.0 MB", AttachmentLogic.formatFileSize(5L * 1024L * 1024L))
        assertEquals("100.0 MB", AttachmentLogic.formatFileSize(100L * 1024L * 1024L))
        assertEquals("1.0 GB", AttachmentLogic.formatFileSize(1024L * 1024L * 1024L))
    }

    @Test
    fun normalizeMimeFallsBackToOctetStream() {
        assertEquals("image/png", AttachmentLogic.normalizeMime("image/png"))
        assertEquals("image/jpeg", AttachmentLogic.normalizeMime("  IMAGE/JPEG  "))
        assertEquals("application/pdf", AttachmentLogic.normalizeMime("application/pdf"))
        assertEquals("application/octet-stream", AttachmentLogic.normalizeMime(null))
        assertEquals("application/octet-stream", AttachmentLogic.normalizeMime(""))
        assertEquals("application/octet-stream", AttachmentLogic.normalizeMime("   "))
        assertEquals("application/octet-stream", AttachmentLogic.normalizeMime("pdf"), "无 / 的 MIME 非法")
    }

    @Test
    fun sanitizeFileNameRemovesPathsControlsAndDots() {
        assertEquals("报告 v2.pdf", AttachmentLogic.sanitizeFileName("报告 v2.pdf"))
        assertEquals("passwd", AttachmentLogic.sanitizeFileName("../../etc/passwd"))
        assertEquals("c.txt", AttachmentLogic.sanitizeFileName("a/b\\c.txt"))
        assertEquals("a_b_c_d_e_f_g_h.txt", AttachmentLogic.sanitizeFileName("a:b*c?d\"e<f>g|h.txt"))
        assertEquals("a_b.txt", AttachmentLogic.sanitizeFileName("a\u0000b.txt"), "控制字符替换为下划线")
        assertEquals("name", AttachmentLogic.sanitizeFileName("name..."), "去末尾点")
        assertEquals("", AttachmentLogic.sanitizeFileName(".."))
        assertEquals("", AttachmentLogic.sanitizeFileName("."))
        assertEquals("", AttachmentLogic.sanitizeFileName("   "))
        assertEquals("", AttachmentLogic.sanitizeFileName(""))
        assertEquals(".gitignore", AttachmentLogic.sanitizeFileName(".gitignore"), "点开头的隐藏文件保留")
        assertEquals("a_b.txt", AttachmentLogic.sanitizeFileName("a\tb.txt"), "制表符等控制符不保留")
    }

    @Test
    fun sanitizeFileNameTruncatesButKeepsExtension() {
        val longStem = "a".repeat(300)
        val sanitized = AttachmentLogic.sanitizeFileName("$longStem.png")
        assertEquals(AttachmentLogic.MAX_FILE_NAME_CHARS, sanitized.length)
        assertTrue(sanitized.endsWith(".png"), "扩展名优先保留: $sanitized")
        assertTrue(sanitized.startsWith("aaa"))

        val longExt = "x." + "y".repeat(40)
        val sanitizedExt = AttachmentLogic.sanitizeFileName(longExt)
        assertEquals("x." + "y".repeat(AttachmentLogic.MAX_EXTENSION_CHARS), sanitizedExt)

        val noExtLong = "b".repeat(300)
        assertEquals(AttachmentLogic.MAX_FILE_NAME_CHARS, AttachmentLogic.sanitizeFileName(noExtLong).length)
    }

    @Test
    fun suggestedSaveNameFallsBackToPodFileId() {
        assertEquals("cat.png", AttachmentLogic.suggestedSaveName(imageAttachment(name = "cat.png")))
        assertEquals("cat.png", AttachmentLogic.suggestedSaveName(imageAttachment(name = "../../cat.png")))
        assertEquals(
            "pod_${TEST_IMAGE_FILE_ID}.png",
            AttachmentLogic.suggestedSaveName(imageAttachment(name = "..")),
            "图片名净化后为空 → pod_<fileId>.png",
        )
        assertEquals(
            "pod_${TEST_IMAGE_FILE_ID}.png",
            AttachmentLogic.suggestedSaveName(imageAttachment(name = "")),
        )
        assertEquals(
            "pod_${TEST_FILE_FILE_ID}",
            AttachmentLogic.suggestedSaveName(fileAttachment(name = "../..")),
            "非图片回退 pod_<fileId>",
        )
        assertEquals("report.pdf", AttachmentLogic.suggestedSaveName(fileAttachment(name = "report.pdf")))
    }

    @Test
    fun exportNameNeverBlank() {
        assertEquals("x.pdf", AttachmentLogic.exportName(fileAttachment(name = "../x.pdf")))
        assertEquals(TEST_FILE_FILE_ID, AttachmentLogic.exportName(fileAttachment(name = "   ")))
    }

    @Test
    fun uniqueFileNameKeepsFreeNameAndAppendsCounterOnCaseInsensitiveConflict() {
        assertEquals("report.pdf", AttachmentLogic.uniqueFileName("report.pdf", emptySet()))
        assertEquals(
            "report (1).pdf",
            AttachmentLogic.uniqueFileName("report.pdf", setOf("report.pdf")),
        )
        assertEquals(
            "report (3).pdf",
            AttachmentLogic.uniqueFileName(
                "report.pdf",
                setOf("REPORT.PDF", "report (1).pdf", "REPORT (2).PDF"),
            ),
            "大小写不敏感比较，并跳过已被占用的序号",
        )
        assertEquals("notes (1)", AttachmentLogic.uniqueFileName("notes", setOf("notes")))
        assertEquals(
            ".gitignore (1)",
            AttachmentLogic.uniqueFileName(".gitignore", setOf(".gitignore")),
            "点开头的隐藏文件不当作扩展名",
        )
        assertEquals(
            "archive.tar (1).gz",
            AttachmentLogic.uniqueFileName("archive.tar.gz", setOf("archive.tar.gz")),
            "只按最后一个点拆扩展名",
        )
        assertEquals(
            "passwd (1)",
            AttachmentLogic.uniqueFileName("../../etc/passwd", setOf("passwd")),
            "净化去路径后再去重",
        )
        assertEquals("pod_file", AttachmentLogic.uniqueFileName("", emptySet()))
    }

    @Test
    fun uniqueFileNameTruncatesStemButKeepsExtensionAndCounterWithinLimit() {
        val maxName = "a".repeat(116) + ".pdf"
        assertEquals(AttachmentLogic.MAX_FILE_NAME_CHARS, maxName.length)
        val conflict = AttachmentLogic.uniqueFileName(maxName, setOf(maxName))
        assertEquals(AttachmentLogic.MAX_FILE_NAME_CHARS, conflict.length)
        assertTrue(conflict.endsWith(".pdf"), "扩展名保留: $conflict")
        assertTrue(conflict.endsWith(" (1).pdf"), "序号保留: $conflict")
        assertTrue(conflict.startsWith("aaa"))
        assertFalse(conflict.equals(maxName, ignoreCase = true))

        val longRaw = "b".repeat(300) + ".txt"
        val fromRaw = AttachmentLogic.uniqueFileName(longRaw, emptySet())
        assertEquals(AttachmentLogic.MAX_FILE_NAME_CHARS, fromRaw.length)
        assertTrue(fromRaw.endsWith(".txt"))
        val fromRawConflict = AttachmentLogic.uniqueFileName(longRaw, setOf(fromRaw))
        assertEquals(AttachmentLogic.MAX_FILE_NAME_CHARS, fromRawConflict.length)
        assertTrue(fromRawConflict.endsWith(" (1).txt"))
    }

    @Test
    fun fileIdMustBe32LowercaseHex() {
        assertTrue(AttachmentLogic.isValidFileId("0123456789abcdef0123456789abcdef"))
        assertTrue(AttachmentLogic.isValidFileId("f".repeat(32)))
        assertFalse(AttachmentLogic.isValidFileId("F".repeat(32)), "必须小写")
        assertFalse(AttachmentLogic.isValidFileId("f".repeat(31)))
        assertFalse(AttachmentLogic.isValidFileId("f".repeat(33)))
        assertFalse(AttachmentLogic.isValidFileId("g".repeat(32)))
        assertFalse(AttachmentLogic.isValidFileId("../../0123456789abcdef01234567"))
        assertFalse(AttachmentLogic.isValidFileId(""))
    }

    @Test
    fun fileGlyphByMimeFamily() {
        assertEquals("📕", AttachmentLogic.fileGlyph("application/pdf"))
        assertEquals("🎵", AttachmentLogic.fileGlyph("audio/mpeg"))
        assertEquals("🎬", AttachmentLogic.fileGlyph("video/mp4"))
        assertEquals("🖼", AttachmentLogic.fileGlyph("image/png"))
        assertEquals("📝", AttachmentLogic.fileGlyph("text/plain"))
        assertEquals("🗜", AttachmentLogic.fileGlyph("application/zip"))
        assertEquals("📄", AttachmentLogic.fileGlyph("application/octet-stream"))
        assertEquals("📄", AttachmentLogic.fileGlyph(null))
    }

    @Test
    fun cacheDirMatchesCoreWipeLayout() {
        val filesDir = File("files-root")
        assertEquals(
            File(File(filesDir, "cache"), "attachments"),
            AttachmentPaths.cacheDir(filesDir),
        )
        assertTrue(AttachmentPaths.cacheDir(filesDir).path.endsWith("cache${File.separator}attachments"))
    }

    @Test
    fun coreFailureMappingAddsAttachmentCopy() {
        val notFound = CoreFailure.Protocol(
            code = CoreErrorCodes.NOT_FOUND,
            httpStatus = 404,
            serverMessage = "not found",
            retryable = false,
        ).toAttachmentUiError()
        assertEquals("附件不存在或已被删除", notFound.message.resolveForTest())
        assertEquals("not_found", notFound.code)
        assertFalse(notFound.retryable)

        val invalid = CoreFailure.Protocol(
            code = CoreErrorCodes.INVALID_REQUEST,
            httpStatus = 400,
            serverMessage = "bad",
            retryable = false,
        ).toAttachmentUiError()
        assertEquals("附件不可用（标识无效）", invalid.message.resolveForTest())
        assertFalse(invalid.retryable)

        val storage = CoreFailure.Local(LocalFailureKind.STORAGE, "disk full").toAttachmentUiError()
        assertEquals("无法写入本机缓存，请清理空间后重试", storage.message.resolveForTest())
        assertTrue(storage.retryable, "本地缓存写失败允许重试")

        // 其它失败沿用 conversations 的通用映射（按 code / TransportKind 分支）。
        val transport = CoreFailure.Transport(TransportKind.CONNECT, "down", retryable = true)
            .toAttachmentUiError()
        assertEquals("网络连接失败，请检查网络后重试", transport.message.resolveForTest())
        assertTrue(transport.retryable)
        assertEquals("transport.connect", transport.code)

        val rateLimited = CoreFailure.Protocol(
            code = CoreErrorCodes.RATE_LIMITED,
            httpStatus = 429,
            serverMessage = "slow down",
            retryable = true,
        ).toAttachmentUiError()
        assertEquals("操作太频繁，请稍后再试", rateLimited.message.resolveForTest())

        val sizeMismatch = AttachmentErrors.sizeMismatch()
        assertEquals("附件大小校验失败，请重试", sizeMismatch.message.resolveForTest())
        assertTrue(sizeMismatch.retryable)

        val unavailable = AttachmentErrors.unavailable()
        assertEquals("附件文件不可用，请重新下载", unavailable.message.resolveForTest())
        assertTrue(unavailable.retryable)
    }

    @Test
    fun attachmentStringsResolve() {
        // 新资源文件 strings_attachments.xml 被 TestUiStrings 扫描；抽查关键文案存在且可解析。
        assertEquals("保存", stringRes(R.string.attachment_action_save))
        assertEquals("保存到下载位置", stringRes(R.string.attachment_action_save_to_location))
        assertEquals("用其他应用打开", stringRes(R.string.attachment_action_open))
        assertEquals("没有可打开该文件的应用", stringRes(R.string.attachment_error_no_app))
        assertEquals("分享失败", stringRes(R.string.attachment_error_share_failed))
        assertEquals("已保存到相册", stringRes(R.string.attachment_saved))
        assertEquals("已保存到下载/Pod", stringRes(R.string.attachment_saved_downloads))
        assertEquals("已保存到所选文件夹", stringRes(R.string.attachment_saved_custom))
        assertEquals("保存失败，请重试", stringRes(R.string.attachment_save_failed))
        assertEquals(
            "下载位置不可用，请在设置 → 文件与缓存中重新选择或恢复默认",
            stringRes(R.string.attachment_save_location_unavailable),
        )
    }

    private fun stringRes(id: Int): String =
        com.pod.app.ui.text.uiText(id).resolveForTest()
}
