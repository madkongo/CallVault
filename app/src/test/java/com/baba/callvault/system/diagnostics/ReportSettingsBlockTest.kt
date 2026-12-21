/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G12-A2 (design W3-G12 §3.1, §9 ReportSettingsBlockTest and ReportPackagesTest): the report header's settings block. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReportSettingsBlockTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)

    private fun block(appList: ReportSettingsBlock.AppListCounts? = ReportSettingsBlock.AppListCounts(4, 11, 1), streak: Int? = 2) =
        ReportSettingsBlock.lines(prefs, app.packageName, appList, streak) { "NONE" }

    @Test
    fun `every listed setting appears under the heading`() {
        prefs.setRecordingState(RecordingState.STOPPED)
        val lines = block()
        assertEquals(ReportSettingsBlock.HEADING, lines.first())
        assertFalse(lines.any { it.startsWith("Keep originals after merge:") })
        listOf(
            "Master switch: off", "Phone calls:", "Auto-record incoming / outgoing:", "Record from answer:", "Ignore anonymous incoming:",
            "Ignore cross-country incoming / outgoing:", "Contacts mode incoming:", "Contacts mode outgoing:", "Minimum length:",
            "After the call: mode / ask style / unanswered:", "Retention: linked / device days / Drive days / time:", "Space limit:",
            "Hide recordings:", "App calls: on / auto-start / apply ignored contacts:",
            "Apps switched off for recording:", "Apps marked as calling apps:", "Offline recording (loopback):", "Wireless debugging plan: NONE",
            "App list: 4 calling apps, 11 other, 1 not readable", "App-call identity unread streak: 2",
        ).forEach { expected -> assertTrue("$expected in $lines", lines.any { it.startsWith(expected) }) }
    }

    @Test
    fun `a reader that throws prints a question mark, never a default, and the rest still print`() {
        val lines = ReportSettingsBlock.printable(listOf(
            ReportSettingsBlock.Item("A") { error("unreadable") }, ReportSettingsBlock.Item("B") { "on" },
        ))
        assertEquals(listOf(ReportSettingsBlock.HEADING, "A: ?", "B: on"), lines)
    }

    @Test
    fun `an app list or a streak that could not be read says so`() {
        val lines = block(appList = null, streak = null)
        assertTrue(lines.contains("App list: ?"))
        assertTrue(lines.contains("App-call identity unread streak: ?"))
    }

    @Test
    fun `only known calling apps are named, every other package is counted`() {
        prefs.setVoipExcludedPackages(setOf("com.whatsapp", "com.secret.datingapp", "com.bank.app"))
        prefs.setVoipUserCallApps(setOf("com.hidden.healthapp"))
        val text = block().joinToString("\n")
        assertTrue(text, text.contains("Apps switched off for recording: 3 (com.whatsapp; 2 not named)"))
        assertTrue(text, text.contains("Apps marked as calling apps: 1 (none named)"))
        listOf("datingapp", "com.bank", "healthapp", "secret").forEach { assertFalse("$it in $text", text.contains(it)) }
    }

    @Test
    fun `contacts are counted, never named`() {
        prefs.setIgnoredContactsIncoming(setOf("0544557278", "Dana"))
        val text = block().joinToString("\n")
        assertTrue(text, text.contains("(ignored 2, record-only 0)"))
        assertFalse(text, text.contains("Dana") || text.contains("0544557278"))
    }

    @Test
    fun `no number of seven digits or more can appear, and no path or address`() {
        val text = block().joinToString("\n")
        assertFalse(text, Regex("""\d{7,}""").containsMatchIn(text.replace(Regex("""\d+ bytes"""), "")))
        assertFalse(text, text.contains("content://") || text.contains("/storage"))
    }
    @Test
    fun `695 the block says the phones Wi-Fi Calling setting and why it is unknown when the recorder cannot say`() {
        val label = "Wi-Fi Calling (Android's IMS setting, read by the recorder): "
        val read = ReportSettingsBlock.lines(prefs, app.packageName, null, null, wifiCalling = { "setting=on pref=WIFI_PREFERRED registered=yes" }) { "NONE" }
        assertTrue(read.toString(), read.contains(label + "setting=on pref=WIFI_PREFERRED registered=yes"))
        val down = ReportSettingsBlock.lines(prefs, app.packageName, null, null) { "NONE" }
        assertTrue(down.toString(), down.contains(label + "unknown (recorder not connected)"))
    }
}
