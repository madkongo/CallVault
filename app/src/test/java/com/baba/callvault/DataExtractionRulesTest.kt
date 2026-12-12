/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F4-4 (BabApps #431): what rides a device-to-device phone move. The transcripts database (with its stars, tags, notes and
 * transcripts) and the settings snapshot do; the ADB key, the recordings' database (SAF URIs and grants of THIS phone),
 * the preferences (pairing, transport, watchdog state) never do. The cloud backup takes nothing.
 */
class DataExtractionRulesTest {

    private fun rules(): String =
        File("src/main/res/xml/data_extraction_rules.xml").readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")

    private fun section(tag: String): String =
        Regex("<$tag>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL).find(rules())?.groupValues?.get(1) ?: error("no <$tag> section")

    private fun includes(body: String): List<Pair<String, String>> =
        Regex("""<include\s+domain="(\w+)"\s+path="([^"]+)"\s*/>""").findAll(body).map { it.groupValues[1] to it.groupValues[2] }.toList()

    @Test
    fun `device transfer carries the transcripts database, its wal and shm, and the settings snapshot`() {
        val inc = includes(section("device-transfer"))

        assertTrue("database" to "transcripts.db" in inc)
        assertTrue("database" to "transcripts.db-wal" in inc)
        assertTrue("database" to "transcripts.db-shm" in inc)
        assertTrue("file" to "transfer/" in inc)
    }

    @Test
    fun `device transfer is an explicit include list - nothing else rides`() {
        val inc = includes(section("device-transfer"))

        assertEquals(4, inc.size)
        assertFalse("the recordings database holds this phone's SAF URIs", inc.any { it.second.contains("recordings.db") })
        assertFalse("the ADB key never leaves the phone", inc.any { it.second.contains("adbkey") })
        assertFalse("no preferences: pairing, transport and watchdog state are this phone's", inc.any { it.first == "sharedpref" })
        assertFalse("no whole domain", inc.any { it.second == "." })
        assertFalse(section("device-transfer").contains("<exclude domain=\"file\" path=\"adbkey\""))
    }

    @Test
    fun `cloud backup includes nothing and excludes every domain`() {
        val body = section("cloud-backup")

        assertTrue(includes(body).isEmpty())
        listOf("root", "file", "database", "sharedpref", "external").forEach { domain ->
            assertTrue("cloud-backup must exclude $domain", Regex("""<exclude\s+domain="$domain"\s+path="\."\s*/>""").containsMatchIn(body))
        }
    }

    @Test
    fun `the rules file says why the ADB key is out, so nobody adds it later`() {
        val raw = File("src/main/res/xml/data_extraction_rules.xml").readText()

        assertTrue(raw.contains("adbkey"))
    }
}
