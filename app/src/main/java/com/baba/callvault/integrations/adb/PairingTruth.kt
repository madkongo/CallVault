/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import java.math.BigInteger
import java.security.interfaces.RSAPublicKey

/**
 * What `dumpsys adb` says about OUR pairing (BabApps #496, design E2 §1.2, round 3 M1 and M3).
 *
 * The output also holds every paired computer's public key and its `user@host` label. Nothing of that is ever kept, logged or thrown:
 * the one thing that leaves this file is a [Long] (our own key's `lastConnection`) or a closed code.
 */
internal sealed class PairingRead {
    /** Our key's entry, and its last key-authenticated connection (wall clock, milliseconds). */
    data class Found(val lastConnectionMs: Long) : PairingRead()

    /** The keystore was read completely and holds no entry for our key. */
    object NoEntry : PairingRead()

    /** Nothing can be said; never read as "lost" and never as "fresh". */
    data class Unreadable(val why: Why) : PairingRead()

    enum class Why { EMPTY, TRUNCATED, NO_KEYSTORE, MALFORMED, NO_OWN_KEY, SOURCE_FAILED, TIMED_OUT, NO_CONNECTION, IMPLAUSIBLE, BINARY_KEYSTORE }
}

/** Finds our entry in the text of `dumpsys adb`. Pure, holds no state, logs nothing. */
internal object PairingKeystoreParser {
    private const val REGION_OPEN = "<keyStore"
    private const val REGION_CLOSE = "</keyStore>"
    private const val ELEMENT = "<adbKey"
    private const val ABX_MARK = "keystore=ABX"
    private const val MAX_ELEMENT_CHARS = 4_096

    /** A `lastConnection` this far ahead of the clock is skew; further is not a time we wrote or Android recorded (round 2, security M3). */
    const val FUTURE_SKEW_MS = 10 * 60_000L

    /**
     * Reads our own key's `lastConnection`. Anchored (round 2): only the keystore's own XML region is read, an `<adbKey` counts only where an element
     * can start (the line start, or right after a `>`), an element that holds another `<` is malformed, and two entries for our key are ambiguous.
     * A label someone else's key carries cannot become our time; the first match in free text elsewhere in the dump is never used.
     */
    fun parse(dump: String, ownKey: String?, truncated: Boolean, nowWall: Long = System.currentTimeMillis()): PairingRead {
        if (truncated) return PairingRead.Unreadable(PairingRead.Why.TRUNCATED)
        if (dump.isBlank()) return PairingRead.Unreadable(PairingRead.Why.EMPTY)
        if (ownKey.isNullOrBlank()) return PairingRead.Unreadable(PairingRead.Why.NO_OWN_KEY)
        val open = dump.indexOf(REGION_OPEN)
        // Android 12+ writes the keystore as binary XML and system_server prints it already decoded as text: the 8-byte time is destroyed before we
        // see it (the OP9 capture n15/dumpsys-adb-op9-abx.bin). Its own code, so the caller falls back to our own clock (round 3, H1).
        if (open < 0) return PairingRead.Unreadable(if (dump.contains(ABX_MARK)) PairingRead.Why.BINARY_KEYSTORE else PairingRead.Why.NO_KEYSTORE)
        val close = dump.indexOf(REGION_CLOSE, open).let { if (it < 0) dump.length else it }
        val region = dump.substring(open, close)
        var found: Long? = null
        var from = 0
        while (from < region.length) {
            val at = region.indexOf(ELEMENT, from)
            if (at < 0) break
            from = at + ELEMENT.length
            if (!startsElement(region, at)) continue
            val end = region.indexOf('>', at).let { if (it < 0) minOf(region.length, at + MAX_ELEMENT_CHARS) else minOf(it, at + MAX_ELEMENT_CHARS) }
            val element = region.substring(at, end)
            // A second `<` inside one element: a label that tries to start another one. Nothing in this dump can be told from it.
            if (element.indexOf('<', ELEMENT.length) >= 0) return PairingRead.Unreadable(PairingRead.Why.MALFORMED)
            val key = attribute(element, "key") ?: continue
            if (key.substringBefore(' ').trim() != ownKey) continue
            if (found != null) return PairingRead.Unreadable(PairingRead.Why.MALFORMED)
            val number = attribute(element, "lastConnection")?.trim()?.toLongOrNull()
            if (number == null || number < 0L) return PairingRead.Unreadable(PairingRead.Why.MALFORMED)
            if (number > nowWall + FUTURE_SKEW_MS) return PairingRead.Unreadable(PairingRead.Why.IMPLAUSIBLE)
            found = number
        }
        return found?.let { PairingRead.Found(it) } ?: PairingRead.NoEntry
    }

