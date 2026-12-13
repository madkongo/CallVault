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

    /** A player as its toString says: its piid (null = not readable) and whether it is live. A text with no state token is live. */
    data class PlayerRead(val piid: Int?, val live: Boolean)

    /** [text] is an AudioPlaybackConfiguration's toString; its format changes with the SDK (deviceId, deviceIds, mutedState), the two tokens read here do not. */
    fun readPlayer(text: String): PlayerRead {
        val stateAt = text.indexOf(STATE_TOKEN)
        val live = stateAt < 0 || wordAt(text, stateAt + STATE_TOKEN.length) == STATE_STARTED
        return PlayerRead(digitsAfter(text, PIID_TOKEN), live)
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
    data class Sig(val value: String, val players: Int, val recordings: Int, val unparsed: Int) {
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
        for (text in vcPlayerTexts) {
            val read = readPlayer(text)
            if (!read.live) continue
            if (read.piid == null) unparsed++
            players += read.piid?.toString() ?: UNPARSED
        }
        val recordings = vcRecordings.map { (session, source) -> "$session/$source" }
        return Sig("p=${players.sorted().joinToString(",")};r=${recordings.sorted().joinToString(",")}", players.size, recordings.size, unparsed)
    }

    /** Tokens in milliseconds of refill: [creditMs] / [BUCKET_REFILL_MS] tokens at [atMs]. May be negative while a reservation waits. */
    data class Bucket(val creditMs: Long = CAPACITY_MS, val atMs: Long = 0L)

    /** [readyAtMs]: when the reserved token is there (now, while the bucket is not empty). */
    data class Reserved(val bucket: Bucket, val readyAtMs: Long)

    /** Takes one token ahead of time: a pull that finds the bucket empty is told when its token comes, and the next one waits behind it. */
    fun reserve(bucket: Bucket, nowMs: Long): Reserved {
        val credit = minOf(CAPACITY_MS, bucket.creditMs + maxOf(0L, nowMs - bucket.atMs))
        val after = credit - BUCKET_REFILL_MS
        return Reserved(Bucket(after, nowMs), if (after >= 0L) nowMs else nowMs - after)
    }
}
