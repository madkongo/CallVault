/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

/**
 * Layer 1 of the report's system sections (G12-B, design W3-G12 §3.9, security R2-11): the system lines past diagnoses
 * were read from, as typed fields. Each template is an anchored regex over the (already redacted) message, and the line
 * is REBUILT from its typed groups only: a free-text tail goes through [LineSkeleton], so a name in it keeps none of
 * itself. A message no template matches is the skeleton's.
 *
 * Group types: `int` at most 9 digits (a phone number has more), `ours` our own package or one of its processes,
 * `word` one of a fixed set, `code` Android's own upper-case code names (a signal, a process state). A lower-case group
 * appears only in a line about our own process (an oom-adj code such as `fg` or `cch+75`). No `int` or `hex` group sits on a field that can hold a phone number, an IMEI or an account:
 * no template is written for a telephony, contacts or SMS tag. Every pattern is linear (RegexCostGuardTest) and has no
 * look-behind (RegexLookBehindIcuGuardTest); the rebuilt message goes through the export redactor again.
 */
object SystemLineTemplates {

    /** One template: the tags it applies to, its pattern, and how it rebuilds a match. */
    private class Template(val tags: Set<String>, val pattern: Regex, val rebuild: (MatchResult, (String) -> String) -> String)

    private const val PKG = """com\.baba\.callvault(?::[a-z]{1,16})?"""
    private const val INT = """\d{1,9}"""
    private const val SINT = """-?\d{1,4}"""

    /** ActivityManager's start reasons (ProcessList "Start proc … for <reason>"), a fixed set: never free text. */
    private const val START_REASONS =
        """service|broadcast|activity|top-activity|next-top-activity|pre-top-activity|content provider|backup|restart|added application|on-hold"""

    private val TEMPLATES = listOf(
        // ActivityManager: "Process com.baba.callvault (pid 4242) has died: fg  FGS" (our process's death).
        Template(
            setOf("ActivityManager"),
            Regex("""^Process ($PKG) \(pid ($INT)\) has died: ([a-z]{1,6}(?:\+\d{1,3})?) {1,4}([A-Z]{1,6})$"""),
        ) { m, _ -> "Process ${m.groupValues[1]} (pid ${m.groupValues[2]}) has died: ${m.groupValues[3]} ${m.groupValues[4]}" },
        // ActivityManager: "Killing 4242:com.baba.callvault/u0a234 (adj 900): <reason>".
        Template(
            setOf("ActivityManager"),
            Regex("""^Killing ($INT):($PKG)/(u\d{1,4}a\d{1,5}) \(adj ($SINT)\): (.*)$"""),
        ) { m, tail -> "Killing ${m.groupValues[1]}:${m.groupValues[2]}/${m.groupValues[3]} (adj ${m.groupValues[4]}): ${tail(m.groupValues[5])}" },
        // ActivityManager: "Start proc 4242:com.baba.callvault:drive/u0a234 for service {…}".
        Template(
            setOf("ActivityManager"),
            Regex("""^Start proc ($INT):($PKG)/(u\d{1,4}a\d{1,5}) for ($START_REASONS) (.*)$"""),
        ) { m, _ -> "Start proc ${m.groupValues[1]}:${m.groupValues[2]}/${m.groupValues[3]} for ${m.groupValues[4]}" },
        // AudioPolicyService::releaseInput: "releaseInput releasing active client portId 87" (the release-without-stop path).
        Template(
            setOf("AudioPolicyInterfaceImpl", "AudioPolicyService"),
            Regex("""^([A-Za-z]{1,32}) releasing active client portId ($INT)$"""),
        ) { m, _ -> "${m.groupValues[1]} releasing active client portId ${m.groupValues[2]}" },
        // libc: "Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0 in tid 4250 (CV:Recorder), pid 4242 (com.baba.callvault)".
        Template(
            setOf("libc"),
            Regex("""^Fatal signal ($INT) \((SIG[A-Z]{1,8})\), code ($SINT) \(([A-Z_]{1,24})\)(.*)$"""),
        ) { m, tail -> "Fatal signal ${m.groupValues[1]} (${m.groupValues[2]}), code ${m.groupValues[3]} (${m.groupValues[4]})${tail(m.groupValues[5])}" },
        // tombstoned: "received crash request for pid 4250".
        Template(
            setOf("tombstoned"),
            Regex("""^received crash request for pid ($INT)$"""),
        ) { m, _ -> "received crash request for pid ${m.groupValues[1]}" },
        // adbd: "adbd started", "remote usb connection closed" … are left to the skeleton; the state change has a template.
        Template(
            setOf("adbd"),
            Regex("""^(usb|tcp|wifi|tls)? ?(connection|transport) (closed|opened|offline|online|disconnected|connected|lost|reset|established)$"""),
        ) { m, _ -> listOf(m.groupValues[1], m.groupValues[2], m.groupValues[3]).filter { it.isNotEmpty() }.joinToString(" ") },
    )

    /** The tags that have a template. */
    val TAGS: Set<String> = TEMPLATES.flatMap { it.tags }.toSet()

    /**
     * The rebuilt message of a line of [tag] whose message is [message] (already redacted), or null when no template
     * matches. [tail] turns a free-text tail into its skeleton. The rebuilt text is cleaned again by [clean].
     */
    fun rebuild(tag: String, message: String, tail: (String) -> String, clean: (String) -> String): String? {
        for (t in TEMPLATES) {
            if (tag !in t.tags) continue
            val m = t.pattern.matchEntire(message) ?: continue
            return clean(t.rebuild(m, tail))
        }
        return null
    }
}
