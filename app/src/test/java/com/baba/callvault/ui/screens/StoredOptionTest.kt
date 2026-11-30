/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.ui.common.OptionItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** G09-B (design 3.1, N2-023): a stored value that is not a preset is shown as itself, never as the first preset. */
class StoredOptionTest {

    private val presets = listOf(OptionItem("0", "Keep forever"), OptionItem("7", "7 days"), OptionItem("30", "30 days"), OptionItem("90", "90 days"))

    @Test fun `a preset is not added twice`() {
        assertSame(presets, StoredOption.withStored(presets, "30", "30 days"))
    }

    @Test fun `a non-preset value is inserted in numeric order and labelled as itself`() {
        val out = StoredOption.withStored(presets, "45", "45 days")
        assertEquals(listOf("0", "7", "30", "45", "90"), out.map { it.key })
        assertEquals("45 days", out.first { it.key == "45" }.label)
    }

    @Test fun `a value above every preset goes last`() {
        assertEquals(listOf("0", "7", "30", "90", "400"), StoredOption.withStored(presets, "400", "400 days").map { it.key })
    }

    @Test fun `a non-numeric key is appended`() {
        assertEquals("zz", StoredOption.withStored(presets, "zz", "zz").last().key)
    }

    @Test fun `zero and negative values are keyed as the off option`() {
        assertEquals("0", StoredOption.keyOf(0L))
        assertEquals("0", StoredOption.keyOf(-5L))
        assertEquals("45", StoredOption.keyOf(45L))
    }

    @Test fun `the selected option is found by key, and never falls back to the first preset`() {
        val out = StoredOption.withStored(presets, "45", "45 days")
        assertEquals("45 days", StoredOption.selected(out, "45").label)
        assertEquals("Keep forever", StoredOption.selected(out, "0").label)
    }

    @Test fun `a bit rate that is not in the list is shown with its own number`() {
        val out = StoredOption.withStored(listOf(OptionItem("24000", "24 kbps"), OptionItem("64000", "64 kbps")), "32000", "32 kbps")
        assertEquals(listOf("24000", "32000", "64000"), out.map { it.key })
    }
}
