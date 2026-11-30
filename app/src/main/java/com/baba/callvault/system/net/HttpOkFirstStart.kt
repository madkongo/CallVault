/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.net

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.utils.DurablePrefs

/**
 * The first-start Home card of the http OK (W3-G13 §16.5, carried to G12-C): an existing user whose saved custom server is http and
 * needs the OK learns it on Home before the next call is transcribed, not at the next failed attempt. At app start, off the main
 * thread and once, the saved address is classified; one that needs the OK is remembered by its origin, and [shown] keeps the card up
 * until the OK is given for that origin or the address changes. A name that did not resolve is not an answer: nothing is settled, and
 * the next start looks again (Q1).
 */
@DurablePrefs(offMain = "run() is called from the app-start IO coroutine; the readers only read")
object HttpOkFirstStart {

    private const val FILE = "cv_http_ok_card"
    private const val KEY_DONE = "first_start_done"
    private const val KEY_ORIGIN = "origin"

    /** Looks once, when the user has a custom http server; true when the card is now owed. Blocking (a name lookup). */
    fun run(context: Context): Boolean {
        val app = context.applicationContext
        val file = app.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (file.getBoolean(KEY_DONE, false)) return false
        val prefs = AppPreferences(app)
        if (prefs.getTranscriptionService() != TranscriptionService.CUSTOM) return settle(file, null)
        val url = prefs.getTranscriptionCustomBaseUrl()
        if (url.isBlank() || url.trim().startsWith("https://", ignoreCase = true)) return settle(file, null)
        return when (val status = CustomServerNet.status(app, url)) {
            is CleartextConsent.Status.Ask -> settle(file, status.origin)
            CleartextConsent.Status.Unresolved -> false // not an answer: look again at the next start
            else -> settle(file, null)
        }
    }

    private fun settle(file: android.content.SharedPreferences, origin: String?): Boolean {
        file.edit().putBoolean(KEY_DONE, true).apply { if (origin != null) putString(KEY_ORIGIN, origin) }.commit()
        return origin != null
    }

    /**
     * Is the card up now: an origin was remembered, it is still the saved address, and no OK is stored for it. Reads only preferences.
     * Null when they cannot be read (unknown, never "no card").
     */
    fun shown(context: Context): Boolean? = runCatching {
        val app = context.applicationContext
        val origin = app.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_ORIGIN, null) ?: return@runCatching false
        val prefs = AppPreferences(app)
        CleartextConsent.originOf(prefs.getTranscriptionCustomBaseUrl()) == origin && prefs.getCustomHttpConsentOrigin() != origin
    }.getOrNull()

    internal fun forgetForTest(context: Context) {
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().clear().commit()
    }
}
