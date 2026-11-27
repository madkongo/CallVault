/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import androidx.annotation.VisibleForTesting
import com.baba.callvault.integrations.adb.TraceText

/**
 * The one redactor every log line goes through before it is written or exported (design W3-G12 §3.8, BabApps #442):
 * the always-on writers (through AlwaysOnRedactor), AppLogger's own writes, and the export pass that re-cleans files
 * written before this version. Each line of the text is cleaned on its own:
 *
 * 0. a raw cap of [RedactionNormaliser.RAW_CAP_CHARS] characters, before anything can expand the text;
 * 1. private-use characters stripped, NFKC, then the category pass ([RedactionNormaliser]): the normalised text is what is
 *    matched and written;
 * 2. a cut at [LINE_CAP_CHARS] on a token boundary;
 * 3. our own values protected as spans ([RedactionSpans]);
 * 4. the new hand-loop rules (phone URIs, paths, mDNS serials, host names, MAC, long hex and digit runs, short numbers
 *    after a phone word), then the existing [LogRedaction] rules (numbers, names, e-mail, API keys) and LAN addresses;
 * 5. linear by construction: no new rule is a regex (RegexCostGuardTest holds the old ones);
 * 6. FAIL CLOSED: any throw in any step withholds the line, `[line withheld: redactor error <Class>] keys=<k1,…>`, with
 *    only the keys of [KnownLogKeys] and `<key>` for any other. Raw text is never passed.
 *
 * `clean(clean(x)) == clean(x)`: the export re-cleans the always-on files, so a second pass must change nothing.
 */
object Redaction {

    /**
     * Where the line goes. [ALWAYS_ON] has no salt (the recorder process has none), so a contact name is removed, not
     * pseudonymised, and every content:// or file:// address is cut; [EXPORT] uses the app's salt.
     */
    enum class Target { ALWAYS_ON, EXPORT }

    /** The longest line written, suffix included. */
    const val LINE_CAP_CHARS = 2 * 1024

    /** What a cut line ends with. ASCII, so NFKC on a second pass leaves it alone. */
    const val CUT_SUFFIX = "...(cut)"


    /**
     * Test hook: called with each stage's name and text; a throw from it is a redactor fault. Null in production.
     * Internal, so only this module's tests (JVM and androidTest) can set it.
     */
    @VisibleForTesting
    @Volatile
    internal var faultHook: ((stage: String, line: String) -> Unit)? = null

    /** Cleans [text] for [target]. [salt] is the app's per-install salt for [Target.EXPORT]. */
    fun clean(text: String, target: Target, salt: String? = null, namesAroundDate: Boolean = false): String {
        val effectiveSalt = if (target == Target.ALWAYS_ON) null else salt
        return if (text.indexOf('\n') < 0) {
            cleanLineClosed(text, target, effectiveSalt, namesAroundDate)
        } else {
            text.split('\n').joinToString("\n") { cleanLineClosed(it, target, effectiveSalt, namesAroundDate) }
        }
    }

    private fun cleanLineClosed(line: String, target: Target, salt: String?, namesAroundDate: Boolean): String {
        val capped = RedactionNormaliser.rawCap(line)
        stage("raw", capped)
        val normalised = RedactionNormaliser.capAtToken(RedactionNormaliser.normalise(capped), LINE_CAP_CHARS, CUT_SUFFIX)
        stage("normalised", normalised)
        val out = matchStage(normalised, target, salt, namesAroundDate)
        return RedactionNormaliser.capAtToken(out, LINE_CAP_CHARS, CUT_SUFFIX).also { stage("done", it) }
    }

    /**
     * Steps 3-4 on an already normalised line, with no cap: the cost tests call it directly with 8 KB inputs, to show
     * the rules are linear past the cap. Not a public entry point: it does not fail closed and does not normalise.
     */
    @VisibleForTesting
    internal fun matchStage(normalised: String, target: Target, salt: String? = null, namesAroundDate: Boolean = false): String {
        val spans = RedactionSpans()
        var t = spans.protect(normalised)
        stage("protected", t)
        t = newRules(t, target)
        stage("rules", t)
        t = spans.restoreContactTokens(t)
        t = TraceText.scrubHosts(LogRedaction.redact(t, salt, namesAroundDate))
        stage("existing", t)
        return spans.restoreAll(t)
    }

    private val URI = Regex("""(?:content|file)://[^\s"'<>)\]]+""")

    private fun newRules(text: String, target: Target): String {
        var t = text
        t = RedactionDigits.unprotectedStamps(t)
        t = RedactionDigits.phoneUris(t)
        t = RedactionPaths.paths(t)
        if (target == Target.ALWAYS_ON && t.contains("://")) t = URI.replace(t, RedactionDigits.URI_PLACEHOLDER)
        t = RedactionHosts.mdnsSerials(t)
        t = RedactionHosts.hostValuesByKey(t)
        t = RedactionHosts.hostNames(t)
        t = RedactionHosts.macs(t)
        t = RedactionDigits.longHexRuns(t)
        t = RedactionDigits.longDigitRuns(t)
        t = RedactionDigits.shortNumbersAfterPhoneWords(t)
        return t
    }

    private fun stage(name: String, text: String) {
        faultHook?.invoke(name, text)
    }
}
