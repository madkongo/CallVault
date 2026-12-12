/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * The selected filter chip ("All", "Incoming"...) on the waiting-calls screen drew dark red (owner, OP12 2026-12-09): M3's default
 * selected container is secondaryContainer, which is CoralDeep in CallVault's dark theme. It must look like the Recordings chips
 * (HomeScreen FilterChip: primary at 14 %, primary text; surfaceVariant and onSurfaceVariant when not selected).
 */
class WaitlistChipColorsTest {

    // Stand-ins with every role distinct, so a chip reading the wrong role cannot pass by accident.
    private val dark = darkColorScheme(primary = Color(0xFF00A3A3), secondaryContainer = Color(0xFF5E1F2A), errorContainer = Color(0xFF93000A),
        surfaceVariant = Color(0xFF333B3B), onSurfaceVariant = Color(0xFFBFC8C8))
    private val light = lightColorScheme(primary = Color(0xFF006A6A), secondaryContainer = Color(0xFFFFD9DE), surfaceVariant = Color(0xFFDAE5E4),
        onSurfaceVariant = Color(0xFF3F4948))

    @Test
    fun `dark the selected chip uses the Recordings primary tint, never the coral secondary or the error container`() {
        val c = waitlistChipStyle(dark)
        assertNotEquals("not CoralDeep", dark.secondaryContainer, c.selectedContainer)
        assertNotEquals(dark.errorContainer, c.selectedContainer)
        assertEquals(dark.primary.copy(alpha = 0.14f), c.selectedContainer)
        assertEquals(dark.primary, c.selectedLabel)
        assertEquals(dark.surfaceVariant, c.container)
        assertEquals(dark.onSurfaceVariant, c.label)
    }

    @Test
    fun `light the same roles`() {
        val c = waitlistChipStyle(light)
        assertEquals(light.primary.copy(alpha = 0.14f), c.selectedContainer)
        assertEquals(light.primary, c.selectedLabel)
        assertEquals(light.surfaceVariant, c.container)
    }
}
