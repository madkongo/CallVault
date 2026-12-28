/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.utils.FILE_NAME_TEMPLATE_PRESETS
import com.baba.callvault.utils.FileNameStamp
import com.baba.callvault.utils.RecordingFileNameFormatter
import com.baba.callvault.utils.RecordingFileNameFormatter.FileNamePlaceholder

/**
 * Whether a file name is one CallVault writes. A NAME IS NOT PROOF OF AUTHORSHIP for deletion (BabApps #157): retention
 * deletes only what the catalogue's origin proves ([RetentionPolicy.isOursToSweep]). This grammar is NOT a delete gate. It still decides
 * [com.baba.callvault.system.storage.FileOwnership]'s class for the copy to Drive and the Drive-only move, where a LEGACY row, or a FOUND
 * row whose name fits the active template, reads as OWN: that is weaker than retention's rule and is tracked apart from #157. It is also
 * the unstar check's over-asking fallback ([RetentionPolicy.mayBeSweptByNameOnly]) and, as [isBuiltInName], the LEGACY-row test.
 *
 * Kept apart from [RecordingsRepository.parseName], which is lenient on purpose: the list should show a date for
 * any name it can, and since 2.5.2 that includes any day+time stamp found anywhere ("audio_2024-03-05_14-22-10").
 * That leniency is fine for display and wrong for deletion, because the user's folder may hold other apps' audio.
 *
 * So the whole name must match a CallVault grammar, anchored at both ends:
 *  - a built-in preset that uses `{date}` (stamp `yyyyMMdd_HHmmss.SSS±hhmm`). The stamp is NOT unique to CallVault, so a match is not
 *    proof of authorship. Retention accepts it only for a LEGACY row, as a call-recording name in the recording folder (2.5.2.1 already
 *    swept such files); a FOUND or DRIVE_SEEN row with this name is never swept;
 *  - the app-call grammar `{date}[_in|_out]_voip[-App][_caller]`;
 *  - the template active now, compiled tag by tag. This is the only way a `{day}`/`{time}` or Honor name qualifies,
 *    and it is only as strict as that template: one like `{contact_name}_{day-}_{time-}` also matches a foreign
 *    `audio_2024-03-05_14-22-10`, which nothing in the name can tell apart.
 * Names written under an earlier custom template stop ageing out: the safe direction (a pull-to-refresh catalogues
 * them, and the catalogued pass needs no name test).
 */
internal object AuthoredName {

    /** `{date}` exactly as [RecordingFileNameFormatter] writes it (`yyyyMMdd_HHmmss.SSSZ`, Western digits). */
    private const val FULL_STAMP = """\d{8}_\d{6}\.\d{3}[+-]\d{4}"""

    private val VOIP = Regex("""$FULL_STAMP(?:_(?:in|out))?_voip(?:-[^_]*)?(?:_.*)?""")

    private val TAG = Regex("""\{[^{}]*\}""")

    /** The waiting publisher's recovered-note name (G16 §2.3 row 9): `CallVault_recovered_<yyyy-MM-dd_HH-mm-ss>`. */
    private val RECOVERED = Regex("""CallVault_recovered_\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2}""")

    /** G02-E's repaired copy: `<base> (repaired)`. */
    private const val REPAIRED = " (repaired)"

    /** A provider's clash number at the end: ` (1)`. */
    private val NUMBERED = Regex(""" \(\d{1,3}\)$""")

    // Compiled as before #560 (direction and cross-country never optional): the LEGACY sweep's test does not widen.
    private val BUILT_IN_DATE_PRESETS = FILE_NAME_TEMPLATE_PRESETS.map { it.template }
        .filter { it.contains(FileNamePlaceholder.DATE.tag) }
        .map { compile(it, factsMayBeEmpty = false) }

    /** True when [displayName] (with its extension) matches a grammar CallVault writes; see the class comment. */
    fun isCallVaultName(displayName: String, activeTemplate: String): Boolean {
        // A provider's clash number and G02-E's repaired copy keep the name they were given (G16 §2.3, L3, M9c).
        val base = displayName.substringBeforeLast('.').replace(NUMBERED, "").removeSuffix(REPAIRED).replace(NUMBERED, "")
        if (RECOVERED.matches(base)) return true
        if (VOIP.matches(base)) return true
        if (BUILT_IN_DATE_PRESETS.any { it.matches(base) }) return true
        // An app call named by the template (#560) is ours by its mark, under whichever template it was written.
        return compile(activeTemplate).matches(base) || AppCallNames.markOf(displayName) != null
    }

    /**
     * True when [displayName] matches a grammar that carries CallVault's own `{date}` stamp (built-in presets, app calls, recovered
     * notes), ignoring the template active now. The only name test retention accepts, and only for rows of unproven origin (#157).
     */
    fun isBuiltInName(displayName: String): Boolean {
        val base = displayName.substringBeforeLast('.').replace(NUMBERED, "").removeSuffix(REPAIRED).replace(NUMBERED, "")
        return RECOVERED.matches(base) || VOIP.matches(base) || BUILT_IN_DATE_PRESETS.any { it.matches(base) }
    }

