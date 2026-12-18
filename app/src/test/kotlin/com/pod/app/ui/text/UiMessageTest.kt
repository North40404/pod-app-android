package com.pod.app.ui.text

import com.pod.app.R
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 资源文案测试基础设施自检：JVM 侧直接读 strings*.xml 解析。 */
class UiMessageTest {

    @Test
    fun resolvesSimpleStringResource() {
        assertEquals("会话", uiText(R.string.tab_conversations).resolveForTest())
    }

    @Test
    fun resolvesUnknownAsRaw() {
        assertEquals("server text", UiMessage.Raw("server text").resolveForTest())
    }

    @Test
    fun everyRStringHasStringsXmlEntry() {
        val fields = Class.forName("com.pod.app.R\$string").declaredFields
        assertTrue(fields.isNotEmpty(), "R.string 不应为空")
        val missing = fields.filter { TestUiStrings.template(it.name) == null }.map { it.name }
        assertEquals(emptyList(), missing, "以下 R.string 在 strings*.xml 中找不到对应资源")
    }

    @Test
    fun allFormatSpecifiersArePositionalAndSupported() {
        val fieldNames = Class.forName("com.pod.app.R\$string").declaredFields.map { it.name }
        val allowedSpec = Regex("%%|%\\d+\\$[sd]")
        val bad = ArrayList<String>()
        for (name in fieldNames) {
            val template = TestUiStrings.template(name) ?: continue
            val leftover = allowedSpec.replace(template, "")
            if (leftover.contains('%')) bad += "$name=$template"
        }
        assertEquals(emptyList(), bad, "存在非位置/不支持的格式化占位符: $bad")
    }
}
