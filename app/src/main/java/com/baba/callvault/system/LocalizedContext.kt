/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatDelegate
import com.baba.callvault.data.AppPreferences
import java.util.Locale

/**
 * A context whose strings follow the language chosen inside CallVault (Settings > Language), else the phone's.
 *
 * The per-app language is applied by Android to activities; a service, a worker or a bare application context
 * can still format text in the system language. A notification built from such a context came out in English
 * next to Chinese ones on a Chinese-language app (BabApps item 123). Every notification's text goes through
 * [of]; `NotificationTextLocaleGuardTest` fails when a builder reads strings from a context that skipped it.
 */
object LocalizedContext {

    /** The app's chosen locale, or null when none is set (the phone's language then applies). */
    fun appLocale(base: Context): Locale? {
        val fromCompat = runCatching {
            AppCompatDelegate.getApplicationLocales().takeIf { !it.isEmpty }?.get(0)
        }.getOrNull()
        // AppCompat only knows the locale it was told about in this process; on Android 13+ ask the system,
        // which is where setApplicationLocales stores it.
        // An API-availability check, not a behaviour gate: LocaleManager exists from API 33.
        val systemKnows = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        val systemRead = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) readSystem(base) else SystemRead.Unread
        val fromSystem = (systemRead as? SystemRead.Has)?.locale
        val prefs = runCatching { AppPreferences(base) }.getOrNull()
        // Below Android 13 nothing else remembers the choice in a process that never opened an activity (a
        // boot, a worker, a notification after an update): AppCompat answers only once an activity loaded it
        // (review C143). On 13+ the mirror follows the system's own answer, so a language reset in Android's
        // settings does not leave a stale tag that a downgrade or a backup restore would replay (O3, BabApps #441).
        prefs?.let { apply(it, mirrorAction(systemKnows, fromCompat, systemRead, noneConfirmed = noneStreak.confirms(systemRead, android.os.SystemClock.elapsedRealtime()))) }
        return resolve(fromCompat, fromSystem, prefs?.getAppLanguageTag(), systemKnows)
    }

    /** The system's per-app language. A throw or a missing service is [SystemRead.Unread], never "none". */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun readSystem(base: Context): SystemRead {
        val locales = runCatching { base.getSystemService(LocaleManager::class.java)?.applicationLocales }.getOrNull()
            ?: return SystemRead.Unread
        return if (locales.isEmpty) SystemRead.None else SystemRead.Has(locales.get(0))
    }

    /**
     * Which locale wins: what AppCompat loaded in this process, else what Android 13+ reports, else - below
     * Android 13 only - the tag mirrored in our own preferences. On 13+ the system is the truth (the user can
     * change the per-app language in Android's settings without opening CallVault), so a mirror never overrides
     * a system that says "no per-app language".
     */
    internal fun resolve(compat: Locale?, system: Locale?, storedTag: String?, systemKnowsLocale: Boolean): Locale? {
        if (compat != null) return compat
        if (systemKnowsLocale) return system
        return storedTag?.takeIf { it.isNotEmpty() }?.let { Locale.forLanguageTag(it) }
    }

    /** What Android 13+ answered about the per-app language. */
    sealed interface SystemRead {
        data object Unread : SystemRead
        data object None : SystemRead
        data class Has(val locale: Locale) : SystemRead
    }

    /** What to do with the mirrored tag in our preferences. */
    sealed interface MirrorAction {
        data object Keep : MirrorAction
        data object Clear : MirrorAction
        data class Set(val tag: String) : MirrorAction
    }

    /**
     * Row 55 (BabApps #528): an empty answer from the system is not yet "no per-app language" (a transient empty answer at boot
     * would wipe the mirror, and several callers read within milliseconds of each other). [confirms] is true for an empty answer that
     * comes at least [gapMs] (on the clock that counts deep sleep) after the FIRST empty one of the run; any real answer or an
     * unread resets the run.
     */
    internal class NoneStreak(private val gapMs: Long = NONE_CONFIRM_GAP_MS) {
        private var firstAt = NOT_SEEN

        @Synchronized fun confirms(read: SystemRead, nowMs: Long): Boolean {
            if (read != SystemRead.None) { firstAt = NOT_SEEN; return false }
            if (firstAt == NOT_SEEN) { firstAt = nowMs; return false }
            return nowMs - firstAt >= gapMs
        }

        private companion object { const val NOT_SEEN = Long.MIN_VALUE }
    }

    /** How long after the first empty answer a later empty answer confirms "no per-app language". */
    const val NONE_CONFIRM_GAP_MS = 60_000L

    private val noneStreak = NoneStreak()

    @androidx.annotation.VisibleForTesting internal fun resetNoneStreakForTest() { noneStreak.confirms(SystemRead.Unread, 0L) }

    /**
     * On 13+ only a SUCCESSFUL system read writes: a language is mirrored, a CONFIRMED "none" ([noneConfirmed]: an empty answer a
     * minute after the first) removes the key. An unread system, or a first empty answer, changes nothing (a failed read is not "no
     * language"). Below 13, unchanged: the AppCompat answer is mirrored when there is one, and nothing is cleared.
     */
    internal fun mirrorAction(systemKnowsLocale: Boolean, compat: Locale?, system: SystemRead, noneConfirmed: Boolean = true): MirrorAction =
        if (systemKnowsLocale) {
            when (system) {
                is SystemRead.Has -> MirrorAction.Set(system.locale.toLanguageTag())
                SystemRead.None -> if (noneConfirmed) MirrorAction.Clear else MirrorAction.Keep
                SystemRead.Unread -> MirrorAction.Keep
            }
        } else {
            compat?.let { MirrorAction.Set(it.toLanguageTag()) } ?: MirrorAction.Keep
        }

    private fun apply(prefs: AppPreferences, action: MirrorAction) {
        when (action) {
            MirrorAction.Keep -> Unit
            MirrorAction.Clear -> if (prefs.getAppLanguageTag() != null) prefs.setAppLanguageTag("")
            is MirrorAction.Set -> if (prefs.getAppLanguageTag() != action.tag) prefs.setAppLanguageTag(action.tag)
        }
    }

    /**
     * [base] in the per-app language Android itself reports (13+), and in the phone's language otherwise. READ-ONLY and preference-free: it never
     * builds [AppPreferences], never reads or writes the mirrored tag (that file is credential-encrypted, and a second process must not write it).
     * For a receiver that runs before the first unlock ([com.baba.callvault.services.boot.LockedBootNotice]); everything else uses [of].
     */
    fun ofSystem(base: Context): Context {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return base
        val locale = (readSystem(base) as? SystemRead.Has)?.locale ?: return base
        return runCatching {
            val config = Configuration(base.resources.configuration)
            config.setLocale(locale)
            base.createConfigurationContext(config)
        }.getOrDefault(base)
    }

    fun of(base: Context): Context {
        val locale = appLocale(base) ?: return base
        return runCatching {
            val config = Configuration(base.resources.configuration)
            config.setLocale(locale)
            base.createConfigurationContext(config)
        }.getOrDefault(base)
    }
}
