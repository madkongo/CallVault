/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import com.baba.callvault.system.diagnostics.RecorderProcessReport
import com.baba.callvault.system.diagnostics.ReportPackages
import com.baba.callvault.system.phone.KnownConflictingApps
import com.baba.callvault.utils.SaltedKey
import java.util.Locale

/**
 * The texts [Arg]'s factories print (BabApps #484, design W3-G12B2 §1.2), as pure functions, and each kind's OUTPUT
 * grammar ([isValidOutput]), which SafeWire's decode checks again. Every function is closed: a value outside its cap,
 * list or shape prints a placeholder that keeps the kind and, for text, the length (`<big>`, `<mime:12ch>`), never the
 * value.
 */
internal object ArgText {

    const val BIG = "<big>"
    const val OUR_CODE = "com.baba."
    const val ENUM_OTHER = "<enum>"
    const val CLASS_OTHER = "<class>"
    const val LIST_MAX = 32

    // Caps (security R2-M1): they stop the longest numbers (E.164 with a country code, 12-15 digits) but NOT every phone
    // number: `bytes` (1e11) admits 10- and 11-digit values, `epochMs` some 13-digit ones, and `ms`/`count` 8-9 digits. Size
    // cannot tell those from a number (§1.2), so the protection is that call sites never pass a phone-derived value
    // (NumberLaunderGuard, NumericArgNameGuard, review) with the redactor as layer two.
    const val COUNT_MAX = 9_999_999L
    const val SEQ_MAX = 9_999_999L
    const val MS_MAX = 360_000_000L
    const val BYTES_MAX = 100_000_000_000L
    const val SECONDS_MAX = 100_000_000L
    const val PID_MAX = 9_999_999L
    const val STATUS_MAX = 99_999L
    const val DEC_MAX = 1_000_000.0
    const val DEC_PLACES_MAX = 3
    private const val PORT_MAX = 65_535
    private const val ERRNO_MAX = 200

    /** 2020-01-01T00:00Z and 2100-01-01T00:00Z. */
    const val EPOCH_MIN = 1_577_836_800_000L
    const val EPOCH_MAX = 4_102_444_800_000L
    const val TIME_OTHER = "<time>"

    fun capped(v: Long, max: Long): String = if (v in -max..max) v.toString() else BIG

    fun port(n: Int): String = if (n in 0..PORT_MAX) n.toString() else "?"

    fun errno(n: Int): String {
        val name = FailureText.ERRNO.entries.firstOrNull { it.value == n }?.key
        return when {
            name != null -> "errno $n $name"
            n in 1..ERRNO_MAX -> "errno $n"
            else -> "errno ?"
        }
    }

    fun epochMs(v: Long): String = if (v in EPOCH_MIN..EPOCH_MAX) v.toString() else TIME_OTHER

    fun dec(v: Double, places: Int): String {
        if (v.isNaN() || v.isInfinite()) return "?"
        if (v > DEC_MAX || v < -DEC_MAX) return BIG
        return String.format(Locale.ROOT, "%.${places.coerceIn(0, DEC_PLACES_MAX)}f", v)
    }

    fun id(v: Long, salt: String): String = if (salt.isBlank()) "<id>" else "id:" + SaltedKey.render(v.toString(), salt)

    fun key(value: String, salt: String): String = SaltedKey.render(value, salt)

    /** A class's simple name: `[A-Za-z0-9_$]{1,48}`, else `<class>` (security L2). */
    fun simpleClass(simple: String): String = if (SIMPLE_CLASS.matches(simple)) simple else CLASS_OTHER

    private val SIMPLE_CLASS = Regex("[A-Za-z0-9_$]{1,48}")

    fun ssid(text: String?): String =
        if (text.isNullOrBlank() || text == "<unknown ssid>" || text == "\"\"") "(none)" else "[ssid]"

    // ---- packages ----

    /** Ours is fixed here, never a parameter (general H2). */
    val OUR_PACKAGES = setOf("com.baba.callvault", "com.baba.callvault.instrtest")
    private val ALWAYS_PACKAGES = setOf("android", "com.android.shell")

    private val CONFLICTING_PACKAGES: Set<String> by lazy { KnownConflictingApps.entries.map { it.packageName }.toSet() }

