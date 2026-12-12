/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.baba.callvault.integrations.adb.AutoBlocker
import com.baba.callvault.utils.AppLogger

/**
 * Where the user turns Samsung Auto Blocker off (BabApps #418): Samsung's own screen when it is there
 * (`com.samsung.android.rampart/.ui.MainSettingActivity`, seen on One UI 8), else the Security settings.
 * The package is visible through the manifest's `<queries>`; the choice is made when the intent is built, because a
 * PendingIntent cannot fall back when it fires.
 */
object AutoBlockerSettings {

    private const val TAG = "CV:AutoBlockerSettings"
    internal val RAMPART_SCREEN = ComponentName(AutoBlocker.PACKAGE, "com.samsung.android.rampart.ui.MainSettingActivity")

    fun intent(context: Context): Intent {
        val own = Intent().setComponent(RAMPART_SCREEN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // The screen must exist AND be exported: a notification tap on one that is not would do nothing at all.
        val found = runCatching { context.packageManager.getActivityInfo(RAMPART_SCREEN, 0).let { it.exported && it.enabled } }.getOrDefault(false)
        return if (found) own else fallback()
    }

    private fun fallback(): Intent = Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun pendingIntent(context: Context, requestCode: Int): PendingIntent =
        PendingIntent.getActivity(context, requestCode, intent(context), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** Opens it; if Samsung's screen refuses to start (not exported, renamed), the Security settings, then all Settings. */
    fun open(context: Context) {
        val candidates = listOf(intent(context), fallback(), Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        for (candidate in candidates) {
            if (runCatching { context.startActivity(candidate) }
                    .onFailure { AppLogger.w(TAG, "Could not open $candidate: ${it.message}") }.isSuccess) return
        }
    }
}
