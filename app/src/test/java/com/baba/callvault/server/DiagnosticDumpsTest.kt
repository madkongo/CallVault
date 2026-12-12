/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which diagnostic dumps the privileged daemon is willing to run.
 *
 * This is a **whitelist, not a command runner**, and the distinction is the whole point. The daemon
 * runs as the shell user; a method that took a command string from the app process and executed it
 * would hand shell-uid execution to anything that could reach the binder. So the app names a dump and
 * the daemon decides what that means.
 *
 * The one place a caller's value reaches a command line is the logcat buffer size on restore, which
 * is why most of the tests below are about that single argument.
 */
class DiagnosticDumpsTest {

    @Test
    fun `each known dump maps to a command`() {
        listOf(
            "logcat_size", "logcat_grow", "logcat_dump", "dumpsys_audio", "appops_mic", "processes",
            "processes_times", "logcat_grow_host",
            "setting_adb_enabled", "setting_adb_wifi_enabled", "setting_dev_options", "call_state", "call_sim", "audio_latency",
            "voip_policy", "voip_players", "voip_tracks", "voip_audio_log", "vivo_audio_props",
            "audio_record_state", "voip_owners", "logcat_lifecycle", "logcat_ours", "battery_stats",
            "setting_rampart_blocked_adb_cmd", "setting_rampart_main_switch", "setting_rampart_auto_enabled",
            "sensor_privacy", "audio_recording_clients",
        )
            .forEach { key ->
                assertTrue("$key must be runnable", DiagnosticDumps.commandFor(key, null) != null)
            }
    }

    @Test
    fun `battery stats is a fixed dumpsys with no shell, no argument and never the destructive --checkin`() {
        // `--checkin` is the "real checkin": it hands out the system's SAVED previous-cycle stats and then deletes
        // that file (BatteryStatsService.dumpUnmonitored). `-c` plus our own package is the same CSV with no side
        // effect, and the package argument is what drops the multi-megabyte history from the answer.
        val command = DiagnosticDumps.commandFor("battery_stats", "10234; id")!!.toList()
        assertEquals(
            listOf("/system/bin/dumpsys", "batterystats", "-c", com.baba.callvault.BuildConfig.APPLICATION_ID),
            command,
        )
        assertTrue(command.none { it == "--checkin" || it == "--reset" || it == "/system/bin/sh" })
    }

    @Test
    fun `an unknown dump is refused`() {
        assertNull(DiagnosticDumps.commandFor("rm_rf", null))
        assertNull(DiagnosticDumps.commandFor("", null))
    }

    @Test
    fun `restoring the logcat size accepts a plain size`() {
        val command = DiagnosticDumps.commandFor("logcat_restore", "256K")
        assertTrue("must carry the size", command!!.joinToString(" ").contains("256K"))
    }

    @Test
    fun `restoring the logcat size refuses anything that is not a size`() {
        // The only caller-supplied value that reaches a command line. A shell metacharacter here
        // would run as the shell user, so nothing but digits and a unit suffix is allowed through.
        listOf(
            "256K; rm -rf /data",
            "256K && id",
            "\$(id)",
            "`id`",
            "256K | sh",
            "../../etc",
            "",
            "abc",
            "-1",
        ).forEach { hostile ->
            assertNull("must refuse '$hostile'", DiagnosticDumps.commandFor("logcat_restore", hostile))
        }
    }

    @Test
    fun `the log since a moment accepts only a logcat time`() {
        val command = DiagnosticDumps.commandFor("logcat_since", "11-04 09:30:34.453")!!
        assertTrue(command.last().contains("-T '11-04 09:30:34.453'"))
        listOf(
            "11-04 09:30:34.453; id",
            "11-04 09:30:34.453\n",
            "11-04 09:30:34.453' ; id '",
            "\$(id)",
            "11-04 09:30:34",
            "",
        ).forEach { hostile ->
            assertNull("must refuse '$hostile'", DiagnosticDumps.commandFor("logcat_since", hostile))
        }
        assertNull(DiagnosticDumps.commandFor("logcat_since", null))
    }