    /** The separators [RecordingFileNameFormatter.dropEmptyTags] drops together with an empty tag. */
    private const val SEPARATORS = "_- "

    private fun isFreeText(tag: String) =
        tag == FileNamePlaceholder.PHONE_NUMBER.tag || tag == FileNamePlaceholder.CONTACT_NAME.tag

    /** The facts an app call named by the template leaves empty (#560 D7), dropped with one separator like the free text. */
    private fun isCallFact(tag: String) =
        tag == FileNamePlaceholder.DIRECTION.tag || tag == FileNamePlaceholder.CROSS_COUNTRY.tag

    /** [template] as [compile] reads it, with one capturing group around the first of each tag in [capture]; see [groupOf]. */
    internal class Capturing(val regex: Regex, private val groups: Map<String, Int>) {
        /** The text of [tag]'s group in [match], or null when the tag is absent or its optional part was empty. */
        fun groupOf(match: MatchResult, tag: String): MatchGroup? = groups[tag]?.let { match.groups[it] }
    }

    /**
     * [template] as an anchored pattern: each tag by the shape the formatter writes, everything else literal.
     * With `{date}` in the template, a number or contact tag may be empty, and then the formatter drops one separator beside it (the one before,
     * else the one after; BabApps #464), so that separator is optional together with the text.
     */
    internal fun compile(template: String, factsMayBeEmpty: Boolean = true): Regex =
        compileCapturing(template, emptySet(), factsMayBeEmpty).regex

    /** [compile], with numbered (never named: ICU on older Android) groups around the first of each tag in [capture]. */
    internal fun compileCapturing(template: String, capture: Set<String>, factsMayBeEmpty: Boolean = true): Capturing {
        val literals = mutableListOf<String>()
        val tags = mutableListOf<String>()
        var at = 0
        TAG.findAll(template).forEach { m ->
            literals += template.substring(at, m.range.first)
            tags += m.value
            at = m.range.last + 1
        }
        literals += template.substring(at)
        val groups = mutableMapOf<String, Int>()
        val patterns = tags.map { tag ->
            val plain = patternFor(tag)
            if (tag in capture && tag !in groups) {
                groups[tag] = groups.size + 1 // the groups open in tag order; every other group in the pattern is (?:...)
                "($plain)"
            } else plain
        }.toMutableList()
        // The optional form only with the unique {date} stamp, as the formatter drops only then; without it, a bare
        // day/time stamp would be claimed as ours and aged out by retention (BabApps #464 r2, C1).
        val mayBeEmpty = FileNamePlaceholder.DATE.tag in tags
        for (i in tags.indices) {
            if (!mayBeEmpty || !(isFreeText(tags[i]) || (factsMayBeEmpty && isCallFact(tags[i])))) continue
            val before = literals[i].lastOrNull()?.takeIf { it in SEPARATORS }
            val after = literals[i + 1].firstOrNull()?.takeIf { it in SEPARATORS }
            when {
                before != null -> {
                    literals[i] = literals[i].dropLast(1)
                    patterns[i] = "(?:" + Regex.escape(before.toString()) + patterns[i] + ")?"
                }
                after != null -> {
                    literals[i + 1] = literals[i + 1].drop(1)
                    patterns[i] = "(?:" + patterns[i] + Regex.escape(after.toString()) + ")?"
                }
            }
        }
        val pattern = StringBuilder()
        tags.indices.forEach { pattern.append(Regex.escape(literals[it])).append(patterns[it]) }
        pattern.append(Regex.escape(literals.last()))
        return Capturing(Regex(pattern.toString()), groups)
    }

    private fun patternFor(tag: String): String = when (tag) {
        FileNamePlaceholder.DATE.tag -> FULL_STAMP
        RecordingFileNameFormatter.DATE_COMPACT_TAG -> """\d{14}"""
        FileNameStamp.DAY_TAG -> """\d{8}"""
        FileNameStamp.DAY_DASHED_TAG -> """\d{4}-\d{2}-\d{2}"""
        FileNameStamp.TIME_TAG -> """\d{6}"""
        FileNameStamp.TIME_DASHED_TAG -> """\d{2}-\d{2}-\d{2}"""
        FileNamePlaceholder.DIRECTION.tag -> "(?:in|out)"
        FileNamePlaceholder.CROSS_COUNTRY.tag -> "(?:true|false)"
        // The call's source (#560): Phone, or an app label, which never holds the '_' the list splits on.
        FileNamePlaceholder.SOURCE.tag -> "[^_]+"
        // Free text (a number, a contact name), possibly empty.
        FileNamePlaceholder.PHONE_NUMBER.tag, FileNamePlaceholder.CONTACT_NAME.tag -> ".*"
        // A tag the formatter does not know is written literally, as the formatter leaves it.
        else -> Regex.escape(tag)
    }
}
