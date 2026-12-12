/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.baba.callvault.data.calls.CallKind
import com.baba.callvault.data.calls.PhoneCall
import com.baba.callvault.data.calls.PhoneCallMatch
import com.baba.callvault.data.calls.PhoneCallReader
import com.baba.callvault.utils.AppLogger
import org.json.JSONObject

/**
 * The number behind a recording whose file name carries only the contact's name, so its photo is looked up by number
 * (two contacts sharing a name still get the right picture). In order: the number parsed from the name, the details
 * `.json` beside the recording (`call.phone_number`), then the call-log row at the recording's start and direction,
 * matched the way "All calls" matches ([PhoneCallMatch.nearest]). Never logs a number or a name.
 */
object ContactNumberSources {

    private const val TAG = "CV:ContactPhotos"

    /** The first non-blank answer, asking each source only when the earlier ones gave none. A source that throws is skipped. */
    internal fun firstNumber(parsed: String?, sidecar: () -> String?, callLog: () -> String?): String? {
        if (!parsed.isNullOrBlank()) return parsed
        for ((name, source) in listOf("details file" to sidecar, "call log" to callLog)) {
            val n = try {
                source()
            } catch (e: Exception) {
                AppLogger.w(TAG, "Number from the $name failed: ${e.javaClass.name}")
                null
            }
            if (!n.isNullOrBlank()) return n
        }
        return null
    }

    /** `call.phone_number` of a details file, or null. */
    internal fun phoneNumberOf(json: String): String? = runCatching {
        val call = JSONObject(json).optJSONObject("call") ?: return@runCatching null
        if (call.isNull("phone_number")) null else call.optString("phone_number").takeIf { it.isNotBlank() }
    }.getOrNull()

    /** The number of the answered call at [startedAt] in the recording's direction (any, when unknown), or null. */
    internal fun callLogNumber(calls: List<PhoneCall>, startedAt: Long, incoming: Boolean?): String? {
        val kind = when (incoming) {
            true -> CallKind.INCOMING
            false -> CallKind.OUTGOING
            null -> null
        }
        return PhoneCallMatch.nearest(calls.filter { kind == null || it.kind == kind }, startedAt)?.number
    }

    /** The document id of the `.json` beside a path-based document id ("primary:Folder/name.m4a"), or null. */
    internal fun siblingJsonId(documentId: String): String? {
        if (!documentId.contains('/')) return null
        val dir = documentId.substringBeforeLast('/')
        val name = documentId.substringAfterLast('/')
        return "$dir/${name.substringBeforeLast('.', name)}.json"
    }

    /** What the card knows about a recording without a number. */
    class Recording(val localUri: Uri?, val startedAt: Long?, val incoming: Boolean?, val isPhoneCall: Boolean)

    /** Resolves on the calling (IO) thread. */
    internal fun resolve(context: Context, parsed: String?, rec: Recording): String? =
        firstNumber(parsed, { rec.localUri?.let { sidecarNumber(context, it) } }, { callLogNumber(context, rec) })

    private fun sidecarNumber(context: Context, audio: Uri): String? {
        if (!DocumentsContract.isDocumentUri(context, audio)) return null
        val jsonId = siblingJsonId(DocumentsContract.getDocumentId(audio)) ?: return null
        val jsonUri = if (DocumentsContract.isTreeUri(audio)) {
            DocumentsContract.buildDocumentUriUsingTree(audio, jsonId)
        } else {
            DocumentsContract.buildDocumentUri(audio.authority, jsonId)
        }
        val text = try {
            context.contentResolver.openInputStream(jsonUri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (_: java.io.FileNotFoundException) {
            null // No details file beside this recording: the next source answers.
        } ?: return null
        return phoneNumberOf(text)
    }

    private fun callLogNumber(context: Context, rec: Recording): String? {
        val at = rec.startedAt ?: return null
        if (!rec.isPhoneCall) return null
        val window = PhoneCallMatch.TOLERANCE_MS
        val calls = PhoneCallReader.betweenOrNull(context, at - window, at + window) ?: return null
        return callLogNumber(calls, at, rec.incoming)
    }
}
