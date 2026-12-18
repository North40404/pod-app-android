package com.pod.app.ui.text

import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * JVM 单测用的文案解析器：直接读取 `app/src/main/res/values/strings*.xml`（与运行时同一个
 * source of truth），不依赖 Android Resources / Robolectric。
 *
 * - `UiMessage.Res` 通过反射把 `R.string.*` 的 int 反查成资源名；
 * - 支持 `%1$s` / `%2$d` 等 Java 格式化参数和嵌套 [UiMessage] 参数；
 * - 支持常见 Android 转义（`\'`、`\"`、`\n`、`\t`、`\\`、`\uXXXX`）。
 *
 * 用法：`assertEquals("账号或密码不正确。", state.errorText.resolveForTest())`。
 */
object TestUiStrings {
    private val templates: Map<String, String> by lazy { loadTemplates() }
    private val rNames: Map<Int, String> by lazy { loadRStringNames() }

    /** 资源名 → 原始模板（已做 Android 转义解码）；资源不存在返回 null。 */
    fun template(name: String): String? = templates[name]

    fun resolve(message: UiMessage): String = when (message) {
        is UiMessage.Raw -> message.text
        is UiMessage.Res -> {
            val name = rNames[message.id] ?: error("R.string id not found: ${message.id}")
            val template = templates[name] ?: error("strings.xml missing resource: $name")
            val args = message.args.map { if (it is UiMessage) resolve(it) else it }
            if (args.isEmpty()) {
                template
            } else {
                String.format(Locale.ROOT, template, *args.toTypedArray())
            }
        }
    }

    private fun stringsDir(): File {
        val configured = System.getProperty("pod.stringsDir")
        val candidates = listOfNotNull(configured?.let(::File), File("src/main/res/values"))
        return candidates.firstOrNull { it.isDirectory }
            ?: error("strings dir not found; checked: $candidates")
    }

    private fun loadTemplates(): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        val files = stringsDir().listFiles { file ->
            file.isFile && file.name.startsWith("strings") && file.name.endsWith(".xml")
        }.orEmpty().sortedBy { it.name }
        for (file in files) {
            val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val nodes = document.getElementsByTagName("string")
            for (index in 0 until nodes.length) {
                val element = nodes.item(index) as Element
                val name = element.getAttribute("name")
                result[name] = unescapeAndroidString(element.textContent)
            }
        }
        return result
    }

    private fun loadRStringNames(): Map<Int, String> {
        val result = HashMap<Int, String>()
        val fields = Class.forName("com.pod.app.R\$string").declaredFields
        for (field in fields) {
            result[field.getInt(null)] = field.name
        }
        return result
    }

    private fun unescapeAndroidString(raw: String): String {
        val out = StringBuilder(raw.length)
        var index = 0
        while (index < raw.length) {
            val char = raw[index]
            if (char != '\\' || index == raw.length - 1) {
                out.append(char)
                index += 1
                continue
            }
            val next = raw[index + 1]
            when (next) {
                'n' -> {
                    out.append('\n')
                    index += 2
                }
                't' -> {
                    out.append('\t')
                    index += 2
                }
                '\'' -> {
                    out.append('\'')
                    index += 2
                }
                '"' -> {
                    out.append('"')
                    index += 2
                }
                '\\' -> {
                    out.append('\\')
                    index += 2
                }
                'u' -> {
                    val hex = raw.substring(index + 2, minOf(index + 6, raw.length))
                    out.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                    index += 6
                }
                else -> {
                    out.append(next)
                    index += 2
                }
            }
        }
        return out.toString()
    }
}

/** 单测里把 `UiMessage` 解析成当前中文字符串。 */
fun UiMessage.resolveForTest(): String = TestUiStrings.resolve(this)
