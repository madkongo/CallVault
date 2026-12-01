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
 * Which Wi-Fi networks accepted Wireless debugging for "only during calls" (BabApps #124, design W1-G04 §7.3). Only a short hash of the
 * network's identity is kept (never a name or BSSID), the trusted ones newest last and at most [DuringCallsWdPolicy.MAX_TRUSTED], and the
 * one refusal with the wall time it was seen. A file of its own, not an exported setting.
 */
@DurablePrefs(offMain = "written by the trust probe's own worker thread; reads are small and happen on worker threads (the ring check, the keep-alive tick)")
class DuringCallsTrustStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun trustOf(hash: String?): DuringCallsWdPolicy.Trust = when {
        hash.isNullOrEmpty() -> DuringCallsWdPolicy.Trust.NEVER_PROBED
        hash in trusted() -> DuringCallsWdPolicy.Trust.TRUSTED
        refusedHash() == hash -> DuringCallsWdPolicy.Trust.REFUSED
        else -> DuringCallsWdPolicy.Trust.NEVER_PROBED
    }

    /** Whether a refusal of this network is older than [minAgeMs] (or its time is unreadable or from the future), so the network is asked again. */
    fun refusedReprobeDue(hash: String?, nowWallMs: Long, minAgeMs: Long = DuringCallsWdPolicy.REPROBE_REFUSED_MS): Boolean {
        if (hash.isNullOrEmpty() || refusedHash() != hash) return false
        val at = prefs.getLong(KEY_REFUSED_AT, 0L)
        return at <= 0L || nowWallMs - at !in 0 until minAgeMs
    }

    fun markTrusted(hash: String?) {
        if (hash.isNullOrEmpty()) return
        val next = (trusted() - hash + hash).takeLast(DuringCallsWdPolicy.MAX_TRUSTED)
        val edit = prefs.edit().putString(KEY_TRUSTED, next.joinToString(","))
        if (refusedHash() == hash) edit.remove(KEY_REFUSED).remove(KEY_REFUSED_AT)
        edit.commit()
    }

    fun markRefused(hash: String?, nowWallMs: Long) {
        if (hash.isNullOrEmpty()) return
        val keep = trusted() - hash
        prefs.edit().putString(KEY_TRUSTED, keep.joinToString(",")).putString(KEY_REFUSED, hash).putLong(KEY_REFUSED_AT, nowWallMs).commit()
    }

    private fun trusted(): List<String> = prefs.getString(KEY_TRUSTED, "").orEmpty().split(',').filter { it.isNotEmpty() }
    private fun refusedHash(): String? = prefs.getString(KEY_REFUSED, null)

    companion object {
        private const val FILE = "cv_wd_during_calls_trust"
        private const val KEY_TRUSTED = "trusted"
        private const val KEY_REFUSED = "refused"
        private const val KEY_REFUSED_AT = "refused_at"

        /**
         * The network's stable key: the BSSID when the platform lets us read it, else the link's IPv4 addresses and routes (the router), hashed.
         * Null when neither can be read: nothing is then judged or remembered.
         */
        fun hashOfCurrent(context: Context): String? {
            val bssid = WifiIdentity.of(context)?.split(',')?.firstNotNullOfOrNull { it.substringAfter('|', "").takeIf { b -> b.isNotEmpty() } }
            val key = bssid ?: RefusalLatchStore.linkSignatureOf(context).takeIf { it.isNotEmpty() } ?: return null
            return RefusalLatchStore.hashOf(key).takeIf { it.isNotEmpty() }
        }
    }
}
