/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.LoopbackArm
import com.baba.callvault.ui.common.OfflineDialogMode
import com.baba.callvault.ui.viewmodels.OfflineToggleRunner.DialogView
import com.baba.callvault.ui.viewmodels.OfflineToggleRunner.Transition
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

/**
 * N2-084 (G11-A §2.7): the off-Wi-Fi toggle tells the truth after a rotation. The transition is held by the process, one at a
 * time; its result (and the failure's reason) is shown again after a recreation until it is seen; while it runs the toggle
 * shows where it is going and cannot be tapped; otherwise it shows the stored opt-in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OfflineToggleRunnerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val originalEnable = OfflineToggleRunner.enable
    private val originalDisable = OfflineToggleRunner.disable

    @Before
    fun settle() = runBlocking {
        // Leave any earlier test's transition finished and seen.
        val done = OfflineToggleRunner.state.first { it !is Transition.Working }
        if (done is Transition.Done) OfflineToggleRunner.markSeen(done.seq)
    }

    @After
    fun restore() {
        OfflineToggleRunner.enable = originalEnable
        OfflineToggleRunner.disable = originalDisable
    }

    private fun awaitDone(): Transition.Done = runBlocking { OfflineToggleRunner.state.first { it is Transition.Done && !it.seen } as Transition.Done }

    @Test
    fun `single flight - a second start while working is refused`() {
        val gate = CountDownLatch(1)
        var runs = 0
        OfflineToggleRunner.enable = { runs++; gate.await(); LoopbackArm.ARMED }
        assertTrue(OfflineToggleRunner.start(context, OfflineDialogMode.ENABLE))
        assertFalse(OfflineToggleRunner.start(context, OfflineDialogMode.ENABLE))
        assertFalse(OfflineToggleRunner.start(context, OfflineDialogMode.DISABLE))
        gate.countDown()
        awaitDone()
        assertEquals(1, runs)
    }

    @Test
    fun `while enabling the toggle shows on and cannot be tapped, while disabling, off and locked`() {
        assertEquals(OfflineToggleRunner.ToggleLook(checked = true, enabled = false),
            OfflineToggleRunner.toggleLook(Transition.Working(OfflineDialogMode.ENABLE), stored = false, supported = true))
        assertEquals(OfflineToggleRunner.ToggleLook(checked = false, enabled = false),
            OfflineToggleRunner.toggleLook(Transition.Working(OfflineDialogMode.DISABLE), stored = true, supported = true))
    }

    @Test
    fun `idle or done - the stored opt-in, so a failed arm never leaves it showing on`() {
        val failed = Transition.Done(OfflineDialogMode.ENABLE, LoopbackArm.NO_WIFI, null, 1, seen = false)
        assertEquals(OfflineToggleRunner.ToggleLook(checked = false, enabled = true), OfflineToggleRunner.toggleLook(failed, stored = false, supported = true))
        assertEquals(OfflineToggleRunner.ToggleLook(checked = false, enabled = false), OfflineToggleRunner.toggleLook(Transition.Idle, stored = true, supported = false))
    }

    @Test
    fun `a failed arm's reason is shown after a recreation, until OK`() {
        OfflineToggleRunner.enable = { LoopbackArm.NEEDS_WIRELESS_DEBUGGING }
        OfflineToggleRunner.start(context, OfflineDialogMode.ENABLE)
        val done = awaitDone()
        // A recreated screen has no local step left (asking = null): the runner alone re-opens the result.
        assertEquals(DialogView.Failed(LoopbackArm.NEEDS_WIRELESS_DEBUGGING, done.seq), OfflineToggleRunner.dialogView(OfflineToggleRunner.state.value, asking = null))
        OfflineToggleRunner.markSeen(done.seq)
        assertNull(OfflineToggleRunner.dialogView(OfflineToggleRunner.state.value, asking = null))
    }

    @Test
    fun `a success re-opens after recreation until seen, a stale seq does not mark it`() {
        OfflineToggleRunner.enable = { LoopbackArm.ARMED }
        OfflineToggleRunner.start(context, OfflineDialogMode.ENABLE)
        val done = awaitDone()
        OfflineToggleRunner.markSeen(done.seq - 1)
        assertEquals(DialogView.Succeeded(done.seq), OfflineToggleRunner.dialogView(OfflineToggleRunner.state.value, asking = null))
        OfflineToggleRunner.markSeen(done.seq)
        assertNull(OfflineToggleRunner.dialogView(OfflineToggleRunner.state.value, asking = null))
    }

    @Test
    fun `a disable that closed at once needs no dialog, one left open says so`() {
        OfflineToggleRunner.disable = { false }
        OfflineToggleRunner.start(context, OfflineDialogMode.DISABLE)
        val left = awaitDone()
        assertEquals(DialogView.LeftOpen(left.seq), OfflineToggleRunner.dialogView(OfflineToggleRunner.state.value, asking = null))
        OfflineToggleRunner.markSeen(left.seq)
        OfflineToggleRunner.disable = { true }
        OfflineToggleRunner.start(context, OfflineDialogMode.DISABLE)
        runBlocking { OfflineToggleRunner.state.first { it is Transition.Done && it.seq > left.seq } }
        assertNull(OfflineToggleRunner.dialogView(OfflineToggleRunner.state.value, asking = null))
    }

    @Test
    fun `r2 - an enable that never returns ends in an unknown result, never stuck working`() {
        val never = CountDownLatch(1)
        OfflineToggleRunner.boundMs = 200L
        try {
            // Ignores interrupts, like an ADB socket or OfflineRecording's lock (r3): the bound must still end Working.
            OfflineToggleRunner.enable = {
                while (never.count > 0) try { never.await() } catch (e: InterruptedException) { /* keep blocking */ }
                LoopbackArm.ARMED
            }
            // A safety release so a broken bound fails this test instead of hanging the run: the order is asserted, not a time.
            Thread { Thread.sleep(SAFETY_RELEASE_MS); never.countDown() }.apply { isDaemon = true }.start()
            OfflineToggleRunner.start(context, OfflineDialogMode.ENABLE)
            val done = awaitDone()
            assertTrue("the toggle left Working while the call was still blocked", never.count > 0)
            assertEquals(DialogView.Unknown(done.seq), OfflineToggleRunner.dialogView(OfflineToggleRunner.state.value, asking = null))
            OfflineToggleRunner.markSeen(done.seq)
        } finally {
            OfflineToggleRunner.boundMs = 90_000L
            never.countDown()
        }
    }

    @Test
    fun `r2 L4 - a thrown enable is shown as unknown, not as a reason nobody observed`() {
        OfflineToggleRunner.enable = { throw IllegalStateException("boom") }
        OfflineToggleRunner.start(context, OfflineDialogMode.ENABLE)
        val done = awaitDone()
        assertEquals(DialogView.Unknown(done.seq), OfflineToggleRunner.dialogView(OfflineToggleRunner.state.value, asking = null))
        OfflineToggleRunner.markSeen(done.seq)
    }

    @Test
    fun `the warning is the only local step`() {
        assertEquals(DialogView.Warning, OfflineToggleRunner.dialogView(Transition.Idle, asking = OfflineDialogMode.ENABLE))
        assertEquals(DialogView.Working(OfflineDialogMode.ENABLE), OfflineToggleRunner.dialogView(Transition.Working(OfflineDialogMode.ENABLE), asking = OfflineDialogMode.ENABLE))
    }

    private companion object {
        const val SAFETY_RELEASE_MS = 30_000L
    }
}
