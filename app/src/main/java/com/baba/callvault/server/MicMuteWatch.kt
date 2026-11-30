/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Whether Android's system-wide microphone mute (`AudioManager.setMicrophoneMute`, which a call app's own mute button
 * sets) is on, polled at most every [pollMs] by the near feeder, and the always-on account of it.
 *
 * Measured on a OnePlus 9 Pro (WhatsApp, Shizuku mode): the mute flag flipped while the user pressed mute, and the
 * zeroed mic made the near capture re-take its AudioRecord 29 and 22 times in two spells. A muted mic is not a
 * silencing, so [QuietMicStreak] takes this as input.
 *
 * [read] returns null when the state cannot be read. Then the watch says "not muted" (so behaviour is exactly the old
 * one) and notes why once. Single-threaded (the near feeder); [diagnostics] may be read from any thread.
 */
internal class MicMuteWatch(private val read: () -> Boolean?, private val pollMs: Long = POLL_MS, private val backoffMs: Long = BACKOFF_MS) {

    @Volatile var muted = false; private set
    @Volatile var readable = true; private set
    @Volatile var spells = 0; private set
    @Volatile var totalMutedMs = 0L; private set

    /** The open spell was already on when the capture began and has not changed since: a mute no one pressed in this call. */
    val spellAtCaptureStart: Boolean get() = muted && mutedAtStart && spells == 1

    private val verdicts = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** An always-on line about a stale-mute verdict (audit #3); the same text is kept once, at most [MAX_VERDICT_LINES]. */
    fun noteStaleVerdict(line: String) {
        if (verdicts.size < MAX_VERDICT_LINES && line !in verdicts) verdicts += line
    }

    private var nextPollMs = Long.MIN_VALUE
    private var mutedAtStart = false
    private var mutedSinceMs = 0L
    private var lastSampleMs = 0L
    private var unreadableNote: String? = null
    private val lines = java.util.concurrent.CopyOnWriteArrayList<String>()

    /**
     * The system's mute flag read right now, without moving the watch's state or poll clock; null when unreadable (a throw counts as
     * unreadable). The stale-mute rescue asks this at the moment it would re-take, because the polled [muted] can be seconds old (#412 G3).
     */
    fun readNow(): Boolean? = try { read() } catch (_: Throwable) { null }

    /** The mute state at [nowMs] (ms since the capture started); reads the system at most once per poll interval. */
    fun sample(nowMs: Long): Boolean {
        lastSampleMs = nowMs
        if (nextPollMs != Long.MIN_VALUE && nowMs < nextPollMs) return muted
        val now = try {
            read()
        } catch (t: Throwable) {
            if (unreadableNote == null) unreadableNote = "threw ${t.javaClass.simpleName}"
            null
        }
        nextPollMs = nowMs + if (now == null) backoffMs else pollMs
        if (now == null) {
            if (readable) {
                readable = false
                if (unreadableNote == null) unreadableNote = "returned no answer"
            }
            // A state that cannot be read must not leave a spell open: behave as before.
            if (muted) endSpell(nowMs)
            return false
        }
        readable = true
        if (now && !muted) {
            if (spells == 0 && nowMs <= START_WINDOW_MS) mutedAtStart = true
            muted = true
            mutedSinceMs = nowMs
            spells++
            if (spells <= MAX_SPELL_LINES) {
                lines += "VoIP mic muted by the call app at ${nowMs}ms" +
                    if (mutedAtStart && spells == 1) " (already on at capture start: suspect, possibly stale)" else ""
            }
        } else if (!now && muted) {
            endSpell(nowMs)
        }
        return muted
    }

    private fun endSpell(nowMs: Long) {
        muted = false
        val length = nowMs - mutedSinceMs
        totalMutedMs += length
        if (spells <= MAX_SPELL_LINES) lines += "VoIP mic unmuted at ${nowMs}ms after ${length}ms"
    }

    /** Lines for the always-on log; "" when the mic was never muted and the state was always readable. */
    fun diagnostics(retakesAvoided: Int): String {
        val out = ArrayList<String>(lines)
        out += verdicts
        unreadableNote?.let {
            out += "VoIP mic mute state unreadable ($it); re-takes behave as without mute detection"
        }
        if (spells > 0) {
            val open = if (muted) lastSampleMs - mutedSinceMs else 0L
            out += "VoIP mic mute summary: spells=$spells mutedMs=${totalMutedMs + open} retakesAvoided=$retakesAvoided"
        }
        return out.joinToString("\n")
    }

    companion object {
        private val VERDICT_PREFIXES = listOf("VoIP stale mute", "VoIP mute began during the call", "VoIP near capture silenced at call start")

        private val MUTED_AT = Regex("""VoIP mic muted by the call app at (\d+)ms""")
        private val UNMUTED_AT = Regex("""VoIP mic unmuted at (\d+)ms""")

        /**
         * The call app's mute spells, written in the capture health, as spans in ms from the capture start (BabApps #432, #398): a
         * mute with no unmute after it runs to [endMs]. Who muted is not said by the platform, so these are "muted by the user or
         * another app".
         */
        fun spansIn(health: String?, endMs: Long): List<com.baba.callvault.services.recording.verdict.Span> {
            if (health.isNullOrBlank()) return emptyList()
            val spans = ArrayList<com.baba.callvault.services.recording.verdict.Span>()
            var open: Long? = null
            for (line in health.lineSequence()) {
                MUTED_AT.find(line)?.let { open = it.groupValues[1].toLongOrNull() }
                UNMUTED_AT.find(line)?.let { m ->
                    val from = open
                    val to = m.groupValues[1].toLongOrNull()
                    if (from != null && to != null) spans += com.baba.callvault.services.recording.verdict.Span(from, to)
                    open = null
                }
            }
            open?.let { spans += com.baba.callvault.services.recording.verdict.Span(it, endMs) }
            return spans
        }

        /** The stale-mute verdicts and the mid-call note inside the capture-health text, for the always-on log. */
        fun verdictLinesIn(health: String?): List<String> =
            health?.lineSequence()?.map { it.trim() }?.filter { l -> VERDICT_PREFIXES.any { l.startsWith(it) } }?.toList().orEmpty()

        const val POLL_MS = 100L
        private const val START_WINDOW_MS = 500L
        const val BACKOFF_MS = 2_000L
        /** Spells listed one by one; the summary counts all of them. */
        private const val MAX_SPELL_LINES = 4
        const val MAX_LISTED_LINES = MAX_SPELL_LINES * 2 + 1
        const val MAX_VERDICT_LINES = 4
    }
}
