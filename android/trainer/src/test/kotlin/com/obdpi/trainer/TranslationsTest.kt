package com.obdpi.trainer

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** Keeps the languages and the two themes complete while people edit them by hand. */
class TranslationsTest {
    private fun entries(path: String, tag: String): List<Element> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/$path"))
            .getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun names(elements: List<Element>) = elements.map { it.getAttribute("name") }

    @Test fun everyTextExistsInBothLanguagesWithTheSamePlaceholders() {
        val placeholder = Regex("%\\d\\$[a-z]|%%")
        for ((vietnamese, english) in listOf(
            "main/res/values/strings.xml" to "main/res/values-en/strings.xml",
            "debug/res/values/bench.xml" to "debug/res/values-en/bench.xml",
        )) {
            val source = entries(vietnamese, "string").filter { it.getAttribute("translatable") != "false" }
            val translated = entries(english, "string")
            assertEquals("Missing in $english", emptySet<String>(), names(source).toSet() - names(translated).toSet())
            assertEquals("Missing in $vietnamese", emptySet<String>(), names(translated).toSet() - names(source).toSet())
            assertEquals("Order differs", names(source), names(translated))
            source.zip(translated).forEach { (from, to) ->
                fun found(element: Element) = placeholder.findAll(element.textContent).map { it.value }.sorted().toList()
                assertEquals("Placeholders of ${from.getAttribute("name")}", found(from), found(to))
                assertTrue("${to.getAttribute("name")} is empty", to.textContent.isNotBlank())
            }
        }
    }

    @Test fun bothThemesDefineTheSameColors() = assertEquals(
        names(entries("main/res/values/colors.xml", "color")), names(entries("main/res/values-night/colors.xml", "color")),
    )

    @Test fun layoutsTakeTheirTextFromTheTextFiles() {
        val literal = Regex("android:(text|hint|contentDescription)=\"(?!@|\\?)[^\"]+\"")
        val found = File("src/main/res").walk().filter { it.parentFile!!.name.startsWith("layout") && it.isFile }
            .flatMap { file -> literal.findAll(file.readText()).map { "${file.name}: ${it.value}" } }.toList()
        assertEquals(emptyList<String>(), found)
    }
}
