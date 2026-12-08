/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.storage

import android.content.Context
import androidx.core.content.edit
import com.baba.callvault.data.AppPreferences

/**
 * Security review 2.5.2, E1 (owner decision 2026-12-08): "Hide recordings" is ON for new installs, and nothing changes for anyone else.
 *
 * Decided once per install, at the first app start of a version with this code, before anything reads the setting:
 *  - a fresh install (no stored value, first install time equal to last update time, setup not finished): ON is written;
 *  - every other install keeps what it had: a stored value is never touched, and an existing install with none gets OFF written,
 *    the value it always had. Install times that cannot be read count as an existing install (nothing changes).
 *  - an existing install whose recordings are not hidden gets ONE suggestion card on Home ([suggestionShown]); "Turn on" goes through
 *    the same code as the Settings switch ([accept]), and either answer ends it for good.
 *
 * Precedent for telling a fresh install from an update: BatteryAllowList.RealProbes.updatedSinceInstall.
 */
object HideRecordingsDefault {

    enum class Install { FRESH, EXISTING }

    enum class Outcome { ALREADY_SETTLED, ON_FOR_NEW_INSTALL, UNCHANGED }

    private const val PREFS = "hide_recordings_default"
    private const val KEY_SETTLED = "settled"
    private const val KEY_SUGGEST = "suggest_pending"
    private const val SETTING_KEY = "hide_recordings"

    /** A fresh install only on positive evidence: both times read, equal, and setup never finished. */
    fun installOf(firstInstallMs: Long?, lastUpdateMs: Long?, setupDone: Boolean): Install =
        if (firstInstallMs != null && lastUpdateMs != null && firstInstallMs == lastUpdateMs && !setupDone) Install.FRESH else Install.EXISTING

    /** Runs once per install; later calls do nothing. Main thread is fine: two small prefs reads and one package-info read. */
    fun settle(context: Context, install: () -> Install = { realInstall(context) }): Outcome {
        val own = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (own.getBoolean(KEY_SETTLED, false)) return Outcome.ALREADY_SETTLED
        val prefs = AppPreferences(context)
        // Whether a value is stored (an answer, an import): the exported settings hold only stored keys. One read, once per install.
        val stored = prefs.currentSettings().containsKey(SETTING_KEY)
        val outcome = if (!stored && install() == Install.FRESH) {
            prefs.setHideRecordingsEnabled(true)
            Outcome.ON_FOR_NEW_INSTALL
        } else {
            // The value this install already behaves by, written down so a later change of the default can never move it.
            if (!stored) prefs.setHideRecordingsEnabled(prefs.isHideRecordingsEnabled())
            Outcome.UNCHANGED
        }
        own.edit {
            putBoolean(KEY_SUGGEST, outcome == Outcome.UNCHANGED && !prefs.isHideRecordingsEnabled())
            putBoolean(KEY_SETTLED, true)
        }
        return outcome
    }

    /** Whether Home shows the one-time card: suggested, and the user has not turned the setting on some other way meanwhile. */
    fun suggestionShown(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SUGGEST, false) &&
            !AppPreferences(context).isHideRecordingsEnabled()

    /** "Turn on": exactly the Settings switch (SettingsViewModel.setHideRecordingsEnabled), then the card is gone for good. */
    fun accept(context: Context) {
        val app = context.applicationContext
        AppPreferences(app).setHideRecordingsEnabled(true)
        HideRecordings.applyAsync(app)
        end(app)
    }

    /** "Not now": the card is gone for good; the setting is unchanged. */
    fun decline(context: Context) = end(context.applicationContext)

    private fun end(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean(KEY_SUGGEST, false) }
    }

    private fun realInstall(context: Context): Install {
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val setupDone = runCatching { AppPreferences(context).isWizardCompleted() }.getOrDefault(true)
        return installOf(info?.firstInstallTime, info?.lastUpdateTime, setupDone)
    }
}
