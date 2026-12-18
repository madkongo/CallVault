/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import androidx.annotation.VisibleForTesting
import com.baba.callvault.utils.KnownLogKeys
import com.baba.callvault.utils.safelog.templates.LogTemplate
import com.baba.callvault.utils.safelog.templates.TemplateRegistry
import com.baba.callvault.utils.safelog.templates.WriterLines
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass

/**
 * One always-on log line (BabApps #484, design W3-G12B2 §1.1): a [LogTemplate] (fixed text, made only by an area enum)
 * and the [Arg]s that fill its `{}` placeholders. The constructor is private, so [of] is the only way to make one, and
 * an [Arg] can only come from its own factories. So a private value cannot reach an always-on line: the unsafe form
 * does not compile. Final, not a data class, not Serializable; immutable once made.
 */
class SafeLine private constructor(val template: LogTemplate, private val args: List<Arg>) {

    private val renderedText = lazy(LazyThreadSafetyMode.PUBLICATION) {
        TemplateText.render(template.text, args.map { it.render() })
    }
    private val rendered: String get() = renderedText.value

    /** Whether the text has been built yet: a line posted to the writer is built there, not on the caller's thread (design §3.1). */
    internal val isRendered: Boolean get() = renderedText.isInitialized()

    /**
     * One pass over the template's text: each `{}` takes the next argument's text verbatim (never scanned again, so an
     * argument holding `{}` stays text). A placeholder with no argument left prints `{?}`; spare arguments print ` [+n]`.
     */
    fun render(): String = rendered

    override fun toString(): String = rendered

    /** The arguments, for SafeWire's encoder only. */
    internal fun argsForWire(): List<Arg> = args

    companion object {
        /** The only way to make a line. The arguments are copied, so a later change to the caller's array cannot reach it. */
        fun of(template: LogTemplate, vararg args: Arg): SafeLine = SafeLine(template, args.toList())

        internal fun ofList(template: LogTemplate, args: List<Arg>): SafeLine = SafeLine(template, args.toList())
    }
}

/** How a template's `{}` placeholders are filled; pure, so its edge cases are tested on their own. */
internal object TemplateText {
    const val PLACEHOLDER = "{}"
    const val MISSING = "{?}"

    fun placeholders(text: String): Int {
        var n = 0
        var i = text.indexOf(PLACEHOLDER)
        while (i >= 0) { n++; i = text.indexOf(PLACEHOLDER, i + PLACEHOLDER.length) }
        return n
    }

    fun render(text: String, args: List<String>): String {
        val out = StringBuilder(text.length + args.sumOf { it.length })
        var next = 0
        var i = 0
        while (i < text.length) {
            if (text.startsWith(PLACEHOLDER, i)) {
                out.append(if (next < args.size) args[next] else MISSING)
                next++
                i += PLACEHOLDER.length
            } else {
                out.append(text[i])
                i++
            }
        }
        val spare = args.size - next
        if (spare > 0) out.append(" [+").append(spare).append(']')
        return out.toString()
    }
}

/** The kinds of argument; the wire carries the name. */
enum class ArgKind {
    COUNT, SEQ, MS, BYTES, SECONDS, PID, UID, PORT, ERRNO, STATUS, EPOCH, DEC, ID, FLAG, CODE, CLASS, FAIL, REC, HOST, SSID,
    KEY, PKG, MIME, LANG, SVC, USBFN, URI, PROC, THREAD, OURPROC, APK, REGION, SKEL, SYSLINE, LINE, LIST, DEVICE, ROM, DIGEST, APPVER, KNOWNAPP,
}

/** The separators a list may use: a fixed set, never caller text. */
enum class ListSep(val text: String) {
    COMMA(", "), BAR(" | "), SEMICOLON("; "), SPACE(" "),

    /** `a,b`: today's `joinToString(",")` (review L1), so a moved site keeps its bytes. */
    COMMA_TIGHT(","),
    SEMICOLON_TIGHT(";"),
    MIDDOT(" · "),

    /** One item per line: a recorder answer that spans lines (the capture health), logged as it was written. */
    NEWLINE("\n"),
}