    @Test
    fun `restoring without a size is refused rather than defaulted`() {
        // Guessing a buffer size would silently resize the user's logcat ring to something they
        // never had.
        assertNull(DiagnosticDumps.commandFor("logcat_restore", null))
    }

    @Test
    fun `dumps that need no shell are run directly, not through one`() {
        // A pipeline needs sh -c; a plain dump does not, and running one through a shell only widens
        // what a mistake in this table could do.
        val direct = DiagnosticDumps.commandFor("dumpsys_audio", null)!!
        assertEquals("/system/bin/dumpsys", direct.first())

        val piped = DiagnosticDumps.commandFor("logcat_lifecycle", null)!!
        assertEquals("/system/bin/sh", piped.first())
    }

    @Test
    fun `every command is an absolute path`() {
        // A relative name is resolved against PATH, which is not ours to trust in a privileged
        // process. Flagged by CodeQL on this codebase before.
        listOf("logcat_size", "logcat_grow", "logcat_dump", "dumpsys_audio", "appops_mic", "processes")
            .forEach { key ->
                val command = DiagnosticDumps.commandFor(key, null)!!
                assertTrue("$key must exec an absolute path, got ${command.first()}", command.first().startsWith("/"))
            }
    }

    @Test
    fun `the settings reads are read-only, fixed, and take no caller input`() {
        // These exist because Android 17 lies to the app process about these two settings and the daemon
        // is uid 2000, which the platform exempts. The value of the seam is entirely in it being a
        // *fixed* read: the key names the setting, so nothing crossing the binder can choose one.
        listOf("setting_adb_enabled" to "adb_enabled", "setting_adb_wifi_enabled" to "adb_wifi_enabled", "setting_dev_options" to "development_settings_enabled")
            .forEach { (key, name) ->
                val command = DiagnosticDumps.commandFor(key, null)!!
                assertTrue("$key must read, never write", command.contains("get") && !command.contains("put"))
                assertTrue("$key must name its own setting", command.contains(name))
                // An argument must not be able to redirect it -- only logcat_restore takes one at all.
                assertTrue("$key must ignore any argument", DiagnosticDumps.commandFor(key, "put global x 1")!!.contentEquals(command))
            }
    }

    @Test
    fun `the Auto Blocker reads are read-only secure-namespace gets, fixed, and take no caller input`() {
        listOf(
            "setting_rampart_blocked_adb_cmd" to "rampart_blocked_adb_cmd",
            "setting_rampart_main_switch" to "rampart_main_switch_enabled",
            "setting_rampart_auto_enabled" to "rampart_auto_enabled_switch_enabled",
        ).forEach { (key, name) ->
            val command = DiagnosticDumps.commandFor(key, null)!!
            assertTrue("$key must read, never write", command.contains("get") && !command.contains("put"))
            assertTrue("$key reads the secure namespace", command.contains("secure") && !command.contains("global"))
            assertTrue("$key must name its own setting", command.contains(name))
            assertTrue("$key must ignore any argument", DiagnosticDumps.commandFor(key, "put secure x 1")!!.contentEquals(command))
        }
    }

    @Test
    fun `the call state read is the precise foreground state, fixed, and takes no caller input`() {
        // "Start when they answer" needs DIALING/ALERTING vs ACTIVE, which sits behind a signature
        // permission for the app but is in the telephony registry's dump for the shell. The key names
        // the field; nothing crossing the binder can widen the read.
        val command = DiagnosticDumps.commandFor("call_state", null)!!
        val line = command.joinToString(" ")
        assertTrue("must read the telephony registry", line.contains("dumpsys telephony.registry"))
        assertTrue("must select the foreground, background and ringing call states", Regex("m\\(Foreground\\|Background\\|Ringing\\)CallState").containsMatchIn(line))
        assertTrue("must ignore any argument", DiagnosticDumps.commandFor("call_state", "; id")!!.contentEquals(command))
    }

