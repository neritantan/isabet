package org.isabet.core.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** The modern app's language files: the same names and the same {placeholders} in each. */
class LanguageFilesTest {
    private val res = File(System.getProperty("isabet.shared")).resolve("../mobile/app/src/modern/res")

    /** name (with the quantity of a plural) -> text. */
    private fun texts(folder: String): Map<String, String> {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(res.resolve("$folder/strings.xml")).documentElement
        fun all(tag: String, e: Element = root) = e.getElementsByTagName(tag).let { l -> (0 until l.length).map { l.item(it) as Element } }
        return all("string").associate { it.getAttribute("name") to it.textContent } +
            all("plurals").flatMap { p -> all("item", p).map { "${p.getAttribute("name")}/${it.getAttribute("quantity")}" to it.textContent } }
    }

    private val tr = texts("values")
    private val en = texts("values-en")

    @Test
    fun `English has every text and the same placeholders`() {
        assertEquals(tr.keys, en.keys)
        val holes = Regex("\\{\\w+\\}|%d")
        for ((name, t) in tr) assertEquals(holes.findAll(t).map { it.value }.toSet(), holes.findAll(en.getValue(name)).map { it.value }.toSet(), name)
    }

    @Test
    fun `the app keeps its name and nothing Turkish is left in the English file`() {
        assertEquals("İsabet", en["app_name"])
        for ((name, t) in en) if (name != "app_name") assertTrue(t.none { it in "çğıöşüÇĞİÖŞÜ" }, "$name: $t")
    }

    @Test
    fun `the result for an unsure drop does not say that it went in`() {
        for (name in listOf("result_drops_eye", "result_drops", "result_closed", "result_unsure", "result_line_cannot_tell")) {
            val t = en.getValue(name).lowercase()
            for (claim in listOf("into", "went in", "in your", "entered", "success")) assertTrue(claim !in t, "$name: $t")
        }
    }
}
