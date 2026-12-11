/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import com.baba.callvault.utils.safelog.templates.RecorderLines
import com.baba.callvault.utils.safelog.templates.TemplateRegistry
import java.util.concurrent.ConcurrentHashMap

/**
 * A [SafeLine] as recorder answer text, and back (BabApps #484, design W3-G12B2 §5.3). A field is
 * `SOH "SL2" US <AREA.NAME>`, then `US <KIND> RS <text>` per argument, then `STX`. LINE and LIST arguments nest whole
 * fields and lists (to depth [MAX_DEPTH]), so argument text never becomes template text.
 *
 * Decode trusts a field only when the caller says the host's APK matched ours ([decode]'s `trusted`) and the WHOLE text
 * is one field. Its template must be in [TemplateRegistry] and every argument passes its kind's own check again
 * ([Arg.fromWire]); anything else is `<bad:KIND>` and the line is still kept. Untrusted or malformed text is plain text:
 * its control characters are stripped and it becomes a skeleton. Decode never throws. This is integrity plus a
 * closed-world check; the proof is that the recorder is compiled against the same types. The marker exists only here.
 */
object SafeWire {

    private const val SOH = '\u0001'
    private const val STX = '\u0002'
    private const val US = '\u001F'
    private const val RS = '\u001E'
    private const val GS = '\u001D'
    private const val MARKER = "\u0001SL2\u001F"

    const val MAX_DEPTH = 4
    private const val MAX_FIELD_CHARS = 16_384

    fun encode(line: SafeLine): String = StringBuilder().also { encodeField(line, it, 1) }.toString()

    private fun encodeField(line: SafeLine, out: StringBuilder, depth: Int) {
        out.append(MARKER).append(line.template.wireId)
        for (a in line.argsForWire()) {
            out.append(US)
            encodeArg(a, out, depth)
        }
        out.append(STX)
    }

    private fun encodeArg(a: Arg, out: StringBuilder, depth: Int) {
        out.append(a.kind.name).append(RS)
        when (a.kind) {
            ArgKind.LINE -> if (depth < MAX_DEPTH && a.nested != null) encodeField(a.nested, out, depth + 1)
            ArgKind.LIST -> if (depth < MAX_DEPTH && a.sep != null) {
                out.append(a.sep.name)
                for (item in a.items) {
                    out.append(GS)
                    encodeArg(item, out, depth + 1)
                }
            }
            else -> out.append(SafeSkeleton.stripControl(a.wire))
        }
    }

    /**
     * The line in [field]. With [trusted] false, or when [field] is not exactly one well-formed field, it is plain text:
     * a skeleton of its printable characters ([RecorderLines.UNTRUSTED_TEXT]).
     */
    fun decode(field: String, trusted: Boolean): SafeLine = decode(field, trusted, WireBudget())

    internal fun decode(field: String, trusted: Boolean, budget: WireBudget): SafeLine {
        if (trusted && field.length <= MAX_FIELD_CHARS && field.startsWith(MARKER) && field.endsWith(STX)) {
            val parsed = runCatching { Parser(field, budget).wholeField() }.getOrNull()
            if (parsed != null) return parsed
        }
        return plain(field)
    }

    /** Whether [raw] holds a wire field at all (a cheap check; machine-only answers skip all wire work). */
    fun hasField(raw: String): Boolean = raw.contains(MARKER)

    /** A recorder answer with each wire field replaced by its render, and the decoded lines (design §5.2 rule 3). */
    class Rewritten internal constructor(val plain: String, val lines: List<SafeLine>)

    /**
     * [raw] with every top-level wire field decoded ([decode], one shared [WireBudget] per call) and replaced by its render, so
     * a parser reads `plain`. Text with no field is returned as the same String (same bytes). A field that never closes is cut
     * to its printable characters; a render's line breaks become spaces, so the answer's line splits do not change.
     */
    fun rewrite(raw: String, trusted: Boolean): Rewritten {
        if (!raw.contains(MARKER)) return Rewritten(raw, emptyList())
        val budget = WireBudget()
        val out = StringBuilder(raw.length)
        val lines = ArrayList<SafeLine>()
        var i = 0
        while (i < raw.length) {
            val at = raw.indexOf(MARKER, i)
            if (at < 0) { out.append(raw, i, raw.length); break }
            out.append(raw, i, at)
            val end = fieldEnd(raw, at)
            if (end < 0) { out.append(SafeSkeleton.stripControl(raw.substring(at))); break }
            val line = decode(raw.substring(at, end), trusted, budget)
            lines += line
            out.append(line.render().replace('\n', ' ').replace('\r', ' '))
            i = end
        }
        return Rewritten(out.toString(), lines)
    }

    /** The index after the STX that closes the field opening at [from] (nested fields counted), or -1. */
    private fun fieldEnd(text: String, from: Int): Int {
        var depth = 0
        for (k in from until text.length) {
            if (text[k] == SOH) depth++
            else if (text[k] == STX && --depth == 0) return k + 1
        }
        return -1
    }

    private fun plain(text: String): SafeLine = SafeLine.of(RecorderLines.UNTRUSTED_TEXT, Arg.skeleton(SafeSkeleton.stripControl(text)))

    /** A recursive-descent reader of one field; any shape it does not expect makes the whole field plain text. */
    private class Parser(val s: String, val budget: WireBudget) {
        var i = 0

        fun wholeField(): SafeLine? {
            val line = field(1) ?: return null
            return if (i == s.length) line else null
        }

