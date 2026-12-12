/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

/**
 * How a failure reads in an always-on line (BabApps #484, design W3-G12B2 §1.3): CallEndLog's `describe`,
 * `failureClass`, `missingName` and `ourFrame` and its ERRNO table, here without Android so the recorder can use them.
 * Never the message, which holds paths, file names and through them contacts:
 * - an I/O, SAF or permission failure (an IOException or SecurityException in its chain): the class and the errno name
 *   found in the chain's messages, from the fixed table ([failureClass]);
 * - anything else: the class and OUR first stack frame, `Class.method:line`;
 * - a LinkageError or ClassNotFoundException also names what was missing, only under a known prefix, else `[name]`.
 *
 * [facts] keeps the full class names for SafeWire, whose decode resolves them again ([fromWire]).
 * CallEndLog keeps its own copy until a later job makes it a delegate (FailureTextTest holds the two equal).
 */
object FailureText {

    /** What a line says about a failure; the class names are full, so the wire can resolve them. */
    class Facts internal constructor(
        val failureClass: String,
        val io: Boolean,
        val errnoName: String?,
        val missing: String?,
        val frameClass: String?,
        val frameMethod: String?,
        val frameLine: Int?,
    )

    fun describe(failure: Throwable): String = render(facts(failure))

    fun failureClass(failure: Throwable): String {
        val name = errnoName(failure)
        return if (name == null) failure.javaClass.simpleName else "${failure.javaClass.simpleName} (errno ${ERRNO.getValue(name)} $name)"
    }

    fun facts(failure: Throwable): Facts {
        val io = causes(failure).any { it is java.io.IOException || it is SecurityException }
        val frame = if (io) null else ourFrameElement(failure)
        return Facts(
            failureClass = failure.javaClass.name,
            io = io,
            errnoName = if (io) errnoName(failure) else null,
            missing = if (io) null else missingName(failure),
            frameClass = frame?.className,
            frameMethod = frame?.methodName,
            frameLine = frame?.lineNumber,
        )
    }

    fun render(f: Facts): String {
        val cls = ArgText.simpleClass(f.failureClass.substringAfterLast('.'))
        if (f.io) return if (f.errnoName == null) cls else "$cls (errno ${ERRNO[f.errnoName]} ${f.errnoName})"
        val frame = f.frameClass?.let { "at ${it.substringAfterLast('.')}.${f.frameMethod}:${f.frameLine}" }
        val parts = listOfNotNull(f.missing, frame)
        return if (parts.isEmpty()) cls else "$cls (${parts.joinToString(", ")})"
    }

