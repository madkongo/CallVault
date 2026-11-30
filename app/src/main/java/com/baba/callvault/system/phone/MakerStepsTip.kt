/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.phone

import android.content.Context
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The Home tip for the maker's background steps (W3-G08 §4.1, M4). Shown only when a probe resolved a maker screen on this phone
 * ([MakerBackgroundScreens.resolve]; no brand gate) and the user has answered neither "Done" (confirmed) nor "Not now". Both answers are
 * kept per install in `cv_maker_steps`; the Settings row stays whatever the answer. Not exported: a per-phone nag state, like
 * `cv_optional_perms`, so no setting-decision row.
 *
 * Unknown always means no tip (an unreadable answer never nags) and is told once per process; a failed write leaves the tip to show again.
 */
object MakerStepsTip {

    internal interface Store {
        fun confirmed(): Boolean
        fun notNow(): Boolean

        /** True when the write was committed. */
        fun writeConfirmed(): Boolean
        fun writeNotNow(): Boolean
    }

    private const val FILE = "cv_maker_steps"
    private const val KEY_CONFIRMED = "confirmed"
    private const val KEY_NOT_NOW = "not_now"

    private class PrefsStore(context: Context) : Store {
        private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        override fun confirmed() = prefs.getBoolean(KEY_CONFIRMED, false)
        override fun notNow() = prefs.getBoolean(KEY_NOT_NOW, false)
        override fun writeConfirmed() = prefs.edit().putBoolean(KEY_CONFIRMED, true).commit()
        override fun writeNotNow() = prefs.edit().putBoolean(KEY_NOT_NOW, true).commit()
    }

    private val toldUnreadable = AtomicBoolean(false)

    /** The table as a pure function: a resolved screen and no answer. A missing or unreadable [store] shows nothing. */
    internal fun shouldShow(screenResolved: Boolean, store: Store?, context: Context? = null): Boolean {
        if (!screenResolved || store == null) return false
        return try {
            !store.confirmed() && !store.notNow()
        } catch (e: RuntimeException) {
            if (context != null) tellUnreadable(context)
            false
        }
    }

    /** Off the main thread (a preference file is read). */
    fun shouldShow(context: Context, screenResolved: Boolean): Boolean =
        shouldShow(screenResolved, if (screenResolved) PrefsStore(context) else null, context)

    /** "Done". Off the main thread: it commits. False = not saved, so the tip shows again (the safe side). */
    fun confirm(context: Context): Boolean = confirm(PrefsStore(context), context)

    /** "Not now". Off the main thread. */
    fun notNow(context: Context): Boolean = notNow(PrefsStore(context), context)

    internal fun confirm(store: Store, context: Context): Boolean = saved(context) { store.writeConfirmed() }

    internal fun notNow(store: Store, context: Context): Boolean = saved(context) { store.writeNotNow() }

    private fun saved(context: Context, write: () -> Boolean): Boolean {
        val ok = try {
            write()
        } catch (e: RuntimeException) {
            false
        }
        if (!ok) UsbDebuggingEvents.record(context, SafeLine.of(SystemLines.MAKER_TIP_NOT_SAVED))
        return ok
    }

    /** One line per process: a stuck read would otherwise repeat at every resume of Home. */
    private fun tellUnreadable(context: Context) {
        if (toldUnreadable.compareAndSet(false, true)) UsbDebuggingEvents.record(context, SafeLine.of(SystemLines.MAKER_TIP_UNREADABLE))
    }

    internal fun forgetForTest() = toldUnreadable.set(false)
}