        private fun field(depth: Int): SafeLine? {
            if (depth > MAX_DEPTH || !s.startsWith(MARKER, i)) return null
            i += MARKER.length
            val id = until(US, STX)
            val template = TemplateRegistry.byWireId[id]
            val args = ArrayList<Arg>()
            val fieldBudget = budget.forField()
            while (i < s.length && s[i] == US) {
                i++
                args += arg(depth, fieldBudget) ?: return null
            }
            if (i >= s.length || s[i] != STX) return null
            i++
            // An unknown template: the field is kept, as a skeleton of its readable parts.
            return if (template == null) plain(s.substring(0, i)) else SafeLine.ofList(template, args)
        }

        private fun arg(depth: Int, fieldBudget: WireBudget): Arg? {
            val kindName = until(RS)
            if (i >= s.length || s[i] != RS) return null
            i++
            val kind = ArgKind.entries.firstOrNull { it.name == kindName }
            return when (kind) {
                null -> Arg.bad(null).also { skipLeaf() }
                ArgKind.LINE -> if (s.startsWith(MARKER, i)) field(depth + 1)?.let { Arg.line(it) } else badNested(kind)
                ArgKind.LIST -> list(depth, fieldBudget)
                else -> Arg.fromWire(kind, until(US, STX, GS), fieldBudget)
            }
        }

        private fun list(depth: Int, fieldBudget: WireBudget): Arg? {
            val sepName = until(US, STX, GS)
            val sep = ListSep.entries.firstOrNull { it.name == sepName } ?: return badNested(ArgKind.LIST)
            val items = ArrayList<Arg>()
            while (i < s.length && s[i] == GS) {
                i++
                if (depth + 1 > MAX_DEPTH) return null
                items += arg(depth + 1, fieldBudget) ?: return null
            }
            return Arg.list(items, sep)
        }

        /** A LINE or LIST cut at the depth limit, or with a bad payload: kept as `<bad:KIND>`. */
        private fun badNested(kind: ArgKind): Arg {
            skipLeaf()
            return Arg.bad(kind)
        }

        private fun skipLeaf() { until(US, STX, GS) }

        private fun until(vararg stops: Char): String {
            val from = i
            while (i < s.length && s[i] !in stops && s[i] != SOH) i++
            return s.substring(from, i)
        }
    }
}

/** How many classes one read (16) and one field (4) may resolve (design §5.3, security R2-L1). */
internal class WireBudget(private var left: Int = PER_READ, private val parent: WireBudget? = null) {
    fun forField(): WireBudget = WireBudget(PER_FIELD, this)

    fun take(): Boolean {
        if (left <= 0) return false
        if (parent != null && !parent.take()) return false
        left--
        return true
    }

    companion object {
        const val PER_READ = 16
        const val PER_FIELD = 4
    }
}

/**
 * Class lookups for decode (design §5.3): `Class.forName(name, false, loader)`, so resolving runs no static initialiser,
 * inside
 * `catch (Throwable)`, so a LinkageError or an initialiser failure is a miss and decode never throws. A name is at most
 * [MAX_FQCN] characters. Results and each class's declared method names are cached, up to [MAX_CACHED] classes.
 */
internal object WireClasses {
    private const val MAX_FQCN = 200
    private const val MAX_CACHED = 256
    private const val OUR_ENUMS = "com.baba.callvault."

    private val classes = ConcurrentHashMap<String, Result<Class<*>>>()
    private val methods = ConcurrentHashMap<String, Set<String>>()

    fun resolve(name: String, budget: WireBudget): Class<*>? {
        if (name.length > MAX_FQCN || !isFqcn(name)) return null
        classes[name]?.let { return it.getOrNull() }
        if (!budget.take()) return null
        val found = try {
            Result.success(Class.forName(name, false, WireClasses::class.java.classLoader))
        } catch (t: Throwable) {
            Result.failure(t)
        }
        if (classes.size < MAX_CACHED) classes[name] = found
        return found.getOrNull()
    }

    /** Dot-separated Java identifiers (ASCII letters, digits, `_`, `$`; no part empty or starting with a digit), by hand. */
    private fun isFqcn(name: String): Boolean {
        if (name.isEmpty()) return false
        var partStart = true
        for (c in name) {
            when {
                c == '.' -> { if (partStart) return false; partStart = true }
                c in 'a'..'z' || c in 'A'..'Z' || c == '_' || c == '$' -> partStart = false
                c in '0'..'9' -> { if (partStart) return false }
                else -> return false
            }
        }
        return !partStart
    }

    /**
     * `fqcn.NAME` → (fqcn, the constant) when the class is one of our enums and holds that constant. Reading the constants
     * DOES run that enum's static initialiser (review L6/L7): only for an enum under `com.baba.callvault.`, our own code.
     */
    fun enumConstant(payload: String, budget: WireBudget): Pair<String, Enum<*>>? {
        val fqcn = payload.substringBeforeLast('.', "")
        val name = payload.substringAfterLast('.')
        if (!fqcn.startsWith(OUR_ENUMS)) return null
        val cls = resolve(fqcn, budget)?.takeIf { it.isEnum } ?: return null
        val constant = runCatching { cls.enumConstants?.map { it as Enum<*> }?.firstOrNull { it.name == name } }.getOrNull() ?: return null
        return fqcn to constant
    }

    fun declaresMethod(fqcn: String, method: String, budget: WireBudget): Boolean {
        val cls = resolve(fqcn, budget) ?: return false
        if (method == "<init>" || method == "<clinit>") return true
        val names = methods[fqcn] ?: runCatching { cls.declaredMethods.map { it.name }.toSet() }.getOrNull()?.also {
            if (methods.size < MAX_CACHED) methods[fqcn] = it
        } ?: return false
        return method in names
    }
}