    /** The first frame in our own code, in the failure or its causes: `Class.method:line`. */
    fun ourFrame(failure: Throwable): String? =
        ourFrameElement(failure)?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }

    private fun ourFrameElement(failure: Throwable): StackTraceElement? =
        causes(failure).flatMap { it.stackTrace.asSequence() }.firstOrNull { it.className.startsWith(OUR_CODE) }

    private fun causes(t: Throwable): Sequence<Throwable> = generateSequence(t) { it.cause }.take(MAX_CAUSES)

    private fun errnoName(failure: Throwable): String? = causes(failure).firstNotNullOfOrNull { t ->
        t.message?.let { msg -> ERRNO_NAME.find(msg)?.value?.takeIf { it in ERRNO } }
    }

    /**
     * The missing class or member of a linkage failure, read from the message's known SHAPES only: `No virtual method
     * m(…) in class Lpkg/Cls;` → `pkg.Cls.m`; `Didn't find class "pkg.Cls"`; `Failed resolution of: Lpkg/Cls;`; a bare
     * class name. Only a name under a known prefix is printed; anything else is `[name]`.
     */
    fun missingName(failure: Throwable): String? {
        if (failure !is LinkageError && failure !is ClassNotFoundException) return null
        val msg = failure.message ?: return null
        val name = NO_METHOD.find(msg)?.let { "${it.groupValues[2].replace('/', '.')}.${it.groupValues[1]}" }
            ?: DIDNT_FIND.find(msg)?.groupValues?.get(1)
            ?: RESOLUTION.find(msg)?.groupValues?.get(1)?.replace('/', '.')
            ?: msg.trim().takeIf { BARE_CLASS.matches(it) }
        return name?.takeIf(::isMissingShape) ?: NAME_OTHER
    }

    // ---- the wire ----

    private const val SEP = '|'
    private const val NONE = "-"

    /** `fqcn|io|errno|missing|frameClass|method|line`, each `-` when absent; every part is checked again on decode. */
    fun wire(f: Facts): String = listOf(
        f.failureClass, if (f.io) "1" else "0", f.errnoName ?: NONE, f.missing ?: NONE, f.frameClass ?: NONE,
        f.frameMethod ?: NONE, f.frameLine?.toString() ?: NONE,
    ).joinToString(SEP.toString())

    /**
     * The facts in [payload] when every part holds (design §5.3, FAIL): the class resolves; the frame's class is under
     * `com.baba.`, resolves, and declares the method; the errno is in the table; the missing name is under a known
     * prefix or `[name]`. Else null, which the caller prints as `<bad:FAIL>`.
     */
    internal fun fromWire(payload: String, budget: WireBudget): Facts? {
        val p = payload.split(SEP)
        if (p.size != WIRE_PARTS) return null
        val (cls, io, errno, missing, frameClass) = p
        val method = p[METHOD_AT]
        val line = p[LINE_AT]
        if (io != "0" && io != "1") return null
        if (WireClasses.resolve(cls, budget)?.let { Throwable::class.java.isAssignableFrom(it) } != true) return null
        if (errno != NONE && (io != "1" || errno !in ERRNO)) return null
        if (missing != NONE && (io == "1" || !(missing == NAME_OTHER || isMissingShape(missing)))) return null
        val hasFrame = frameClass != NONE
        if (hasFrame != (method != NONE) || hasFrame != (line != NONE)) return null
        if (hasFrame) {
            if (io == "1" || !frameClass.startsWith(OUR_CODE)) return null
            if (!WireClasses.declaresMethod(frameClass, method, budget)) return null
            if (!LINE_FORM.matches(line)) return null
        }
        return Facts(cls, io == "1", errno.takeIf { it != NONE }, missing.takeIf { it != NONE }, frameClass.takeIf { hasFrame },
            method.takeIf { hasFrame }, line.takeIf { hasFrame }?.toInt())
    }

    /**
     * A missing class or member name (security L3, F0a r2): under a known prefix, at most [MAX_NAME] characters and
     * [MAX_SEGMENTS] dot-separated parts, each a Java identifier of at most [MAX_SEGMENT] characters that does not start
     * with a digit. So a long or digit-led tail (a number in a crafted class name) is `[name]`.
     */
    private fun isMissingShape(name: String): Boolean {
        if (name.length > MAX_NAME || !KNOWN_PREFIX.matches(name)) return false
        val parts = name.split('.')
        return parts.size <= MAX_SEGMENTS && parts.all { p ->
            p.length in 1..MAX_SEGMENT && !p[0].isDigit() && p.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '$' }
        }
    }

    private const val MAX_SEGMENTS = 12
    private const val MAX_SEGMENT = 64
    private const val WIRE_PARTS = 7
    private const val METHOD_AT = 5
    private const val LINE_AT = 6
    private const val MAX_NAME = 200
    private const val MAX_CAUSES = 4
    private const val OUR_CODE = "com.baba."
    const val NAME_OTHER = "[name]"

    private val LINE_FORM = Regex("-?\\d{1,6}")
    private val ERRNO_NAME = Regex("""\bE[A-Z]{2,14}\b""")
    private val NO_METHOD = Regex("""^No (?:virtual|static|direct|interface|super) method (\w+)\([^)]*\)\S* in class L([\w/$]+);""")
    private val DIDNT_FIND = Regex("""^Didn't find class "([\w.$]+)"""")
    private val RESOLUTION = Regex("""^Failed resolution of: L([\w/$]+);""")
    private val BARE_CLASS = Regex("""[\w.$]+""")
    private val KNOWN_PREFIX = Regex("""^(?:android|androidx|java|javax|kotlin|kotlinx|dalvik|com\.google|com\.baba)\.[\w.$]+$""")

    /** Linux errno values of the names a storage, Drive or network failure carries (CallEndLog's table). */
    val ERRNO: Map<String, Int> = mapOf(
        "EPERM" to 1, "ENOENT" to 2, "EIO" to 5, "EBADF" to 9, "EAGAIN" to 11, "ENOMEM" to 12, "EACCES" to 13, "EBUSY" to 16,
        "EEXIST" to 17, "ENOTDIR" to 20, "EISDIR" to 21, "EINVAL" to 22, "EMFILE" to 24, "ENOSPC" to 28, "EROFS" to 30,
        "EPIPE" to 32, "ENAMETOOLONG" to 36, "ENOTEMPTY" to 39, "ENETUNREACH" to 101, "ECONNRESET" to 104, "ENOTCONN" to 107,
        "ETIMEDOUT" to 110, "ECONNREFUSED" to 111, "EHOSTUNREACH" to 113, "EDQUOT" to 122,
    )
}
