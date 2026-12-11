/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.utils.DurablePrefs

/**
 * The pairing clock and the hop marker (BabApps #496, design E2 §1.2): when our key last made a key-authenticated connection (read from
 * `dumpsys adb`, or our own stamp when that cannot be read), the "tcpip sent, not yet closed" marker with the boot it belongs to, the last try
 * and the count of hops that moved nothing. Absent is absent, never zero. A file of its own, written by the refresh's worker only.
 */
@DurablePrefs(offMain = "written only by the pairing refresh's worker (the alarm run or the call-end release); reads are small")
internal class PairingClockStore(context: Context) : PairingClock {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun lastKeyAuthWall(): Long? = prefs.getLong(KEY_LAST, ABSENT).takeIf { it != ABSENT }

    override fun setLastKeyAuth(wall: Long, source: ClockSource) {
        prefs.edit().putLong(KEY_LAST, wall).putString(KEY_SOURCE, source.name).commit()
    }

    override fun source(): ClockSource? = prefs.getString(KEY_SOURCE, null)?.let { s -> ClockSource.values().firstOrNull { it.name == s } }

    override fun marker(): HopMarker {
        val stage = prefs.getString(KEY_STAGE, null)?.let { s -> HopStage.values().firstOrNull { it.name == s } } ?: HopStage.NONE
        return HopMarker(stage, prefs.getInt(KEY_BOOT, 0))
    }

    override fun setMarker(marker: HopMarker) {
        prefs.edit().putString(KEY_STAGE, marker.stage.name).putInt(KEY_BOOT, marker.bootCount).commit()
    }

    override fun lastTryWall(): Long = prefs.getLong(KEY_TRY, 0L)

    override fun setLastTryWall(wall: Long) {
        prefs.edit().putLong(KEY_TRY, wall).commit()
    }

    override fun ineffectiveHops(): Int = prefs.getInt(KEY_INEFFECTIVE, 0)

    override fun setIneffectiveHops(count: Int) {
        prefs.edit().putInt(KEY_INEFFECTIVE, count).commit()
    }

    override fun plannedAt(): Long = prefs.getLong(KEY_PLANNED, 0L)

    override fun setPlannedAt(wall: Long) {
        prefs.edit().putLong(KEY_PLANNED, wall).commit()
    }

    override fun noticeFor(): Long = prefs.getLong(KEY_NOTICE, 0L)

    override fun setNoticeFor(last: Long) {
        prefs.edit().putLong(KEY_NOTICE, last).commit()
    }

    override fun offerPending(): Boolean = prefs.getBoolean(KEY_OFFER, false)

    override fun setOfferPending(pending: Boolean) {
        prefs.edit().putBoolean(KEY_OFFER, pending).commit()
    }

    override fun closeTries(): Int = prefs.getInt(KEY_CLOSE_TRIES, 0)

    override fun setCloseTries(count: Int) {
        prefs.edit().putInt(KEY_CLOSE_TRIES, count).commit()
    }

    override fun listenerStuckTold(): Boolean = prefs.getBoolean(KEY_STUCK_TOLD, false)

    override fun setListenerStuckTold(told: Boolean) {
        prefs.edit().putBoolean(KEY_STUCK_TOLD, told).commit()
    }

    override fun failedHops(): Int = prefs.getInt(KEY_FAILED, 0)

    override fun setFailedHops(count: Int) {
        prefs.edit().putInt(KEY_FAILED, count).commit()
    }

    override fun netSkips(): Int = prefs.getInt(KEY_NET_SKIPS, 0)

    override fun setNetSkips(count: Int) {
        prefs.edit().putInt(KEY_NET_SKIPS, count).commit()
    }

    override fun untrustedRaw(): String? = prefs.getString(KEY_UNTRUSTED, null)

    override fun setUntrustedRaw(raw: String?) {
        prefs.edit().putString(KEY_UNTRUSTED, raw).commit()
    }

    private companion object {
        const val KEY_CLOSE_TRIES = "close_tries"
        const val KEY_STUCK_TOLD = "stuck_told"
        const val KEY_FAILED = "failed_hops"
        const val KEY_NET_SKIPS = "net_skips"
        const val KEY_UNTRUSTED = "untrusted_networks"
        const val KEY_NOTICE = "notice_for"
        const val KEY_OFFER = "offer_pending"
        const val KEY_PLANNED = "planned_at"
        const val FILE = "cv_pairing_clock"
        const val KEY_LAST = "last_key_auth"
        const val KEY_SOURCE = "source"
        const val KEY_STAGE = "stage"
        const val KEY_BOOT = "boot"
        const val KEY_TRY = "last_try"
        const val KEY_INEFFECTIVE = "ineffective"
        const val ABSENT = Long.MIN_VALUE
    }
}
