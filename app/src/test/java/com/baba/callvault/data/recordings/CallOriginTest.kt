/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** G11 design note §3.4 (N2-141, L6): one origin for a row, whatever asks. */
class CallOriginTest {
    private val carrier = "20260101_100000.000+0200_in_0501111111.ogg"
    private val app = "20260101_100000.000+0200_voip-WhatsApp_Dana.ogg"
    private val unnamedApp = "20260101_100000.000+0200_voip_Dana.ogg"
    private val imported = "20260101_100000.000+0200_import_Voice.m4a"

    @Test fun `the origin matrix`() {
        assertEquals(CallOrigin.Phone, CallOrigin.of(carrier, null, false))
        assertEquals(CallOrigin.App("WhatsApp"), CallOrigin.of(app, "WhatsApp", false))
        assertEquals(CallOrigin.UnnamedApp, CallOrigin.of(unnamedApp, null, false))
        assertEquals(CallOrigin.Imported, CallOrigin.of(imported, null, true))
    }

    @Test fun `an import is Imported even when a stale app label rides on the row, and even when the flag is missing`() {
        assertEquals(CallOrigin.Imported, CallOrigin.of(imported, "WhatsApp", true))
        assertEquals(CallOrigin.Imported, CallOrigin.of(imported, null, false))
        assertEquals(CallOrigin.Imported, CallOrigin.of(carrier, null, true))
    }

    @Test fun `a blank app label is not an app`() {
        assertEquals(CallOrigin.UnnamedApp, CallOrigin.of(unnamedApp, "  ", false))
    }

    @Test fun `app keys ignore case and outer spaces, and a renamed app is another origin`() {
        assertEquals(CallOrigin.App("WhatsApp").key, CallOrigin.App(" whatsapp ").key)
        assertNotEquals(CallOrigin.App("WhatsApp").key, CallOrigin.App("WhatsApp Business").key)
        assertEquals(setOf("phone", "other", "imported"), setOf(CallOrigin.Phone.key, CallOrigin.UnnamedApp.key, CallOrigin.Imported.key))
    }
}
