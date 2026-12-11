/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.RecordingsRepository as R
import com.baba.callvault.data.recordings.RecordingsRepository.ParsedName

/** Reads a phone-call file name written by [com.baba.callvault.utils.RecordingFileNameFormatter] (BabApps #464). */
internal object CallFileNameParser {

    private fun directionOf(token: String): RecordingDirection? = when (token) {
        "in" -> RecordingDirection.INCOMING
        "out" -> RecordingDirection.OUTGOING
        else -> null
    }

    private fun isDirectionToken(token: String) = token == "in" || token == "out"

    private fun tokensOf(text: String): List<String> = text.split('_').filter { it.isNotBlank() }

    /**
     * A phone-call name: the date token is the anchor, wherever the template put it (BabApps #464). The in/out marker
     * can sit anywhere around it, and a contact and number written before the marker are kept, not dropped.
     */
    fun parse(base: String, parts: List<String>): ParsedName {
        val dateMatch = R.DATE_TOKEN.find(base)
        if (dateMatch == null) {
            // No date to anchor on: the old reading, text after a marker is the number.
            val dirIndex = parts.indexOfFirst(::isDirectionToken)
            if (dirIndex <= 0) return ParsedName(null, null, null, null)
            val number = parts.subList(dirIndex + 1, parts.size).joinToString("_").ifBlank { null }
            return ParsedName(directionOf(parts[dirIndex]), R.formatDate(parts.subList(0, dirIndex).joinToString("_")), R.parseStartedAt(parts.subList(0, dirIndex).joinToString("_")), number)
        }
        val rawDate = dateMatch.value
        val pre = tokensOf(base.substring(0, dateMatch.range.first))
        val post = tokensOf(base.substring(dateMatch.range.last + 1))
        // A marker after the date wins over one before it, so a contact called "in" cannot claim the direction.
        val inPost = post.indexOfFirst(::isDirectionToken)
        val inPre = pre.indexOfFirst(::isDirectionToken)
        val before: List<String>
        val after: List<String>
        val direction: RecordingDirection?
        when {
            inPost >= 0 -> {
                before = pre + post.subList(0, inPost)
                after = post.subList(inPost + 1, post.size)
                direction = directionOf(post[inPost])
            }
            inPre >= 0 -> {
                before = pre.filterIndexed { i, _ -> i != inPre }
                after = post
                direction = directionOf(pre[inPre])
            }
            else -> {
                before = pre
                after = post
                direction = null
            }
        }
        val rest = before + after
        // "{date}_{direction}_{number}" and its older kin: after the marker alone, the text is the number slot as it
        // always was; a number-like text stays the number (below), anything else is the contact (BabApps #464 r2, M1).
        val legacyNumberSlot = direction != null && inPost >= 0 && before.isEmpty() && rest.none(R::looksLikePhoneNumber)
        if (legacyNumberSlot) {
            // The slot text is not number-like here (rest.none above). With a letter in it, it is the contact: set
            // contactName and leave number null, or the resolver would look "John Doe" up as a number (BabApps #464 r2,
            // M1). Without a letter ("-1", a placeholder) it stays in the number slot exactly as before.
            val slot = after.joinToString("_").ifBlank { null }
            val isName = slot != null && slot.any { it.isLetter() }
            return ParsedName(
                direction, R.formatDate(rawDate), R.parseStartedAt(rawDate),
                number = if (isName) null else slot, contactName = if (isName) slot else null,
            )
        }
        return splitNumberAndName(direction, rawDate, rest)
    }

    /** The number is the first token that looks like one; what is left, joined, is the contact name. */
    private fun splitNumberAndName(direction: RecordingDirection?, rawDate: String, rest: List<String>): ParsedName {
        val numberIndex = rest.indexOfFirst { R.looksLikePhoneNumber(it) }
        return ParsedName(
            direction = direction,
            displayDate = R.formatDate(rawDate),
            startedAtMillis = R.parseStartedAt(rawDate),
            number = rest.getOrNull(numberIndex),
            contactName = rest.filterIndexed { i, _ -> i != numberIndex }.joinToString("_").ifBlank { null },
        )
    }
}
