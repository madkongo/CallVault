/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.server.TrustEntry
import com.baba.callvault.server.TrustSnapshot
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrustLines

/**
 * BabApps #554 (design 2026-12-09-design-554-trusted-wifi.md rev 3, §4 (a)): makes every Wi-Fi the phone joins trusted for
 * Wireless debugging before the next restart, in standalone mode. One runner per join: it replaces both `approveJoinedWifi` and
 * the 143 toggle's trigger for the join it handles, so there are never two toggles or approvers on one join. The app drives;
 * the recorder answers stateless calls; every write of the switch is the app's own, through the 143 machinery ([TrustJoinPorts]).
 *
 * Steps R0-R10 as the design names them, each with one always-on line. What it keeps between runs is in memory only: the
 * access points to retry at the leave (never persisted, never logged), the access point last seen (for roams), and the per-boot
 * facts ("sync does not work here", the list-full line). [run] and [leave] are serialised; call them off the main thread.
 */
class TrustJoinRunner(private val ports: TrustJoinPorts) {

    private class Kept(val entry: TrustEntry)

    /** Access points to allow at the leave (R10), by address; each is tried there once and dropped. */
    private val kept = LinkedHashMap<String, Kept>()
    private var heldBssid: String? = null
    private var boot = Int.MIN_VALUE
    private var hiddenServerThisBoot = false
    private var listFullSaid = false

    @Synchronized
    fun keptCount(): Int = kept.size

    /** A capabilities callback's access point: true for a readable one that differs from the one held (a roam). The first is held only. */
    @Synchronized
    fun isRoam(bssid: String?): Boolean {
        val b = bssid?.lowercase()?.takeIf { com.baba.callvault.server.WifiTrustParse.isBssid(it) && it != PLACEHOLDER } ?: return false
        val before = heldBssid
        heldBssid = b
        return before != null && before != b
    }

    /** Wi-Fi was lost: the next access point seen is a join's, not a roam. */
    @Synchronized
    fun forgetHeld() { heldBssid = null }

    /** One run (R0-R9). Null when R0 refused (the reason is logged). */
    @Synchronized
    fun run(trigger: TrustTrigger): TrustOutcome? {
        ports.log(SafeLine.of(TrustLines.TW_RUN, Arg.code(trigger)))
        newBootCheck()
        gateRefusal()?.let { ports.log(SafeLine.of(TrustLines.TW_GATE, Arg.code(it))); return null }
        val snap = ports.snapshot() ?: run { ports.log(SafeLine.of(TrustLines.TW_GATE, Arg.code(TrustGate.RECORDER_PING))); return null }
        logSnapshot(snap)
        val current = snap.current ?: return end(TrustOutcome.NO_WIFI_IDENTITY, null)
        heldBssid = current.bssid
        var budget = MAX_ALLOWS_PER_RUN - 1 // one is kept for the current network (R6)
        budget -= neighbours(snap, TrustStep.SIBLINGS, budget)
        neighbours(snap, TrustStep.SAVED_NEARBY, budget)
        if (snap.trusted == true) return end(TrustOutcome.ALREADY_TRUSTED, current)
        val reconnect = snap.reconnectMode == true || ports.quirkKeptOffWifi()
        return when (snap.wdSetting) {
            0 -> whenOff(current, reconnect)
            1 -> whenOn(current)
            else -> { ports.log(SafeLine.of(TrustLines.TW_GATE, Arg.code(TrustGate.WD_UNREADABLE))); keep(current); end(TrustOutcome.GUARD_UNREADABLE, current) }
        }
    }

