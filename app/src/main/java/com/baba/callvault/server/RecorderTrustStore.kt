/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context
import android.provider.Settings
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The app's side of the recorder's trust (W3-G13 §3.1, §17): a per-install secret that only a recorder this app started carries,
 * and the record of the one fallback recorder that was started without it because ADB passed none on this phone.
 *
 * Both live in the no-backup prefs file [PREFS] (every sharedpref domain is excluded from cloud and Android 11 backup; the
 * device-transfer rules name only the transcript database). `cv_recorder_trust` must never join `AppPreferences.EXPORTABLE_KEYS`:
 * a secret that travelled to another phone would trust nothing there. A reinstall or clear data makes a new secret.
 *
 * Every write is `commit()` (a durable fact); every method that writes runs off the main looper (launch threads, the provider's binder
 * threads, app-start background work). Reading never creates.
 */
object RecorderTrustStore {
    const val PREFS = "cv_recorder_trust"
    private const val KEY_SECRET = "install_secret"
    private const val KEY_CHANNEL_FAILED = "channel_failed"

    @Volatile
    private var cachedSecret: String? = null

    /** The secret, created on first use; null when the prefs cannot be read or written (callers then keep today's uid rule). */
    fun secretOrCreate(context: Context): String? {
        cachedSecret?.let { return it }
        synchronized(this) {
            cachedSecret?.let { return it }
            val prefs = runCatching { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }.getOrNull() ?: return null
            val stored = runCatching { prefs.getString(KEY_SECRET, null) }.getOrNull()
            if (SecretText.isWellFormed(stored)) return stored.also { cachedSecret = it }
            val fresh = newSecret()
            val saved = runCatching { prefs.edit().putString(KEY_SECRET, fresh).commit() }.getOrDefault(false)
            return if (saved) fresh.also { cachedSecret = it } else null
        }
    }

    /** The secret when it already exists and reads; never creates (the provider's check must not write on a binder thread). */
    fun secretIfPresent(context: Context): String? {
        cachedSecret?.let { return it }
        val stored = runCatching { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SECRET, null) }.getOrNull()
        return stored?.takeIf { SecretText.isWellFormed(it) }?.also { cachedSecret = it }
    }

    internal fun newSecret(): String {
        val bytes = ByteArray(SecretText.LENGTH / 2)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    // ----- the fallback recorder's record (M1) -----

    /** The persisted record, or null when none, unreadable or damaged. */
    fun channelFailed(context: Context): ChannelFailedRecord? =
        runCatching { ChannelFailedRecord.decode(prefs(context).getString(KEY_CHANNEL_FAILED, null)) }.getOrNull()

    /** Writes the record durably. True only when it was committed: a launch that cannot persist it must not run the fallback. */
    fun writeChannelFailed(context: Context, record: ChannelFailedRecord): Boolean =
        runCatching { prefs(context).edit().putString(KEY_CHANNEL_FAILED, record.encode()).commit() }.getOrDefault(false)

    /**
     * M2: the record is cleared only when the DEAD binder's pid is the recorded one. One death recipient serves every binder we are
     * handed, so a death says only "a recorder died": our own successor, delivered after an app restart, must never be refused
     * because an older recorder's death cleared its record.
     */
    fun clearChannelFailedIfPid(context: Context, deadPid: Int): Boolean {
        val rec = channelFailed(context) ?: return false
        if (rec.pid != deadPid) return false
        return runCatching { prefs(context).edit().remove(KEY_CHANNEL_FAILED).commit() }.getOrDefault(false)
    }

    /** A successor of the fallback daemon takes over the record (same boot, new pid and start time). */
    fun replaceChannelFailed(context: Context, record: ChannelFailedRecord): Boolean = writeChannelFailed(context, record)

    /** An equal-secret delivery or a different boot ends the record (§17.1). */
    fun clearChannelFailed(context: Context): Boolean =
        runCatching { prefs(context).edit().remove(KEY_CHANNEL_FAILED).commit() }.getOrDefault(false)

    /** Settings.Global.BOOT_COUNT, or -1 when unreadable (a record is then never matched). */
    fun bootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrDefault(-1)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun forgetForTest() {
        cachedSecret = null
    }
}

/**
 * M1: "write the pid record BEFORE any delivery can be judged". The launcher opens this window before it starts a fallback launch and
 * the launch drain closes it once the daemon's pid line is read and the record is committed. A delivery that carries no secret while
 * the window is open waits here (bounded) for the record, so the record is never written after a refusal.
 */
object FallbackLaunchWindow {
    @Volatile
    private var latch: CountDownLatch? = null

    fun open() {
        latch = CountDownLatch(1)
    }

    /** The record is committed, or the launch ended without one. */
    fun close() {
        latch?.countDown()
    }

    fun isOpen(): Boolean = latch?.let { it.count > 0 } == true

    /** True once the window is closed (or was never open); false when [timeoutMs] passed first. */
    fun await(timeoutMs: Long): Boolean = latch?.await(timeoutMs, TimeUnit.MILLISECONDS) ?: true

    internal fun forgetForTest() {
        latch?.countDown()
        latch = null
    }
}
