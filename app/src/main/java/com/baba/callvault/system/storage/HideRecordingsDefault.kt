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
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines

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

    /** Why [settle] decided as it did, for the always-on line (round 2, M2). */
    enum class Why { NEW_INSTALL, VALUE_STORED, EXISTING_INSTALL }

    /** The two answers of the card, for the always-on line. */
    enum class CardAnswer { TURN_ON, NOT_NOW }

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
        val fresh = !stored && install() == Install.FRESH
        val why = if (stored) Why.VALUE_STORED else if (fresh) Why.NEW_INSTALL else Why.EXISTING_INSTALL
        val outcome = if (fresh) {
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
        note(context, SafeLine.of(UiLines.HIDE_DEFAULT_SETTLED, Arg.code(outcome), Arg.code(why)))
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
        note(app, SafeLine.of(UiLines.HIDE_CARD_ANSWER, Arg.code(CardAnswer.TURN_ON)))
        end(app)
    }

    /** "Not now": the card is gone for good; the setting is unchanged. */
    fun decline(context: Context) {
        val app = context.applicationContext
        note(app, SafeLine.of(UiLines.HIDE_CARD_ANSWER, Arg.code(CardAnswer.NOT_NOW)))
        end(app)
    }

    /** One always-on line (it runs before AppLogger.init, so the ordinary log alone could drop it). Never throws. */
    private fun note(context: Context, line: SafeLine) {
        runCatching { CallEndLog.record(context, line) }
    }

    private fun end(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean(KEY_SUGGEST, false) }
    }

    private fun realInstall(context: Context): Install {
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val setupDone = runCatching { AppPreferences(context).isWizardCompleted() }.getOrDefault(true)
        return installOf(info?.firstInstallTime, info?.lastUpdateTime, setupDone)
    }
}
