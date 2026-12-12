/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CallLog

/** The system call log: applies the window selection (two bounds) and the DESC sort the reader asks for. Subclasses replace [answer]. */
internal open class WindowProvider(
    private val table: List<Triple<Long, Long, Int>>,
    /** Per call start: the number the log holds and its presentation (1 allowed, 2 restricted, 3 unknown); a call with no entry has a blank number. */
    private val numbers: Map<Long, Pair<String?, Int>> = emptyMap(),
) : ContentProvider() {
    open fun answer(projection: Array<out String>?, selectionArgs: Array<out String>?): Cursor? {
        val after = selectionArgs!![0].toLong()
        val before = selectionArgs[1].toLong()
        val columns = projection ?: arrayOf(CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.TYPE, CallLog.Calls.CACHED_NAME, CallLog.Calls._ID)
        val cursor = MatrixCursor(columns)
        table.withIndex().filter { it.value.first > after && it.value.first < before }.sortedByDescending { it.value.first }.forEach { (i, r) ->
            cursor.addRow(columns.map<String, Any> { c ->
                when (c) {
                    CallLog.Calls.DATE -> r.first
                    CallLog.Calls.DURATION -> r.second
                    CallLog.Calls.TYPE -> r.third
                    CallLog.Calls.CACHED_NAME -> ""
                    CallLog.Calls.NUMBER -> numbers[r.first]?.first ?: ""
                    CallLog.Calls.NUMBER_PRESENTATION -> numbers[r.first]?.second ?: CallLog.Calls.PRESENTATION_ALLOWED
                    else -> (i + 1).toLong()
                }
            })
        }
        return cursor
    }

    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
        answer(projection, selectionArgs)
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
