/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * What [UsbDebuggingShellRead.current] gives the policy, now that the keep-alive no longer reads every tick.
 */
class UsbDebuggingShellReadTest {

    private val t0 = 1_000_000L

    @Before
    fun reset() = UsbDebuggingShellRead.forget()

    private fun answer(adbd: AdbdState, now: Long) = UsbDebuggingPolicy.of(
        settingSaysOn = false,
        adbd = adbd,
        wirelessDebuggingOn = false,
        shellSaysOn = UsbDebuggingShellRead.current(now),
    )

    @Test
    fun `S1 - a screen-off adbd restart on a redacting phone with USB on still reads ON, as with the per-tick read`() {
        // Tick: setting redacted to 0, Wireless debugging off, adbd up. R1 proves USB debugging on; no shell read.
        assertEquals(ShellReadNeed.R1_DECIDES, UsbDebuggingPolicy.shellReadNeed(false, AdbdState.RUNNING, false))
        UsbDebuggingShellRead.noteProvenOnByR1(UsbDebuggingShellRead.generation(), t0)
        assertEquals(UsbDebuggingState.ON, answer(AdbdState.RUNNING, t0))

        // adbd stops for a moment (OnePlus/Xiaomi/Samsung screen-off restart). Before this branch the last tick's shell
        // read (1) answered ON here; the R1 proof must answer the same, not fall to R2's OFF.
        assertEquals(UsbDebuggingState.ON, answer(AdbdState.STOPPED, t0 + 30_000))
    }

    @Test
    fun `an R1 proof never overwrites a fresh shell read of OFF - USB turned off while adbd is still up`() {
        // USB debugging switched off with Wireless debugging off: adbd keeps running for a few seconds (OP9, 2026-11-04).
        // The observer's own shell read says OFF; a tick that began after the switch change must not replace it with ON.
        val started = UsbDebuggingShellRead.generation()
        UsbDebuggingShellRead.refreshWith(t0) { "0" }
        UsbDebuggingShellRead.noteProvenOnByR1(started, t0 + 50)
        assertEquals(false, UsbDebuggingShellRead.current(t0 + 100))
        assertEquals(UsbDebuggingState.OFF, answer(AdbdState.STOPPED, t0 + 5_000))
    }

    @Test
    fun `an R1 proof expires like a shell read, so a long adbd stop still reads OFF`() {
        UsbDebuggingShellRead.noteProvenOnByR1(UsbDebuggingShellRead.generation(), t0)
        assertEquals(UsbDebuggingState.OFF, answer(AdbdState.STOPPED, t0 + 16 * 60_000))
    }

    @Test
    fun `a switch change forgets an R1 proof, so turning USB debugging off reads OFF at once`() {
        UsbDebuggingShellRead.noteProvenOnByR1(UsbDebuggingShellRead.generation(), t0)
        UsbDebuggingShellRead.forget()
        assertEquals(UsbDebuggingState.OFF, answer(AdbdState.STOPPED, t0 + 1_000))
    }

    @Test
    fun `a shell read is kept until it expires - nothing on a tick forgets it`() {
        UsbDebuggingShellRead.refreshWith(t0) { "1" }
        assertEquals(true, UsbDebuggingShellRead.current(t0 + 90_000))
    }

    @Test
    fun `S3 - a read still running when a switch changes is dropped, not stored as fresh`() {
        // The adb_enabled observer starts a read; USB debugging is switched off while it is in flight.
        val got = UsbDebuggingShellRead.refreshWith(t0) {
            UsbDebuggingShellRead.forget() // the switch change lands mid-read
            "1" // what the shell saw before the change
        }
        assertEquals(null, got)
        assertEquals(null, UsbDebuggingShellRead.current(t0 + 1_000))
        // So R2 decides again instead of the stale on.
        assertEquals(UsbDebuggingState.OFF, answer(AdbdState.STOPPED, t0 + 1_000))
    }

    @Test
    fun `a read begun after the switch change is kept`() {
        UsbDebuggingShellRead.forget()
        assertEquals(false, UsbDebuggingShellRead.refreshWith(t0) { "0" })
        assertEquals(false, UsbDebuggingShellRead.current(t0 + 1_000))
    }

    // ---- S4: the timeline says why the value is unknown, not just "?" ----

