/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G11-B (N2-086, BabApps #441): an app call, or an import, never borrows the length of a carrier call that started within the call log's
 * matching window. The one rule is [CallLogLength.forRow] (the list pass and the backfill both read it).
 */
class AppCallDurationTest {
    private val carrier = "20260101_100000.000+0200_in_0501111111.ogg"
    private val app = "20260101_100000.000+0200_voip-WhatsApp_Dana.ogg"
    private val imported = "20260101_100000.000+0200_import_Voice.m4a"
    private val startedAt = RecordingsRepository.parseName(carrier).startedAtMillis!!
    private val log = mapOf(startedAt to CallDurationLookup.CallMatch(300L, true))

    @Test
    fun `a carrier call takes the call log length`() {
        assertEquals(300L, CallLogLength.forRow(carrier, startedAt, log, emptySet()))
    }

    @Test
    fun `an app call at the same minute takes nothing from the call log`() {
        assertEquals(null, CallLogLength.forRow(app, startedAt, log, emptySet()))
    }

    @Test
    fun `an import takes nothing from the call log`() {
        assertEquals(null, CallLogLength.forRow(imported, startedAt, log, emptySet()))
    }

    @Test
    fun `only carrier calls are asked of the call log`() {
        val rows = listOf(carrier to 1L, app to 2L, imported to 3L)
        assertEquals(listOf(1L), CallLogLength.startsToAsk(rows))
    }
}
