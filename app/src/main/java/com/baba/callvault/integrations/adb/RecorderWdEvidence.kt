/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.SystemClock
import android.provider.Settings
import com.baba.callvault.server.RecorderConnection

/**
 * Asks the live recorder what it saw around a change of Wireless debugging (BabApps #434, G04-A) and turns the answer into [WdEvidence].
 * Without a recorder (boot, adbd down), with an older recorder that lacks the call, or when a read does not finish, the answer is
 * [WdEvidence.ABSENT]: evidence missing is never "no", and the change is held as unknown. The reason goes to the always-on timeline as a
 * word, never a number or a message. Blocking (bounded at [CAP_MS]): never on the main thread.
 */
object RecorderWdEvidence {
    /** Every read inside the recorder is bounded at 1.5 s and the whole answer at 3 s; the app waits a little longer than that. */
    private const val CAP_MS = 3_500L

    /** The access point seen at the last look, to tell a roam: only trusted for [BSSID_FRESH_MS]. */
    private class LastBssid(val hash: String, val atElapsed: Long)
    @Volatile private var lastBssid: LastBssid? = null
    private const val BSSID_FRESH_MS = 10 * 60 * 1000L

    /** Why the last read had no answer, for the timeline: a word. */
    @Volatile var lastUnavailableReason: String? = null
        private set

    fun read(context: Context, atEpochMs: Long, screenOffOrLocked: Boolean?): WdEvidence {
        val wire = ask(atEpochMs)
        if (wire == null) return WdEvidence.ABSENT
        val now = SystemClock.elapsedRealtime()
        val previous = lastBssid?.takeIf { now - it.atElapsed in 0..BSSID_FRESH_MS }?.hash
        WdEvidence.bssidHashOf(wire)?.let { lastBssid = LastBssid(it, now) }
        return WdEvidence.parse(wire, previous, screenOffOrLocked, settingsPackages(context))
    }

    private fun ask(atEpochMs: Long): String? {
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }
        if (recorder == null) { lastUnavailableReason = "no recorder"; return null }
        return when (val r = BoundedCall.run("cv-wd-evidence", CAP_MS) { recorder.wdEvidence(atEpochMs) }) {
            is BoundedResult.Done -> r.value.also { lastUnavailableReason = null }
            is BoundedResult.Threw -> { lastUnavailableReason = if (r.error is DeadObjectException) "recorder died" else "older recorder"; null }
            BoundedResult.TimedOut, BoundedResult.Busy -> { lastUnavailableReason = "timed out"; null }
            BoundedResult.NoValue -> { lastUnavailableReason = "no answer"; null }
        }
    }

    /** The packages that answer the developer-settings intent: where the user switches Wireless debugging by hand. A probe, not a brand list. */
    internal fun settingsPackages(context: Context): Set<String> = runCatching {
        context.packageManager.queryIntentActivities(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS), PackageManager.MATCH_DEFAULT_ONLY)
            .mapNotNull { it.activityInfo?.packageName }.toSet()
    }.getOrDefault(emptySet())

    fun forgetForTest() { lastBssid = null; lastUnavailableReason = null }
}