    /**
     * R10: Wi-Fi was left (or the access point changed). Every kept access point is allowed once, after a fresh identity read drops
     * any that is current now (MEDIUM-7): the current address on 11-16, every entry with the current name on 17. What is left is not
     * current, so the allow is side-effect free. Returns how many were sent.
     */
    @Synchronized
    fun leave(): Int {
        if (kept.isEmpty()) return 0
        val batch = kept.values.map { it.entry }
        val id = ports.identity()
        if (id == null) {
            ports.log(SafeLine.of(TrustLines.TW_LEAVE_SKIPPED, Arg.code(TrustSkip.NO_ANSWER), Arg.count(batch.size)))
            return 0 // kept for the next leave or run: unknown is never "not current"
        }
        kept.clear()
        val (send, dropped) = dropCurrent(batch, id)
        // The ones dropped are current now: a normal run judges them (a roam onto a kept sibling runs R1-R8).
        val reply = if (send.isEmpty()) null else ports.allow(send.take(MAX_ALLOWS_PER_RUN))
        ports.log(SafeLine.of(TrustLines.TW_LEAVE, Arg.count(send.size), Arg.count(reply?.verifiedCount ?: 0), Arg.count(dropped)))
        send.zip(reply?.verified.orEmpty()).filter { it.second == true }.forEach { ports.noteTrusted(it.first) }
        return send.size
    }

    private fun newBootCheck() {
        val b = ports.bootCount()
        if (b == boot) return
        // Probes are per boot (LOW-5): an OTA may change the API, the keystore and the reconnect behaviour.
        boot = b
        hiddenServerThisBoot = false
        listFullSaid = false
    }

    private fun gateRefusal(): TrustGate? {
        val f = ports.gate()
        return when {
            !f.standalone -> TrustGate.NOT_STANDALONE
            !f.settingOn -> TrustGate.SETTING_OFF
            !f.unlocked -> TrustGate.LOCKED
            f.inRevertWindow -> TrustGate.FIRST_UNLOCK
            f.callUp -> TrustGate.CALL
            else -> null
        }
    }

    private fun logSnapshot(s: TrustSnapshot) = ports.log(
        SafeLine.of(
            TrustLines.TW_SNAPSHOT, Arg.code(Tri.of(s.trusted)), Arg.code(Tri.of(s.served)),
            // -1 = not read: a typed count in every position, so no 8-digit value can reach the line (G12-B2).
            Arg.count(s.wdSetting ?: -1), Arg.code(Tri.of(s.reconnectMode)), Arg.count(s.apiShape ?: -1), Arg.count(s.entries ?: -1),
            Arg.count(s.siblings.size), Arg.count(s.savedNearby.size), Arg.code(Tri.of(s.nearbyReadable)),
        ),
    )

    /** R2 (siblings, 2-argument API only) or R3 (other saved networks nearby). Returns how many allows it used. */
    private fun neighbours(snap: TrustSnapshot, step: TrustStep, budget: Int): Int {
        val all = if (step == TrustStep.SIBLINGS) snap.siblings else snap.savedNearby
        if (all.isEmpty()) return 0
        val skip = when {
            !snap.nearbyReadable -> TrustSkip.UNREADABLE
            step == TrustStep.SIBLINGS && snap.apiShape != 2 -> TrustSkip.SHAPE_3
            (snap.entries ?: 0) >= LIST_FULL_AT -> TrustSkip.LIST_FULL.also { sayListFull(snap.entries ?: 0) }
            snap.served == true -> TrustSkip.SERVED
            snap.served == null -> TrustSkip.SERVED_UNKNOWN
            budget <= 0 -> TrustSkip.CAP
            else -> null
        }
        if (skip != null) {
            // Served (or unknown): the allow would be ignored, or a sibling allow on 17 would switch WD on; the leave tries them.
            if (skip == TrustSkip.SERVED || skip == TrustSkip.SERVED_UNKNOWN) all.forEach { keep(it) }
            ports.log(SafeLine.of(TrustLines.TW_ALLOW_SKIPPED, Arg.code(step), Arg.code(skip), Arg.count(all.size)))
            return 0
        }
        val id = ports.identity()
        if (id == null) {
            all.forEach { keep(it) }
            ports.log(SafeLine.of(TrustLines.TW_ALLOW_SKIPPED, Arg.code(step), Arg.code(TrustSkip.NO_ANSWER), Arg.count(all.size)))
            return 0
        }
        val (send, dropped) = dropCurrent(all, id)
        val batch = send.take(budget)
        val reply = if (batch.isEmpty()) null else ports.allow(batch)
        ports.log(SafeLine.of(TrustLines.TW_ALLOW, Arg.code(step), Arg.count(batch.size), Arg.count(reply?.verifiedCount ?: 0), Arg.count(dropped)))
        batch.zip(reply?.verified.orEmpty()).filter { it.second == true }.forEach { ports.noteTrusted(it.first) }
        return batch.size
    }

