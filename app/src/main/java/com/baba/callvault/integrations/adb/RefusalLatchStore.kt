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
 * The refusal latch kept across a process death (BabApps #434, N2-129): Android's refusal of Wireless debugging on the current network.
 * It holds a hash of the network identity (never the BSSID), the link generation and the boot, so a killed and restarted keep-alive does
 * not forget a refusal and ask Android again, which shows the user an approval prompt each time. A file of its own, not an exported setting.
 */
@DurablePrefs(offMain = "the latch is armed and cleared on the keep-alive's relaunch and watch threads and on a user-request thread; the restore runs once at start-up and only reads")
class RefusalLatchStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** [linkSignature] is a hash of the link's addresses and routes when the refusal was seen: a link change while the process was dead shows as a different one. */
    data class Saved(val identityHash: String, val generation: Long, val boot: Int, val linkSignature: String)

    fun load(): Saved? {
        val hash = prefs.getString(KEY_HASH, null) ?: return null
        return Saved(hash, prefs.getLong(KEY_GENERATION, 0L), prefs.getInt(KEY_BOOT, -1), prefs.getString(KEY_SIGNATURE, "").orEmpty())
    }

    fun save(identityHash: String, generation: Long, boot: Int, linkSignature: String) {
        prefs.edit().putString(KEY_HASH, identityHash).putLong(KEY_GENERATION, generation).putInt(KEY_BOOT, boot).putString(KEY_SIGNATURE, linkSignature).commit()
    }

    fun clear() {
        if (prefs.contains(KEY_HASH)) prefs.edit().clear().commit()
    }

    companion object {
        private const val FILE = "cv_wd_refusal_latch"
        private const val KEY_HASH = "identity_hash"
        private const val KEY_GENERATION = "generation"
        private const val KEY_BOOT = "boot"
        private const val KEY_SIGNATURE = "link_signature"

        /** A hash of the active network's addresses and routes ("" when unreadable): what a link change (a new IP, a roam to another router) alters. */
        fun linkSignatureOf(context: Context): String = runCatching {
            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
            val lp = cm.getLinkProperties(cm.activeNetwork) ?: return@runCatching ""
            signatureOf(
                lp.linkAddresses.map { it.address to it.prefixLength },
                lp.routes.map { it.destination.address to it.destination.prefixLength },
            )
        }.getOrDefault("")

        /**
         * IPv4 addresses and routes only: IPv6 privacy addresses rotate on their own, and a signature that changed with them would drop the refusal for no
         * reason (and bring back the approval prompt the latch exists to avoid).
         */
        fun signatureOf(addresses: List<Pair<java.net.InetAddress, Int>>, routes: List<Pair<java.net.InetAddress, Int>>): String {
            val parts = (addresses + routes).filter { it.first is java.net.Inet4Address }.map { "${it.first.hostAddress}/${it.second}" }
            return if (parts.isEmpty()) "" else hashOf(parts.sorted().joinToString("|"))
        }

        /** A short stable digest of the identity ("" for no identity), so the file holds no BSSID. */
        fun hashOf(identity: String?): String {
            if (identity == null) return ""
            val d = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
            return d.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}
