/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.share

/**
 * How many files one share can carry, and what type to call them (G11-C §4.4, N2-106, M6).
 *
 * A share's addresses travel in a Binder transaction (about 1 MB for the whole process), once as `EXTRA_STREAM` and once in the
 * `ClipData`. Too many and the chooser throws TransactionTooLargeException, which used to be only logged: the user tapped Share and
 * nothing happened. So the share is bounded by the bytes its addresses take, not by a fixed count, because a Drive address is far longer
 * than a local one. Kept apart from Android so it can be tested.
 */
object ShareBudget {

    /** A quarter of the 1 MB buffer, leaving room for the chooser-to-target hop and the rest of the Intent (📐, E6 measures real Drive addresses). */
    const val URI_BUDGET_BYTES = 256L * 1024

    /** What an address costs in the parcel: UTF-16 (two bytes a character), counted twice (`EXTRA_STREAM` and `ClipData`). */
    fun uriBytes(uri: String): Long = uri.length.toLong() * 2 * 2

    fun uriBytes(uris: List<String>): Long = uris.sumOf { uriBytes(it) }

    fun fits(uris: List<String>): Boolean = uriBytes(uris) <= URI_BUDGET_BYTES

    /**
     * The largest prefix of [costs], in list order, whose sum stays within [budget]; never fewer than one when there is any (a single
     * call must still be shareable: the system would reject what cannot go, and the user is told). Zero for an empty list.
     */
    fun firstThatFit(costs: List<Long>, budget: Long = URI_BUDGET_BYTES): Int {
        if (costs.isEmpty()) return 0
        var sum = 0L
        var count = 0
        for (cost in costs) {
            if (sum + cost > budget) break
            sum += cost
            count++
        }
        return count.coerceAtLeast(1)
    }

    /** The type of a file from its name's ending, with no call to the file's provider; null when it is not one we know. */
    fun typeOfName(fileName: String): String? = when (fileName.substringAfterLast('.', "").lowercase()) {
        "ogg", "opus", "oga" -> "audio/ogg"
        "m4a", "mp4", "aac" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/x-wav"
        "flac" -> "audio/flac"
        "amr" -> "audio/amr"
        "3gp" -> "audio/3gpp"
        "txt" -> "text/plain"
        else -> null
    }

    /**
     * One type for the whole share, over ALL its files: the type itself when they agree, the generic audio type when they are all audio, and the
     * match-anything type otherwise (including any file whose type is not known).
     */
    fun commonType(types: List<String?>): String {
        val known = types.filterNotNull()
        if (known.size != types.size || known.isEmpty()) return "*/*"
        known.distinct().singleOrNull()?.let { return it }
        return if (known.all { it.startsWith("audio/") }) "audio/*" else "*/*"
    }

    /**
     * What a call adds to the share's addresses, estimated before its text files exist: its recording's address, and for each text file
     * a FileProvider address of at most [fileUriPrefix] plus its name with every character as a worst-case percent escape.
     */
    fun callCost(audioUri: String?, textFileNameLengths: List<Int>, fileUriPrefix: Int): Long =
        (audioUri?.let { uriBytes(it) } ?: 0L) +
            textFileNameLengths.sumOf { (fileUriPrefix + it * PERCENT_ESCAPE_FACTOR).toLong() * 2 * 2 }

    /**
     * How many of [calls], from the first, one share of [ticks] can carry. Only a share that goes as FILES (the recording ticked)
     * carries addresses; text alone goes as a message and is not bounded. A text file's name is estimated as its call's name plus
     * [TEXT_NAME_EXTRA] characters for the word and ending.
     */
    fun callsThatFit(calls: List<ShareableCall>, ticks: Set<SharePart>, fileUriPrefix: Int): Int {
        if (!CallSharePlan.asFiles(ticks)) return calls.size
        val costs = calls.map { call ->
            val texts = listOfNotNull(
                call.displayName.length.takeIf { SharePart.TRANSCRIPT in ticks && call.hasTranscript },
                call.displayName.length.takeIf { SharePart.SUMMARY in ticks && call.hasSummary },
            ).map { it + TEXT_NAME_EXTRA }
            callCost(if (SharePart.RECORDING in ticks) call.audioUri else null, texts, fileUriPrefix)
        }
        return firstThatFit(costs)
    }

    private const val TEXT_NAME_EXTRA = 32
    private const val PERCENT_ESCAPE_FACTOR = 3
}
