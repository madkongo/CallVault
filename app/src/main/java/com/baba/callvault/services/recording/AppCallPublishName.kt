/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.data.recordings.AppCallNames
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.CustomFileNameTemplate
import com.baba.callvault.utils.HONOR_DIALER_TEMPLATE
import com.baba.callvault.utils.RecordingFileNameFormatter
import com.baba.callvault.utils.RecordingFileNameFormatter.FileNamePlaceholder
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LogKeyed
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AppCallNameLines
import java.util.Date
import java.util.SimpleTimeZone

/**
 * The name an app call is published under (BabApps #560): the custom template when it can carry an app call, else the fixed
 * `_voip` name, byte for byte as before. Only the final name changes: the start, staging and rescue names keep the `_voip`
 * grammar (the call path is untouched). [resolve] is pure; [atCallEnd] records the mark once, before the file is visible.
 */
object AppCallPublishName {

    private const val TAG = "CV:AppCallName"

    /** Over this many UTF-8 bytes the fixed name is kept: room under the 255-byte limit for " (n)" and " (repaired)" (D8). */
    const val MAX_NAME_BYTES = 200

    /** Why the fixed name was kept, as the closed word the call-end line prints. */
    enum class Reason(override val logKey: String) : LogKeyed {
        HONOR("honor"), INVALID("invalid"), NO_SOURCE("no_source"), NO_DATE("no_date"), LABEL("label"), LENGTH("length"),
    }

    /** [name] is the published name; [label] and [template] are set only when the template named it, else [reason] says why not. */
    data class Resolved(val name: String, val label: String?, val template: String?, val reason: Reason?)

    /** The finish of one call: what was learned late put into the `_voip` name (unchanged), then the template applied once (D2). */
    fun finisher(template: String, label: String?, caller: String?, directionToken: String?): (String) -> Resolved = { start ->
        resolve(VoipLateCaller.finalName(start, label, caller, directionToken), template)
    }

    /**
     * [legacy], the `_voip` name the call would be published under, renamed by [template] when it can carry an app call (D1): it has
     * `{source}` and the full `{date}`, it is valid, and it is not the Honor shape. The app, caller and direction are read back from
     * [legacy] itself, so the template shows exactly what the fixed name would have.
     */
    fun resolve(legacy: String, template: String): Resolved {
        fun keep(reason: Reason) = Resolved(legacy, null, null, reason)
        if (template == HONOR_DIALER_TEMPLATE) return keep(Reason.HONOR)
        if (CustomFileNameTemplate.problemOf(template) != null) return keep(Reason.INVALID)
        if (FileNamePlaceholder.SOURCE.tag !in template) return keep(Reason.NO_SOURCE)
        if (FileNamePlaceholder.DATE.tag !in template) return keep(Reason.NO_DATE)
        val parsed = RecordingsRepository.parseName(legacy)
        val label = parsed.voipApp?.let(::cleanLabel).orEmpty()
        if (label.isEmpty() || label.equals(RecordingFileNameFormatter.PHONE_SOURCE, ignoreCase = true)) return keep(Reason.LABEL)
        val startedAt = parsed.startedAtMillis ?: return keep(Reason.INVALID)
        val zone = stampZone(legacy) ?: return keep(Reason.INVALID)
        val extension = legacy.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        val name = RecordingFileNameFormatter.renderTemplate(
            template = template,
            startedAt = Date(startedAt),
            direction = when (parsed.direction) {
                RecordingDirection.INCOMING -> "in"
                RecordingDirection.OUTGOING -> "out"
                null -> ""
            },
            phone = "",
            contact = parsed.contactName?.let(RecordingFileNameFormatter::cleanContactName).orEmpty(),
            crossCountry = "",
            timeZone = zone,
            source = label,
        ) + extension
        if (name.toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES) return keep(Reason.LENGTH)
        return Resolved(name, label, template, null)
    }

    /**
     * Once per call, before the publish and the waiting moves (S3): the mark recorded in memory for a template name, and one line.
     * [startName] is the start name the call was staged under; [displayName] the output's own name, which should be the same (D2).
     */
    fun atCallEnd(context: Context, resolved: Resolved, startName: String, displayName: String): String {
        if (displayName.substringAfterLast('/') != startName) AppLogger.w(TAG, "The app call's output name differs from its start name; publishing by the start name")
        val label = resolved.label
        val template = resolved.template
        if (label != null && template != null) {
            AppCallNames.record(resolved.name, label, template)
            CallEndLog.record(context, SafeLine.of(AppCallNameLines.CO_NAME_TEMPLATE_USED))
        } else {
            CallEndLog.record(context, SafeLine.of(AppCallNameLines.CO_NAME_TEMPLATE_LEGACY, Arg.code(resolved.reason ?: Reason.INVALID)))
        }
        return resolved.name
    }

    /** D6: a contact name's cleaning, plus no '_' (the list splits names on it). Spaces and '-' stay ("WhatsApp Business"). */
    internal fun cleanLabel(label: String): String = RecordingFileNameFormatter.cleanContactName(label.replace("_", ""))

    /** The `±hhmm` the `_voip` stamp was written with, so the template's `{date}` is the same text (null when it has none). */
    private fun stampZone(legacy: String): SimpleTimeZone? {
        val m = ZONE.find(legacy) ?: return null
        val (sign, hh, mm) = m.destructured
        val ms = (hh.toInt() * 60 + mm.toInt()) * 60_000
        return SimpleTimeZone(if (sign == "-") -ms else ms, "stamp")
    }

    private val ZONE = Regex("""^\d{8}_\d{6}\.\d{3}([+-])(\d{2})(\d{2})""")
}