    /** The phone profile's app: its name when it is in [KnownConflictingApps] (our fixed table), else [pkg]'s own salted form. */
    fun knownAppOrKey(name: String, salt: String): String = if (name in CONFLICTING_PACKAGES) name else pkg(name, salt)

    fun pkg(name: String, salt: String): String = when {
        name in OUR_PACKAGES || name in ALWAYS_PACKAGES || name in ReportPackages.KNOWN_CALLING_APPS -> name
        salt.isBlank() -> "<pkg>"
        else -> "pkg:" + SaltedKey.render(name, salt)
    }

    // ---- closed lists ----

    val MIMES = setOf(
        "audio/ogg", "audio/opus", "audio/mp4", "audio/mp4a-latm", "audio/m4a", "audio/x-m4a", "audio/mpeg", "audio/mp3",
        "audio/wav", "audio/x-wav", "audio/wave", "audio/aac", "audio/aac-adts", "audio/amr", "audio/amr-wb", "audio/3gpp",
        "audio/flac", "audio/x-flac", "audio/raw", "audio/*", "video/mp4", "video/3gpp", "application/ogg", "application/json",
        "application/octet-stream", "text/plain", "text/markdown", "*/*",
    )

    /** Whisper's language codes the app offers, plus their legacy forms (TranscriptionLanguageChoice) and `auto`. */
    val LANGS = setOf(
        "he", "en", "ar", "zh", "fr", "de", "hu", "it", "pl", "pt", "ru", "es", "vi", "el", "fa", "uk", "ur", "bn", "yue", "tr",
        "hi", "iw", "in", "id", "ji", "yi", "ja", "ko", "nl", "sv", "cs", "ro", "auto",
    )

    /** `init.svc.*` values. */
    val SVC_STATES = setOf("running", "stopped", "restarting", "stopping", "(empty)")

    /** USB gadget functions as `sys.usb.config` and `dumpsys usb` print them. */
    val USB_FUNCTIONS = setOf(
        "none", "adb", "mtp", "ptp", "rndis", "ncm", "midi", "accessory", "audio_source", "uvc", "mass_storage", "hisuite",
        "charging", "diag", "serial_cdev", "rmnet", "dpl", "acm", "conn_gadget", "ffs", "bicr", "gnss", "ecm", "eem", "uac1", "uac2",
        "audio", "rmnet_bam", "rmnet_ipa", "dm", "tethering",
    )

    /** Document and media authorities a URI may name (design S11): our storage, Drive, the platform's own. */
    val URI_AUTHORITIES = setOf(
        "com.android.externalstorage.documents", "com.android.providers.downloads.documents",
        "com.android.providers.media.documents", "media", "com.google.android.apps.docs.storage",
        "com.google.android.apps.docs.storage.legacy", "com.baba.callvault.fileprovider", "com.baba.callvault.documents",
    )

    private fun other(kind: String, text: String) = "<$kind:${text.length.coerceAtMost(LEN_MAX)}ch>"

    private const val LEN_MAX = 99_999

    fun mime(text: String): String = text.lowercase(Locale.ROOT).let { if (it in MIMES) it else other("mime", text) }

    fun lang(text: String): String = text.lowercase(Locale.ROOT).let { if (it in LANGS) it else other("lang", text) }

    fun svcState(text: String): String {
        val t = text.trim().ifEmpty { "(empty)" }
        return if (t in SVC_STATES) t else other("svc", text)
    }

    /**
     * Each comma part is its own closed name or `<other:N>` (N its length), so whether `adb` is present always shows; only a
     * value with more than [USB_PARTS_MAX] parts is withheld whole.
     */
    fun usbFunctions(text: String): String {
        val parts = text.trim().split(',')
        if (parts.size > USB_PARTS_MAX) return other("usbfn", text)
        return parts.joinToString(",") { if (it in USB_FUNCTIONS) it else "<other:${it.length.coerceAtMost(LEN_MAX)}>" }
    }

    // ---- the phone's own identity (BabApps #484 SJ1 round 1b) ----

    private const val BUILD_MAX = 40
    private const val DIGEST_BYTES = 32
    private const val DIGEST_HEX = 10
    private val BUILD_FORM = Regex("[A-Za-z0-9 :_+?-]{1,40}")
    private val DIGEST_FORM = Regex("[0-9a-f]{5}:[0-9a-f]{5}")
    private val BUILD_FIELDS = setOf("MODEL", "ID", "DISPLAY", "MANUFACTURER")