/**
 * An enum of ours that prints a log key instead of its Kotlin name (review L1-L2, F0a r2): `Trigger.APP_START` with
 * `logKey = "app-start"` prints `app-start`, so a moved line keeps today's bytes. The key must be a short lower-case
 * token (`[a-z0-9][a-z0-9_.:-]{0,39}`), else the constant's name prints. Read only from enums under `com.baba.`.
 */
interface LogKeyed {
    val logKey: String
}

/**
 * One argument of a [SafeLine] (design §1.2). The constructor is private and every factory sits in the companion, so
 * calls read `Arg.count(n)`. Each factory takes a typed value, or a String it checks INSIDE against closed lists or a
 * closed grammar ([ArgText]); none takes a caller's lambda, word set or "ours" value. The text is computed when the
 * factory runs, on the caller's thread, so a value that changes later cannot change the line. Final, not data, not
 * Serializable.
 */
class Arg private constructor(
    internal val kind: ArgKind,
    private val text: String,
    /** What the wire carries when it differs from [text] (an enum's or a class's full name, a failure's facts). */
    internal val wire: String = text,
    internal val nested: SafeLine? = null,
    internal val items: List<Arg> = emptyList(),
    internal val sep: ListSep? = null,
    /** A nested line's text, built when first read (so a line posted to the writer is built there, not by the caller). */
    private val lazyText: Lazy<String>? = null,
) {
    fun render(): String = lazyText?.value ?: text

    override fun toString(): String = render()

    companion object {
        fun count(n: Int): Arg = Arg(ArgKind.COUNT, ArgText.capped(n.toLong(), ArgText.COUNT_MAX))
        fun seq(n: Int): Arg = Arg(ArgKind.SEQ, ArgText.capped(n.toLong(), ArgText.SEQ_MAX))
        fun seq(n: Long): Arg = Arg(ArgKind.SEQ, ArgText.capped(n, ArgText.SEQ_MAX))
        fun ms(v: Long): Arg = Arg(ArgKind.MS, ArgText.capped(v, ArgText.MS_MAX))
        fun bytes(v: Long): Arg = Arg(ArgKind.BYTES, ArgText.capped(v, ArgText.BYTES_MAX))
        fun seconds(v: Long): Arg = Arg(ArgKind.SECONDS, ArgText.capped(v, ArgText.SECONDS_MAX))
        fun pid(n: Int): Arg = Arg(ArgKind.PID, ArgText.capped(n.toLong(), ArgText.PID_MAX))
        fun uid(n: Int): Arg = Arg(ArgKind.UID, ArgText.capped(n.toLong(), ArgText.PID_MAX))
        fun port(n: Int): Arg = Arg(ArgKind.PORT, ArgText.port(n))
        fun errno(n: Int): Arg = Arg(ArgKind.ERRNO, ArgText.errno(n))
        fun status(n: Int): Arg = Arg(ArgKind.STATUS, ArgText.capped(n.toLong(), ArgText.STATUS_MAX))
        fun epochMs(v: Long): Arg = Arg(ArgKind.EPOCH, ArgText.epochMs(v))
        fun dec(v: Double, places: Int): Arg = Arg(ArgKind.DEC, ArgText.dec(v, places))
        fun id(v: Long): Arg = Arg(ArgKind.ID, ArgText.id(v, LogSalt.current()))
        fun flag(b: Boolean): Arg = Arg(ArgKind.FLAG, b.toString())

        fun code(e: Enum<*>): Arg {
            // A constant with a body is an anonymous subclass; its enum is the superclass.
            val cls = e.javaClass.let { if (it.isEnum) it else it.superclass ?: it }
            val ours = cls.name.startsWith(ArgText.OUR_CODE)
            return Arg(ArgKind.CODE, if (ours) ArgText.codeText(e) else ArgText.ENUM_OTHER, wire = if (ours) "${cls.name}.${e.name}" else ArgText.ENUM_OTHER)
        }

        fun cls(t: Throwable): Arg = ofClass(t.javaClass)
        fun cls(k: KClass<*>): Arg = ofClass(k.java)

        /** A class of newer Android known by its exact name (see [NamedFailureClass]): prints the simple name, wire carries the full name. */
        fun cls(n: NamedFailureClass): Arg = Arg(ArgKind.CLASS, n.simpleName, wire = n.fullName)

        private fun ofClass(c: Class<*>): Arg {
            val simple = ArgText.simpleClass(c.simpleName)
            return Arg(ArgKind.CLASS, simple, wire = if (simple == ArgText.CLASS_OTHER) ArgText.CLASS_OTHER else c.name)
        }

        fun failure(t: Throwable): Arg {
            val facts = FailureText.facts(t)
            return Arg(ArgKind.FAIL, FailureText.render(facts), wire = FailureText.wire(facts))
        }

        fun recording(name: String): Arg = Arg(ArgKind.REC, RecordingName.safeName(name))

        fun recording(name: String, stampOnly: Boolean): Arg {
            if (!stampOnly) return recording(name)
            val stamp = RecordingName.safeName(name).substringBefore(' ')
            return if (stamp.startsWith("stamp=")) Arg(ArgKind.REC, stamp)
            else line(SafeLine.of(com.baba.callvault.utils.safelog.templates.CallEndLines.SPEAKER_NO_STAMP))
        }
        fun host(text: String): Arg = Arg(ArgKind.HOST, HostClass.of(text))
        fun ssid(text: String?): Arg = Arg(ArgKind.SSID, ArgText.ssid(text))
        fun key(value: String): Arg = Arg(ArgKind.KEY, ArgText.key(value, LogSalt.current()))
        fun pkg(name: String): Arg = Arg(ArgKind.PKG, ArgText.pkg(name, LogSalt.current()))
        /** The phone profile's conflicting app: its name from [com.baba.callvault.system.phone.KnownConflictingApps] (our fixed table), else the salted key [pkg] gives. Only PhoneProfile calls it. */
        fun knownAppOrKey(name: String): Arg = Arg(ArgKind.KNOWNAPP, ArgText.knownAppOrKey(name, LogSalt.current()))
        fun mime(text: String): Arg = Arg(ArgKind.MIME, ArgText.mime(text))
        fun lang(text: String): Arg = Arg(ArgKind.LANG, ArgText.lang(text))
        fun svcState(text: String): Arg = Arg(ArgKind.SVC, ArgText.svcState(text))
        /**
         * This phone's `Build.MODEL`, read here: the factory takes no text, so no caller can hand it any. Cut to safe characters and 40 of them.
         * A hardware name, not private (BabApps #484 SJ1 round 1b).
         */
        fun deviceModel(): Arg = Arg(ArgKind.DEVICE, ArgText.buildText(ArgText.buildField("MODEL")))

        /** This phone's `Build.MANUFACTURER`, read here (no parameter), shaped as [deviceModel]: the maker of the phone, not a person's data. */
        fun deviceMaker(): Arg = Arg(ArgKind.DEVICE, ArgText.buildText(ArgText.buildField("MANUFACTURER")))

        /** This ROM's `Build.ID`, read here (no parameter); dots become colons so the redactor does not read it as a phone number. */
        fun romBuild(): Arg = Arg(ArgKind.ROM, ArgText.buildText(ArgText.buildField("ID")))

        /** This ROM's `Build.DISPLAY`, read here (no parameter); shaped as [romBuild]. */
        fun romDisplay(): Arg = Arg(ArgKind.ROM, ArgText.buildText(ArgText.buildField("DISPLAY")))

        /**
         * The first 10 hex characters (5 bytes) of a SHA-256 digest as `12345:67890` (colon: see ArgText.digestHex), rendered here from its 32 bytes: enough to tell a stale file from a damaged
         * one, and short of the 12-hex MAC rule so the redactor keeps it. Any other length prints `?`, so text cannot ride in as bytes.
         */
        fun digest(bytes: ByteArray): Arg = Arg(ArgKind.DIGEST, ArgText.digestHex(bytes))

        /** OUR app's `BuildConfig.VERSION_NAME` (no parameter), cut to `[A-Za-z0-9.+_-]` and 40 characters. */
        fun appVersion(): Arg = Arg(ArgKind.APPVER, ArgText.versionText(com.baba.callvault.BuildConfig.VERSION_NAME))

        fun usbFunctions(text: String): Arg = Arg(ArgKind.USBFN, ArgText.usbFunctions(text))
        fun uri(text: String): Arg = Arg(ArgKind.URI, ArgText.uri(text))
        fun process(args: String, user: String?): Arg = Arg(ArgKind.PROC, ArgText.process(args, user))
        /** Named `threadName`, not `thread`: ThreadingPolicyGuardTest reads `thread(` as kotlin.concurrent.thread. */
        fun threadName(t: Thread): Arg = Arg(ArgKind.THREAD, ArgText.threadName(t.name))

        /** A thread's name kept as a String (AdbShell's `holder`, review L3): the same closed list as [threadName]. */
        fun threadName(name: String): Arg = Arg(ArgKind.THREAD, ArgText.threadName(name))

        /** A home region as HomeRegion.label prints it (review L4): `IL`, `IL(sim)`, `none`; ISO-3166 only, else `<region:Nch>`. */
        fun region(label: String): Arg = Arg(ArgKind.REGION, ArgText.region(label))
        fun ourProcess(name: String): Arg = Arg(ArgKind.OURPROC, ArgText.ourProcess(name))
        fun apkPath(path: String): Arg = Arg(ArgKind.APK, ArgText.apkPath(path))

        /** Foreign free text as a skeleton over the INSTALLED vocabulary (design §1.2, §6.3); sites are ratcheted. */
        fun skeleton(text: String): Arg = Arg(ArgKind.SKEL, SafeSkeleton.of(text, Vocabulary.installed()))

        /** One logcat line of another process, or one of ours, as the system report would show it, always a skeleton. */
        fun systemLine(raw: String, appUid: Int, ourPids: Set<Int>): Arg =
            Arg(ArgKind.SYSLINE, SafeSkeleton.systemLine(raw, appUid, ourPids, Vocabulary.installed()))

        /** The nested line is NOT built here: it is built the first time the text is read, which is on `cv-always-on` for a posted line. */
        fun line(l: SafeLine): Arg = Arg(ArgKind.LINE, "", nested = l, lazyText = lazy(LazyThreadSafetyMode.PUBLICATION) { l.render() })

        /** At most [ArgText.LIST_MAX] items, then `…(+n)`. */
        fun list(items: List<Arg>, sep: ListSep): Arg {
            val kept = items.take(ArgText.LIST_MAX).toList()
            val more = items.size - kept.size
            val text = kept.joinToString(sep.text) { it.render() } + if (more > 0) "${sep.text}…(+$more)" else ""
            return Arg(ArgKind.LIST, text, items = kept, sep = sep)
        }

        /** What a wire argument that fails its check prints: `<bad:KIND>`, its kind and nothing of its text. */
        internal fun bad(kind: ArgKind?): Arg = Arg(kind ?: ArgKind.SKEL, "<bad:${kind?.name ?: "KIND"}>")

        /**
         * A leaf argument decoded from the wire (design §5.3): the text is checked again against [kind]'s own output
         * grammar, and anything that fails is `<bad:KIND>`. CODE, CLASS and FAIL resolve their classes ([WireClasses]).
         * Never throws. LINE and LIST are rebuilt by SafeWire through [line] and [list].
         */
        internal fun fromWire(kind: ArgKind, payload: String, budget: WireBudget): Arg {
            val bad = bad(kind)
            return runCatching {
                when (kind) {
                    ArgKind.CODE -> WireClasses.enumConstant(payload, budget)?.let { (fqcn, e) -> Arg(kind, ArgText.codeText(e), wire = "$fqcn.${e.name}") }
                        ?: if (payload == ArgText.ENUM_OTHER) Arg(kind, payload) else bad
                    ArgKind.CLASS -> if (payload == ArgText.CLASS_OTHER) Arg(kind, payload)
                    else WireClasses.resolve(payload, budget)?.let { ofClass(it) } ?: bad
                    ArgKind.FAIL -> FailureText.fromWire(payload, budget)?.let { Arg(kind, FailureText.render(it), wire = FailureText.wire(it)) } ?: bad
                    ArgKind.SKEL -> skeleton(payload)
                    ArgKind.SYSLINE -> Arg(kind, SafeSkeleton.reshapeSystemLine(payload, Vocabulary.installed()))
                    ArgKind.LINE, ArgKind.LIST -> bad
                    else -> if (ArgText.isValidOutput(kind, payload)) Arg(kind, payload) else bad
                }
            }.getOrDefault(bad)
        }
    }
}

