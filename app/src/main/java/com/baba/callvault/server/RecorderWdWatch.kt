/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.WdWords
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines

/** What one read of the switch gave. A failed read is never a value. */
sealed class WdRead {
    data class Value(val value: Int) : WdRead()
    /** The read failed, timed out or answered something that is not 0 or 1. */
    object Failed : WdRead()
    /** The spawn fallback's daily allowance is used up: no read is made. */
    object Capped : WdRead()
}

/** What the recorder's Wireless-debugging watch needs from the phone, as seams so the logic is tested without one. */
interface WdWatchPhone {
    fun readValue(): WdRead
    /** The boot count, or null while it cannot be read (an unknown boot is never written into a record). */
    fun bootCount(): Int?
    /** The boot count only if it is already known: never a read, so it is safe on a binder thread. */
    fun bootCountIfKnown(): Int?
    fun wallMs(): Long
    fun elapsedMs(): Long
    /** The focus and the system-log line around [atEpochMs]: `focus` as [WdWatchRecord.focus], `adbmgr` as [WdWatchRecord.adbmgr]. May spawn: once per CHANGE only. */
    fun lookAround(atEpochMs: Long): Pair<String, String>
    /**
     * The log word for the package [lookAround] saw in front at the change just recorded, or null when it saw none (a screen word). Called AFTER the CHANGE record is written,
     * bounded by the phone: it feeds ONLY the log, never a record, so whatever it does cannot change a decision.
     */
    fun describeFocus(): FocusReport? = null
    /** Diagnostic only: the app called this recorder lately. The app's own watch intervals decide what it saw, not this. */
    fun appRecentlyCalled(): Boolean
    fun shutdownRequested(): Boolean
    /** The recorder wrote [value] itself within the last few seconds. */
    fun ownWriteRecent(value: Int): Boolean
    /** Runs [job] after [delayMs] on the watch's own thread. */
    fun postDelayed(delayMs: Long, job: () -> Unit)
}

/**
 * The recorder watches Wireless debugging while the app is dead (BabApps #454, G04-A rounds 6-7). It records FACTS (see [WdWatchRecord]); the app turns them into verdicts
 * with the same rule table it uses live. POLL only: a ContentObserver cannot be registered from this process (measured: "Failed to find PID"). A poll is ONE in-process binder
 * call every [POLL_MS] (no process spawn), on the watch's own thread, with no wakelock: the handler runs on uptime, so it pauses while the CPU sleeps. It never rests on the
 * app's state: a rest would leave a stretch that neither the app nor the recorder watched. A heartbeat every [HEARTBEAT_MS] is appended to the bounded ring.
 * A poll merges an on-off inside its interval; coverage never claims more than "the last recorded value equals the value now".
 */
