/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Who holds RECORD_AUDIO running, for the normal-mode judge's recorder check (BabApps #579, design D17), in the recorder. One per host.
 *
 * Push, when the [Source] can watch (Android 12+, WATCH_APPOPS held): the first read registers the watcher, marks itself seeding, polls once,
 * stores the poll and replays the callbacks that came in while it polled. Every [RESEED_MS] the next read polls again; a poll that disagrees
 * with the push set on a holder no callback touched meanwhile switches this host to poll mode for its life, and so does a callback that does
 * not parse. Otherwise (Android 11, a failed registration) every read polls. A failed poll is unread, never "nobody".
 *
 * The set is guarded by [lock]; no binder call is ever made while holding it.
 */
internal class RecordOps(private val source: Source, private val nowMs: () -> Long) {

    data class Holder(val uid: Int, val pkg: String)

    interface Source {
        /** One filtered, bounded read of the running RECORD_AUDIO holders; null = unread (timed out, Busy, threw, no such method). */
        fun poll(): Set<Holder>?

        /** Registers the active-op watcher; false when this host cannot push. [onChange] and [onBroken] may run on any thread. */
        fun watch(onChange: (Holder, Boolean) -> Unit, onBroken: () -> Unit): Boolean
    }

    /** [holders] null = unread; [push] = this host answers from its push set. */
    data class Answer(val holders: Set<Holder>?, val push: Boolean)

    private enum class Mode { NEW, REGISTERING, PUSH, POLL }
    private enum class Step { POLL, PUSH, REGISTER, SEED, RESEED, ONE_OFF }

    private val lock = Any()
    private var mode = Mode.NEW
    private var seeding = false
    private val queued = ArrayList<Pair<Holder, Boolean>>()
    private var overflowed = false
    private var pushSet: MutableSet<Holder>? = null
    private var seededAt = 0L

    fun read(): Answer = when (synchronized(lock) { nextStep() }) {
        Step.POLL -> Answer(source.poll(), push = false)
        Step.ONE_OFF -> Answer(source.poll(), push = synchronized(lock) { mode == Mode.PUSH })
        Step.PUSH -> synchronized(lock) { Answer(pushSet?.toSet(), push = true) }
        Step.REGISTER -> register()
        Step.SEED -> seed(reseed = false)
        Step.RESEED -> seed(reseed = true)
    }

    /** The `;rec=…;recsrc=…` fields: app uids only (>= 10000), never [hostUid]; `-` for none, `unread` when the read failed. */
    fun field(hostUid: Int): String {
        val a = read()
        val rec = a.holders?.filter { it.uid >= APP_UID_START && it.uid != hostUid }?.sortedBy { it.uid }
            ?.joinToString(",") { "${it.uid}:${it.pkg}" }?.ifEmpty { "-" } ?: "unread"
        return ";rec=$rec;recsrc=${if (a.push) "push" else "poll"}"
    }

    private fun nextStep(): Step = when (mode) {
        Mode.POLL -> Step.POLL
        Mode.REGISTERING -> Step.ONE_OFF
        Mode.NEW -> { mode = Mode.REGISTERING; seeding = true; Step.REGISTER }
        Mode.PUSH -> when {
            seeding -> Step.ONE_OFF
            pushSet == null -> { seeding = true; Step.SEED }
            overflowed || nowMs() - seededAt >= RESEED_MS -> { seeding = true; Step.RESEED }
            else -> Step.PUSH
        }
    }

    private fun register(): Answer {
        val ok = runCatching { source.watch(::onChange, ::onBroken) }.getOrDefault(false)
        if (ok) { synchronized(lock) { if (mode == Mode.REGISTERING) mode = Mode.PUSH }; return seed(reseed = false) }
        synchronized(lock) { toPollMode() }
        return Answer(source.poll(), push = false)
    }

    private fun seed(reseed: Boolean): Answer {
        val polled = source.poll()
        synchronized(lock) {
            seeding = false
            if (mode != Mode.PUSH) { queued.clear(); return Answer(polled, push = false) }
            if (polled == null || overflowed) {
                // Neither the old snapshot nor partial replay can exclude a running recorder.
                pushSet = null
                queued.clear()
                overflowed = false
                return Answer(null, push = true)
            }
            val touched = queued.map { it.first }.toSet()
            val old = pushSet
            if (reseed && old != null && !overflowed && ((old - polled) + (polled - old)).any { it !in touched }) {
                toPollMode()
                return Answer(polled, push = false)
            }
            pushSet = polled.toMutableSet().also { set -> queued.forEach { (h, active) -> if (active) set.add(h) else set.remove(h) } }
            queued.clear()
            overflowed = false
            seededAt = nowMs()
            return Answer(pushSet?.toSet(), push = true)
        }
    }

    private fun onChange(holder: Holder, active: Boolean) {
        synchronized(lock) {
            if (mode == Mode.POLL || mode == Mode.NEW) return
            if (seeding || mode == Mode.REGISTERING) {
                if (queued.size < MAX_QUEUED) queued.add(holder to active) else overflowed = true
                return
            }
            val set = pushSet ?: return
            if (active) set.add(holder) else set.remove(holder)
        }
    }

    private fun onBroken() = synchronized(lock) { toPollMode() }

    private fun toPollMode() {
        mode = Mode.POLL
        seeding = false
        pushSet = null
        queued.clear()
    }

    companion object {
        /** The cap on one AppOps read (design D17, as the Telecom gate). TIMEOUT MEANING: unread, so the app dumps (never "no call"). */
        const val CAP_MS = 150L

        /** The push set is checked against a poll this often (design D17: <= 6 polls an hour). */
        const val RESEED_MS = 600_000L

        /** Callbacks kept while a poll runs; more than this forces a re-seed at the next read. */
        private const val MAX_QUEUED = 256

        private const val APP_UID_START = 10_000
    }
}