/**
 * The words a skeleton may keep (design §1.2). The constructor is private: the only vocabulary is the build's asset,
 * hash-checked in [fromAsset] (a mismatch gives [EMPTY]), installed once by [install]. With none installed (the recorder
 * installs none) every word of foreign text is `<word>`.
 */
class Vocabulary private constructor(internal val words: Set<String>, val bundled: Boolean) {

    val size: Int get() = words.size

    companion object {
        val EMPTY = Vocabulary(emptySet(), bundled = false)

        private val installedRef = AtomicReference<Vocabulary?>(null)
        private val problem = AtomicReference<SafeLine?>(null)

        /**
         * The vocabulary in [bytes] when their SHA-256 equals [VocabularyHash.SHA256], else [EMPTY]. The same byte array
         * is hashed and parsed (no second read). A mismatch is kept for [takeProblem], so it is said once.
         */
        fun fromAsset(bytes: ByteArray): Vocabulary {
            val hex = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            if (hex != VocabularyHash.SHA256) {
                problem.compareAndSet(null, SafeLine.of(WriterLines.VOCABULARY_HASH_MISMATCH, Arg.bytes(bytes.size.toLong())))
                return EMPTY
            }
            val words = String(bytes, Charsets.UTF_8).lineSequence().map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }.toSet()
            return Vocabulary(words, bundled = true)
        }

