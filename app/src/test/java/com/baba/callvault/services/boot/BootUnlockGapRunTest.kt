/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.Application
import android.app.NotificationManager
import android.content.ContentProvider
import android.database.Cursor
import android.provider.CallLog
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.data.health.WindowProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/**
 * N2-019 (design W3-G07 §4.3, every row of its table) through the real wiring: the locked-boot note, the preferences, the call-log provider,
 * the observed-end ring, the notification and the always-on log. Nothing but the clock and the provider is faked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootUnlockGapRunTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val boot = 1_700_000_000_000L
    private val elapsed = 120_000L
    private val now = boot + elapsed

    @Before fun setUp() {
        shadowOf(app).grantPermissions(android.Manifest.permission.READ_CALL_LOG, android.Manifest.permission.POST_NOTIFICATIONS)
        AppPreferences(app).apply {
            setPrivilegedMode(PrivilegedMode.SHIZUKU)
            setCarrierRecordingEnabled(true)
            setAutoRecordIncomingEnabled(true)
            setAutoRecordOutgoingEnabled(true)
        }
        LockedBootMirror.noteLockedBoot(app, boot)
        LockedBootMirror.takeOutcome(app)
    }

    @After fun tearDown() {
        LockedBootMirror.write(app, false)
        manager.cancelAll()
    }

    private fun provider(vararg startsAt: Long, respond: ((Array<out String>?) -> Cursor?)? = null) {
        val table = startsAt.map { Triple(it, 30L, CallLog.Calls.INCOMING_TYPE) }
        val p = if (respond == null) WindowProvider(table) else object : WindowProvider(table) {
            override fun answer(projection: Array<out String>?, selectionArgs: Array<out String>?): Cursor? = respond(selectionArgs)
        }
        ShadowContentResolver.registerProviderInternal(CallLog.AUTHORITY, (p as ContentProvider).apply { attachInfo(app, null) })
    }

    private fun run() = kotlinx.coroutines.runBlocking { BootUnlockGap.run(app, nowWallMs = now, nowElapsedMs = elapsed, hooks = BootUnlockGap.Hooks(retryScope = kotlinx.coroutines.test.TestScope(kotlinx.coroutines.test.StandardTestDispatcher()))) }
    private fun log() = UsbDebuggingEvents.readForReport(app).orEmpty()
    private fun posted() = shadowOf(manager).allNotifications
    private fun observed() = SetupHealthStore(app).read().observedCallEnds
    private fun has(line: SafeLine) = log().contains(line.render())

    @Test fun `calls inside the window are told once, in the plural form, and each is marked as seen`() {
        provider(boot + 10_000, boot + 40_000)
        run()
        assertEquals(1, posted().size)
        assertEquals(app.resources.getQuantityString(R.plurals.g07c_notif_missed_text, 2, "2"), posted().single().extras.getString("android.text"))
        assertEquals(listOf(boot + 70_000, boot + 40_000), observed())
        assertTrue(log(), has(SafeLine.of(WdLines.BG_COUNTED, Arg.count(2))))
    }

    @Test fun `one call reads in the singular`() {
        provider(boot + 10_000)
        run()
        assertEquals(app.resources.getQuantityString(R.plurals.g07c_notif_missed_text, 1, "1"), posted().single().extras.getString("android.text"))
    }

    @Test fun `no call in the window posts nothing and marks nothing`() {
        provider(boot + 1_000, now - 1_000)
        run()
        assertTrue(posted().isEmpty())
        assertTrue(observed().isEmpty())
        assertTrue(log(), has(SafeLine.of(WdLines.BG_NONE_MISSED)))
    }

    @Test fun `a read at its row cap tells at least n, says capped in the log, and marks at most the ring`() {
        provider(*(1L..250L).map { boot + 5_000 + it * 100 }.toLongArray())
        run()
        assertEquals(app.resources.getQuantityString(R.plurals.g07c_notif_missed_text, BootUnlockGap.READ_ROW_CAP, "${BootUnlockGap.READ_ROW_CAP}+"), posted().single().extras.getString("android.text"))
        assertTrue(posted().single().extras.getString("android.text")!!.contains("200+"))
        assertEquals(SetupHealthStore.RING_SIZE, observed().size)
        assertTrue(log(), has(SafeLine.of(WdLines.BG_COUNTED_CAPPED, Arg.count(BootUnlockGap.READ_ROW_CAP))))
    }

    @Test fun `a hold released at the deadline writes its own typed line`() {
        BootUnlockGap.sayHoldReleased(app)
        assertTrue(log(), has(SafeLine.of(WdLines.BG_HOLD_RELEASED)))
    }

    @Test fun `an unreadable log claims nothing and marks nothing`() {
        provider { throw IllegalStateException("provider died") }
        run()
        assertTrue(posted().isEmpty())
        assertTrue(observed().isEmpty())
        // r2 MEDIUM-3: the reason now carries its cause (the failure class), so the line is the "failed" template, not the bare "unknown" one.
        assertTrue(log(), log().contains("could not be counted (CALL_LOG_FAILED: IllegalStateException"))
    }

    @Test fun `a clock set before the unlock claims nothing and marks nothing`() {
        provider(boot + 10_000)
        LockedBootMirror.noteLockedBoot(app, boot - BootUnlockGap.CLOCK_TOLERANCE_MS - 1)
        run()
        assertTrue(posted().isEmpty())
        assertTrue(observed().isEmpty())
        assertTrue(log(), has(SafeLine.of(WdLines.BG_NOTICE_SKIPPED, Arg.code(BootUnlockGap.Skip.CLOCK_MOVED))))
    }

    @Test fun `a locked boot that left no note claims nothing`() {
        provider(boot + 10_000)
        LockedBootMirror.noteLockedBoot(app, 0L)
        run()
        assertTrue(posted().isEmpty())
        assertTrue(log(), has(SafeLine.of(WdLines.BG_NOTICE_SKIPPED, Arg.code(BootUnlockGap.Skip.LOCKED_STEP_NOT_NOTED))))
    }

    @Test fun `a notice that could not be shown leaves the calls unmarked, so Home still raises them`() {
        provider(boot + 10_000)
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        run()
        assertTrue(posted().isEmpty())
        assertTrue("a call nobody was told about must not be marked as seen: ${observed()}", observed().isEmpty())
        assertTrue(log(), has(SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(BootUnlockGap.Skip.POST_NOTIFICATIONS_DENIED))))
    }

    @Test fun `phone-call recording switched off tells nothing about carrier calls`() {
        provider(boot + 10_000)
        AppPreferences(app).setCarrierRecordingEnabled(false)
        run()
        assertTrue(posted().isEmpty())
        assertTrue(observed().isEmpty())
    }

    @Test fun `without the call log permission nothing is claimed`() {
        provider(boot + 10_000)
        shadowOf(app).denyPermissions(android.Manifest.permission.READ_CALL_LOG)
        run()
        assertTrue(posted().isEmpty())
        assertFalse(has(SafeLine.of(WdLines.BG_NONE_MISSED)))
        assertTrue(log(), has(SafeLine.of(WdLines.BG_NOTICE_SKIPPED, Arg.code(BootUnlockGap.Skip.NO_CALL_LOG_PERMISSION))))
    }
}
