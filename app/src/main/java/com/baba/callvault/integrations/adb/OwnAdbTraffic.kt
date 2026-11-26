/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import java.math.BigInteger
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/**
 * What CallVault itself sent to adbd lately (BabApps #434): our connects, our commands, and our public key. The system log shows every TLS
 * connect and every `adbd service requested '<cmd>'`, ours included; evidence of ANOTHER tool is a line that is not on this list.
 * Short and in memory: a process death forgets it, which can only make a line look foreign, and a foreign verdict with the user in front of Settings
 * is asked about, never acted on.
 */
object OwnAdbTraffic {
    /** A connect line this close to one of our own connects is ours (the handshake logs several lines). */
    const val CONNECT_WINDOW_MS = 10_000L

    /** A command line this close to one of our own sends of the same command is ours. */
    const val COMMAND_WINDOW_MS = 15_000L
    private const val KEEP_MS = 10 * 60 * 1000L
    private const val MAX_ENTRIES = 128

    private val lock = Any()
    private val connects = ArrayDeque<Long>()
    private val commands = ArrayDeque<Pair<String, Long>>()
    private val restarts = ArrayDeque<Long>()

    /**
     * An off this soon after OUR OWN adbd restart command (`tcpip:` or `usb:`) is put down to that restart. The measured reaction (the POCO X7 Pro, and Shizuku's
     * watchdog) comes 1.2-1.5 s after our command; 3 s is twice that, the same margin as the revert window. Timing alone, beyond this, proves nothing.
     */
    const val RESTART_WINDOW_MS = 3_000L

    /** True when we sent a `tcpip:` or `usb:` command within [windowMs] before [nowMs]. A process death forgets it: the off is then asked about, not credited to us. */
    fun restartCommandWithin(windowMs: Long = RESTART_WINDOW_MS, nowMs: Long = System.currentTimeMillis()): Boolean =
        synchronized(lock) { restarts.any { nowMs - it in 0..windowMs } }

    /** A connect of ours begins or ends now (the handshake logs lines in between). */
    fun noteConnect(wallMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        connects.addLast(wallMs)
        trim(wallMs)
    }

    /** We open [destination] (`shell:<cmd>` and the like): its command text, hashed, with the time. */
    fun noteCommand(destination: String, wallMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        commands.addLast(hashOf(bodyOf(destination)) to wallMs)
        if (destination.startsWith("tcpip:") || destination.startsWith("usb:")) restarts.addLast(wallMs)
        trim(wallMs)
    }

    fun isOwnConnectNear(epochMs: Long): Boolean = synchronized(lock) { connects.any { kotlin.math.abs(it - epochMs) <= CONNECT_WINDOW_MS } }

    fun isOwnCommand(bodyHash: String, epochMs: Long): Boolean =
        synchronized(lock) { commands.any { it.first == bodyHash && kotlin.math.abs(it.second - epochMs) <= COMMAND_WINDOW_MS } }

    fun forgetForTest() = synchronized(lock) { connects.clear(); commands.clear(); restarts.clear() }

    private fun trim(now: Long) {
        while (connects.isNotEmpty() && (now - connects.first() > KEEP_MS || connects.size > MAX_ENTRIES)) connects.removeFirst()
        while (commands.isNotEmpty() && (now - commands.first().second > KEEP_MS || commands.size > MAX_ENTRIES)) commands.removeFirst()
        while (restarts.isNotEmpty() && (now - restarts.first() > KEEP_MS || restarts.size > MAX_ENTRIES)) restarts.removeFirst()
    }

    /** The part after the service prefix: `shell,v2,TERM=x,raw:settings get ...` and `shell:settings get ...` both give `settings get ...`. */
    fun bodyOf(destination: String): String = destination.substringAfter(':', destination).trim()

    /** A short stable digest: the log text and the key never leave the phone, and are only compared. */
    fun hashOf(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(6).joinToString("") { "%02x".format(it) }

    /** The hash of our own adb public key, as the system logs it in a "key message", or null when the key cannot be read. */
    fun ownKeyHash(context: Context): String? = runCatching {
        keyHashOf(AdbConnectionManager.getInstance(context).ownPublicKey() as RSAPublicKey)
    }.getOrNull()

    /** The hash of [key]'s adb word, or null when it is not a 2048-bit key (the encoder writes 64 words, so any other size would be a wrong word, not a hash). */
    fun keyHashOf(key: RSAPublicKey): String? = if (key.modulus.bitLength() != 2048) null else hashOf(adbKeyToken(key))

    /** The base64 word of an adb public key (the Android RSA struct), which is what comes before the "user@host" in a key message. */
    fun adbKeyToken(key: RSAPublicKey): String = Base64.getEncoder().encodeToString(androidRsaStruct(key.modulus, key.publicExponent.toInt()))

    /** `{len=64, n0inv, modulus[64], rr[64], exponent}` as little-endian 32-bit words: 524 bytes. */
    fun androidRsaStruct(n: BigInteger, exponent: Int): ByteArray {
        val words = 64
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32.subtract(n.mod(r32).modInverse(r32)).toLong() // -1/n[0] mod 2^32
        val rr = BigInteger.ONE.shiftLeft(2048 * 2).mod(n)
        val out = java.nio.ByteBuffer.allocate(4 + 4 + 4 * words + 4 * words + 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        out.putInt(words).putInt(n0inv.toInt())
        fun le(v: BigInteger) { val b = v.toByteArray(); for (i in 0 until 256) out.put(if (i < b.size) b[b.size - 1 - i] else 0) }
        le(n); le(rr)
        out.putInt(exponent)
        return out.array()
    }
}
