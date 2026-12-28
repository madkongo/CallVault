/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.FailureText

/**
 * A short summary of how the recorder had to build or start the current capture's records when the normal way did
 * not work (review N21b): the vendor constructor crash, the constructor-free rebuild and its field layout, the shell
 * Application and the retry, Honor's start repair — each with its failure reason.
 *
 * Those steps were logged only to the recorder's debug log, and a field reporter usually has debug logging off. The
 * summary rides on the existing `captureDiagnostics()` answer ([CaptureDiagnosticsSlot]) after [MARKER], so the AIDL
 * is unchanged and an older recorder simply sends none; the app writes it to the always-on call log
 * ([callEndLine]).
 *
 * A capture built the normal way records nothing: a normal build only notes itself when an earlier step of the same
 * capture already needed recovery ([noteNormalIfActive]), which costs one volatile read otherwise. No phone numbers
 * or names reach it — only record labels and framework exception messages.
 */
internal class CaptureRecoveryLog(
    private val shellAppState: () -> String = ShellApplication::state,
) {

    // Every event carries the number of its FIRST write, so the summary lists them in the order they happened (a keyed line updated later keeps its place).
    private class Entry(val seq: Long, val text: String)

    private val events = ArrayList<Entry>()
    private val keyedEvents = LinkedHashMap<String, Entry>()
    private var nextSeq = 0L
    private var dropped = 0

    @Volatile
    private var active = false

    /** Records one record's outcome, e.g. ("VoIP far-party sink", "ctor crashed(…) > rebuilt(A17 layout)"). */
    fun note(what: String, outcome: String) {
        val event = clip("${labelOf(what)}=${oneLine(outcome)}", MAX_EVENT)
        synchronized(this) {
            if (events.size < MAX_EVENTS) events += Entry(nextSeq++, event) else dropped++
            active = true
        }
    }

    /**
     * Like [note], but an event with the same [key] is replaced in place, and keyed events have their own room of [MAX_KEYED]: an incident
     * updated on every attempt (a reopen that keeps failing, a probe) never uses the general slots, so a burst of them cannot push another
     * component's note out of the [MAX_EVENTS] (BabApps #569). A new key past the room is counted in the "(+N more)" tail.
     */
    fun noteKeyed(key: String, outcome: String) {
        val event = clip("${labelOf(key)}=${oneLine(outcome)}", MAX_EVENT)
        synchronized(this) {
            val old = keyedEvents[key]
            if (old != null) keyedEvents[key] = Entry(old.seq, event)
            else if (keyedEvents.size < MAX_KEYED) keyedEvents[key] = Entry(nextSeq++, event)
            else dropped++
            active = true
        }
    }

    /** A record built the normal way is only worth a word next to one that was not. */
    fun noteNormalIfActive(what: String) {
        if (active) note(what, "normal")
    }

    /** A new capture starts: nothing before it is its own. */
    fun reset() {
        synchronized(this) {
            events.clear()
            keyedEvents.clear()
            nextSeq = 0L
            dropped = 0
            active = false
        }
    }

    /** The summary of everything since the last [reset] or [drain], then forgets it; "" when nothing was recorded. */
    fun drain(): String {
        val (taken, more) = synchronized(this) {
            if (!active) return ""
            val copy = (events + keyedEvents.values).sortedBy { it.seq }.map { it.text } to dropped
            events.clear()
            keyedEvents.clear()
            dropped = 0
            active = false
            copy
        }
        val tail = buildList {
            if (more > 0) add("(+$more more)")
            add("shellApp=${runCatching(shellAppState).getOrDefault("?")}")
        }
        val room = MAX_SUMMARY - tail.sumOf { it.length + SEPARATOR.length }
        return (fitEach(taken, room) + tail).joinToString(SEPARATOR)
    }

    companion object {
        /** The recorder process's one log: every capture it builds goes through [HostAudioRecord]. */
        val current = CaptureRecoveryLog()

        /** Separates the summary from the capture's own health in the `captureDiagnostics()` answer. */
        const val MARKER = "\ncapture recovery: "

        /** A worst-case sink and mic chain (about 400 characters each, three reasons apiece) fit whole. */
        const val MAX_SUMMARY = 1_200
        private const val MAX_EVENTS = 8

        /** Room for the keyed incidents of the direct capture: three incidents of two lines, a hold line and a same-record gap line. */
        private const val MAX_KEYED = 8
        private const val MAX_EVENT = 600
        private const val SEPARATOR = "; "
        const val MAX_REASON = 100

        /**
         * A failure as a short reason: `Class: detail`, the class and its place or errno, never its message (design W3-G12B2 §11,
         * leak 4 / M8). Keeps the `<Class>[: detail]` shape that RouteRead parses.
         */
        fun reason(error: Throwable): String {
            val described = FailureText.describe(error)
            // The fields a ROM lacks are our own fixed names, so they stay (they tell a vivo Android 17 layout from another).
            val missing = (error as? ChannelFieldsMissing)?.let { "missing: ${it.missing.joinToString(", ")}" }
            val detail = listOfNotNull(missing, described.substringAfter(" (", "").removeSuffix(")").ifEmpty { null }).joinToString(", ")
            val cls = described.substringBefore(" (")
            return reason(if (detail.isEmpty()) cls else "$cls: $detail")
        }

        /** Any other reason text, bounded the same way. */
        fun reason(text: String): String = clip(oneLine(text), MAX_REASON)

        /** [diagnostics] with [summary] after it; [diagnostics] unchanged when there is no summary. */
        fun append(diagnostics: String, summary: String): String =
            if (summary.isEmpty()) diagnostics else diagnostics + MARKER + summary

        /** The capture's own health and the recovery summary, as the app received them; either may be null. */
        fun split(diagnostics: String?): Pair<String?, String?> {
            if (diagnostics == null) return null to null
            val at = diagnostics.lastIndexOf(MARKER)
            if (at < 0) return diagnostics to null
            return diagnostics.substring(0, at) to diagnostics.substring(at + MARKER.length).takeIf { it.isNotBlank() }
        }

        /** The always-on line for one app call, or null when every record was built the normal way. */
        fun callEndLine(diagnostics: String?): String? =
            split(diagnostics).second?.let { "app call capture recovery: $it" }

        /** "VoIP far-party sink" → "sink", "VoIP near (resume)" → "mic (resume)"; other paths keep their words. */
        internal fun labelOf(what: String): String = what.removePrefix("VoIP ")
            .replace("far-party sink", "sink")
            .replace(Regex("^far\\b"), "sink")
            .replace(Regex("^near\\b"), "mic")

        /**
         * [events] joined into at most [room] characters, every event keeping its head: short events stay whole and
         * the long ones share what is left equally, so a long sink chain never pushes the mic out of the summary.
         */
        private fun fitEach(events: List<String>, room: Int): List<String> {
            var budget = room - SEPARATOR.length * (events.size - 1).coerceAtLeast(0)
            val caps = IntArray(events.size)
            var left = events.size
            for (i in events.indices.sortedBy { events[it].length }) {
                caps[i] = minOf(events[i].length, (budget / left).coerceAtLeast(0))
                budget -= caps[i]
                left--
            }
            return events.mapIndexed { i, event -> clip(event, caps[i]) }
        }

        private fun oneLine(text: String) = text.replace(Regex("[\\r\\n]+"), " ")

        private fun clip(text: String, max: Int) =
            if (text.length <= max) text else text.take((max - 1).coerceAtLeast(0)) + "…"
    }
}
