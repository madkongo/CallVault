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

/**
 * The install consent (W3-G17 14.2, N2): the user's tap that asks for an install counts for [WINDOW_MS], on the same boot and the
 * same release, and no longer. Owner rule C3: nothing is installed unattended. Without this, a job that waits for Wi-Fi could
 * install hours after the tap, or after a reboot, on a release that changed in between.
 *
 * Written at the tap ([grant]), read and cleared when the install worker starts ([take]), and judged by [decide] at the moment the
 * worker would install, after the download and the check of the file. A WorkManager re-run finds nothing, so it never installs.
 */
object UpdateInstallConsent {

    /** How long a tap's consent lasts. */
    const val WINDOW_MS = 10 * 60_000L

    private const val UNREADABLE = -1

    /** What the tap recorded: the boot it happened in, the elapsed clock then, and the release it asked for. */
    data class Record(val bootCount: Int, val tapElapsedMs: Long, val tag: String, val continued: Boolean = false)

    /** Why the worker may or may not install; the typed log line prints the name. */
    enum class Verdict { INSTALL, NO_RECORD, OTHER_TAG, OTHER_BOOT, EXPIRED }

    fun encode(record: Record): String = "${record.bootCount},${record.tapElapsedMs},${record.tag}"

    /** Null for anything that is not exactly what [encode] wrote: an unreadable record is no consent. */
    fun parse(text: String?): Record? {
        val parts = text?.split(',', limit = 3) ?: return null
        if (parts.size != 3 || parts[2].isEmpty()) return null
        val boot = parts[0].toIntOrNull() ?: return null
        val elapsed = parts[1].toLongOrNull() ?: return null
        return Record(boot, elapsed, parts[2])
    }

    /**
     * The rule. Same release, same boot (a boot count that cannot be read never matches), and `now - tap` inside the window and not
     * negative; everything else is download-only. Pure, so the table is testable with a fake clock.
     */
    fun decide(record: Record?, tag: String, bootNow: Int, elapsedNow: Long): Verdict = when {
        record == null -> Verdict.NO_RECORD
        record.tag != tag -> Verdict.OTHER_TAG
        bootNow == UNREADABLE || record.bootCount == UNREADABLE || record.bootCount != bootNow -> Verdict.OTHER_BOOT
        elapsedNow - record.tapElapsedMs !in 0..WINDOW_MS -> Verdict.EXPIRED
        else -> Verdict.INSTALL
    }

    /** `Settings.Global.BOOT_COUNT`, or -1 when it cannot be read (a record made with -1 never installs). */
    fun bootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrDefault(UNREADABLE)

    /** Records the consent for [tag], now. Call only when a job that may install is about to be enqueued. */
    fun grant(context: Context, tag: String) {
        val record = Record(bootCount(context), SystemClock.elapsedRealtime(), tag)
        AppPreferences(context).setUpdateInstallConsent(encode(record))
    }

    /** STUB */
    fun begin(context: Context): Record? = take(context)

    /** STUB */
    fun settle(context: Context, outcome: InstallOutcome) {}

    /** Reads the record and clears it: the worker's first step, so a re-run of the same job finds no consent. */
    fun take(context: Context): Record? {
        val preferences = AppPreferences(context)
        val record = parse(preferences.getUpdateInstallConsent())
        preferences.setUpdateInstallConsent(null)
        return record
    }

    /** Drops the consent without using it (a re-grant whose job could not be changed). */
    fun clear(context: Context) = AppPreferences(context).setUpdateInstallConsent(null)

    /** The verdict for [record] taken at the worker's start, judged now. */
    fun decideNow(context: Context, record: Record?, tag: String): Verdict =
        decide(record, tag, bootCount(context), SystemClock.elapsedRealtime())
}
