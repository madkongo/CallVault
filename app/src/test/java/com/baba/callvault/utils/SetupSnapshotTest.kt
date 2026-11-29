/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.server.ModeChangeTrigger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps item 92: what the setup journal must say at each setup screen, and when it may write or reopen. */
class SetupSnapshotTest {

    private fun facts(screen: String = "Permissions") = SetupSnapshot.Facts(
        screen = SetupSnapshot.screenWord(screen), mode = Arg.code(PrivilegedMode.STANDALONE), wirelessDebuggingRaw = Arg.status(-1),
        wifi = Arg.code(WifiState.CONNECTED), romDisplay = Arg.line(SafeLine.of(SetupLines.SNAPSHOT_UNREAD)), romId = Arg.line(SafeLine.of(SetupLines.SNAPSHOT_UNREAD)), android = Arg.count(37),
        shizukuInstalled = Arg.flag(true), shizukuRunning = Arg.flag(false), shizukuPermission = Arg.flag(false), recorderConnected = Arg.flag(false),
    )

    @Test
    fun the_line_carries_every_fact_the_reviewer_asked_for() {
        val line = SetupSnapshot.format(facts()).render()
        listOf(
            "Setup screen shown: Permissions", "mode=STANDALONE", "adb_wifi_enabled=-1", "wifi=CONNECTED",
            "rom=? (?) Android API 37",
            "shizuku: installed=true running=false permission=false", "recorder connected=false",
        ).forEach { assertTrue("missing '$it' in: $line", line.contains(it)) }
    }

    @Test
    fun the_typed_line_keeps_the_old_text_except_for_the_android_release_the_report_header_prints() {
        // BabApps #484 SJ1 r1b: the old line had `rom=<display> (<id>) Android <release> (API <n>)`; the ROM is back (Arg.romDisplay / Arg.romBuild),
        // the release is `Android API <n>` (the report header prints the release).
        assertEquals(
            "Setup screen shown: Permissions | mode=STANDALONE | adb_wifi_enabled=-1 (-1 = key absent) | wifi=CONNECTED | rom=? (?) Android API 37 | " +
                "shizuku: installed=true running=false permission=false | recorder connected=false",
            SetupSnapshot.format(facts()).render(),
        )
    }

    @Test
    fun a_fact_that_could_not_be_read_prints_a_question_mark_and_hides_nothing_else() {
        val line = SetupSnapshot.format(
            SetupSnapshot.Facts(
                screen = SetupSnapshot.screenWord("Wizard"), mode = Arg.line(SafeLine.of(SetupLines.SNAPSHOT_UNREAD)), wirelessDebuggingRaw = Arg.status(0),
                wifi = Arg.code(WifiState.NOT_CONNECTED), romDisplay = Arg.line(SafeLine.of(SetupLines.SNAPSHOT_UNREAD)), romId = Arg.line(SafeLine.of(SetupLines.SNAPSHOT_UNREAD)), android = Arg.count(34),
                shizukuInstalled = Arg.flag(false), shizukuRunning = Arg.flag(false), shizukuPermission = Arg.flag(false), recorderConnected = Arg.flag(true),
            ),
        ).render()
        assertTrue(line, line.startsWith("Setup screen shown: Wizard | mode=? | adb_wifi_enabled=0"))
        assertTrue(line, line.contains("wifi=NOT_CONNECTED") && line.endsWith("recorder connected=true"))
    }

    @Test
    fun each_setup_screen_is_named() {
        listOf("Disclaimer", "Permissions", "Wizard").forEach {
            assertTrue(SetupSnapshot.format(facts(it)).render().startsWith("Setup screen shown: $it |"))
        }
    }

    @Test
    fun the_screen_and_mode_lines_are_kept_and_never_thinned() {
        listOf(SetupSnapshot.TAG, SetupSnapshot.MODE_TAG).forEach {
            assertTrue(SetupJournalPolicy.shouldRecord(it, isClosed = false, bytesWritten = 0))
            assertTrue(SetupJournalPolicy.isNeverThinned(it))
        }
    }

    @Test
    fun a_mode_change_is_written_even_after_the_journal_ended_but_nothing_else_is() {
        assertTrue(SetupJournalPolicy.shouldRecord(SetupSnapshot.MODE_TAG, isClosed = true, bytesWritten = 0))
        assertFalse(SetupJournalPolicy.shouldRecord(SetupSnapshot.TAG, isClosed = true, bytesWritten = 0))
        assertFalse(SetupJournalPolicy.shouldRecord("CV:AdbShell", isClosed = true, bytesWritten = 0))
        // The size cap still holds for it.
        assertFalse(SetupJournalPolicy.shouldRecord(SetupSnapshot.MODE_TAG, isClosed = true, bytesWritten = SetupJournalPolicy.MAX_BYTES))
    }

    @Test
    fun a_mode_change_names_both_modes_and_what_triggered_it() {
        // BabApps #484 SJ2: typed. The trigger is the CLASS of the first frame outside the switch code, as a closed word (it was `Class.method`).
        assertEquals(
            "Mode change: SHIZUKU -> STANDALONE, triggered by permissions-screen",
            SafeLine.of(
                SetupLines.RB_MODE_CHANGE, Arg.code(PrivilegedMode.SHIZUKU), Arg.code(PrivilegedMode.STANDALONE),
                Arg.code(ModeChangeTrigger.of("PermissionsScreenKt.PermissionsContent\$startSwitch")!!),
            ).render(),
        )
    }

    @Test
    fun the_trigger_is_the_first_caller_outside_the_backend() {
        val stack = arrayOf(
            StackTraceElement("com.baba.callvault.utils.SetupSnapshot", "triggerOf", "x", 1),
            StackTraceElement("com.baba.callvault.server.RecorderBackend", "switchTo", "x", 2),
            StackTraceElement("com.baba.callvault.server.RecorderBackend", "completeSwitch", "x", 3),
            StackTraceElement("kotlin.jvm.internal.Foo", "invoke", "x", 4),
            StackTraceElement("com.baba.callvault.ui.screens.PrivilegedModeSubSection", "onPick", "x", 5),
        )
        assertEquals("PrivilegedModeSubSection.onPick", SetupSnapshot.triggerOf(stack))
        assertEquals("unknown", SetupSnapshot.triggerOf(emptyArray()))
    }

    @Test
    fun a_sealed_journal_reopens_on_any_setup_screen_only_while_no_recorder_is_connected() {
        assertTrue(SetupJournal.mayReopen(recorderConnected = false))
        assertFalse(SetupJournal.mayReopen(recorderConnected = true))
    }

    @Test
    fun the_sealed_state_follows_the_last_marker_not_the_last_line() {
        val sealed = "a\n=== a recorder connected; setup finished [journal-end] ===\n"
        assertTrue(SetupJournal.isSealed(sealed))
        // A mode change written after the end marker must not make a restarted app think it is open.
        assertTrue(SetupJournal.isSealed(sealed + "2026 [I] CV:SetupMode: Mode change: SHIZUKU -> STANDALONE\n"))
        val reopened = sealed + "=== setup needed again (the Wizard screen is showing); journal reopened ===\n"
        assertFalse(SetupJournal.isSealed(reopened))
        // And sealing again after a reopen is seen.
        assertTrue(SetupJournal.isSealed(reopened + "=== a recorder connected; setup finished [journal-end] ===\n"))
        assertFalse(SetupJournal.isSealed("fresh journal\n"))
    }
}
