/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * "The call app holds the mic" (G03 design §5.3, N1, #390, H5): any live capture by an app uid other than ours, of any source
 * except a hotword detector or the echo reference. A mic re-take while another app captures can silence THAT app's capture,
 * which mutes the user to the far side (memory voip-mic-capture-mutes-user, 2026-10-19), so no re-take is made then.
 *
 * Source states follow the design's §0: [Reading.None] is READ_EMPTY (a successful read with no app uid other than ours),
 * [Reading.Unread] is anything else (a failed, timed-out or busy read, an anonymised uid of -1, a missing list). UNREAD is never
 * read as "no other capture": the rule that needs "nobody else captures" needs [Reading.None].
 */
internal object OtherCaptures {

    /** The first uid Android gives an installed app; anything below is the platform (the same line as [VoipCallCandidates]). */
    private const val APP_UID_START = 10_000

    sealed class Reading {
        /** Read, and no app uid other than ours captures. */
        object None : Reading()

        /** Read, and an app other than us captures: [uid] with [source] (the first such capture). Silenced or not makes no difference. */
        data class Live(val uid: Int, val source: Source) : Reading()

        /** Not read: failed, timed out, busy, anonymised or no list. */
        object Unread : Reading()
    }

    /** The capture sources a line names, a closed set; every other source number is [OTHER]. */
    enum class Source { VC, MIC, DEFAULT, CAMCORDER, UNPROCESSED, PERFORMANCE, RECOGNITION, SUBMIX, OTHER }

    fun sourceOf(source: Int): Source = when (source) {
        VoipCallCandidates.SOURCE_VOICE_COMMUNICATION -> Source.VC
        VoipCallCandidates.SOURCE_MIC -> Source.MIC
        VoipCallCandidates.SOURCE_DEFAULT -> Source.DEFAULT
        VoipCallCandidates.SOURCE_CAMCORDER -> Source.CAMCORDER
        VoipCallCandidates.SOURCE_UNPROCESSED -> Source.UNPROCESSED
        VoipCallCandidates.SOURCE_VOICE_PERFORMANCE -> Source.PERFORMANCE
        VoipCallCandidates.SOURCE_VOICE_RECOGNITION -> Source.RECOGNITION
        VoipCallCandidates.SOURCE_REMOTE_SUBMIX -> Source.SUBMIX
        else -> Source.OTHER
    }

    /** The two sources that never count: a hotword detector and the echo reference are not a call app's capture (N1). */
    private fun isIgnoredSource(source: Int): Boolean =
        source == VoipCallCandidates.SOURCE_HOTWORD || source == VoipCallCandidates.SOURCE_ECHO_REFERENCE

    /**
     * What [captures] (the audio service's live recording configurations; null when the getter failed) says about other apps.
     * [ownUid] is the recorder's uid; platform uids (below 10000) are neither "our" captures nor an app's, so they do not count (§0).
     * One anonymised uid (-1) makes the whole read UNREAD: the list may hide the very capture that matters.
     */
    fun read(captures: List<VoipCallCandidates.RawCap>?, ownUid: Int): Reading {
        if (captures == null) return Reading.Unread
        if (captures.any { it.uid < 0 }) return Reading.Unread
        val other = captures.firstOrNull { it.uid != ownUid && it.uid >= APP_UID_START && !isIgnoredSource(it.source) }
            ?: return Reading.None
        return Reading.Live(other.uid, sourceOf(other.source))
    }

    /** What the quiet mic does once its streak is full (§5.3's table). */
    enum class Retake {
        /** Nobody else captures and Android says (or will not say whether) our record was silenced: take the mic back. */
        RETAKE,

        /** Nobody else captures and Android says our record is NOT silenced: a pause in the call, not a loss. */
        PAUSE,

        /** Another app's capture is live: re-taking could mute the user. */
        OTHER_LIVE,

        /** The other captures could not be read: never act blind. */
        OTHER_UNREAD,
    }

    /** The table of §5.3. [ownSilenced]: Android's flag on our own record; null when it will not say. */
    fun decide(others: Reading, ownSilenced: Boolean?): Retake = when (others) {
        is Reading.Live -> Retake.OTHER_LIVE
        Reading.Unread -> Retake.OTHER_UNREAD
        Reading.None -> if (ownSilenced == false) Retake.PAUSE else Retake.RETAKE
    }

    /**
     * Reads [others] on demand for the near feeder. A read that came back [Reading.Unread] is not repeated for [unreadGapMs]
     * (every read is a bounded binder call and the feeder waits for it): the answer in between is [Reading.Unread] again, which
     * is the safe one. A [Reading.None] or [Reading.Live] answer is never reused, because a stale "nobody else captures" is the
     * one answer that could let a re-take mute the user. Not thread-safe: the near feeder owns it.
     */
    class Probe(
        private val others: () -> Reading,
        private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
        private val unreadGapMs: Long = UNREAD_GAP_MS,
    ) {
        private var lastUnreadAtMs = Long.MIN_VALUE

        fun reading(): Reading {
            val now = nowMs()
            if (lastUnreadAtMs != Long.MIN_VALUE && now - lastUnreadAtMs < unreadGapMs) return Reading.Unread
            val answer = runCatching(others).getOrDefault(Reading.Unread)
            if (answer === Reading.Unread) lastUnreadAtMs = now
            return answer
        }

        companion object {
            const val UNREAD_GAP_MS = 1_000L
        }
    }

    /**
     * The debug hook `voip_callapp_capture=absent|live_vc|live_mic|silenced|unread` (design §0, run D10): the reading it forces, or
     * null when the hook is not set or says something else (the real read then runs). A silenced capture is still live.
     */
    fun fromFault(value: String?): Reading? = when (value?.trim()) {
        "absent" -> Reading.None
        "live_vc", "silenced" -> Reading.Live(FAULT_UID, Source.VC)
        "live_mic" -> Reading.Live(FAULT_UID, Source.MIC)
        "unread" -> Reading.Unread
        else -> null
    }

    private const val FAULT_UID = 10_999

    /** The always-on summary of skipped re-takes inside the capture-health text (see NearCapture.retakeSkipNote). */
    const val SKIPPED_PREFIX = "VoIP near re-takes skipped"

    fun skippedLinesIn(health: String?): List<String> =
        health?.lineSequence()?.map { it.trim() }?.filter { it.startsWith(SKIPPED_PREFIX) }?.toList().orEmpty()

    /** The cap on one read of the live recording configurations (the feeder waits this long at most, once per full quiet streak). */
    const val READ_CAP_MS = 100L
}