    @Test
    fun `the sim read is the per-phone registry state and takes no caller input`() {
        val command = DiagnosticDumps.commandFor("call_sim", "; id")!!
        val line = command.joinToString(" ")
        assertTrue(line.contains("dumpsys telephony.registry"))
        assertTrue(line.contains("Phone Id="))
        assertTrue(line.contains("head -n"))
        assertTrue(!line.contains("; id"))
    }

    @Test
    fun `the app-call routing dumps take no argument and are capped on the device`() {
        // vivo, 2026-09-28: the far party of an app call was silent with the sink open. These three answer
        // where the call's audio went. Fixed commands, no caller input; each is cut short on the device so a
        // multi-megabyte dump never crosses the binder.
        listOf("voip_policy", "voip_players", "voip_tracks", "voip_audio_log", "vivo_audio_props", "voip_owners").forEach { key ->
            val cmd = DiagnosticDumps.commandFor(key, "ignored; rm -rf /")!!.joinToString(" ")
            assertTrue("$key must be capped: $cmd", cmd.contains("head -n") || cmd.contains("tail -n"))
            assertTrue("$key must not carry the argument: $cmd", !cmd.contains("rm -rf"))
        }
    }

    @Test
    fun `the lifecycle slice reads the crash and events buffers, bounded, with no caller input`() {
        // The crash buffer and Android's event log (am_crash, am_kill, am_proc_died) say why we died even on a phone
        // whose system log is quiet. Bounded on the device so it stays far below the binder's 1 MB limit.
        val command = DiagnosticDumps.commandFor("logcat_lifecycle", "ignored; rm -rf /")!!
        val script = command.joinToString(" ")
        assertEquals("/system/bin/sh", command.first())
        assertTrue(script.contains("-b crash"))
        assertTrue(script.contains("-b events"))
        assertTrue(script.contains("tail -n"))
        assertTrue("the argument must never reach the shell", !script.contains("rm -rf"))
    }

    @Test
    fun `the cut log runs only with a valid identity, and the identity never reaches a shell`() {
        // The command is fixed: logcat itself, no shell. The argument is parsed in-process as digits.
        val command = DiagnosticDumps.commandFor("logcat_ours", "10024")!!
        assertEquals("/system/bin/logcat", command.first())
        assertTrue(command.none { it.contains("10024") })
        assertNull(DiagnosticDumps.run("logcat_ours", "10024; rm -rf /"))
        assertNull(DiagnosticDumps.run("logcat_ours", null))
    }

    @Test
    fun `the lifecycle slice is cut in-process, so its argument is ignored and it is refused nothing`() {
        // Bounded by characters in the recorder (S1); still a fixed script with no caller input.
        val script = DiagnosticDumps.commandFor("logcat_lifecycle", null)!!.joinToString(" ")
        assertTrue(script.contains("-b crash"))
        assertTrue(DiagnosticDumps.LIFECYCLE_MAX_CHARS <= 250_000)
    }

    @Test
    fun `sensor privacy is one fixed read-only dumpsys with no argument (BabApps 409)`() {
        val cmd = DiagnosticDumps.commandFor("sensor_privacy", "; rm -rf /")!!.joinToString(" ")
        assertTrue(cmd, cmd.contains("dumpsys sensor_privacy"))
        assertFalse(cmd, cmd.contains("rm -rf"))
    }

    @Test
    fun `the recording clients dump greps the monitor lines and does not cut the dump first (BabApps 410)`() {
        val cmd = DiagnosticDumps.commandFor("audio_recording_clients", "x")!!.joinToString(" ")
        assertTrue(cmd, cmd.contains("grep -E 'rec (start|update|stop) riid:'"))
        assertFalse(cmd, cmd.contains("head -n"))
    }
}
