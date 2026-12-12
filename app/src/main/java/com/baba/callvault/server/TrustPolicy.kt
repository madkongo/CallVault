/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.utils.safelog.LogKeyed

/**
 * W3-G13 §17.2: why the app took, spared or sent away a recorder that delivered its binder. A closed list: each word is said on the
 * always-on log (typed, no values) and counted, and the refusals are told to the user ([TrustNotices]).
 */
enum class DeliveryCause(override val logKey: String, val refusal: Boolean) : LogKeyed {
    /** A different, well-formed install secret: another install, a work-profile twin, an imposter, or a clear-data leftover. */
    FOREIGN_SECRET("foreign-secret", true),
    MALFORMED_SECRET("malformed-secret", true),

    /** No secret, and not our own launch: no fallback record, no successor nonce. */
    NO_SECRET_NOT_OUR_LAUNCH("no-secret", true),

    /** A live recorder is held and the delivery came from another process. */
    NOT_HELD_PID("not-held-pid", true),

    /** Taken without a secret because ADB passed none on this phone and the launch pid matches (M1). Not a refusal. */
    KEY_CHANNEL_FAILED("key-channel-failed", false),

    /** The app's own secret could not be read: today's uid rule stays. Not a refusal. */
    SECRET_UNREADABLE("secret-unreadable", false),

    /** An older daemon's redelivery: spared, never armed, replaced after its call (today's STALE_APK). Not a refusal. */
    STALE_SPARED("stale-spared", false),
}

/** What the app does with one delivery. [cause] is null for an ordinary accept. */
sealed interface TrustVerdict {
    val cause: DeliveryCause?

    data class Accept(override val cause: DeliveryCause? = null) : TrustVerdict
    data class Refuse(override val cause: DeliveryCause) : TrustVerdict

    /** Not armed and not refused: the old daemon finishes the call it may be on. */
    data object Spare : TrustVerdict {
        override val cause: DeliveryCause = DeliveryCause.STALE_SPARED
    }
}

/** Everything [DeliveryJudge] decides from. Built by the provider from the delivery and the app's own state. */
data class DeliveryFacts(
    /** The delivery install-secret extra; null when absent. */
    val extraSecret: String?,
    /** The app's own secret; null when its prefs could not be read. */
    val ownSecret: String?,
    /** A redelivery whose `EXTRA_HOST_APK` is not the installed APK (DaemonReuse STALE_APK). */
    val staleRedelivery: Boolean,
    /** The nonce is the one the app made and has not used or expired (checked without using it up). */
    val successorNonceValid: Boolean,
    /** A fallback record exists, is unexpired, same boot, and the calling pid and its start time are the recorded ones. */
    val channelFailedMatches: Boolean,
    /** A recorder is held and answers a ping, and this delivery is not from its pid. */
    val heldElsewhere: Boolean,
)

/** W3-G13 §17.2's table, as one pure function: the same answer in every mode, no I/O, no clock. */
object DeliveryJudge {

    fun judge(f: DeliveryFacts): TrustVerdict {
        val own = f.ownSecret ?: return TrustVerdict.Accept(DeliveryCause.SECRET_UNREADABLE)
        val extra = f.extraSecret
        if (extra != null) {
            if (!SecretText.isWellFormed(extra)) return TrustVerdict.Refuse(DeliveryCause.MALFORMED_SECRET)
            if (!SecretText.equal(extra, own)) return TrustVerdict.Refuse(DeliveryCause.FOREIGN_SECRET)
            return if (f.heldElsewhere && !f.successorNonceValid) TrustVerdict.Refuse(DeliveryCause.NOT_HELD_PID) else TrustVerdict.Accept()
        }
        // Absent from here on.
        if (f.staleRedelivery) return TrustVerdict.Spare
        if (f.successorNonceValid) return TrustVerdict.Accept()
        if (f.heldElsewhere) return TrustVerdict.Refuse(DeliveryCause.NOT_HELD_PID)
        if (f.channelFailedMatches) return TrustVerdict.Accept(DeliveryCause.KEY_CHANNEL_FAILED)
        return TrustVerdict.Refuse(DeliveryCause.NO_SECRET_NOT_OUR_LAUNCH)
    }
}

