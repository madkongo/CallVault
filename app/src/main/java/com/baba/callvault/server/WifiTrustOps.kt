/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.FailureChain

/**
 * The recorder's side of BabApps #554 (design 2026-12-09-design-554-trusted-wifi.md §4 (a)): stateless binder answers for the
 * app's [com.baba.callvault.integrations.adb.trust.TrustJoinRunner]. Every op but [OP allow][WifiTrustWire.OP_ALLOW] reads only;
 * `allow` only calls `IAdbManager.allowWirelessDebugging` (the prompt's own Allow) and never writes the switch: in standalone
 * mode the app makes every write of it. Refuses everything while a recording runs (the busy rule of [DebuggingSettingWrite]).
 * The recorder's own lines are debug-only; the app logs the answers always-on, with access points salted and names never.
 */
class WifiTrustOps(private val shell: Shell = Shell.REAL) {

    /** The shell reads, a seam for tests. */
    interface Shell {
        fun identity(): WifiIdentity?
        fun adbDump(): String?
        fun scan(): String?
        fun saved(): String?
        fun wdSetting(): Int?
        fun adbEnabled(): String?
        fun prop(key: String): String?
        fun wirelessPort(): Int?
        fun apiShape(): Int?
        fun allow(entry: TrustEntry, always: Boolean): Boolean
        fun sleep(ms: Long)
        fun adbdListensOnTcp(): Boolean

        companion object {
            val REAL: Shell = RealShell
        }
    }

    fun handle(op: String?, args: Array<String>?, busy: () -> String?): String {
        busy()?.let { return if (op == WifiTrustWire.OP_ALLOW) WifiTrustWire.encodeAllow(TrustAllowReply(emptyList(), "busy")) else WifiTrustWire.encodeVerdict(null, "busy") }
        return runCatching {
            when (op) {
                WifiTrustWire.OP_SNAPSHOT -> WifiTrustWire.encode(snapshot(full = true))
                WifiTrustWire.OP_IDENTITY -> WifiTrustWire.encode(snapshot(full = false))
                WifiTrustWire.OP_ALLOW -> WifiTrustWire.encodeAllow(allow(args.orEmpty().toList()))
                WifiTrustWire.OP_DISABLE_PROVEN -> disableProven().let { WifiTrustWire.encodeVerdict(it, null) }
                WifiTrustWire.OP_GUARD -> guard().let { WifiTrustWire.encodeVerdict(it.first, it.second) }
                else -> WifiTrustWire.encodeVerdict(null, "op")
            }
        }.getOrElse {
            AppLogger.w(TAG, "wifiTrust($op) threw ${FailureChain.describe(it)}")
            WifiTrustWire.encodeVerdict(null, "threw")
        }
    }

    /** [full] false reads the identity and the API shape only (the fresh read right before a sibling or leave allow, MEDIUM-7). */
    fun snapshot(full: Boolean): TrustSnapshot {
        val id = shell.identity()
        val shape = shell.apiShape()
        val current = id?.let { TrustEntry(it.bssid, it.ssid) }
        if (!full) return TrustSnapshot(current, null, null, null, null, shape, null, emptyList(), emptyList(), false)
        val dump = shell.adbDump()
        val trustedSet = WirelessDebuggingApproval.parseTrustedBssids(dump)
        val trusted = id?.let { WifiTrustParse.isTrusted(dump, it, byName = shape == 3) }
        val port = shell.wirelessPort()
        val served = when {
            port != null -> port > 0
            else -> WifiTrustParse.adbWifiEnabled(dump)
        }
        val scan = if (id == null) null else WifiTrustParse.scanResults(shell.scan())
        val saved = if (id == null) null else WifiTrustParse.savedNetworks(shell.saved())
        val (siblings, savedNearby) = if (id == null) emptyList<TrustEntry>() to emptyList() else WifiTrustParse.candidates(scan, saved, id, trustedSet.orEmpty())
        return TrustSnapshot(
            current = current,
            trusted = trusted,
            served = served,
            wdSetting = shell.wdSetting(),
            reconnectMode = WifiTrustParse.hasAdbWifiSection(dump),
            apiShape = shape,
            entries = trustedSet?.size,
            siblings = siblings,
            savedNearby = if (saved == null) emptyList() else savedNearby,
            nearbyReadable = scan != null && saved != null,
        )
    }

    /**
     * One `allowWirelessDebugging(always, …)` per entry, at most [MAX_ALLOWS]; then the keystore is read back at least
     * [READ_BACK_FIRST_MS] later, and once more at [READ_BACK_SECOND_MS] for any entry not seen yet (Android persists it
     * asynchronously on 11-16). An entry that could not be called answers false; an unreadable list, null.
     */
    fun allow(raw: List<String>): TrustAllowReply {
        val entries = raw.take(MAX_ALLOWS).map { WifiTrustWire.entryOf(it) }
        val called = entries.map { e -> e != null && shell.allow(e, always = true) }
        val callFailed = entries.indices.count { entries[it] != null && !called[it] }
        shell.sleep(READ_BACK_FIRST_MS)
        var seen = readBack(entries)
        if (seen.any { it != true }) {
            shell.sleep(READ_BACK_SECOND_MS - READ_BACK_FIRST_MS)
            seen = readBack(entries)
        }
        return TrustAllowReply(entries.indices.map { i -> if (!called[i]) false else seen[i] }, null, callFailed)
    }

