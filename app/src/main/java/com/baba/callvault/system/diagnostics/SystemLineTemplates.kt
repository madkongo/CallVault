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
        // DEBUG (debuggerd's tombstone in logcat, the only record of a shell/root recorder's native crash):
        // "      #00 pc 000000000004e8f0  /apex/com.android.runtime/lib64/bionic/libc.so (abort+164) (BuildId: <40 hex>)".
        // Round 3 (review G R2-M1): debuggerd demangles (`android::AudioRecord::start(…)+120`, templates, `(anonymous
        // namespace)`) and prints ` (offset 0x…)` for a library mapped from an APK; the tail is parsed by hand (linear).
        Template(setOf("DEBUG"), Regex("""^ {0,8}#(\d{2,3}) pc ([0-9a-f]{1,16}) {1,4}(/[^ ]+)((?: .*)?)$""")) { m, _ ->
            frameLine(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
        },
        // DEBUG: "Cmdline: com.baba.callvault" / "Cmdline: app_process / com.baba.callvault.server.RecorderServer …".
        Template(setOf("DEBUG"), Regex("""^Cmdline: (.*)$""")) { m, _ -> "Cmdline: ${RecorderProcessReport.shownName(m.groupValues[1])}" },
        // DEBUG: "pid: 4242, tid: 4250, name: CV:Recorder  >>> com.baba.callvault <<<".
        Template(setOf("DEBUG"), Regex("""^pid: ($INT), tid: ($INT), name: ([^ ]{1,64}) {1,4}>>> (\S+) <<<$""")) { m, tail ->
            "pid: ${m.groupValues[1]}, tid: ${m.groupValues[2]}, name: ${tail(m.groupValues[3].trim())}  >>> ${shownPackage(m.groupValues[4])} <<<"
        },
        // DEBUG: "signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0000000000000000".
        Template(setOf("DEBUG"), Regex("""^signal ($INT) \((SIG[A-Z]{1,8})\), code ($SINT) \(([A-Z_]{1,24})\), fault addr (0x[0-9a-f]{1,16}|--------)(.*)$""")) { m, tail ->
            val addr = m.groupValues[5].let { if (it.startsWith("0x")) "0x" + it.drop(2).trimStart('0').ifEmpty { "0" } else it }
            "signal ${m.groupValues[1]} (${m.groupValues[2]}), code ${m.groupValues[3]} (${m.groupValues[4]}), fault addr $addr" + tail(m.groupValues[6])
        },
        // DEBUG: "Build fingerprint: '…'" and "Revision: '0'" and "ABI: 'arm64'": system-defined values.
        Template(setOf("DEBUG"), Regex("""^(Build fingerprint|Revision|ABI): '([A-Za-z0-9._:-]{1,64}(?:/[A-Za-z0-9._:-]{1,64}){0,8})'$""")) { m, _ -> "${m.groupValues[1]}: '${m.groupValues[2]}'" },
        // SELinux denials, from the kernel (no AOSP literal can admit their words): as `avc` / `auditd` / `SELinux`, or
        // under the denied process's own tag (`app_process: type=1400 audit(…): avc: denied …`).
        Template(
            setOf("avc", "auditd", "SELinux", "app_process"),
            Regex("""^(?:type=1400 audit\(\d{1,12}\.\d{1,3}:\d{1,10}\): )?avc: {1,2}(denied|granted) \{ ([a-z_ ]{1,64}) \} for (.*)$"""),
        ) { m, tail -> "avc: ${m.groupValues[1]} { ${m.groupValues[2].trim()} } for " + avcFields(m.groupValues[3], tail) },
    )

    /** Our package, Android's and the known calling apps as themselves; any other package is `<pkg>`. */
    private fun shownPackage(p: String): String = if (ReportPackages.isKept(p, OUR_PACKAGE)) p else LineSkeleton.PKG

    private const val OUR_PACKAGE = com.baba.callvault.BuildConfig.APPLICATION_ID

    /**
     * One backtrace frame. A system library (`/apex`, `/system`, `/vendor`, `/product`, `/system_ext`, `/odm`) keeps its
     * path and symbol; a library of ours keeps its base name (the part after `!` for an APK-mapped one) and symbol; any
     * other library (another app's) is `[path]` with its symbol dropped. The symbol is printable ASCII only.
     */
    private fun frameLine(n: String, pc: String, path: String, tailRaw: String): String {
        var tail = tailRaw
        val buildId = Regex(""" \(BuildId: ([0-9a-f]{40})\)$""").find(tail)?.let { tail = tail.removeRange(it.range); it.groupValues[1] }
        var offset: String? = null
        if (tail.startsWith(" (offset 0x")) {
            val end = tail.indexOf(')')
            if (end > 0) {
                offset = tail.substring(" (offset ".length, end).takeIf { o -> o.length <= 18 && o.drop(2).all { it in '0'..'9' || it in 'a'..'f' } }
                tail = tail.substring(end + 1)
            }
        }
        var symbol: String? = null
        if (tail.startsWith(" (") && tail.endsWith(")")) {
            val inner = tail.substring(2, tail.length - 1)
            val plus = inner.lastIndexOf('+')
            if (plus > 0 && inner.substring(plus + 1).let { o -> o.isNotEmpty() && o.length <= 9 && o.all { it in '0'..'9' } }) {
                symbol = inner.takeIf { it.length <= MAX_SYMBOL && it.all { c -> c in ' '..'~' } }
            }
        }
        val where = tombstonePath(path)
        val keepSymbol = where != "[path]"
        return "      #$n pc ${pc.trimStart('0').ifEmpty { "0" }}  $where" +
            (offset?.let { " (offset $it)" } ?: "") +
            (if (keepSymbol && symbol != null) " ($symbol)" else "") +
            (if (keepSymbol && buildId != null) " (BuildId: $buildId)" else "")
    }

    private const val MAX_SYMBOL = 400

    /**
     * A frame's file: a system path as it is; a path in our own app folder by its base name (after `!` when the library is
     * mapped from an APK); any other path (another app's library) is `[path]`.
     */
    private fun tombstonePath(path: String): String = when {
        SYSTEM_PATH.any { path.startsWith(it) } -> path
        // Our own folder exactly (round 4, R3-L4): `…/com.baba.callvault-1/…` or `…/com.baba.callvault/…`, never a look-alike.
        path.contains("/$OUR_PACKAGE-") || path.contains("/$OUR_PACKAGE/") -> path.substringAfterLast('!').substringAfterLast('/')
        else -> "[path]"
    }

    private val SYSTEM_PATH = listOf("/apex/", "/system/", "/vendor/", "/product/", "/system_ext/", "/odm/")

    /** The typed fields of a denial (`pid`, `scontext`, `tcontext`, `tclass`, `permissive`); every other field is a skeleton. */
    private fun avcFields(fields: String, tail: (String) -> String): String {
        val kept = ArrayList<String>()
        val rest = ArrayList<String>()
        for (f in fields.split(' ').filter { it.isNotEmpty() }) {
            val key = f.substringBefore('=', "")
            val value = f.substringAfter('=', "")
            val ok = when (key) {
                "pid" -> value.length in 1..9 && value.all { it in '0'..'9' }
                "scontext", "tcontext" -> SELINUX_LABEL.matches(value)
                "tclass" -> value.length in 1..32 && value.all { it in 'a'..'z' || it == '_' }
                "permissive" -> value == "0" || value == "1"
                else -> false
            }
            if (ok) kept += f else rest += f
        }
        return (kept + listOfNotNull(rest.takeIf { it.isNotEmpty() }?.let { tail(it.joinToString(" ")) })).joinToString(" ")
    }

    /** `u:r:shell:s0`, `u:object_r:system_data_file:s0`, `u:r:untrusted_app:s0:c512,c768`: an SELinux label. */
    private val SELINUX_LABEL = Regex("""u:(?:object_)?r:[a-z0-9_]{1,64}:s0(?::c\d{1,4}(?:,c\d{1,4}){0,8})?""")

    /** The tags that have a template. */
    val TAGS: Set<String> = TEMPLATES.flatMap { it.tags }.toSet()

    /**
     * The rebuilt message of a line of [tag] whose message is [message], or null when no template matches. [tail] turns
     * a free-text tail into its skeleton (redacting it first). The rebuilt text is cleaned by [clean]: the typed fields
     * are matched on the RAW message (the redactor would turn a 16-hex pc into `[id]` before a template could read it)
     * and only typed fields are rebuilt, so the redactor runs as the second layer (design §3.9).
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