class RecorderWdWatch(
    private val phone: WdWatchPhone,
    private val log: WdWatchLog,
    private val say: (SafeLine) -> Unit = {},
    private val sink: (String) -> Unit = {},
) {

    @Volatile var mode: String = "poll"
        private set
    private var last: Int? = null
    private var started = false
    private var bootAttempts = 0
    private var failures = 0
    private var breakWritten = false
    private val focusFailuresSaid = java.util.EnumSet.noneOf(FocusWhy::class.java)

    /** Begins watching. START is written only once the boot count and the value are both read, so no record carries a guess. */
    fun start() {
        phone.postDelayed(0L) { tryStart() }
    }

    private fun tryStart() {
        if (started) return
        val boot = phone.bootCount()
        val read = if (boot != null) phone.readValue() else null
        if (boot == null || read !is WdRead.Value) {
            if (++bootAttempts == BOOT_ATTEMPTS) sink("the Wireless debugging watch could not read the boot count or the switch in $BOOT_ATTEMPTS tries; it keeps trying, and nothing is recorded meanwhile")
            phone.postDelayed(if (bootAttempts < BOOT_ATTEMPTS) BOOT_RETRY_MS else POLL_MS) { tryStart() }
            return
        }
        started = true
        last = read.value
        append(boot, WdWatchRecord.Kind.START, read.value)
        phone.postDelayed(HEARTBEAT_MS) { heartbeat() }
        phone.postDelayed(POLL_MS) { poll() }
    }

    private fun poll() {
        sample()
        phone.postDelayed(POLL_MS) { poll() }
    }

    private fun heartbeat() {
        sample()
        val boot = phone.bootCount()
        val v = last
        if (boot != null && v != null) append(boot, WdWatchRecord.Kind.HEARTBEAT, v)
        phone.postDelayed(HEARTBEAT_MS) { heartbeat() }
    }

    /** One read: a change is recorded; a failed read is NEVER a change, and a run of failures (or a used-up allowance) is a BREAK record, once per outage. */
    internal fun sample() {
        val boot = phone.bootCount() ?: return
        when (val r = phone.readValue()) {
            is WdRead.Value -> {
                failures = 0
                breakWritten = false
                val before = last ?: return
                if (r.value == before) return
                val at = phone.wallMs()
                val (focus, adbmgr) = runCatching { phone.lookAround(at) }.getOrDefault("na" to "na")
                append(boot, WdWatchRecord.Kind.CHANGE, r.value, focus, adbmgr, ours = phone.ownWriteRecent(r.value))
                last = r.value
                sayFocus()
            }
            WdRead.Failed -> if (++failures >= FAILURES_BEFORE_BREAK) writeBreak(boot, "the switch could not be read $failures times in a row")
            WdRead.Capped -> writeBreak(boot, "the fallback read allowance for the day is used up; no read is made")
        }
    }

    /** After the record: the word for the screen in front. Never throws, never changes a record; a failure is said once per reason per process. */
    private fun sayFocus() {
        val report = runCatching { phone.describeFocus() }.getOrNull() ?: return
        val why = report.why
        if (report.word != FocusWord.UNKNOWN || why == null) {
            runCatching { say(SafeLine.of(WdLines.WD_FOCUS_WORD, WdWords.focus(report.word))) }
            return
        }
        if (!focusFailuresSaid.add(why)) return
        val cause = report.error?.let { Arg.cls(it) } ?: Arg.line(SafeLine.of(WdLines.WD_FOCUS_NO_CLASS))
        runCatching { say(SafeLine.of(WdLines.WD_FOCUS_UNKNOWN_WHY, WdWords.focusWhy(why), cause)) }
    }

    private fun writeBreak(boot: Int, why: String) {
        if (breakWritten) return
        breakWritten = true
        sink("Wireless debugging watch break: $why; what happens meanwhile is unknown to the app, which asks")
        append(boot, WdWatchRecord.Kind.BREAK, last ?: -1)
    }

    /** Facts are gathered BEFORE the ring is touched: the ring's lock is never held across a read or a spawn. */
    private fun append(boot: Int, kind: WdWatchRecord.Kind, value: Int, focus: String = "na", adbmgr: String = "na", ours: Boolean = false) {
        val wall = phone.wallMs(); val el = phone.elapsedMs(); val app = phone.appRecentlyCalled(); val shutdown = phone.shutdownRequested()
        log.append { seq -> WdWatchRecord(seq, boot, kind, value, wall, el, focus, adbmgr, ours, app, shutdown, mode) }
    }

    /** The answer to the app, from the in-memory mirror: a header line, then the records after the cursor (a page of at most 64). */
    fun since(bootId: Int, seq: Long): Array<String> {
        // Never a read here (a binder thread): with the boot count still unknown the header says -1, which the app reads as a break.
        val boot = phone.bootCountIfKnown() ?: -1
        return (listOf(WdWatchRecord.header(boot, log.lastSeq(), mode)) + log.since(bootId, seq).map { it.encode() }).toTypedArray()
    }

    companion object {
        const val POLL_MS = 5_000L
        const val HEARTBEAT_MS = 15 * 60 * 1000L
        const val BOOT_ATTEMPTS = 5
        const val BOOT_RETRY_MS = 1_000L
        const val FAILURES_BEFORE_BREAK = 12
    }
}
