/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.AdbdEarlyCheckTrigger
import com.baba.callvault.integrations.adb.WifiJoinRecoveryPolicy
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * The keep-alive's always-on words (BabApps #484, R3B row 3). Each golden is the String the line had before it was typed,
 * so a template that drifts from it fails here. The one deliberate difference is the arrow of the toggle and outcome lines (`->`).
 */
class KeepAliveJoinWordsTest {

    @Test
    fun `every join decision prints the reason it always had`() {
        for (d in WifiJoinRecoveryPolicy.Decision.entries) {
            assertEquals(d.name, d.reason, KeepAliveJoinWords.decision(d).render())
        }
    }

    @Test
    fun `every early check trigger prints its label`() {
        for (t in AdbdEarlyCheckTrigger.entries) {
            assertEquals(t.name, t.label, KeepAliveJoinWords.trigger(t).render())
        }
    }

    @Test
    fun `the backoff end prints each of its words`() {
        fun ended(why: BackoffEnd) = SafeLine.of(KeepAliveLines.BO_ENDED, Arg.line(SafeLine.of(why.template))).render()
        assertEquals("retry backoff ended: the USB debugging switch changed", ended(BackoffEnd.USB_SWITCH_CHANGED))
        assertEquals("retry backoff ended: the Wireless debugging switch changed", ended(BackoffEnd.WD_SWITCH_CHANGED))
        assertEquals("retry backoff ended: Wi-Fi lost", ended(BackoffEnd.WIFI_LOST))
        assertEquals("retry backoff ended: Wi-Fi joined", ended(BackoffEnd.WIFI_JOINED))
        assertEquals("retry backoff ended: the recorder connected", ended(BackoffEnd.RECORDER_CONNECTED))
        for (t in AdbdEarlyCheckTrigger.entries) {
            val line = SafeLine.of(KeepAliveLines.BO_ENDED, Arg.line(SafeLine.of(KeepAliveLines.BO_EARLY_CHECK, Arg.line(KeepAliveJoinWords.trigger(t)))))
            assertEquals("retry backoff ended: early adbd check (${t.label})", line.render())
        }
    }

    @Test
    fun `a skip reason prints the sentence it always had`() {
        assertEquals("a recording on the local fallback is using the ADB connection", SkipReason.LocalFallbackBusy.line().render())
        assertEquals("no Wi-Fi and off-Wi-Fi recording is off", SkipReason.NoWifiOffWifiOff.line().render())
        assertEquals("recovery impossible: NEEDS_WIFI", SkipReason.RecoveryImpossible(ReadinessNotice.NEEDS_WIFI).line().render())
        assertEquals(
            "recovery impossible: AUTO_BLOCKER (no open adb tcp port answers, or 3 launches through it failed)",
            SkipReason.RecoveryImpossible(ReadinessNotice.AUTO_BLOCKER, 3).line().render(),
        )
        assertEquals(
            "backing off: Wireless debugging published no connect service 4 times in a row; trying again at the next slot, or at once when Wi-Fi or the Wireless debugging switch changes",
            SkipReason.BackingOff(4).line().render(),
        )
        assertEquals(
            "Android refused Wireless debugging on this network: relaunching without writing the switch until the network changes or you switch it on",
            SkipReason.RefusalStands.line().render(),
        )
    }

    @Test
    fun `the skip dedup compares the typed value, not a text`() {
        assertEquals(SkipReason.BackingOff(3), SkipReason.BackingOff(3))
        assertNotEquals(SkipReason.BackingOff(3), SkipReason.BackingOff(4))
        assertEquals(SkipReason.RecoveryImpossible(ReadinessNotice.NEEDS_WIFI), SkipReason.RecoveryImpossible(ReadinessNotice.NEEDS_WIFI))
        assertNotEquals(SkipReason.RecoveryImpossible(ReadinessNotice.NEEDS_WIFI), SkipReason.RecoveryImpossible(ReadinessNotice.NEEDS_WIFI, 2))
        assertNotEquals(SkipReason.LocalFallbackBusy as SkipReason, SkipReason.NoWifiOffWifiOff)
    }

