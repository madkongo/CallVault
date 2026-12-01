/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext

/**
 * The tap on the "tap to finish the update" notice (W3-G17 2.5). No UI: it asks the call gate and, only when no call is up, shows
 * the system install dialog. A call up (or an unreadable gate) gives a toast and puts the notice back, so nothing installs during a
 * call even if the user taps late. Not exported: the only producer of its extras is our own immutable PendingIntent, so the intent
 * it launches is the one PackageInstaller handed us. It keeps no state and opens no storage of its own: [UpdateConfirmFlow] does.
 */
class UpdateConfirmActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = applicationContext
        @Suppress("DEPRECATION")
        val confirm = intent.getParcelableExtra<Intent>(EXTRA_CONFIRM)
        val sessionId = intent.getIntExtra(EXTRA_SESSION_ID, UpdateInstallReceiver.NO_SESSION)
        if (confirm == null) {
            UpdateConfirmFlow.onExtrasMissing(app)
            finish()
            return
        }
        UpdateConfirmFlow.askGate(app) { action ->
            if (action == UpdateConfirmFlow.Action.OPEN) open(confirm, sessionId) else hold(app, confirm, sessionId)
            finish()
        }
    }

    // The intent is the installer's own, carried by our immutable PendingIntent (see the class text).
    @SuppressLint("UnsafeIntentLaunch")
    private fun open(confirm: Intent, sessionId: Int) {
        val app = applicationContext
        runCatching { startActivity(confirm) }
            .onSuccess { if (sessionId != UpdateInstallReceiver.NO_SESSION) UpdateConfirmWatch.arm(app, sessionId) }
            .onFailure { UpdateConfirmFlow.onOpenFailed(app, sessionId, it) }
    }

    private fun hold(app: Context, confirm: Intent, sessionId: Int) {
        Toast.makeText(app, LocalizedContext.of(app).getString(R.string.update_confirm_after_call), Toast.LENGTH_LONG).show()
        // Auto-cancel removed the notice when it was tapped: put the same one back.
        UpdateNotifications.showConfirm(app, confirm, sessionId)
    }

    companion object {
        const val EXTRA_CONFIRM = "com.baba.callvault.update.CONFIRM_INTENT"
        const val EXTRA_SESSION_ID = "com.baba.callvault.update.SESSION_ID"
    }
}
