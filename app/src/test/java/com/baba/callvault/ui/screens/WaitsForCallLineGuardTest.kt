/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GitHub #96 / BabApps #536 round 2: every place with a Play button that a call can refuse says why ("playback waits until
 * the call is over"). A refused Play is never silent, so the line is on the player page, the list row, the transcript sheet
 * and the Share-a-part preview. A source check: the screens are Compose, and this is the one thing that must not be dropped.
 */
class WaitsForCallLineGuardTest {

    private fun source(relative: String): String {
        val roots = listOf("app/src/main/java", "src/main/java")
        val file = roots.map { File(it, relative) }.firstOrNull { it.isFile } ?: error("missing $relative")
        return file.readText()
    }

    @Test
    fun the_transcript_player_bar_shows_the_line() {
        val bar = source("com/baba/callvault/ui/common/TranscriptPlayerBar.kt")
        assertTrue(bar.contains("blockedByCall: Boolean"))
        assertTrue(bar.contains("WaitsForCallLine("))
    }

    @Test
    fun the_transcript_view_passes_it_through_and_the_home_sheet_feeds_it() {
        assertTrue(source("com/baba/callvault/ui/common/TranscriptView.kt").contains("blockedByCall = blockedByCall"))
        assertTrue(source("com/baba/callvault/ui/screens/HomeScreen.kt").contains("blockedByCall = isThisTrack && playback.blockedByCall"))
    }

    @Test
    fun the_share_a_part_preview_shows_the_line() {
        assertTrue(source("com/baba/callvault/ui/screens/ShareClipScreen.kt").contains("WaitsForCallLine(isThis && playback.blockedByCall)"))
    }
}
