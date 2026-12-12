/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ApplicationExitInfo
import com.baba.callvault.system.health.ExitEvents.Event
import com.baba.callvault.system.health.ExitEvents.Kind

/**
 * The phone stopping CallVault in the background, counted as ANCHORED kill events (the main process died while the keep-alive held it)
 * and told when it repeats (W3-G07 §5.5, NH3). Pure. Swipes, crashes, update kills and cached evictions are never here
 * ([ExitEvents]). Three or more in 24 hours is one message: through the keep-alive-down notice (4741) while that notice is up, else a
 * Home card, so no stand-down is silent either way.
 */
object KillReport {

    const val MIN_EVENTS = 3
    const val WINDOW_MS = 24L * 60 * 60 * 1000

    /** The words the message gives for the cause. */
    enum class Reason { LOW_MEMORY, BATTERY_MANAGER, RESOURCES, SEVERAL }

    data class Message(val count: Int, val reason: Reason, val newestAtMillis: Long)

    enum class Surface { NONE, HOME_CARD, DOWN_NOTICE }

    /** The anchored kill events of the last 24 hours, newest first. */
    fun recent(events: List<Event>, nowMillis: Long): List<Event> =
        events.filter { it.kind == Kind.BACKGROUND_KILL && nowMillis - it.atMillis in 0..WINDOW_MS && !isNamedPhoneKill(it) }
            .sortedByDescending { it.atMillis }

    /**
     * A kill the phone's own feature is named in (SmartClean, a lock-screen clean, an iAware low-memory kill ...): [OemKillNotice] tells it
     * from the first one (BabApps #533), so this card does not count it a second time. A plain memory kill with no phone tag stays here.
     */
    fun isNamedPhoneKill(event: Event): Boolean = when (val cause = OemKillText.classify(event.reason, event.description, event.importance)) {
        is OemKillText.ExitCause.OemAuto, is OemKillText.ExitCause.OemGesture -> true
        is OemKillText.ExitCause.Memory -> cause.maker != null
        else -> false
    }

    /** The message, or null: unreadable history, fewer than [MIN_EVENTS], or every one already dismissed (a newer event shows it again). */
    fun decide(events: List<Event>?, nowMillis: Long, dismissedAtMillis: Long): Message? {
        if (events == null) return null
        val recent = recent(events, nowMillis)
        if (recent.size < MIN_EVENTS) return null
        val newest = recent.first().atMillis
        if (newest <= dismissedAtMillis) return null
        return Message(recent.size, reasonOf(recent), newest)
    }

    fun reasonOf(events: List<Event>): Reason {
        val each = events.map {
            when (it.reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY -> Reason.LOW_MEMORY
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> Reason.RESOURCES
                else -> Reason.BATTERY_MANAGER
            }
        }.distinct()
        return each.singleOrNull() ?: Reason.SEVERAL
    }

    /** Where the message goes. [downNoticeUp] null (the notification list was unreadable) shows the card: at worst twice, never neither. */
    fun surface(message: Message?, downNoticeUp: Boolean?): Surface = when {
        message == null -> Surface.NONE
        downNoticeUp == true -> Surface.DOWN_NOTICE
        else -> Surface.HOME_CARD
    }
}