    @Test
    fun `the toggle abort reasons print their words`() {
        assertEquals("the service is stopping or the mode changed", SafeLine.of(ToggleAbort.SERVICE_STOPPING.template).render())
        assertEquals("the mode changed", SafeLine.of(ToggleAbort.MODE_CHANGED.template).render())
        assertEquals("a call is in progress", SafeLine.of(ToggleAbort.CALL_IN_PROGRESS.template).render())
        assertEquals("the user switched Wireless debugging off", SafeLine.of(ToggleAbort.USER_SWITCHED_OFF.template).render())
    }

    @Test
    fun `the join and early check lines keep their text`() {
        assertEquals(
            "Wi-Fi join #7: toggling adb_wifi_enabled failed (a write was refused); the in-flight marker stays and the switch is put back on at the next keep-alive tick",
            SafeLine.of(KeepAliveLines.WJ_WRITE_FAILED, Arg.seq(7)).render(),
        )
        assertEquals(
            "Wi-Fi join #2: the relaunch ended with no connect service; connect port so far: null; toggling adb_wifi_enabled 0 -> 1 once",
            SafeLine.of(KeepAliveLines.WJ_TOGGLING, Arg.seq(2), Arg.line(SafeLine.of(KeepAliveLines.WORD_NULL))).render(),
        )
        assertEquals(
            "early adbd check (screen on, confirming look): adbd=STOPPED, stoppedChecks=2, stoppedFor=30000ms",
            SafeLine.of(
                KeepAliveLines.EC_LOOK_CONFIRMING, Arg.line(KeepAliveJoinWords.trigger(AdbdEarlyCheckTrigger.SCREEN_ON)),
                Arg.code(com.baba.callvault.integrations.adb.AdbdState.STOPPED), Arg.count(2), Arg.ms(30_000L),
            ).render(),
        )
        assertEquals(
            "early adbd check (RINGING): recorder ping: TIMED_OUT (no answer within 1500 ms)",
            SafeLine.of(KeepAliveLines.EC_PING_TIMED_OUT, Arg.code(AdbdEarlyCheckTrigger.RINGING), Arg.code(com.baba.callvault.integrations.adb.RecorderReach.Ping.TIMED_OUT), Arg.ms(1_500L)).render(),
        )
    }

    @Test
    fun `a nullable read and age print the word they always printed for none`() {
        assertEquals("null", KeepAliveJoinWords.nullable(null).render())
        assertEquals("1", KeepAliveJoinWords.nullable(1).render())
        assertEquals("null", KeepAliveJoinWords.nullableMs(null).render())
        assertEquals("5000", KeepAliveJoinWords.nullableMs(5_000L).render())
    }

    @Test
    fun `the decision line equals the text it had, for every mode and app-calls flag`() {
        for (mode in PrivilegedMode.entries) for (appCalls in listOf(false, true)) {
            val d = KeepAlivePolicy.decision(mode, appCalls)
            assertEquals("$mode $appCalls", "keep-alive runs: ${d.reason}", KeepAliveDecisionLog().lineIfChanged(d)!!.render())
        }
    }

    @Test
    fun `the snapshot words are the four the timeline knows`() {
        assertEquals(listOf("tick", "screen", "death", "relaunch"), SnapshotWhy.entries.map { SafeLine.of(it.word).render() })
        assertEquals(listOf("tick", "relaunch"), RecoverWhy.entries.map { SafeLine.of(it.template).render() })
    }

    @Test
    fun `a starter prints boot, retry N or start`() {
        assertEquals("boot", Starter.Boot.line().render())
        assertEquals("retry 2", Starter.Retry(2).line().render())
        assertEquals("start", Starter.Plain.line().render())
    }
}
