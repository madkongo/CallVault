package com.baba.callvault.system.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #426: every locale defines the quantity items its plural rules need for the unstar day counts. The table is
 * hardcoded (CLDR forms) so the test does not depend on the device or JVM locale data.
 */
class UnstarPluralsResourceTest {

    private val required: Map<String, Set<String>> = mapOf(
        "values" to setOf("one", "other"),
        "values-ar" to setOf("zero", "one", "two", "few", "many", "other"),
        "values-b+zh+Hant" to setOf("other"),
        "values-bn" to setOf("one", "other"),
        "values-de" to setOf("one", "other"),
        "values-el" to setOf("one", "other"),
        "values-es" to setOf("one", "many", "other"),
        "values-fa" to setOf("one", "other"),
        "values-fr" to setOf("one", "many", "other"),
        "values-hu" to setOf("one", "other"),
        "values-it" to setOf("one", "many", "other"),
        "values-pl" to setOf("one", "few", "many", "other"),
        "values-pt-rBR" to setOf("one", "many", "other"),
        "values-ru" to setOf("one", "few", "many", "other"),
        "values-tr" to setOf("one", "other"),
        "values-uk" to setOf("one", "few", "many", "other"),
        "values-vi" to setOf("other"),
        "values-zh-rCN" to setOf("other"),
    )

    private val names = listOf("unstar_age", "unstar_past_device", "unstar_past_drive")

    private val res: File = listOf("src/main/res", "app/src/main/res").map { File(it) }.first { it.isDirectory }

    private fun quantities(xml: String, plural: String): Set<String> {
        val block = Regex("""<plurals name="$plural">([\s\S]*?)</plurals>""").find(xml)?.groupValues?.get(1) ?: return emptySet()
        return Regex("""<item quantity="(\w+)">""").findAll(block).map { it.groupValues[1] }.toSet()
    }

    @Test fun `the table covers exactly the locale folders`() {
        val folders = res.listFiles { f -> f.isDirectory && f.name.startsWith("values") && File(f, "strings.xml").isFile }!!.map { it.name }.toSet()
        assertEquals(folders, required.keys)
    }

    @Test fun `every locale defines the quantities its plural rules require`() {
        val missing = mutableListOf<String>()
        for ((folder, need) in required) {
            val xml = File(res, "$folder/strings.xml").readText()
            for (n in names) {
                val have = quantities(xml, n)
                if (!have.containsAll(need)) missing += "$folder/$n lacks ${need - have}"
            }
        }
        assertTrue(missing.toString(), missing.isEmpty())
    }

    private fun items(xml: String, plural: String): Map<String, String> {
        val block = Regex("""<plurals name="$plural">([\s\S]*?)</plurals>""").find(xml)?.groupValues?.get(1) ?: return emptyMap()
        return Regex("""<item quantity="(\w+)">(.*?)</item>""").findAll(block).associate { it.groupValues[1] to it.groupValues[2] }
    }

    /** Arabic's dual is the one place a numeral is dropped on purpose: "two days" is a single word, يومان. */
    private fun mayOmitArgument(folder: String, quantity: String) = folder == "values-ar" && quantity == "two"

    @Test fun `every plural item is non-empty and carries its day count`() {
        val bad = mutableListOf<String>()
        for (folder in required.keys) {
            val xml = File(res, "$folder/strings.xml").readText()
            for (n in names) for ((q, text) in items(xml, n)) {
                if (text.isBlank()) bad += "$folder/$n/$q is empty"
                else if (!text.contains("%1\$d") && !mayOmitArgument(folder, q)) bad += "$folder/$n/$q lacks %1\$d"
            }
        }
        assertTrue(bad.toString(), bad.isEmpty())
    }

    @Test fun `every locale has the from-today string, non-empty and without a number`() {
        val bad = mutableListOf<String>()
        for (folder in required.keys) {
            val xml = File(res, "$folder/strings.xml").readText()
            val text = Regex("""<string name="unstar_age_today">(.*?)</string>""").find(xml)?.groupValues?.get(1)
            if (text.isNullOrBlank()) bad += "$folder lacks unstar_age_today" else if (text.contains("%")) bad += "$folder/unstar_age_today has a format"
        }
        assertTrue(bad.toString(), bad.isEmpty())
    }
}