    private fun sayListFull(entries: Int) {
        if (listFullSaid) return
        listFullSaid = true
        ports.log(SafeLine.of(TrustLines.TW_LIST_FULL, Arg.count(entries)))
    }

    /** [entries] minus what is current per [id] (by address, and by name on the 3-argument API), and how many were dropped. */
    private fun dropCurrent(entries: List<TrustEntry>, id: TrustSnapshot): Pair<List<TrustEntry>, Int> {
        val cur = id.current ?: return entries to 0
        val byName = id.apiShape == 3
        val send = entries.filter { it.bssid != cur.bssid && !(byName && it.ssid == cur.ssid) }
        return send to (entries.size - send.size)
    }

    /** WD reads 0: R5 (the built-in approve) or, in reconnect mode, R5r (approve then sync). */
    private fun whenOff(current: TrustEntry, reconnect: Boolean): TrustOutcome {
        if (hiddenServerThisBoot) {
            // Fix (a) for the rest of this boot: the sync did not stop the server here, so the current network waits for the leave.
            keep(current)
            return end(TrustOutcome.DEFERRED_RECONNECT, current)
        }
        if (reconnect) return syncOff(current, allowFirst = true)
        when (ports.approveAndSettle(current)) {
            ApproveEnd.ENABLE_GATE -> { keep(current); return end(TrustOutcome.ENABLE_GATE, current) }
            ApproveEnd.FAILED -> { keep(current); return end(TrustOutcome.ALLOW_FAILED, current) }
            ApproveEnd.APPROVED -> Unit
        }
        val after = ports.snapshot()
        // The served-vs-setting check: a server running with the switch at 0 is reconnect behaviour (NEW-HIGH-5).
        if (after?.served == true && after.wdSetting == 0) return syncOff(current, allowFirst = after.trusted != true)
        if (after?.trusted == true) return end(TrustOutcome.TRUSTED_VERIFIED, current)
        keep(current)
        return end(TrustOutcome.APPROVED_NOT_IN_LIST, current)
    }

    /** R5r, behind the adbd guard (CRITICAL-1): approve, then 1 then 0 so AdbService's own field follows and DISABLE stops the server. */
    private fun syncOff(current: TrustEntry, allowFirst: Boolean): TrustOutcome {
        guardRefusal()?.let { keep(current); return end(it, current) }
        val r = ports.syncOff(current, allowFirst)
        ports.log(SafeLine.of(TrustLines.TW_SYNC, Arg.code(r.end), Arg.code(Tri.of(r.trusted))), warn = r.end == SyncEnd.HIDDEN_SERVER)
        if (r.end == SyncEnd.HIDDEN_SERVER) {
            hiddenServerThisBoot = true
            ports.log(SafeLine.of(TrustLines.TW_HIDDEN_SERVER), warn = true)
            if (r.trusted != true) keep(current)
            return end(TrustOutcome.HIDDEN_SERVER, current)
        }
        return when {
            r.trusted == true -> end(TrustOutcome.TRUSTED_VERIFIED, current)
            r.end == SyncEnd.SYNCED_OFF || r.end == SyncEnd.SYNC_NOT_NEEDED -> { keep(current); end(TrustOutcome.APPROVED_NOT_IN_LIST, current) }
            r.end == SyncEnd.AUTO_BLOCKER -> { keep(current); end(TrustOutcome.AUTO_BLOCKER, current) }
            else -> { keep(current); end(TrustOutcome.SYNC_NOT_DONE, current) }
        }
    }

