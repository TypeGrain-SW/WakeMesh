package dev.wakemesh.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Unit tests run with the module directory as the working directory. */
class StringResourcesTest {
    private val placeholder = Regex("""%(\d\$)?[ds]""")

    private val resources = listOf("src/main/res", "../runtime-android/src/main/res")

    private fun load(folder: String, root: String = resources.first()): Map<String, String> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("$root/$folder/strings.xml")).documentElement
        return (0 until document.childNodes.length).map(document.childNodes::item).filterIsInstance<Element>()
            .filter { it.getAttribute("translatable") != "false" }
            .associate { it.getAttribute("name") to it.textContent }
    }

    @Test
    fun `every string exists in all languages with the same placeholders`() {
        resources.forEach(::checkTranslations)
    }

    private fun checkTranslations(root: String) {
        val english = load("values", root)
        listOf("values-ru", "values-iw").forEach { folder ->
            val translated = load(folder, root)
            assertEquals(english.keys, translated.keys, folder)
            english.forEach { (name, text) ->
                val expected = placeholder.findAll(text).map { it.value }.toSet()
                assertEquals(expected, placeholder.findAll(translated.getValue(name)).map { it.value }.toSet(), "$folder/$name")
            }
        }
    }

    @Test
    fun `stop and snooze labels differ in every language`() {
        listOf("values", "values-ru", "values-iw").map { load(it) }.forEach {
            assertTrue(it.getValue("ring_stop") !in it.getValue("ring_snooze_minutes"))
        }
    }
}
