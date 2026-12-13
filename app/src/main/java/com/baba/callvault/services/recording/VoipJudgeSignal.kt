/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

/**
 * The change signal of the normal-mode judge (BabApps #579 round 3). The app is shown ACTIVE audio configurations only: an idle or paused
 * track is absent from its list, and a track that starts is a new piid. So "something new that the judge has not read" is a call-voice
 * piid or recording the last read did not see, and nothing else moves the signal: not the route (on SDK 31 to 33 the device id is part of
 * the config's text and hash, which is why neither is used), not duplicate callbacks (SDK 34+ delivers 3 or 4 identical lists per play and one
 * more empty one after a release), not a notification player.
 *
 * Pure: it reads text and numbers, never Android. A plain indexOf read, no Regex (the ICU trap of this project).
 */
internal object VoipJudgeSignal {

    /** Pulls in a burst; the bucket holds this many. */
    const val BUCKET_BURST = 32

    /** One token comes back this often. The owner kept 30 s: the cost of a pull is two in-process reads on the live path. */
    const val BUCKET_REFILL_MS = 30_000L

    /** A player whose text has no readable piid is told by this mark and counted. */
    const val UNPARSED = "?"

    private const val CAPACITY_MS = BUCKET_BURST * BUCKET_REFILL_MS
    private const val PIID_TOKEN = "piid:"
    private const val STATE_TOKEN = " state:"
    private const val STATE_STARTED = "started"

    /**
     * The state words that mean a player is NOT playing (AOSP `AudioPlaybackConfiguration.toLogFriendlyPlayerState`), compared without case
     * (BabApps #579 round 4, I6). Fail-open: any other word, an OEM's or a new one, counts as live, so a call is never hidden by a word we do not know.
     */
    private val NOT_LIVE_WORDS = setOf("paused", "stopped", "idle", "released")

    /**
     * A player as its toString says: its piid (null = not readable) and whether it is live. A text with no state token is live.
     * [unknownWord]: the state word, lower-cased, when it is neither `started` nor a known non-live word (it is read as live, and said once).
     */
    data class PlayerRead(val piid: Int?, val live: Boolean, val unknownWord: String? = null)

    /** [text] is an AudioPlaybackConfiguration's toString; its format changes with the SDK (deviceId, deviceIds, mutedState), the two tokens read here do not. */
    fun readPlayer(text: String): PlayerRead {
        val piid = digitsAfter(text, PIID_TOKEN)
        val stateAt = text.indexOf(STATE_TOKEN)
        if (stateAt < 0) return PlayerRead(piid, live = true)
        val word = wordAt(text, stateAt + STATE_TOKEN.length).lowercase(java.util.Locale.ROOT)
        if (word in NOT_LIVE_WORDS) return PlayerRead(piid, live = false)
        return PlayerRead(piid, live = true, unknownWord = word.takeIf { it != STATE_STARTED })
    }

    private fun digitsAfter(text: String, token: String): Int? {
        val at = text.indexOf(token)
        if (at < 0) return null
        val start = at + token.length
        var end = start
        while (end < text.length && text[end] in '0'..'9') end++
        return if (end == start) null else text.substring(start, end).toIntOrNull()
    }

    private fun wordAt(text: String, start: Int): String {
        var end = start
        while (end < text.length && text[end].isLetter()) end++
        return text.substring(start, end)
    }

    /**
     * The call-voice audio the app sees: [value] is its key, [players] and [recordings] the counts that are live, [unparsed] how many
     * players had no readable piid (their count is all the signal knows of them).
     */
    data class Sig(val value: String, val players: Int, val recordings: Int, val unparsed: Int, val unknownWords: Set<String> = emptySet()) {
        /** A pair is the only thing the judge decides about. */
        val pullWorthy: Boolean get() = players >= 1 && recordings >= 1

        companion object {
            val EMPTY = Sig("p=;r=", 0, 0, 0)
        }
    }

    /**
     * [vcPlayerTexts]: the toString of each USAGE_VOICE_COMMUNICATION player; [vcRecordings]: (session, source) of each VOICE_COMMUNICATION
     * recording. A foreign recording's session may be shown as 0: the list then still tells two recordings from one.
     */
    fun sigOf(vcPlayerTexts: List<String>, vcRecordings: List<Pair<Int, Int>>): Sig {
        var unparsed = 0
        val players = ArrayList<String>()
        val unknown = HashSet<String>()
        for (text in vcPlayerTexts) {
            val read = readPlayer(text)
            if (!read.live) continue
            read.unknownWord?.let { unknown += it }
            if (read.piid == null) unparsed++
            players += read.piid?.toString() ?: UNPARSED
        }
        val recordings = vcRecordings.map { (session, source) -> "$session/$source" }
        return Sig("p=${players.sorted().joinToString(",")};r=${recordings.sorted().joinToString(",")}", players.size, recordings.size, unparsed, unknown)
    }

    const val START_TOKENS = 4

    /** Only a running early R lookup spends credit. The caller supplies process elapsed time. */
    data class Bucket(val creditMs: Long = START_TOKENS * BUCKET_REFILL_MS, val atMs: Long = 0L) {
        fun creditAt(now: Long) = minOf(CAPACITY_MS, creditMs + maxOf(0L, now - atMs))
        fun nextTokenAt(now: Long) = now + maxOf(0L, BUCKET_REFILL_MS - creditAt(now))
        fun take(now: Long): Bucket? {
            val credit = creditAt(now)
            if (credit < BUCKET_REFILL_MS) return null
            return Bucket(credit - BUCKET_REFILL_MS, now)
        }
    }
}