    /** WD reads 1: R6 (approve directly, behind the guard), R7 (toggle only when positively served), R8. */
    private fun whenOn(current: TrustEntry): TrustOutcome {
        guardRefusal()?.let { keep(current); return end(it, current) }
        val reply = ports.allow(listOf(current))
        ports.log(SafeLine.of(TrustLines.TW_ALLOW, Arg.code(TrustStep.CURRENT_R6), Arg.count(1), Arg.count(reply?.verifiedCount ?: 0), Arg.count(0)))
        if (reply?.verified?.firstOrNull() == true) return end(TrustOutcome.TRUSTED_VERIFIED, current)
        if (reply == null || reply.refused != null) { keep(current); return end(TrustOutcome.ALLOW_FAILED, current) }
        val served = ports.snapshot()?.served
        if (served != true) {
            // Not served, or not known to be: this is not an allow-once network Android serves, so no toggle (HIGH-3 (ii)).
            keep(current)
            return end(TrustOutcome.APPROVED_NOT_IN_LIST, current)
        }
        return toggle(current)
    }

    /** R8: the 143 toggle with the allow inserted, only behind every guard (CRITICAL-1, HIGH-1/2, Q6). */
    private fun toggle(current: TrustEntry): TrustOutcome {
        val refusal = guardRefusal() ?: when {
            !ports.appLoopback() -> TrustOutcome.NOT_LOOPBACK
            ports.autoBlocking() -> TrustOutcome.AUTO_BLOCKER
            ports.thirdPartyFresh() -> TrustOutcome.THIRD_PARTY_WD
            else -> null
        }
        if (refusal != null) { keep(current); return end(refusal, current) }
        return when (ports.toggleWithTrust(current)) {
            TrustToggleEnd.TRUSTED -> end(TrustOutcome.TRUSTED_VERIFIED, current)
            TrustToggleEnd.NOT_IN_LIST -> { keep(current); end(TrustOutcome.APPROVED_NOT_IN_LIST, current) }
            TrustToggleEnd.DISABLE_NOT_PROVEN -> { keep(current); end(TrustOutcome.DISABLE_NOT_PROVEN, current) }
            TrustToggleEnd.ALLOW_FAILED -> { keep(current); end(TrustOutcome.ALLOW_FAILED, current) }
            TrustToggleEnd.NOT_DONE -> { keep(current); end(TrustOutcome.TOGGLE_NOT_DONE, current) }
        }
    }

    /** The shell's guard: USB debugging on (as the shell reads it), adbd running, the loopback listener. Null = may go on. */
    private fun guardRefusal(): TrustOutcome? {
        val g = ports.adbdGuard() ?: return TrustOutcome.GUARD_UNREADABLE
        return when (g.first) {
            true -> null
            false -> if (g.second == "NOT_LOOPBACK") TrustOutcome.NOT_LOOPBACK else TrustOutcome.NOT_USB_DEBUGGING
            null -> TrustOutcome.GUARD_UNREADABLE
        }
    }

    private fun keep(entry: TrustEntry) {
        kept.getOrPut(entry.bssid) { Kept(entry) }
        while (kept.size > MAX_KEPT) kept.remove(kept.keys.first())
    }

    /** R9: the outcome line (the access point as a salted key only), the stored key, and the run noted for the report header. */
    private fun end(outcome: TrustOutcome, current: TrustEntry?): TrustOutcome {
        val warn = outcome == TrustOutcome.APPROVED_NOT_IN_LIST || outcome == TrustOutcome.HIDDEN_SERVER
        if (current == null) ports.log(SafeLine.of(TrustLines.TW_OUTCOME_NO_ID, Arg.code(outcome)))
        else ports.log(SafeLine.of(TrustLines.TW_OUTCOME, Arg.code(outcome), Arg.key(current.bssid), Arg.count(kept.size)), warn)
        if (current != null && (outcome.trusted)) ports.noteTrusted(current)
        ports.noteRun(outcome)
        return outcome
    }

    companion object {
        /** Design §4 caps: at most 8 allows per run (each rewrites the keystore file), current network first. */
        const val MAX_ALLOWS_PER_RUN = 8

        /** R2/R3 stop at this many entries (MEDIUM-4); the current network is still approved. */
        const val LIST_FULL_AT = 200

        /** The leave list's own bound: memory only, and a leave sends at most [MAX_ALLOWS_PER_RUN]. */
        private const val MAX_KEPT = 16

        private const val PLACEHOLDER = "02:00:00:00:00:00"
    }
}
