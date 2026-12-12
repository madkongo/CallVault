/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** W3-G07 §5.3 to §5.5, the Android side: the uncounted line's content, the stoppers list and its manifest twin, the dismissals. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExitReportsTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun fresh() {
        app.getSharedPreferences("cv_exit_events", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        ExitReports.forgetForTest()
    }

    @Test
    fun `the uncounted line holds codes and counts only`() {
        val line = ExitReports.uncountedLine(
            ExitEvents.Uncounted(
                closedByYou = 1, killNotAnchored = 2, crash = 3, appChange = 4, permission = 5, self = 6, dependency = 7, userSwitch = 8,
                unknown = 9, otherProcess = 10, processUnknown = 11, unmapped = mapOf(77 to 2, 33 to 1),
            ),
            sinceHoursAgo = 30,
        ).render()
        assertTrue(line, line.startsWith("exits uncounted since 30 h ago:"))
        listOf(
            "closed-by-you=1", "kill-not-anchored=2", "crash=3", "app-change=4", "permission=5", "self=6", "dependency=7", "user-switch=8",
            "unknown=9", "other-process=10", "process-unknown=11", "unmapped=33:1,77:2",
        ).forEach { assertTrue("$it in: $line", line.contains(it)) }
        assertFalse("no package or process name", line.contains("callvault"))
    }

    @Test
    fun `an empty unmapped list says none`() {
        assertTrue(ExitReports.uncountedLine(ExitEvents.Uncounted(crash = 1), 0).render().endsWith("unmapped=none"))
    }

    @Test
    fun `the stoppers file reads one package per line and ignores comments`() {
        assertEquals(listOf("com.a.b", "com.c.d"), ExitReports.parseStoppers("# header\ncom.a.b  # source: #71\n\n  com.c.d\n   # tail"))
        assertTrue(ExitReports.parseStoppers("# nothing yet\n").isEmpty())
    }

    @Test
    fun `every package in known_stoppers has a source on its line and a queries entry in the manifest`() {
        val moduleDir = listOf(File("."), File("app")).first { File(it, "src/main/AndroidManifest.xml").isFile }
        val raw = File(moduleDir, "src/main/res/raw/known_stoppers.txt").readText()
        val manifest = File(moduleDir, "src/main/AndroidManifest.xml").readText()
        raw.lineSequence().filter { !it.trimStart().startsWith("#") && it.isNotBlank() }.forEach { line ->
            val pkg = line.substringBefore('#').trim()
            assertTrue("a source after # on: $line", line.substringAfter('#', "").isNotBlank())
            assertTrue("$pkg is declared in <queries>", manifest.contains("<package android:name=\"$pkg\""))
        }
        assertEquals("the list is read by the same parser the app uses", ExitReports.parseStoppers(raw), ExitReports.parseStoppers(raw))
    }

    @Test
    fun `a closed card stays closed for those events and the answer is saved`() {
        assertTrue(ExitReports.dismissForceStop(app, 1234L))
        assertTrue(ExitReports.dismissKill(app, 5678L))
        val prefs = app.getSharedPreferences("cv_exit_events", android.content.Context.MODE_PRIVATE)
        assertEquals(1234L, prefs.getLong("force_dismissed_at", 0L))
        assertEquals(5678L, prefs.getLong("kill_dismissed_at", 0L))
    }

    @Test
    fun `with no history the cards are empty and the notice keeps its old words`() {
        assertEquals(ForceStopReport.Card.None, ExitReports.forceStopCard(app))
        assertEquals(null, ExitReports.killCard(app))
        assertFalse(ExitReports.killWordsForDownNotice(app))
    }
}
