/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallCandidatesAnswer.Epoch
import com.baba.callvault.services.recording.CallCandidatesAnswer.Gate
import com.baba.callvault.services.recording.CallCandidatesAnswer.Holder
import com.baba.callvault.services.recording.CallCandidatesAnswer.Holders
import com.baba.callvault.services.recording.CallCandidatesAnswer.JudgeFields
import com.baba.callvault.services.recording.CallCandidatesAnswer.Managed
import com.baba.callvault.services.recording.CallCandidatesAnswer.Pkgs
import com.baba.callvault.services.recording.CallCandidatesAnswer.RecSource
import com.baba.callvault.services.recording.CallCandidatesAnswer.Seen

/**
 * The fields `voipJudgeRead` adds to the `v1;` answer (BabApps #579 D6, D17, D21, D23), read in the app. A field that is not there means the
 * recorder does not send it (an old host: ABSENT). A word this app does not know is UNREAD, and so is a list with one item it cannot read:
 * never a shorter list, never "nobody". The answer's other fields are read by [CallCandidatesAnswer] exactly as before.
 */
internal object CallCandidatesJudgeFields {

    private val EPOCH = Regex("""([0-9a-f]{1,16}):(\d{1,18}|unlinked)""")

    fun parse(fields: Map<String, String>): JudgeFields = JudgeFields(
        gate = word(fields["tgate"], Gate.ABSENT, Gate.UNREAD, mapOf("none" to Gate.NONE, "in" to Gate.IN, "unread" to Gate.UNREAD)),
        ongoing = pkgs(fields["tongoing"]),
        self = pkgs(fields["tself"]),
        managed = word(fields["tmanaged"], Managed.ABSENT, Managed.UNREAD,
            mapOf("0" to Managed.NO, "1" to Managed.YES, "-" to Managed.NOT_READ, "unread" to Managed.UNREAD)),
        rec = holders(fields["rec"]),
        recSource = word(fields["recsrc"], RecSource.ABSENT, RecSource.UNREAD, mapOf("push" to RecSource.PUSH, "poll" to RecSource.POLL)),
        epoch = epoch(fields["aepoch"]),
    )

    private fun <T> word(raw: String?, absent: T, unread: T, words: Map<String, T>): T = if (raw == null) absent else words[raw] ?: unread

    /** `-` none, `unread`, or a comma list of package names. */
    private fun pkgs(raw: String?): Pkgs = list(raw, ::Pkgs) { it.takeIf { p -> isPackage(p) } }

    /** `-` none, `unread`, or a comma list of `uid:package`. */
    private fun holders(raw: String?): Holders = list(raw, ::Holders) { item ->
        val uid = item.substringBefore(':', "").toIntOrNull()
        val pkg = item.substringAfter(':', "")
        if (uid == null || uid < 0 || !isPackage(pkg)) null else Holder(uid, pkg)
    }

    private fun <T, R> list(raw: String?, make: (Seen, List<T>) -> R, item: (String) -> T?): R = when (raw) {
        null -> make(Seen.ABSENT, emptyList())
        "-" -> make(Seen.EMPTY, emptyList())
        "unread" -> make(Seen.UNREAD, emptyList())
        else -> {
            val items = raw.split(',').map { item(it) }
            if (items.any { it == null }) make(Seen.UNREAD, emptyList()) else make(Seen.READ, items.filterNotNull())
        }
    }

    /** A package name: dot-separated non-empty parts of letters, digits and `_`, starting with a letter (a hand loop: no regex can backtrack). */
    private fun isPackage(p: String): Boolean =
        p.isNotEmpty() && p.length <= MAX_PACKAGE && p[0].isAsciiLetter() && p.split('.').all { part -> part.isNotEmpty() && part.all { it.isAsciiLetter() || it in '0'..'9' || it == '_' } }

    private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'

    private const val MAX_PACKAGE = 255

    private fun epoch(raw: String?): Epoch {
        if (raw == null) return Epoch(Seen.ABSENT)
        val m = EPOCH.matchEntire(raw) ?: return Epoch(Seen.UNREAD)
        return Epoch(Seen.READ, m.groupValues[1], m.groupValues[2].toLongOrNull())
    }
}