    /** True when only blanks lie between [at] and the previous line break or `>` (or the region's start): a real element, not text inside a value. */
    private fun startsElement(text: String, at: Int): Boolean {
        var i = at - 1
        while (i >= 0 && (text[i] == ' ' || text[i] == '\t')) i--
        return i < 0 || text[i] == '\n' || text[i] == '\r' || text[i] == '>'
    }

    /** The value of `name="…"` (or single quotes, or a backslash-escaped quote) inside one element, or null. */
    private fun attribute(element: String, name: String): String? {
        var from = 0
        while (from < element.length) {
            val at = element.indexOf("$name=", from)
            if (at < 0) return null
            from = at + name.length + 1
            if (at > 0 && !element[at - 1].isWhitespace()) continue // "key" must not match inside another name
            var i = at + name.length + 1
            if (i < element.length && element[i] == '\\') i++
            val quote = element.getOrNull(i)?.takeIf { it == '"' || it == '\'' } ?: continue
            val close = element.indexOf(quote, i + 1)
            if (close < 0) return null
            return element.substring(i + 1, close).trimEnd('\\')
        }
        return null
    }
}

/** What a bounded read of `dumpsys adb` gave: the bytes, and whether the cap cut it short. */
internal class DumpResult(val bytes: ByteArray, val truncated: Boolean)

/** Where the text comes from. Returns null when there is no connection to ask over; may throw (read as a failed source). */
internal interface DumpSource {
    fun read(maxBytes: Int): DumpResult?
}

/**
 * The dedicated reader (round 3 M3). It is the only code that touches the dump: the text lives in a local for the length of one parse and
 * is dropped on return; a source that throws is said by class only (its message may quote the text); no line carries any of the output.
 */
internal class PairingTruth(
    private val source: DumpSource,
    private val ownKey: () -> String?,
    private val log: (SafeLine) -> Unit,
    private val nowWall: () -> Long = System::currentTimeMillis,
) {
    fun read(): PairingRead {
        val result = try {
            source.read(MAX_BYTES)
        } catch (e: java.util.concurrent.TimeoutException) {
            return unreadable(PairingRead.Why.TIMED_OUT, null) // its text is never said
        } catch (e: Exception) {
            return unreadable(PairingRead.Why.SOURCE_FAILED, e)
        } ?: return unreadable(PairingRead.Why.NO_CONNECTION, null)
        val key = ownKey()
        val parsed = try {
            PairingKeystoreParser.parse(String(result.bytes, Charsets.UTF_8), key, result.truncated, nowWall())
        } catch (e: Exception) {
            return unreadable(PairingRead.Why.MALFORMED, e)
        }
        if (parsed is PairingRead.Unreadable) return unreadable(parsed.why, null)
        return parsed
    }

    private fun unreadable(why: PairingRead.Why, thrown: Throwable?): PairingRead.Unreadable {
        // A closed code, and for a throw its class: never its message (it may quote the output).
        if (thrown == null) log(SafeLine.of(WdLines.PR_READ_UNREADABLE, Arg.code(why)))
        else log(SafeLine.of(WdLines.PR_READ_FAILED, Arg.code(why), Arg.cls(thrown)))
        return PairingRead.Unreadable(why)
    }

    companion object {
        /** The most `dumpsys adb` may give before the read counts as cut short (round 3 M3). */
        const val MAX_BYTES = 64 * 1024
    }
}

/** Our public key in the text form adbd keeps in its key files (the Android RSA format, base64), so the keystore entry can be matched by key and never by label. */
internal object AndroidPubkeyEncoder {
    private const val WORDS = 64
    private const val MODULUS_BYTES = WORDS * 4

    fun base64(key: RSAPublicKey): String? {
        val n = key.modulus
        if (n.bitLength() != MODULUS_BYTES * 8 || !n.testBit(0)) return null
        val two32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = n.mod(two32).modInverse(two32).negate().mod(two32).toLong()
        val rr = BigInteger.ONE.shiftLeft(MODULUS_BYTES * 8 * 2).mod(n)
        val out = java.io.ByteArrayOutputStream(4 + 4 + MODULUS_BYTES * 2 + 4)
        fun word(v: Long) { repeat(4) { out.write(((v shr (8 * it)) and 0xff).toInt()) } }
        word(WORDS.toLong())
        word(n0inv)
        out.write(littleEndian(n))
        out.write(littleEndian(rr))
        word(key.publicExponent.toLong())
        return java.util.Base64.getEncoder().encodeToString(out.toByteArray())
    }

    private fun littleEndian(v: BigInteger): ByteArray {
        val be = v.toByteArray()
        val out = ByteArray(MODULUS_BYTES)
        for (i in 0 until MODULUS_BYTES) out[i] = if (i < be.size) be[be.size - 1 - i] else 0
        return out
    }
}