/** The secret's text: 32 lower-case hex characters. Hand-written scans only (G13: no new regex). */
object SecretText {
    const val LENGTH = 32

    fun isWellFormed(s: String?): Boolean = s != null && s.length == LENGTH && s.all { it in '0'..'9' || it in 'a'..'f' }

    /** Constant-time compare, so a guess cannot be tuned by timing. */
    fun equal(a: String, b: String): Boolean = java.security.MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /** The signing-certificate hash (SHA-256, lower-case hex, 64 characters). */
    fun isCertHash(s: String?): Boolean = s != null && s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }
}

/**
 * The fallback daemon's record (M1, R4-L1): the pid it printed, its process start time, the boot, and when it was written. Accepted
 * only while every part matches and it has not expired; cleared with its binder's death (M2) and on a different boot.
 */
data class ChannelFailedRecord(val pid: Int, val startTicks: Long, val bootCount: Int, val writtenAtMs: Long) {

    fun encode(): String = "$pid:$startTicks:$bootCount:$writtenAtMs"

    /** True when [callingPid] (the binder's caller), the daemon's own [reportedStartTicks], this [boot] and [nowMs] all agree. */
    fun matches(callingPid: Int, reportedStartTicks: Long?, boot: Int, nowMs: Long): Boolean =
        boot >= 0 && bootCount == boot && pid == callingPid && reportedStartTicks != null && reportedStartTicks == startTicks &&
            nowMs - writtenAtMs in 0..EXPIRES_MS

    companion object {
        /** A fallback daemon older than this is no longer proven by its record; the launcher replaces it. */
        const val EXPIRES_MS = 7L * 24 * 60 * 60 * 1000

        fun decode(text: String?): ChannelFailedRecord? {
            val parts = text?.split(':') ?: return null
            if (parts.size != 4) return null
            return ChannelFailedRecord(
                parts[0].toIntOrNull() ?: return null,
                parts[1].toLongOrNull() ?: return null,
                parts[2].toIntOrNull() ?: return null,
                parts[3].toLongOrNull() ?: return null,
            )
        }
    }
}

/** What the launch stream prints (W3-G13 §17.1): `cv:pid:<pid>:<startTicks>` and `cv:nosecret`. Anything holding the secret is dropped. */
object LaunchMarkers {
    const val NO_SECRET = "cv:nosecret"
    private const val PID_PREFIX = "cv:pid:"

    data class Pid(val pid: Int, val startTicks: Long)

    sealed interface Reading {
        data class Marker(val pid: Pid?, val noSecret: Boolean) : Reading
        data object HoldsSecret : Reading
        data object Other : Reading
    }

    fun read(line: String, secret: String?): Reading {
        if (secret != null && secret.isNotEmpty() && line.contains(secret)) return Reading.HoldsSecret
        val t = line.trim()
        if (t == NO_SECRET) return Reading.Marker(null, true)
        if (!t.startsWith(PID_PREFIX)) return Reading.Other
        val parts = t.substring(PID_PREFIX.length).split(':')
        if (parts.size != 2) return Reading.Other
        val pid = parts[0].toIntOrNull()?.takeIf { it > 0 } ?: return Reading.Other
        val ticks = parts[1].toLongOrNull()?.takeIf { it >= 0 } ?: return Reading.Other
        return Reading.Marker(Pid(pid, ticks), false)
    }
}

/** A process's start time (field 22 of /proc/<pid>/stat, clock ticks since boot), read from the text of that file. */
object StartTicks {
    /** Fields after the `(comm)` part: comm can hold spaces and brackets, so the last ')' is the anchor. */
    fun parse(stat: String?): Long? {
        val close = stat?.lastIndexOf(')') ?: return null
        if (close < 0) return null
        val rest = stat.substring(close + 1).trim().split(' ')
        // After comm: field 3 is state, so field 22 is index 19.
        return rest.getOrNull(19)?.toLongOrNull()?.takeIf { it >= 0 }
    }
}
