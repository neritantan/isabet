package org.isabet.core.ui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
    fun `nothing on the screens around the session or in the voice says that a drop went in or is in the right place`() {
        val shell = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(res.resolve("values/shell.xml")).documentElement
            .getElementsByTagName("string").let { l -> (0 until l.length).associate { (l.item(it) as Element).getAttribute("name") to l.item(it).textContent } }
        val clips = Json.parseToJsonElement(File(System.getProperty("isabet.shared")).resolve("audio/en/clips.json").readText()).jsonObject
            .mapValues { it.value.jsonPrimitive.content }
        assertTrue(shell.size > 20 && clips.size > 10)
        for ((name, t) in shell + clips) {
            for (claim in listOf("into", "went in", "in your eye", "entered", "success", "perfect", "aligned", "right place")) assertTrue(claim !in t.lowercase(), "$name: $t")
            assertTrue(t.none { it in "çğıöşüÇĞİÖŞÜ" }, "$name: $t")
        }
    }
}
