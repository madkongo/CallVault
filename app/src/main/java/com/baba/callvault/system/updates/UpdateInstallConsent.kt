/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines

/**
 * The install consent (W3-G17 14.2, N2): the user's tap that asks for an install counts for [WINDOW_MS], on the same boot and the
 * same release, and no longer. Owner rule C3: nothing is installed unattended. Without this, a job that waits for Wi-Fi could
 * install hours after the tap, or after a reboot, on a release that changed in between.
 *
 * Written at the tap ([grant]), read when the install worker starts ([begin]), judged by [decide] at the moment the worker would
 * install (after the download and the check of the file), and used up when the job really finishes ([settle]). A job that starts
 * late is download-only; a job that started in time keeps the consent through its own pauses, for a day at most.
 */
object UpdateInstallConsent {

    /** How long a tap's consent lasts for a job that has not started yet (a job that waited for Wi-Fi is download-only). */
    const val WINDOW_MS = 10 * 60_000L

    /** How long the consent of a job that DID start inside [WINDOW_MS] lasts, through its own pauses and reruns: a stale tap cannot install days later. */
    const val CONTINUED_WINDOW_MS = 24 * 60 * 60_000L

    private const val UNREADABLE = -1

    /**
     * What the tap recorded: the boot it happened in, the elapsed clock then, and the release it asked for. [continued] is set once the
     * job has started inside [WINDOW_MS]: from then on the consent holds for [CONTINUED_WINDOW_MS], counted from the tap.
     */
    data class Record(val bootCount: Int, val tapElapsedMs: Long, val tag: String, val continued: Boolean = false)

    /** Why the worker may or may not install; the typed log line prints the name. */
    enum class Verdict { INSTALL, NO_RECORD, OTHER_TAG, OTHER_BOOT, EXPIRED }

    private const val CONTINUED_PREFIX = "k:"

    fun encode(record: Record): String = (if (record.continued) CONTINUED_PREFIX else "") + "${record.bootCount},${record.tapElapsedMs},${record.tag}"

    /** Null for anything that is not exactly what [encode] wrote: an unreadable record is no consent. */
    fun parse(text: String?): Record? {
        val continued = text?.startsWith(CONTINUED_PREFIX) == true
        val parts = text?.removePrefix(CONTINUED_PREFIX)?.split(',', limit = 3) ?: return null
        if (parts.size != 3 || parts[2].isEmpty()) return null
        val boot = parts[0].toIntOrNull() ?: return null
        val elapsed = parts[1].toLongOrNull() ?: return null
        return Record(boot, elapsed, parts[2], continued)
    }

    /**
     * The rule. Same release, same boot (a boot count that cannot be read never matches), and `now - tap` inside the window and not
     * negative; everything else is download-only. Pure, so the table is testable with a fake clock.
     */
    fun decide(record: Record?, tag: String, bootNow: Int, elapsedNow: Long): Verdict = when {
        record == null -> Verdict.NO_RECORD
        record.tag != tag -> Verdict.OTHER_TAG
        bootNow == UNREADABLE || record.bootCount == UNREADABLE || record.bootCount != bootNow -> Verdict.OTHER_BOOT
        elapsedNow - record.tapElapsedMs !in 0..(if (record.continued) CONTINUED_WINDOW_MS else WINDOW_MS) -> Verdict.EXPIRED
        else -> Verdict.INSTALL
    }

    /** `Settings.Global.BOOT_COUNT`, or -1 when it cannot be read (a record made with -1 never installs). */
    fun bootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrDefault(UNREADABLE)

    /**
     * Records the consent for [tag], now. Call only when a job that may install is about to be enqueued. True when a fresh record was
     * written; false when the job of this same release had already started and its record, with its day, was left as it is.
     */
    fun grant(context: Context, tag: String): Boolean {
        val preferences = AppPreferences(context)
        val boot = bootCount(context)
        val now = SystemClock.elapsedRealtime()
        // A tap on the job that has already started (it is queued for a rerun, or running) must not shorten its consent: a fresh record would
        // count ten minutes from this tap, and a rerun that comes later is download-only. The first tap's day stands.
        val existing = parse(preferences.getUpdateInstallConsent())
        if (existing != null && existing.continued && decide(existing, tag, boot, now) == Verdict.INSTALL) return false
        preferences.setUpdateInstallConsent(encode(Record(boot, now, tag)))
        // A new job: its failed checks and its runs without progress are counted from here. The tap runs on an IO thread, so the write is a commit;
        // a lost reset leaves an old count, which can only end the job earlier with the notice (the partial is kept, the next tap resumes it).
        if (!UpdateCheckFailures(context).set(0) || !UpdateNoProgress(context).reset()) {
            CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_COUNTER_WRITE_FAILED, Arg.code(CounterKind.RESET)))
        }
        return true
    }

    /**
     * The worker's first step. Reads the record; a job that starts inside [WINDOW_MS] marks it [Record.continued], so its own reruns (a
     * slow link, a pause for the network, a system stop) keep the consent for [CONTINUED_WINDOW_MS]. A job that starts later, in another
     * boot, or on an unreadable record is download-only: the record is dropped and the caller's [decideNow] says why.
     * A job that has already started finds its record already continued and leaves it as it is.
     */
    fun begin(context: Context): Record? {
        val preferences = AppPreferences(context)
        val record = parse(preferences.getUpdateInstallConsent())
        if (record == null) {
            preferences.setUpdateInstallConsent(null)
            return null
        }
        if (record.continued) return record
        if (decide(record, record.tag, bootCount(context), SystemClock.elapsedRealtime()) != Verdict.INSTALL) {
            preferences.setUpdateInstallConsent(null)
            return record
        }
        val kept = record.copy(continued = true)
        preferences.setUpdateInstallConsent(encode(kept))
        return kept
    }

    /**
     * The worker's last step: the consent is kept only while the job asks for another run ([InstallOutcome.retriesLater]: a stop, a
     * pause for the network, an older download still running). Every other end (installed, held, failed, download-only) uses it up.
     */
    fun settle(context: Context, outcome: InstallOutcome) {
        if (!outcome.retriesLater) clear(context)
    }

    /** Drops the consent without using it (a re-grant whose job could not be changed). */
    fun clear(context: Context) = AppPreferences(context).setUpdateInstallConsent(null)

    /**
     * True when the tap's yes no longer holds for [record] (what [begin] returned): the job starts later than [WINDOW_MS] after its tap, a
     * job that did start has outlived [CONTINUED_WINDOW_MS], the phone has restarted since the tap (elapsed time means nothing across a
     * boot), the record is for another release than [tag] (the one about to be fetched), or there is no readable record at all. Only a record that still says INSTALL is a yes; used to keep a mobile-data job
     * from spending data without a fresh one.
     */
    fun hasLapsed(context: Context, record: Record?, tag: String? = record?.tag): Boolean =
        record == null || tag == null || decideNow(context, record, tag) != Verdict.INSTALL

    /** The verdict for [record] taken at the worker's start, judged now. */
    fun decideNow(context: Context, record: Record?, tag: String): Verdict =
        decide(record, tag, bootCount(context), SystemClock.elapsedRealtime())
}
