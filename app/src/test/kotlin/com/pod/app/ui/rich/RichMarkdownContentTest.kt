package com.pod.app.ui.rich

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 富内容上限判定的 JVM 单测（不依赖 Android 设备/Robolectric）。
 *
 * 覆盖 docs/pod-app-android/04-富内容.md §4 的降级规则：128 KiB / 500 行，
 * 空文本不渲染，超限降级纯文本。判定逻辑本身是纯 Kotlin，见 [RichMarkdownContent]。
 */
class RichMarkdownContentTest {

    @Test
    fun `empty and blank content renders nothing`() {
        assertEquals(RichMarkdownContent.Empty, classifyRichMarkdown(""))
        assertEquals(RichMarkdownContent.Empty, classifyRichMarkdown("   "))
        assertEquals(RichMarkdownContent.Empty, classifyRichMarkdown("\n\t \r\n"))
    }

    @Test
    fun `normal markdown is renderable`() {
        val text = "# 标题\n\n中文段落与 `code`、**粗体**。"
        assertEquals(RichMarkdownContent.Renderable(text), classifyRichMarkdown(text))
    }

    @Test
    fun `exactly at byte limit is still renderable`() {
        val text = "a".repeat(RichMarkdownLimits.MAX_BYTES)
        assertEquals(RichMarkdownContent.Renderable(text), classifyRichMarkdown(text))
    }

    @Test
    fun `one byte over limit falls back to plain text`() {
        val text = "a".repeat(RichMarkdownLimits.MAX_BYTES + 1)
        val content = classifyRichMarkdown(text)
        assertTrue(content is RichMarkdownContent.PlainTextFallback)
        content as RichMarkdownContent.PlainTextFallback
        assertEquals(RichMarkdownContent.PlainTextFallback.Reason.TooManyBytes, content.reason)
        assertEquals(text, content.text)
    }

    @Test
    fun `limit counts utf8 bytes for cjk text`() {
        // 中 = 3 字节；43690 * 3 = 131070 <= 128 KiB，43691 * 3 = 131073 > 128 KiB。
        val fit = "中".repeat(43_690)
        assertEquals(131_070, fit.toByteArray(Charsets.UTF_8).size)
        assertTrue(classifyRichMarkdown(fit) is RichMarkdownContent.Renderable)

        val tooBig = "中".repeat(43_691)
        assertEquals(131_073, tooBig.toByteArray(Charsets.UTF_8).size)
        val content = classifyRichMarkdown(tooBig)
        assertTrue(content is RichMarkdownContent.PlainTextFallback)
        assertEquals(
            RichMarkdownContent.PlainTextFallback.Reason.TooManyBytes,
            (content as RichMarkdownContent.PlainTextFallback).reason,
        )
    }

    @Test
    fun `exactly 500 lines is renderable but 501 lines falls back`() {
        val fiveHundred = (1..500).joinToString("\n") { "line $it" }
        assertEquals(500, countMarkdownLines(fiveHundred))
        assertEquals(RichMarkdownContent.Renderable(fiveHundred), classifyRichMarkdown(fiveHundred))

        val tooMany = (1..501).joinToString("\n") { "line $it" }
        assertEquals(501, countMarkdownLines(tooMany))
        val content = classifyRichMarkdown(tooMany)
        assertTrue(content is RichMarkdownContent.PlainTextFallback)
        assertEquals(
            RichMarkdownContent.PlainTextFallback.Reason.TooManyLines,
            (content as RichMarkdownContent.PlainTextFallback).reason,
        )
    }

    @Test
    fun `line counting handles trailing newline and single line`() {
        assertEquals(0, countMarkdownLines(""))
        assertEquals(1, countMarkdownLines("no newline"))
        assertEquals(2, countMarkdownLines("a\nb"))
        assertEquals(2, countMarkdownLines("a\n"))
        assertFalse(countMarkdownLines("a") > 1)
    }
}