    private fun describe(now: Long = t0 + 1_000, alive: Boolean = true) = UsbDebuggingShellRead.describe(now, alive)

    @Test
    fun `the timeline shows a fresh value and where it came from`() {
        UsbDebuggingShellRead.refreshWith(t0) { "0" }
        assertEquals("off", describe())
        UsbDebuggingShellRead.refreshWith(t0) { "1" }
        assertEquals("on", describe())
        // A fresh shell read wins over a proof; after a switch change the proof is what shows.
        UsbDebuggingShellRead.noteProvenOnByR1(UsbDebuggingShellRead.generation(), t0)
        assertEquals("on", describe())
        UsbDebuggingShellRead.forget()
        UsbDebuggingShellRead.noteProvenOnByR1(UsbDebuggingShellRead.generation(), t0)
        assertEquals("on(r1)", describe())
    }

    @Test
    fun `the timeline tells skipped, no recorder, failed and stale apart`() {
        UsbDebuggingShellRead.markNotNeeded()
        assertEquals("skip", describe())

        assertEquals("?(no recorder)", describe(alive = false))

        UsbDebuggingShellRead.refreshWith(t0) { throw IllegalStateException("binder died") }
        assertEquals("?(failed)", describe())

        UsbDebuggingShellRead.refreshWith(t0) { "garbage" }
        assertEquals("?(failed)", describe())

        UsbDebuggingShellRead.refreshWith(t0) { "1" }
        assertEquals("?(stale)", describe(now = t0 + 16 * 60_000))
    }

    @Test
    fun `the timeline says when a switch change emptied it`() {
        UsbDebuggingShellRead.refreshWith(t0) { "1" }
        UsbDebuggingShellRead.forget()
        assertEquals("?(switch changed)", describe())
        UsbDebuggingShellRead.refreshWith(t0) { UsbDebuggingShellRead.forget(); "1" }
        assertEquals("?(dropped: switch changed mid-read)", describe())
    }

    // ---- G07-E (#368): the tick asks only when the value is older than READ_EVERY_MS ----

    @Test
    fun `with no value a read is due`() {
        assertEquals(true, UsbDebuggingShellRead.dueForRead(t0))
    }

    @Test
    fun `a value under ten minutes old needs no read, and ten minutes old does`() {
        UsbDebuggingShellRead.refreshWith(t0) { "0" }
        assertEquals(false, UsbDebuggingShellRead.dueForRead(t0 + 9 * 60_000))
        assertEquals(true, UsbDebuggingShellRead.dueForRead(t0 + 10 * 60_000))
    }

    @Test
    fun `a value still answers between ten and fifteen minutes, and not after`() {
        UsbDebuggingShellRead.refreshWith(t0) { "0" }
        assertEquals(false, UsbDebuggingShellRead.current(t0 + 14 * 60_000))
        assertEquals(null, UsbDebuggingShellRead.current(t0 + 16 * 60_000))
    }

    @Test
    fun `a failed read is not retried by the next tick, only after the interval`() {
        UsbDebuggingShellRead.refreshWith(t0) { null }
        assertEquals(false, UsbDebuggingShellRead.dueForRead(t0 + 60_000))
        assertEquals(true, UsbDebuggingShellRead.dueForRead(t0 + 10 * 60_000))
    }

    @Test
    fun `a switch change makes a read due at once`() {
        UsbDebuggingShellRead.refreshWith(t0) { "0" }
        UsbDebuggingShellRead.forget()
        assertEquals(true, UsbDebuggingShellRead.dueForRead(t0 + 1_000))
    }

    @Test
    fun `R1's proof does not count as a read attempt, so a later READ need is due after the interval from the real read`() {
        UsbDebuggingShellRead.refreshWith(t0) { null }
        UsbDebuggingShellRead.noteProvenOnByR1(UsbDebuggingShellRead.generation(), t0 + 9 * 60_000)
        assertEquals(true, UsbDebuggingShellRead.dueForRead(t0 + 10 * 60_000))
    }

    @Test
    fun `R1 proof, then the need turns into READ a minute later, then a read is due`() {
        UsbDebuggingShellRead.noteProvenOnByR1(UsbDebuggingShellRead.generation(), t0)
        assertEquals(true, UsbDebuggingShellRead.dueForRead(t0 + 60_000))
    }
}
