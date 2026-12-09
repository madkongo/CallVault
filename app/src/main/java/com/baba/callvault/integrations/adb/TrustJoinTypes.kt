/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.server.TrustAllowReply
import com.baba.callvault.server.TrustEntry
import com.baba.callvault.server.TrustSnapshot
import com.baba.callvault.utils.safelog.LogKeyed
import com.baba.callvault.utils.safelog.SafeLine

/** What started a [TrustJoinRunner] run (design §4 Triggers). */
enum class TrustTrigger(override val logKey: String) : LogKeyed {
    JOIN("join"), ROAM("roam"), CONNECT("connect"), LEAVE("leave"),
}

/** Why R0 did not run (one always-on `TW_GATE` line each). */
enum class TrustGate(override val logKey: String) : LogKeyed {
    NOT_STANDALONE("not-standalone"),
    SETTING_OFF("setting-off"),
    LOCKED("locked-since-boot"),
    FIRST_UNLOCK("first-unlock"),
    CALL("call"),
    RECORDER_PING("recorder-ping"),
    RUNNING("already-running"),
    WD_UNREADABLE("wd-unreadable"),
    THROTTLED("throttled"),
    UNLOCK_UNREADABLE("unlock-unreadable"),
    CALL_UNREADABLE("call-unreadable"),
}

/** How a run ended (`TW_OUTCOME`). */
enum class TrustOutcome(override val logKey: String, val trusted: Boolean = false) : LogKeyed {
    NO_WIFI_IDENTITY("NO_WIFI_IDENTITY"),
    ALREADY_TRUSTED("ALREADY_TRUSTED", trusted = true),
    TRUSTED_VERIFIED("TRUSTED_VERIFIED", trusted = true),
    APPROVED_NOT_IN_LIST("APPROVED_NOT_IN_LIST"),
    NOT_USB_DEBUGGING("NOT_USB_DEBUGGING"),
    NOT_LOOPBACK("NOT_LOOPBACK"),
    GUARD_UNREADABLE("GUARD_UNREADABLE"),
    AUTO_BLOCKER("AUTO_BLOCKER"),
    THIRD_PARTY_WD("THIRD_PARTY_WD"),
    ENABLE_GATE("ENABLE_GATE"),
    ALLOW_FAILED("ALLOW_FAILED"),
    DEFERRED_RECONNECT("DEFERRED_RECONNECT"),
    DISABLE_NOT_PROVEN("DISABLE_NOT_PROVEN"),
    TOGGLE_NOT_DONE("TOGGLE_NOT_DONE"),
    SYNC_NOT_DONE("SYNC_NOT_DONE"),
    HIDDEN_SERVER("HIDDEN_SERVER"),
    NOT_SERVED("NOT_SERVED"),
    /** M-5: this network already had its actions this boot and was not verified twice: no more toggles until the next boot. */
    TRIED_THIS_BOOT("TRIED_THIS_BOOT"),
}

/** A yes / no / unknown for the always-on lines. */
enum class Tri(override val logKey: String) : LogKeyed {
    YES("y"), NO("n"), UNKNOWN("?");

    companion object {
        fun of(b: Boolean?): Tri = when (b) { true -> YES; false -> NO; null -> UNKNOWN }
    }
}

/** Which batch an allow belongs to (`TW_ALLOW step=`). */
enum class TrustStep(override val logKey: String) : LogKeyed {
    SIBLINGS("r2"), SAVED_NEARBY("r3"), CURRENT_R6("r6"), TOGGLE("r8"), LEAVE("r10"),
}

/** Why a batch was not sent (`TW_ALLOW … skipped`). */
enum class TrustSkip(override val logKey: String) : LogKeyed {
    SERVED("served"), SERVED_UNKNOWN("served-unknown"), SHAPE_3("api-shape-3"), LIST_FULL("list-full"),
    UNREADABLE("unreadable"), NO_ANSWER("no-identity-answer"), CAP("cap"), CALL("call"),
    NEW_BOOT("new-boot"), WAIT_UNRECORDED("wait-unrecorded"), GUARD("guard"), DISABLE_NOT_PROVEN("disable-not-proven"),
}

/** The R0 facts, read by the app. */
data class TrustGateFacts(
    val standalone: Boolean,
    val settingOn: Boolean,
    val unlocked: Boolean,
    val inRevertWindow: Boolean,
    val callUp: Boolean,
)

/** How R5's approve ended. */
enum class ApproveEnd { APPROVED, ENABLE_GATE, FAILED }