        /**
         * Installs [v] once (compare-and-set): a later call changes nothing and returns false. Main call sites are held to
         * guard-sites/SafeLogInstallSites.tsv (SafeLogWallGuardsTest).
         */
        fun install(v: Vocabulary): Boolean {
            val done = installedRef.compareAndSet(null, v)
            if (!done) problem.compareAndSet(null, SafeLine.of(WriterLines.VOCABULARY_INSTALL_REFUSED))
            return done
        }

        /** A problem to write once on an always-on line (a hash mismatch, a refused install), then cleared. */
        fun takeProblem(): SafeLine? = problem.getAndSet(null)

        internal fun installed(): Vocabulary = installedRef.get() ?: EMPTY

        /** Our own template words plus the keys the redactor knows: what a line of OURS may keep in a skeleton (M9). */
        internal val ours: Set<String> by lazy {
            val fromTemplates = TemplateRegistry.all.flatMap { WORD.findAll(it.text).map { m -> m.value }.toList() }
            (fromTemplates + KnownLogKeys.ALL).toSet()
        }

        private val WORD = Regex("[A-Za-z][A-Za-z_']{1,39}")

        /** Tests only: SafeLogWallGuardsTest fails on any call outside the test sources. */
        @VisibleForTesting
        internal fun resetForTest() {
            installedRef.set(null)
            problem.set(null)
        }
    }
}

/**
 * This install's log salt (design §1.2, L4): installed once by the app process, read only inside this package by
 * [Arg.key], [Arg.pkg] and [Arg.id]. It is never a parameter and never returned. With none (the recorder process) keys
 * print `k:?`, packages `<pkg>` and ids `<id>`.
 */
object LogSalt {
    private val ref = AtomicReference<String?>(null)

    /**
     * Installs [salt] once; a blank salt or a second call changes nothing and returns false. First wins, so only the
     * app's own start may call it: SafeLogWallGuardsTest holds every main call site to guard-sites/SafeLogInstallSites.tsv.
     */
    fun install(salt: String): Boolean = salt.isNotBlank() && ref.compareAndSet(null, salt)

    internal fun current(): String = ref.get().orEmpty()

    /** Tests only: SafeLogWallGuardsTest fails on any call outside the test sources. */
    @VisibleForTesting
    internal fun resetForTest() = ref.set(null)
}
