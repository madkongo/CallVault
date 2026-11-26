/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/** What the recorder's Wireless-debugging watch needs from the phone, as seams so the logic is tested without one. */
interface WdWatchPhone {
    /** The value of `adb_wifi_enabled` (1, 0) or -1 when it cannot be read. */
    fun readValue(): Int
    fun bootCount(): Int
    fun wallMs(): Long
    fun elapsedMs(): Long
    /** The focus and the system-log line around [atEpochMs]: `focus` as [WdWatchRecord.focus], `adbmgr` as [WdWatchRecord.adbmgr]. */
    fun lookAround(atEpochMs: Long): Pair<String, String>
    fun appProcessAlive(): Boolean
    /** A client (the app) called this recorder lately: its own watch is running and the poll can rest. */
    fun appConnected(): Boolean
    fun shutdownRequested(): Boolean
    /** The recorder wrote [value] itself within the last few seconds. */
    fun ownWriteRecent(value: Int): Boolean
    /** Registers the change callback; null when it works, else the real cause (unwrapped) as a word, so the watch falls back to polling. */
    fun registerObserver(onChange: () -> Unit): String?
    /** Runs [job] after [delayMs] on the watch's own thread. */
    fun postDelayed(delayMs: Long, job: () -> Unit)
}

/**
 * The recorder watches Wireless debugging while the app is dead (BabApps #454, G04-A round 6). It records FACTS (see [WdWatchRecord]); the app turns them into
 * verdicts with the same rule table it uses live. A ContentObserver when the platform lets uid 2000 register one (the reason it does not is logged, unwrapped);
 * otherwise a poll every [POLL_MS], and only while the app is not connected. A heartbeat every [HEARTBEAT_MS], appended to the bounded ring.
 * A poll merges an on-off inside its interval: that change is not seen at all, which is why the app asks whenever coverage of a gap is not proven.
 */
class RecorderWdWatch(private val phone: WdWatchPhone, private val log: WdWatchLog, private val sink: (String) -> Unit = {}) {

    @Volatile var mode: String = "none"
        private set
    @Volatile private var last: Int = -1
    private var started = false

    @Synchronized fun start() {
        if (started) return
        started = true
        last = phone.readValue()
        val cause = runCatching { phone.registerObserver { onSignal() } }.getOrElse { it.javaClass.simpleName }
        mode = if (cause == null) "observer" else "poll"
        if (cause != null) sink("the Wireless debugging observer could not be registered ($cause); polling every $POLL_MS ms while the app is not connected")
        append(WdWatchRecord.Kind.START, last)
        phone.postDelayed(HEARTBEAT_MS) { heartbeat() }
        if (mode == "poll") phone.postDelayed(POLL_MS) { poll() }
    }

    private fun poll() {
        if (!phone.appConnected()) onSignal()
        phone.postDelayed(POLL_MS) { poll() }
    }

    private fun heartbeat() {
        onSignal() // also a safety net in observer mode: a missed callback is caught within the interval
        append(WdWatchRecord.Kind.HEARTBEAT, last)
        phone.postDelayed(HEARTBEAT_MS) { heartbeat() }
    }

    /** A callback or a poll tick: read the value and record a change. */
    @Synchronized fun onSignal() {
        val now = phone.readValue()
        if (now == last) return
        val at = phone.wallMs()
        val (focus, adbmgr) = runCatching { phone.lookAround(at) }.getOrDefault("na" to "na")
        append(WdWatchRecord.Kind.CHANGE, now, focus, adbmgr, ours = now >= 0 && phone.ownWriteRecent(now))
        last = now
    }

    private fun append(kind: WdWatchRecord.Kind, value: Int, focus: String = "na", adbmgr: String = "na", ours: Boolean = false) {
        log.append { seq ->
            WdWatchRecord(
                seq = seq, boot = phone.bootCount(), kind = kind, value = value, wallAt = phone.wallMs(), elapsed = phone.elapsedMs(),
                focus = focus, adbmgr = adbmgr, ours = ours, appAlive = phone.appProcessAlive(), shutdown = phone.shutdownRequested(), mode = mode,
            )
        }
    }

    /** The answer to the app: a header line, then the records after the cursor. */
    fun since(bootId: Int, seq: Long): Array<String> =
        (listOf(WdWatchRecord.header(phone.bootCount(), log.lastSeq(), mode)) + log.since(bootId, seq).map { it.encode() }).toTypedArray()

    companion object {
        const val POLL_MS = 5_000L
        const val HEARTBEAT_MS = 15 * 60 * 1000L
    }
}
