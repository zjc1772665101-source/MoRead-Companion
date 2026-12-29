package com.mozhi.reader.core.i18n

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * 纯 JVM 核对字符串资源：翻译只能覆盖默认资源已有的键，占位符与默认资源一致，
 * translatable="false" 的条目不得出现在翻译里。资源编译只查 XML 语法，查不出这些。
 */
class LocalizationResourceParityTest {
    private val resDir = File("src/main/res")

    private data class Entry(val text: String, val translatable: Boolean)

    private fun load(dir: String) = load(File(resDir, dir))

    private fun load(directory: File): Map<String, Entry> {
        val entries = linkedMapOf<String, Entry>()
        val names = mutableSetOf<String>()
        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        directory.listFiles().orEmpty().filter { it.extension == "xml" }.sortedBy { it.name }.forEach { file ->
            val nodes = parser.parse(file).documentElement.childNodes
            for (i in 0 until nodes.length) {
                val element = nodes.item(i) as? Element ?: continue
                if (element.tagName !in setOf("string", "plurals", "string-array")) continue
                val name = element.getAttribute("name")
                check(names.add(name)) { "${directory.name}/${file.name}: duplicate resource $name" }
                val translatable = element.getAttribute("translatable") != "false"
                if (element.tagName == "string") {
                    entries[name] = Entry(element.textContent, translatable)
                } else {
                    val items = element.getElementsByTagName("item")
                    for (j in 0 until items.length) {
                        val item = items.item(j) as Element
                        val suffix = if (element.tagName == "plurals") item.getAttribute("quantity") else j.toString()
                        check(entries.put("$name#$suffix", Entry(item.textContent, translatable)) == null)
                    }
                }
            }
        }
        return entries
    }

    private fun placeholders(text: String): List<String> =
        Regex("""%(\d+\$)?[-#+ 0,(]*\d*(\.\d+)?[sdfxXc]""").findAll(text).map { it.value }.sorted().toList()

    private fun translationDirs(): List<String> =
        resDir.listFiles().orEmpty()
            .filter { it.name.startsWith("values-") && File(it, "strings.xml").isFile }
            .map { it.name }

    @Test
    fun translationsOnlyCoverDefaultKeysWithMatchingPlaceholders() {
        val defaults = load("values")
        val defaultNames = defaults.keys.map { it.substringBefore('#') }.toSet()
        val problems = mutableListOf<String>()
        translationDirs().forEach { dir ->
            load(dir).forEach { (key, entry) ->
                val name = key.substringBefore('#')
                val base = defaults[key] ?: defaults["$name#other"]
                when {
                    name !in defaultNames -> problems += "$dir: $name 不在默认资源中"
                    base == null -> Unit // 语言自有的复数类别（如英文 one）
                    !base.translatable -> problems += "$dir: $name 标记为 translatable=false，不应翻译"
                    placeholders(base.text) != placeholders(entry.text) ->
                        problems += "$dir: $key 占位符 ${placeholders(entry.text)} ≠ 默认 ${placeholders(base.text)}"
                }
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun englishCoversEveryTranslatableDefaultIncludingCompanionFiles() {
        val base = load("values").filterValues { it.translatable }
        val english = load("values-en")
        val missing = base.keys.filter { it !in english }
        assertTrue("Missing English resources: $missing", missing.isEmpty())
    }

    @Test
    fun formattedStringsUseIndexedPlaceholders() {
        val problems = (listOf("values") + translationDirs()).flatMap { dir ->
            load(dir).filter { (_, entry) -> placeholders(entry.text).any { !it.contains('$') } }
                .map { (key, _) -> "$dir: $key 请使用 %1\$s 这类带序号的占位符" }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }
}