/** How the R5r sync (approve, then 1, then 0) ended. */
enum class SyncEnd(override val logKey: String) : LogKeyed {
    SYNCED_OFF("SYNCED_OFF"), SYNC_NOT_NEEDED("SYNC_NOT_NEEDED"), HIDDEN_SERVER("HIDDEN_SERVER"),
    BUSY("BUSY"), VETOED("VETOED"), WRITE_FAILED("WRITE_FAILED"), ONE_REFUSED("ONE_REFUSED"), AUTO_BLOCKER("AUTO_BLOCKER"),
    /** The recorder did not answer the served read: unknown, never "not needed" (sf M5). */
    NO_ANSWER("NO_ANSWER"),
    /** The enable gate (the user switched it off, the revert window, …) forbids the 1 the sync needs (M-6). */
    ENABLE_GATE("ENABLE_GATE"),
}

/** The R5r result: how it ended and whether the network was read back as trusted (null = unknown). */
data class SyncResult(val end: SyncEnd, val trusted: Boolean?)

/** How R8 (the 143 toggle with the allow inserted) ended. */
enum class TrustToggleEnd { TRUSTED, NOT_IN_LIST, DISABLE_NOT_PROVEN, ALLOW_FAILED, NOT_DONE }

/**
 * Everything the runner reads and does. In the app: [TrustJoinPortsReal]; in tests: a fake. Every call that can fail answers
 * null (unknown), never a default.
 */
interface TrustJoinPorts {
    fun gate(): TrustGateFacts
    fun bootCount(): Int
    fun nowElapsed(): Long
    /** The full snapshot within the ping budget; null when the recorder did not answer (or is too old to know the op). */
    fun snapshot(): TrustSnapshot?
    /** The identity only (the fresh read before a non-current allow); null when the recorder did not answer. */
    fun identity(): TrustSnapshot?
    /** The shell's adbd guard: (ok, why); null when the recorder did not answer. */
    fun adbdGuard(): Pair<Boolean?, String?>?
    fun allow(entries: List<TrustEntry>): TrustAllowReply?
    fun approveAndSettle(current: TrustEntry): ApproveEnd
    fun syncOff(current: TrustEntry, allowFirst: Boolean): SyncResult
    fun toggleWithTrust(current: TrustEntry): TrustToggleEnd
    /** R8 only (M-1): the app's own ADB connection AND the recorder's launch both ride the plain loopback tcpip listener. */
    fun appLoopback(): Boolean
    fun autoBlocking(): Boolean
    fun thirdPartyFresh(): Boolean
    fun quirkKeptOffWifi(): Boolean
    fun noteTrusted(entry: TrustEntry)
    /** R4's fallback when the keystore cannot be read (M-5): this network is in the app's own approved keys. */
    fun approvedByUs(entry: TrustEntry): Boolean
    /** Per-boot facts that must outlive an OEM kill (L-2, M-5). */
    fun memo(): TrustBootMemo
    /** R10 (M-4): Android's own DISABLE after the Wi-Fi loss has run (null = unknown), waited for within a bound. */
    fun waitDisableProven(): Boolean?
    fun noteRun(outcome: TrustOutcome)
    fun log(line: SafeLine, warn: Boolean = false)
}

/**
 * BabApps #554 per-boot facts (L-2, M-5), kept where an OEM kill of the app does not lose them. [boot] keys every read: a fact of
 * another boot is no fact. The network key is the salted [BssidPrivacy] key, never the address.
 */
interface TrustBootMemo {
    fun hiddenServer(boot: Int): Boolean
    fun noteHiddenServer(boot: Int)
    /** How many unverified action runs this network had this boot. */
    fun tries(boot: Int, bssid: String): Int
    fun noteTry(boot: Int, bssid: String)

    /** The tests' memo, and the fallback when the store cannot be opened. */
    class InMemory : TrustBootMemo {
        private var boot = Int.MIN_VALUE
        private var hidden = false
        private val tries = HashMap<String, Int>()
        private fun at(b: Int) { if (b != boot) { boot = b; hidden = false; tries.clear() } }
        @Synchronized override fun hiddenServer(boot: Int): Boolean { at(boot); return hidden }
        @Synchronized override fun noteHiddenServer(boot: Int) { at(boot); hidden = true }
        @Synchronized override fun tries(boot: Int, bssid: String): Int { at(boot); return tries[bssid] ?: 0 }
        @Synchronized override fun noteTry(boot: Int, bssid: String) { at(boot); tries[bssid] = (tries[bssid] ?: 0) + 1 }
    }
}

/** BabApps #554 H-4: the "Trust each Wi-Fi you join" row is greyed only while it is off by default with offline recording off. */
object TrustSettingRow {
    /** An explicit choice (on or off) is never greyed: R6 runs without offline recording, and the user must be able to turn it off. */
    fun greyed(shizukuMode: Boolean, offlineOn: Boolean, explicit: Boolean?): Boolean = !shizukuMode && !offlineOn && explicit == null
}