    /**
     * One of the phone's own `Build` fields, read by reflection so this package keeps no Android import (ApiPurityTest). The name is one of
     * four constants of ours; anything else, or a JVM without the class, gives null (printed `?`).
     */
    fun buildField(name: String): String? = runCatching {
        if (name !in BUILD_FIELDS) null else Class.forName("android.os." + "Build").getField(name).get(null) as? String
    }.getOrNull()

    /**
     * A `Build` field: dots to colons, anything outside `[A-Za-z0-9 :_+-]` to `?`, 40 characters at most, `?` for null or empty. The report
     * redactor reads 7 or more digits as a phone number, also across `-`, `_`, space and `.`; so a separator between two digits becomes `:`
     * (no number rule joins across it) and a run of 7+ digits is cut into groups of 4 joined by `:` (`20230815` is `2023:0815`).
     */
    fun buildText(raw: String?): String {
        val kept = raw.orEmpty().trim().replace('.', ':').map { if (it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in " :_+-") it else '?' }
        val out = StringBuilder()
        for ((i, c) in kept.withIndex()) {
            val digitBefore = i > 0 && kept[i - 1] in '0'..'9'
            val digitAfter = i + 1 < kept.size && kept[i + 1] in '0'..'9'
            when {
                c in " _-+" && digitBefore && digitAfter -> out.append(':')
                else -> out.append(c)
            }
        }
        return groupLongRuns(out.toString()).take(BUILD_MAX).ifEmpty { "?" }
    }

    private const val DIGIT_RUN_LIMIT = 7
    private const val DIGIT_GROUP = 4

