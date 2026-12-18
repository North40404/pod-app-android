package com.pod.app.feature.attachments

import com.pod.app.ui.rich.RichMarkdownContent
import com.pod.app.ui.rich.classifyRichMarkdown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 文本预览纯逻辑（桌面同口径）：类型判定、2 MiB / 256 KiB 上限、UTF-8 lossy + BOM。 */
class AttachmentPreviewLogicTest {

    @Test
    fun previewableMimesIgnoreParametersAndCase() {
        assertTrue(AttachmentLogic.isPreviewable("text/plain", "notes.bin"))
        assertTrue(AttachmentLogic.isPreviewable("text/markdown", "README"))
        assertTrue(AttachmentLogic.isPreviewable("text/plain; charset=utf-8", "notes.TXT"))
        assertTrue(AttachmentLogic.isPreviewable(" TEXT/MARKDOWN ; charset=UTF-8", "blob"))
        assertTrue(AttachmentLogic.isPreviewable("text/markdown;charset=utf-8", null))
        assertFalse(AttachmentLogic.isPreviewable("text/html", "page.html"))
        assertFalse(AttachmentLogic.isPreviewable("application/json", "data.json"))
        assertFalse(AttachmentLogic.isPreviewable("image/png", "shot.png"))
        assertFalse(AttachmentLogic.isPreviewable("application/pdf", "report.pdf"))
    }

    @Test
    fun previewableExtensionsAreCaseInsensitive() {
        assertTrue(AttachmentLogic.isPreviewable("application/octet-stream", "design.md"))
        assertTrue(AttachmentLogic.isPreviewable("application/pdf", "notes.TXT"))
        assertTrue(AttachmentLogic.isPreviewable("application/json", "Guide.Markdown"))
        assertTrue(AttachmentLogic.isPreviewable(null, "readme.MD"))
        assertFalse(AttachmentLogic.isPreviewable("application/octet-stream", "notes.txt.bak"))
        assertFalse(AttachmentLogic.isPreviewable("application/octet-stream", "md"))
        assertFalse(AttachmentLogic.isPreviewable(null, null))
        assertFalse(AttachmentLogic.isPreviewable("text/plain-ish", "nope"))
    }

    @Test
    fun previewableAttachmentUsesMimeAndName() {
        assertTrue(AttachmentLogic.isPreviewable(textAttachment(name = "a.bin", mime = "text/plain; charset=utf-8")))
        assertTrue(AttachmentLogic.isPreviewable(textAttachment(name = "a.MD", mime = "application/octet-stream")))
        assertFalse(AttachmentLogic.isPreviewable(textAttachment(name = "a.pdf", mime = "application/pdf")))
    }

    @Test
    fun previewLimitsMatchDesktopConstants() {
        assertEquals(2L * 1024L * 1024L, AttachmentLogic.PREVIEW_MAX_BYTES)
        assertEquals(256 * 1024, AttachmentLogic.PREVIEW_RICH_MAX_BYTES)
    }

    @Test
    fun previewRenderModeUses256KiBBudget() {
        val atLimit = "a".repeat(AttachmentLogic.PREVIEW_RICH_MAX_BYTES)
        assertEquals(AttachmentReaderRender.RICH_MARKDOWN, AttachmentLogic.previewRenderMode(atLimit))
        val overLimit = "a".repeat(AttachmentLogic.PREVIEW_RICH_MAX_BYTES + 1)
        assertEquals(AttachmentReaderRender.PLAIN_TEXT, AttachmentLogic.previewRenderMode(overLimit))
        // 多字节字符按 UTF-8 字节数计：256 KiB = 262144 = 87381 * 3 + 1。
        assertEquals(
            AttachmentReaderRender.RICH_MARKDOWN,
            AttachmentLogic.previewRenderMode("中".repeat(87381)),
        )
        assertEquals(
            AttachmentReaderRender.PLAIN_TEXT,
            AttachmentLogic.previewRenderMode("中".repeat(87382)),
        )
    }

    @Test
    fun decodePreviewTextStripsBomAndUsesLossyUtf8() {
        val withBom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "你好".toByteArray()
        assertEquals("你好", AttachmentLogic.decodePreviewText(withBom))
        val invalid = byteArrayOf('a'.code.toByte(), 0xFF.toByte(), 'b'.code.toByte())
        assertEquals("a\uFFFDb", AttachmentLogic.decodePreviewText(invalid))
        assertEquals("plain", AttachmentLogic.decodePreviewText("plain".toByteArray()))
    }

    @Test
    fun richMarkdownClassifierAcceptsPreviewBudgetOverride() {
        val max = "a".repeat(AttachmentLogic.PREVIEW_RICH_MAX_BYTES)
        val renderable = classifyRichMarkdown(
            max,
            maxBytes = AttachmentLogic.PREVIEW_RICH_MAX_BYTES,
            maxLines = Int.MAX_VALUE,
        )
        assertTrue(renderable is RichMarkdownContent.Renderable)
        val tooBig = classifyRichMarkdown(
            max + "a",
            maxBytes = AttachmentLogic.PREVIEW_RICH_MAX_BYTES,
            maxLines = Int.MAX_VALUE,
        )
        assertTrue(tooBig is RichMarkdownContent.PlainTextFallback)
        assertEquals(RichMarkdownContent.PlainTextFallback.Reason.TooManyBytes, tooBig.reason)
        // 预览不受聊天的 500 行限制（行数预算由调用方传 Int.MAX_VALUE）。
        val manyLines = (1..501).joinToString("\n") { "line $it" }
        assertTrue(
            classifyRichMarkdown(
                manyLines,
                maxBytes = AttachmentLogic.PREVIEW_RICH_MAX_BYTES,
                maxLines = Int.MAX_VALUE,
            ) is RichMarkdownContent.Renderable,
        )
        assertTrue(classifyRichMarkdown(manyLines) is RichMarkdownContent.PlainTextFallback)
    }
}
