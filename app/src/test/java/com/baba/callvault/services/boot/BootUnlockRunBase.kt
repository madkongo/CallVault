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
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.data.health.WindowProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.safelog.SafeLine
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Before
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowContentResolver

/** One answered call of the fake system call log. */
data class LogCall(
    val at: Long,
    val seconds: Long = 30,
    val number: String? = null,
    val presentation: Int = CallLog.Calls.PRESENTATION_ALLOWED,
    val type: Int = CallLog.Calls.INCOMING_TYPE,
)

/**
 * The real wiring of the unlock count (locked-boot note, preferences, call-log provider, ring, notification, always-on log), shared by the
 * run tests. Nothing but the clock and the provider is faked. The preferences start with no number rule set.
 */
abstract class BootUnlockRunBase {
    protected val app: Application = ApplicationProvider.getApplicationContext()
    protected val manager: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    protected val boot = 1_700_000_000_000L
    protected val elapsed = 120_000L
    protected val now = boot + elapsed

    @Before fun baseSetUp() {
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

    @After fun baseTearDown() {
        retryScope.cancel()
        LockedBootMirror.write(app, false)
        manager.cancelAll()
        manager.deleteNotificationChannel("health_info")
    }

    protected fun logOf(vararg calls: LogCall, respond: ((Array<out String>?) -> Cursor?)? = null) {
        val table = calls.map { Triple(it.at, it.seconds, it.type) }
        val numbers = calls.filter { it.number != null || it.presentation != CallLog.Calls.PRESENTATION_ALLOWED }.associate { it.at to (it.number to it.presentation) }
        val p = if (respond == null) WindowProvider(table, numbers) else object : WindowProvider(table, numbers) {
            override fun answer(projection: Array<out String>?, selectionArgs: Array<out String>?): Cursor? = respond(selectionArgs)
        }
        ShadowContentResolver.registerProviderInternal(CallLog.AUTHORITY, (p as ContentProvider).apply { attachInfo(app, null) })
    }

    /** The in-process retry of a count that failed runs on this scope, on virtual time: a test advances it, and none is left on the process scope. */
    protected val retryScope = TestScope(UnconfinedTestDispatcher())
    /** Waits for the retries that have started (they hop to a real thread inside the judge) to end; call it after virtual time has passed their delay. */
    protected fun awaitRetries() = runBlocking { retryScope.coroutineContext.job.children.toList().joinAll() }

    /** The clocks agree: at [atWallMs] the phone has been up for [elapsed] plus the time since [now], so the boot the retry derives is this boot's own. */
    internal fun hooks(
        judgeFor: BootUnlockGap.JudgeFactory = BootUnlockGap.JudgeFactory { c, p -> BootUnlockJudge(c, p) },
        atWallMs: Long = now + BootUnlockGap.RETRY_DELAY_MS,
    ) = BootUnlockGap.Hooks(judgeFor = judgeFor, retryScope = retryScope, wallClock = { atWallMs }, elapsedClock = { elapsed + (atWallMs - now) })

    internal fun run(hooks: BootUnlockGap.Hooks = hooks()) = runBlocking { BootUnlockGap.run(app, nowWallMs = now, nowElapsedMs = elapsed, hooks = hooks) }
    internal fun retry(atWallMs: Long = now + 60_000L, hooks: BootUnlockGap.Hooks = hooks(atWallMs = atWallMs)) = runBlocking { BootUnlockGap.retryPending(app, atWallMs, hooks) }
    protected fun log(): String = UsbDebuggingEvents.readForReport(app).orEmpty()
    protected fun posted() = shadowOf(manager).allNotifications
    protected fun observed(): List<Long> = SetupHealthStore(app).read().observedCallEnds
    protected fun has(line: SafeLine) = log().contains(line.render())
    protected fun endOf(call: LogCall) = call.at + call.seconds * 1_000L
}