    /** Every run of [DIGIT_RUN_LIMIT] or more digits, cut into groups of [DIGIT_GROUP] joined by `:`. */
    private fun groupLongRuns(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            if (text[i] !in '0'..'9') {
                out.append(text[i++])
                continue
            }
            var j = i
            while (j < text.length && text[j] in '0'..'9') j++
            val run = text.substring(i, j)
            out.append(if (run.length >= DIGIT_RUN_LIMIT) run.chunked(DIGIT_GROUP).joinToString(":") else run)
            i = j
        }
        return out.toString()
    }

    private val VERSION_FORM = Regex("[A-Za-z0-9.+_-]{1,40}")

    /** Our version name: `[A-Za-z0-9.+_-]`, 40 characters at most, `?` for null or empty. */
    fun versionText(raw: String?): String = raw.orEmpty().trim().map { if (it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in ".+_-") it else '?' }
        .joinToString("").take(BUILD_MAX).ifEmpty { "?" }

    /**
     * 10 lower-case hex of a SHA-256's first 5 bytes as `12345:67890`, `?` unless the input is exactly 32 bytes. The colon is on purpose: ten
     * decimal digits in a row are a phone number to the report redactor (found by the round 1b journal test), and no number rule joins across `:`.
     */
    fun digestHex(bytes: ByteArray): String =
        if (bytes.size != DIGEST_BYTES) "?" else bytes.take(DIGEST_HEX / 2).joinToString("") { "%02x".format(it) }.let { it.take(DIGEST_HEX / 2) + ":" + it.drop(DIGEST_HEX / 2) }

    private const val USB_PARTS_MAX = 16
    private val USB_OTHER = Regex("<other:\\d{1,5}>")

    /** `content://<authority>` for a known authority, `<uri:file>` for a file URI, else `<uri:Nch>`; never a path. */
    fun uri(text: String): String {
        val t = text.trim()
        if (t.startsWith("file:")) return "<uri:file>"
        if (!t.startsWith(CONTENT)) return other("uri", text)
        val authority = t.substring(CONTENT.length).substringBefore('/').substringBefore('?').substringBefore('#')
        return if (authority in URI_AUTHORITIES) "$CONTENT$authority" else other("uri", text)
    }

    private const val CONTENT = "content://"

    // ---- processes and threads ----

    /** RecorderProcessReport's shown name, accepted only when it is in this closed grammar; else `[other]`. */
    fun process(args: String, user: String?): String {
        val shown = runCatching { RecorderProcessReport.shownName(args, user) }.getOrDefault(PROC_OTHER)
        return if (isProcess(shown)) shown else PROC_OTHER
    }

    private const val PROC_OTHER = "[other]"

    private val PROC_BASES = setOf(
        "app_process", "app_process64", "adbd", "shizuku_server", "sh", "logcat", "dumpsys", "system_server",
        "com.baba.callvault", "com.baba.callvault:recorder", "com.baba.callvault:drive",
        "com.baba.callvault.instrtest", "com.baba.callvault.instrtest:recorder", "com.baba.callvault.instrtest:drive",
    )

    private val PROC_SUFFIXES = setOf(
        "", " (CallVault's recorder)", " (not CallVault's)", " (started from a path, not CallVault's)", " (CallVault's recorder's scrcpy capture, by its arguments)",
        " (likely CallVault's: an audio-only scrcpy while CallVault's recorder is not running)",
    )

    private fun isProcess(t: String): Boolean = t == PROC_OTHER || PROC_BASES.any { b -> t.startsWith(b) && t.substring(b.length) in PROC_SUFFIXES }

    private val THREAD_SHAPES = listOf(
        Regex("main"), Regex("DefaultDispatcher-worker-\\d{1,4}"),
        Regex("Binder:\\d{1,7}_[0-9A-F]{1,4}"), Regex("pool-\\d{1,4}-thread-\\d{1,4}"),
    )

    fun threadName(name: String): String = when {
        isThreadName(name) -> name
        // A bounded call's worker is named `<our name>:<slot>` (BoundedCall); the slot holds ids and is never said, the stem still is (security r1 L2).
        name.contains(':') && ThreadNames.isOurs(name.substringBefore(':')) -> name.substringBefore(':')
        else -> "<thread>"
    }

    /** The closed thread-name list (security L2): fixed shapes, plus our own `cv-` names from [ThreadNames]. */
    private fun isThreadName(t: String): Boolean = THREAD_SHAPES.any { it.matches(t) } || ThreadNames.isOurs(t)

    /** An enum's printed text: its [LogKeyed.logKey] when it has the closed key shape, else its name. */
    fun codeText(e: Enum<*>): String = (e as? LogKeyed)?.logKey?.takeIf { LOG_KEY.matches(it) } ?: e.name

    private val LOG_KEY = Regex("[a-z0-9][a-z0-9_.:-]{0,39}")

    private val COUNTRIES: Set<String> = Locale.getISOCountries().toSet()
    private val REGION_SOURCES = setOf("sim", "network", "locale", "none", "stale")
    private val REGION_FORM = Regex("([A-Z]{2})(?:\\(([a-z]{3,7})\\))?")

    fun region(label: String): String = if (isRegion(label)) label else other("region", label)

    private fun isRegion(t: String): Boolean {
        if (t == "none") return true
        val m = REGION_FORM.matchEntire(t) ?: return false
        val source = m.groupValues[2]
        return m.groupValues[1] in COUNTRIES && (source.isEmpty() || source in REGION_SOURCES)
    }

    private val OUR_PROCESS = Regex("com\\.baba\\.callvault(?:\\.instrtest)?(?::[a-z_]{1,20})?")

    fun ourProcess(name: String): String = if (OUR_PROCESS.matches(name)) name else "<proc>"

    private val APK = Regex("/data/app/(?:~~[A-Za-z0-9_=-]{1,64}/)?com\\.baba\\.callvault(?:\\.instrtest)?-[A-Za-z0-9_=-]{1,64}/base\\.apk")

    fun apkPath(path: String): String = if (APK.matches(path)) path else "<apk>"

    // ---- output grammars (what decode accepts) ----

    private val SIGNED = Regex("-?\\d{1,12}")
    private val KEY_FORM = Regex("k:[0-9a-f]{16}")
    private val DEC_FORM = Regex("-?\\d{1,7}(?:\\.\\d{1,3})?")
    private val ERRNO_FORM = Regex("errno (?:\\?|(\\d{1,3})(?: (E[A-Z]{2,14}))?)")
    private val PORT_FORM = Regex("\\d{1,5}")
    private val EPOCH_FORM = Regex("\\d{13}")
    private val OTHER_FORM = Regex("<(mime|lang|svc|usbfn|uri|region):\\d{1,5}ch>")

    private fun numberIn(text: String, max: Long): Boolean =
        text == BIG || (SIGNED.matches(text) && text.toLong().let { it in -max..max })

    private fun otherOf(kind: String, text: String) = OTHER_FORM.matchEntire(text)?.groupValues?.get(1) == kind

    /** Whether [text] is something [kind]'s factory can print. LINE, LIST, CODE, CLASS, FAIL, SKEL and SYSLINE are decoded elsewhere. */
    fun isValidOutput(kind: ArgKind, text: String): Boolean = when (kind) {
        ArgKind.COUNT -> numberIn(text, COUNT_MAX)
        ArgKind.SEQ -> numberIn(text, SEQ_MAX)
        ArgKind.MS -> numberIn(text, MS_MAX)
        ArgKind.BYTES -> numberIn(text, BYTES_MAX)
        ArgKind.SECONDS -> numberIn(text, SECONDS_MAX)
        ArgKind.PID, ArgKind.UID -> numberIn(text, PID_MAX)
        ArgKind.STATUS -> numberIn(text, STATUS_MAX)
        ArgKind.PORT -> text == "?" || (PORT_FORM.matches(text) && text.toInt() <= PORT_MAX)
        ArgKind.ERRNO -> ERRNO_FORM.matchEntire(text)?.let { m ->
            val n = m.groupValues[1]
            val name = m.groupValues[2]
            n.isEmpty() || (name.isEmpty() && n.toInt() in 1..ERRNO_MAX && FailureText.ERRNO.values.none { it == n.toInt() }) ||
                FailureText.ERRNO[name] == n.toIntOrNull()
        } == true
        ArgKind.EPOCH -> text == TIME_OTHER || (EPOCH_FORM.matches(text) && text.toLong() in EPOCH_MIN..EPOCH_MAX)
        ArgKind.DEC -> text == BIG || text == "?" || (DEC_FORM.matches(text) && text.toDouble().let { it in -DEC_MAX..DEC_MAX })
        ArgKind.ID -> text == "<id>" || (text.startsWith("id:") && isSaltedKey(text.removePrefix("id:")))
        ArgKind.FLAG -> text == "true" || text == "false"
        ArgKind.REC -> RecordingName.isOutput(text)
        ArgKind.HOST -> text in HostClass.OUTPUTS
        ArgKind.SSID -> text == "[ssid]" || text == "(none)"
        ArgKind.KEY -> text == SaltedKey.NO_SALT || isSaltedKey(text)
        ArgKind.KNOWNAPP -> text in CONFLICTING_PACKAGES || isValidOutput(ArgKind.PKG, text)
        ArgKind.PKG -> text in OUR_PACKAGES || text in ALWAYS_PACKAGES || text in ReportPackages.KNOWN_CALLING_APPS || text == "<pkg>" ||
            (text.startsWith("pkg:") && isSaltedKey(text.removePrefix("pkg:")))
        ArgKind.MIME -> text in MIMES || otherOf("mime", text)
        ArgKind.LANG -> text in LANGS || otherOf("lang", text)
        ArgKind.SVC -> text in SVC_STATES || otherOf("svc", text)
        ArgKind.USBFN -> text.split(',').let { p -> p.size <= USB_PARTS_MAX && p.all { it in USB_FUNCTIONS || USB_OTHER.matches(it) } } || otherOf("usbfn", text)
        ArgKind.DEVICE, ArgKind.ROM -> BUILD_FORM.matches(text)
        ArgKind.APPVER -> text == "?" || VERSION_FORM.matches(text)
        ArgKind.DIGEST -> text == "?" || DIGEST_FORM.matches(text)
        ArgKind.URI -> text == "<uri:file>" || otherOf("uri", text) ||
            (text.startsWith(CONTENT) && text.removePrefix(CONTENT) in URI_AUTHORITIES)
        ArgKind.PROC -> isProcess(text)
        ArgKind.THREAD -> text == "<thread>" || isThreadName(text)
        ArgKind.REGION -> isRegion(text) || otherOf("region", text)
        ArgKind.OURPROC -> text == "<proc>" || OUR_PROCESS.matches(text)
        ArgKind.APK -> text == "<apk>" || APK.matches(text)
        ArgKind.CODE, ArgKind.CLASS, ArgKind.FAIL, ArgKind.SKEL, ArgKind.SYSLINE, ArgKind.LINE, ArgKind.LIST -> false
    }

    /** SaltedKey's form: `k:` and 16 lower-case hex with at least one letter. */
    private fun isSaltedKey(t: String): Boolean = KEY_FORM.matches(t) && t.drop(2).any { it in 'a'..'f' }
}
