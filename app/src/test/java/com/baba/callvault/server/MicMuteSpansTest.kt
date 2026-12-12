/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.verdict.Span
import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #432, #398: the call app's mute spells, written in the capture health, become mute spans for the verdict. */
class MicMuteSpansTest {

    @Test
    fun `a closed spell is a span from its mute to its unmute`() {
        val health = "VoIP system mic mute turned on at 12000ms\nVoIP mic unmuted at 20000ms after 8000ms"
        assertEquals(listOf(Span(12_000L, 20_000L)), MicMuteWatch.spansIn(health, endMs = 60_000L))
    }

    @Test
    fun `a spell still open at the end runs to the end of the call`() {
        assertEquals(listOf(Span(30_000L, 60_000L)), MicMuteWatch.spansIn("VoIP system mic mute turned on at 30000ms", 60_000L))
    }

    @Test
    fun `a spell that was already on at capture start keeps its suspect note and still counts`() {
        val health = "VoIP system mic mute turned on at 0ms (already on at capture start: suspect, possibly stale)"
        assertEquals(listOf(Span(0L, 60_000L)), MicMuteWatch.spansIn(health, 60_000L))
    }

    @Test
    fun `several spells and no health text`() {
        val health = "VoIP system mic mute turned on at 1000ms\nVoIP mic unmuted at 2000ms after 1000ms\nVoIP system mic mute turned on at 5000ms\nVoIP mic unmuted at 6500ms after 1500ms"
        assertEquals(listOf(Span(1_000L, 2_000L), Span(5_000L, 6_500L)), MicMuteWatch.spansIn(health, 9_000L))
        assertEquals(emptyList<Span>(), MicMuteWatch.spansIn(null, 9_000L))
        assertEquals(emptyList<Span>(), MicMuteWatch.spansIn("nothing here", 9_000L))
    }
}
