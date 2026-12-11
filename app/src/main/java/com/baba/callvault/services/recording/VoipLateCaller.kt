/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

/**
 * A caller learned after the recording started, and how it reaches the file name.
 *
 * The name is first asked for the instant the audio mode flips to a call, which can be before the
 * VoIP app has posted its call notification — the only place the name exists. The file is published
 * only when the call ends, so a name found a few seconds in goes into the name it is published
 * under; nothing is renamed.
 */
object VoipLateCaller {

    /**
     * When to ask again, from the start of the recording. Early enough to catch a notification
     * posted a moment after the audio, late enough that a slow app still gets a chance, and over
     * before a short call ends — the notification is usually gone by the time the end is detected.
     */
    val RETRY_DELAYS_MS: List<Long> = listOf(3_000L, 8_000L, 20_000L)

    /**
     * How long apart the identity job's two reads are when a read can only act as one of a pair (a late discard of a
     * switched-off app, a relabel). Throwing a recording away mid-call costs the whole call, so one read is not enough.
     */
    const val CONFIRM_DELAY_MS: Long = 1_000L

    /** The marker every VoIP file name carries, with or without an app after it. */
    private val VOIP_MARKER = Regex("""_voip(-[^_.]+)?(_[^.]+)?(\.[A-Za-z0-9]+)$""")

    /**
     * [fileName] with [app] on its marker — `{stamp}_voip-{app}[_{caller}].ext` — when it has none.
     *
     * For an app identified after the recording started: Telegram's call audio appears about 2.5 s
     * after the audio mode flips, past the start-time lookup. [app] must already be safe for a file
     * name. A name that already has an app, a blank app, or a name that is not a VoIP recording's is
     * returned unchanged.
     */
    fun withApp(fileName: String, app: String): String {
        val label = app.trim()
        if (label.isEmpty()) return fileName
        val match = VOIP_MARKER.find(fileName) ?: return fileName
        val (existing, caller, extension) = match.destructured
        if (existing.isNotEmpty()) return fileName
        return fileName.substring(0, match.range.first) + "_voip-$label" + caller + extension
    }

    /**
     * [fileName] with `_in` / `_out` just before its `_voip` marker — `{stamp}_out_voip-{App}[_{caller}].ext`
     * (BabApps item 113). The slot is structural (right before the marker), so a caller called "in" is
     * never read as a direction. A null [token], a name that already has one, or a name that is not a
     * VoIP recording's is returned unchanged.
     */
    fun withDirection(fileName: String, token: String?): String {
        if (token == null) return fileName
        val match = VOIP_MARKER.find(fileName) ?: return fileName
        val before = fileName.substring(0, match.range.first)
        if (before.endsWith("_in") || before.endsWith("_out")) return fileName
        return before + "_$token" + fileName.substring(match.range.first)
    }

    /**
     * [fileName] with [caller] in its caller slot — `{stamp}_voip[-App]_{caller}.ext` — when the slot
     * is empty. A name that already has a caller, a blank caller, or a name that is not a VoIP
     * recording's is returned unchanged.
     */
    fun withCaller(fileName: String, caller: String): String {
        val who = caller.trim()
        if (who.isEmpty()) return fileName
        val match = VOIP_MARKER.find(fileName) ?: return fileName
        val (app, existing, extension) = match.destructured
        if (existing.isNotEmpty()) return fileName
        return fileName.substring(0, match.range.first) + "_voip$app" + "_$who" + extension
    }

    /** [fileName] with [app] on its marker, replacing an app already there (G03-A, M5). A blank [app] changes nothing. */
    fun withAppReplaced(fileName: String, app: String): String {
        val label = app.trim()
        if (label.isEmpty()) return fileName
        val match = VOIP_MARKER.find(fileName) ?: return fileName
        val (_, caller, extension) = match.destructured
        return fileName.substring(0, match.range.first) + "_voip-$label" + caller + extension
    }

    /**
     * The name a call is published under: [startName] with what was learned late filled in. [label] is the identity job's
     * app label (G03-A, M5): it replaces the start's app, since a later CONFIRMED read outranks the start's capture owner.
     * Null/blank leaves it as is.
     */
    fun finalName(startName: String, label: String?, caller: String?, directionToken: String?): String {
        val withApp = label?.let { withAppReplaced(startName, it) } ?: startName
        val withCaller = caller?.let { withCaller(withApp, it) } ?: withApp
        return withDirection(withCaller, directionToken)
    }
}