    private fun readBack(entries: List<TrustEntry?>): List<Boolean?> {
        val dump = shell.adbDump()
        val byName = shell.apiShape() == 3
        // An unreadable list stays null (sf M8): "not added" and "could not look" are not the same answer.
        return entries.map { e -> if (e == null) false else WifiTrustParse.isTrusted(dump, WifiIdentity(e.ssid, e.bssid), byName) }
    }

    /**
     * Proof that Android's DISABLE has run (HIGH-1): `persist.adb.tls_server.enable` reads 0 AND the wireless port is 0 (on a
     * phone that hides the port: the A17 dump's `adb_wifi enabled=false`). A settings read alone proves nothing (F15). Null
     * when neither the port nor the dump can say.
     */
    fun disableProven(): Boolean? {
        val tls = shell.prop("persist.adb.tls_server.enable")?.trim()
        if (tls == "1") return false
        val port = shell.wirelessPort()
        val portZero = port?.let { it == 0 } ?: WifiTrustParse.adbWifiEnabled(shell.adbDump())?.let { !it }
        if (tls != "0") return if (portZero == false) false else null
        return portZero
    }

    /**
     * CRITICAL-1: writing Wireless debugging off is safe only while USB debugging keeps adbd up and the loopback listener is the
     * way back. `adb_enabled` read as the shell (uid 2000 is not redacted on Android 17).
     */
    fun guard(): Pair<Boolean?, String?> {
        val usb = shell.adbEnabled()?.trim()
        if (usb == null) return null to "USB_UNREADABLE"
        if (usb != "1") return false to "NOT_USB_DEBUGGING"
        val adbd = shell.prop("init.svc.adbd")?.trim()
        if (adbd == null) return null to "ADBD_UNREADABLE"
        if (adbd != "running") return false to "NOT_USB_DEBUGGING"
        if (!shell.adbdListensOnTcp()) return false to "NOT_LOOPBACK"
        return true to null
    }

    private object RealShell : Shell {
        override fun identity(): WifiIdentity? = WirelessDebuggingApproval.currentIdentity()
        override fun adbDump(): String? = WirelessDebuggingApproval.runCommandWithTimeout(arrayOf("/system/bin/dumpsys", "adb"), CMD_TIMEOUT_MS)
        override fun scan(): String? = WirelessDebuggingApproval.runCommandWithTimeout(arrayOf("/system/bin/cmd", "wifi", "list-scan-results"), CMD_TIMEOUT_MS)
        override fun saved(): String? = WirelessDebuggingApproval.runCommandWithTimeout(arrayOf("/system/bin/cmd", "wifi", "list-networks"), CMD_TIMEOUT_MS)
        override fun wdSetting(): Int? = WirelessDebuggingApproval.readWirelessDebugging()
        override fun adbEnabled(): String? = WirelessDebuggingApproval.getGlobalSetting("adb_enabled")
        override fun prop(key: String): String? = WirelessDebuggingApproval.runCommandWithTimeout(arrayOf("/system/bin/getprop", key), CMD_TIMEOUT_MS)
        override fun wirelessPort(): Int? = adbManagerCall("getAdbWirelessPort") as? Int
        override fun apiShape(): Int? = runCatching { adbManager()?.let { WirelessDebuggingApproval.allowShape(it) } }.getOrNull()
        override fun allow(entry: TrustEntry, always: Boolean): Boolean =
            WirelessDebuggingApproval.approveIdentity(WifiIdentity(entry.ssid, entry.bssid), always) == NetworkApproval.APPROVED
        override fun sleep(ms: Long) = Thread.sleep(ms)
        override fun adbdListensOnTcp(): Boolean = WirelessDebuggingApproval.adbdListensOnTcp()

        private fun adbManager(): Any? = runCatching { WirelessDebuggingApproval.adbManager() }
            .onFailure { AppLogger.w(TAG, "IAdbManager lookup failed: ${FailureChain.describe(it)}") }.getOrNull()

        private fun adbManagerCall(name: String): Any? = runCatching {
            val m = adbManager() ?: return null
            m.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == 0 }?.invoke(m)
        }.onFailure { AppLogger.w(TAG, "IAdbManager.$name failed: ${FailureChain.describe(it)}") }.getOrNull()
    }

    companion object {
        private const val TAG = "CV:WifiTrust"
        const val MAX_ALLOWS = 8
        const val READ_BACK_FIRST_MS = 500L
        const val READ_BACK_SECOND_MS = 1_500L
        private const val CMD_TIMEOUT_MS = 5_000L
    }
}
