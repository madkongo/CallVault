/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import androidx.annotation.StringRes
import com.baba.callvault.R
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.system.permissions.PermissionChecks
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object RecordingFileNameFormatter {
    const val TAG = "CV:RecordingFileNameFormatter"

    /**
     * `yyyyMMddHHmmss`, local time. Not offered as a placeholder of its own: it exists for
     * [HONOR_DIALER_TEMPLATE], whose phone app wants exactly this, and the library can read it back only there.
     */
    const val DATE_COMPACT_TAG = "{date_compact}"
    /**
     * Represents the supported placeholders that can be used in the file name template.
     * Binds the literal tag used in formatting to a localized description for the UI.
     * @param tag The literal placeholder string that will be replaced in the template (e.g., "{date}").
     * @param descriptionResId The string resource ID for the description of this placeholder
     */
    enum class FileNamePlaceholder(val tag: String, @param:StringRes val descriptionResId: Int) {
        DATE("{date}", R.string.placeholder_date_desc),
        // The day and the time on their own (#82). Only a day followed by a time counts as the date of the name.
        DAY(FileNameStamp.DAY_TAG, R.string.placeholder_day_desc),
        DAY_DASHED(FileNameStamp.DAY_DASHED_TAG, R.string.placeholder_day_dashed_desc),
        TIME(FileNameStamp.TIME_TAG, R.string.placeholder_time_desc),
        TIME_DASHED(FileNameStamp.TIME_DASHED_TAG, R.string.placeholder_time_dashed_desc),
        DIRECTION("{direction}", R.string.placeholder_direction_desc),
        PHONE_NUMBER("{phone_number}", R.string.placeholder_phone_number_desc),
        CONTACT_NAME("{contact_name}", R.string.placeholder_contact_name_desc),
        CROSS_COUNTRY("{cross_country}", R.string.placeholder_cross_country_desc),
        // The call's source (BabApps #560): [PHONE_SOURCE] for a phone call, the calling app's label for an app call named by
        // the template ([com.baba.callvault.services.recording.AppCallPublishName]).
        SOURCE("{source}", R.string.placeholder_source_desc)
    }

    /** What `{source}` writes for a phone (carrier) call. Fixed English, whatever the phone's language, so names parse the same everywhere. */
    const val PHONE_SOURCE = "Phone"

    /**
     * Formats a filename based on the user defined string template and the recording metadata and audio codec.
     * Supported placeholders:
     * - {date}: The current date and time
     * - {direction}: The call direction (in/out)
     * - {phone_number}: The best available phone number
     * - {contact_name}: The contact name, if available
     * - {cross_country}: true/false indicating if the call is cross-country
     * - {source}: [PHONE_SOURCE] (an app call's name is built by AppCallPublishName)
     *
     * @param context The context needed to resolve contacts and read preferences.
     * @param metadata Defines the main properties (direction, phone number, cross country).
     * @param codec The selected ScrcpyAudioCodec used to determine the file extension.
     * @param customFormat An optional custom format string to use instead of the one from preferences. Useful for testing or one-off formatting without changing user settings.
     * @param startedAt When the recording started. A rename after the call must pass the original start,
     *   or the name would carry the time the call ended.
     * @return A filesystem-safe filename string.
     */
    fun formatFileName(
        context: Context,
        metadata: RecordingMetadata,
        codec: ScrcpyAudioCodec,
        customFormat: String? = null,
        startedAt: Date = Date()
    ): String {
        val template = customFormat ?: AppPreferences(context).getFileNameTemplate()
        // Honor's phone app matches the number as its call log holds it, not the E.164 form.
        val isHonorDialer = template == HONOR_DIALER_TEMPLATE

        val directionStr = when (metadata.direction) {
            RecordingDirection.INCOMING -> "in"
            RecordingDirection.OUTGOING -> "out"
        }

        val phoneStr = if (isHonorDialer) {
            dialledNumber(metadata.rawPhoneNumber) ?: dialledNumber(metadata.getBestNumber()).orEmpty()
        } else {
            metadata.getBestNumber() ?: ""
        }
        var contactStr = ""

        if (template.contains(FileNamePlaceholder.CONTACT_NAME.tag) && phoneStr.isNotEmpty()) {
            // Voicemail is not a real contact — PhoneLookup misses it, so fall back to its label.
            // For numbers with no saved contact at all, fall back to the number itself so the
            // filename still identifies the call — unless the template already carries the number
            // via {phone_number}, in which case duplicating it would just add noise.
            // The name is the contact's own text, so it is cleaned before it can sit in a path (BabApps #572). The number
            // and the voicemail label are ours and need no cleaning.
            contactStr = getContactName(context, phoneStr)?.let(::cleanContactName)?.takeIf { it.isNotEmpty() }
                ?: VoicemailLabel.labelOrNull(context, phoneStr)
                ?: phoneStr.takeUnless { template.contains(FileNamePlaceholder.PHONE_NUMBER.tag) && !isHonorDialer }
                ?: ""
        }

        if (isHonorDialer) {
            // An unsaved caller's number stands in for the name, minus its '+': HnContacts compiles "name@" as a
            // regex, and a leading '+' would throw there and lose the match. The '+' stays on the number itself.
            val numberAsName = phoneStr.removePrefix("+")
            contactStr = if (contactStr == phoneStr) numberAsName else honorSafeName(contactStr).ifBlank { numberAsName }
        }

        val baseName = renderTemplate(
            template = template,
            startedAt = startedAt,
            direction = directionStr,
            phone = phoneStr,
            contact = contactStr,
            crossCountry = metadata.isCrossCountry.toString(),
        )

        // Log the FINAL name, not the base one. AppLogger's redaction recognises a recording filename
        // by its extension, so a base name would have walked past it with the contact still in it —
        // this was the one place in the app that logged a name with no extension.
        val fileName = "$baseName${codec.containerExtension}"
        AppLogger.v(TAG, "Formatted filename: '$fileName' with template '$template'")
        return fileName
    }

    /** What can sit between two tags and be dropped with an empty one. Not '@': the Honor shape needs its own. */
    private const val SEPARATORS = "_- "

    private val TAG_PATTERN = Regex("""\{[^{}]*\}""")

    /**
     * [template] filled in, with no Context: the one place a name is built, for the real file and for the
     * Settings preview, so the two cannot drift (BabApps #464). An empty [phone] or [contact] drops its tag
     * together with ONE adjacent separator (the one before it, else the one after), so a number that is not in
     * the contacts leaves no leading, trailing or doubled "_". This holds ONLY when [template] has the full `{date}`
     * tag: a name with no unique stamp (`{day}`/`{time}`, `{date_compact}`, the Honor shape) keeps its separator, as it
     * always did, because the bare remainder could be another app's file. The date keeps its milliseconds, so two
     * calls never share a name.
     */
    internal fun renderTemplate(
        template: String,
        startedAt: Date,
        direction: String,
        phone: String,
        contact: String,
        crossCountry: String,
        timeZone: TimeZone = TimeZone.getDefault(),
        source: String = PHONE_SOURCE,
    ): String {
        fun format(pattern: String, locale: Locale) =
            SimpleDateFormat(pattern, locale).apply { this.timeZone = timeZone }.format(startedAt)
        // An app call has no number or cross-country fact and may have no proven direction (#560 D7): each empty one drops too.
        val empties = buildSet {
            if (phone.isEmpty()) add(FileNamePlaceholder.PHONE_NUMBER.tag)
            if (contact.isEmpty()) add(FileNamePlaceholder.CONTACT_NAME.tag)
            if (direction.isEmpty()) add(FileNamePlaceholder.DIRECTION.tag)
            if (crossCountry.isEmpty()) add(FileNamePlaceholder.CROSS_COUNTRY.tag)
        }
        // Only a template with the full {date} drops: its stamp (ms + zone) is unique, so a name written with an empty tag
        // cannot be mistaken for another app's file. Every other template renders as it always did (BabApps #464 r2).
        val filled = if (template.contains(FileNamePlaceholder.DATE.tag)) dropEmptyTags(template, empties) else template
        return filled
            .replace(DATE_COMPACT_TAG, format("yyyyMMddHHmmss", Locale.US))
            .replace(FileNamePlaceholder.DATE.tag, format("yyyyMMdd_HHmmss.SSSZ", Locale.CANADA))
            // Local time, Western digits whatever the phone's language, like the other date forms.
            .replace(FileNamePlaceholder.DAY.tag, format("yyyyMMdd", Locale.US))
            .replace(FileNamePlaceholder.DAY_DASHED.tag, format("yyyy-MM-dd", Locale.US))
            .replace(FileNamePlaceholder.TIME.tag, format("HHmmss", Locale.US))
            .replace(FileNamePlaceholder.TIME_DASHED.tag, format("HH-mm-ss", Locale.US))
            .replace(FileNamePlaceholder.DIRECTION.tag, direction)
            .replace(FileNamePlaceholder.PHONE_NUMBER.tag, phone)
            .replace(FileNamePlaceholder.CONTACT_NAME.tag, contact)
            .replace(FileNamePlaceholder.CROSS_COUNTRY.tag, crossCountry)
            .replace(FileNamePlaceholder.SOURCE.tag, source)
    }

    /**
     * [template] without each tag in [empties] and ONE separator next to it: the one before, else the one after.
     * Left to right on what is left, so "{contact_name}_{phone_number}_{date}" with both empty is "{date}".
     * [com.baba.callvault.data.recordings.AuthoredName.compile] reads the same rule back.
     */
    internal fun dropEmptyTags(template: String, empties: Set<String>): String {
        if (empties.isEmpty()) return template
        val literals = mutableListOf<String>()
        val tags = mutableListOf<String>()
        var at = 0
        TAG_PATTERN.findAll(template).forEach { m ->
            literals += template.substring(at, m.range.first)
            tags += m.value
            at = m.range.last + 1
        }
        literals += template.substring(at)
        for (i in tags.indices) {
            if (tags[i] !in empties) continue
            tags[i] = ""
            when {
                literals[i].lastOrNull()?.let { it in SEPARATORS } == true -> literals[i] = literals[i].dropLast(1)
                literals[i + 1].firstOrNull()?.let { it in SEPARATORS } == true -> literals[i + 1] = literals[i + 1].drop(1)
            }
        }
        return buildString { tags.indices.forEach { append(literals[it]).append(tags[it]) }; append(literals.last()) }
    }

    /** Characters Honor's phone app cannot take in the name: it strips '_' and then uses the name as a regex. */
    private val HONOR_UNSAFE_NAME_CHARS = Regex("""[\\^$.|?*+()\[\]{}]""")

    /**
     * [name] made safe for the Honor preset: '_' becomes a space (HnContacts deletes '_' before the '@' and splits
     * on the rest), regex characters are dropped, spaces are collapsed. Blank when nothing usable is left.
     */
    internal fun honorSafeName(name: String): String =
        name.replace('_', ' ').replace(HONOR_UNSAFE_NAME_CHARS, "").replace(Regex("""\s+"""), " ").trim()

    /** Fewer digits than this is a placeholder ("-1", "Unknown 5"), not a number. Short codes like 087011 pass. */
    internal const val MIN_DIALLED_DIGITS = 3

    /**
     * [number] as the call log shows it, for the Honor preset: digits only, keeping a leading '+'. Null for a
     * missing number or a placeholder, so a junk value is never written as the caller.
     */
    internal fun dialledNumber(number: String?): String? {
        val trimmed = number?.trim()?.trimStart('\u200E', '\u200F', '\u202A', '\u202B', '\u202C')?.trim() ?: return null
        val digits = trimmed.filter { it.isDigit() }
        if (digits.length < MIN_DIALLED_DIGITS) return null
        return if (trimmed.startsWith('+')) "+$digits" else digits
    }

    /**
     * What cannot be carried in a file name or a provider's path: the path and drive separators and the characters Windows and
     * some sync tools refuse (`/ \ : * ? " < > |`), control characters, and the braces that would read as a tag once the name is in
     * the template (a contact called "{cross_country}" would otherwise turn into "false"). Left out, not replaced: a "_" would be
     * read back as a separator between fields.
     */
    private val UNSAFE_IN_NAME = Regex("""[/\\:*?"<>|{}\p{Cntrl}]""")

    /**
     * [name], a contact's own text, as it may sit in a file name (BabApps #572): unsafe characters out, runs of spaces made one, and no
     * space or dot at either end (a trailing dot is dropped by some file systems and renamed by others). Names in any script,
     * with emoji, are kept as they are. Empty when nothing is left, so the caller treats it as no name.
     *
     * Only names written from now on change. A name already on disk is read as it always was: the contact part is free text to
     * [com.baba.callvault.data.recordings.AuthoredName] and to the list's parser, so an old "AC:DC_..." still matches.
     */
    internal fun cleanContactName(name: String): String =
        name.replace(UNSAFE_IN_NAME, "").replace(Regex("""\s+"""), " ").trim().trim('.').trim()

    private fun getContactName(context: Context, phoneNumber: String): String? {
        if (!PermissionChecks.hasContactsPermission(context)) return null

        val lookupUri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber))
        val projection = arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME)

        return context.contentResolver.query(lookupUri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
                if (nameIndex != -1) {
                    cursor.getString(nameIndex)
                } else null
            } else null
        }
    }
}
