/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import com.baba.callvault.data.settings.FreezeWindowCalls.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** G09-A F2 (design 3.5): the window's calls come from the catalog plus the waiting files, not from the Home list's rows. */
class FreezeWindowCallsTest {

    private val carrier = "20261112_143520.000+0200_in_0541234567.ogg"
    private val appCall = "20261112_150000.000+0200_voip-WhatsApp_Dana.ogg"
    private val imported = "20261112_160000.000+0200_import_voice note.ogg"
    private fun pkg(label: String): String? = if (label == "WhatsApp") "com.whatsapp" else null

    private fun calls(catalog: List<Source>, waiting: List<Source> = emptyList()) = FreezeWindowCalls.callsOf(catalog, waiting, ::pkg)

    @Test
    fun `a catalog row gives its direction, number and start, and an app call its package`() {
        val out = calls(listOf(Source(carrier, 1L), Source(appCall, 1L)))
        val phone = out.single { it.name == carrier }
        assertEquals(true, phone.incoming)
        assertEquals("0541234567", phone.number)
        val app = out.single { it.name == appCall }
        assertEquals("WhatsApp", app.voipApp)
        assertEquals("com.whatsapp", app.voipPackage)
    }

    @Test
    fun `a waiting file counts, under the final name its note holds, so a call not yet in the folder is not missed`() {
        val out = calls(catalog = emptyList(), waiting = listOf(Source(carrier, 42L)))
        assertEquals(listOf(carrier), out.map { it.name })
    }

    @Test
    fun `a call in both the catalog and the waiting list is one call`() {
        assertEquals(1, calls(listOf(Source(carrier, 1L)), listOf(Source(carrier, 1L))).size)
    }

    @Test
    fun `an imported file and a sidecar are not calls`() {
        assertEquals(emptyList<String>(), calls(listOf(Source(imported, 1L), Source("20261112_143520.000+0200_in_1.json", 1L))).map { it.name })
    }

    @Test
    fun `the start falls back to the file time when the name has none, and stays null when neither is known`() {
        val odd = "odd name.ogg"
        assertEquals(77L, calls(listOf(Source(odd, 77L))).single().startedAtMs)
        assertNull(calls(listOf(Source(odd, null))).single().startedAtMs)
    }
}
