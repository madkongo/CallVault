/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import android.content.Context
import java.util.UUID

/**
 * Which install of the app wrote a user block (BabApps #431 round 3). A random id made on first use and kept in this app's own
 * preferences: it is not a device identifier, carries no name or number, and a reinstall gets a new one (so what the old
 * install wrote reads as another phone's and is adopted, which is exactly the restore).
 *
 * A block is "ours" when its origin is this id; a revision number alone cannot say so, because two phones count revisions
 * independently and a Drive that is offline leaves our own newer block looking older than the ledger.
 */
object UserOrigin {
    private const val FILE = "cv_user_origin"
    private const val KEY = "id"
    private const val ID_CHARS = 12

    fun id(context: Context): String {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        prefs.getString(KEY, null)?.let { return it }
        val fresh = UUID.randomUUID().toString().replace("-", "").take(ID_CHARS)
        prefs.edit().putString(KEY, fresh).commit()
        return prefs.getString(KEY, fresh) ?: fresh
    }

    /** The identity of one block as one writer made it: the same bytes of the same writer give the same key. */
    fun keyOf(block: UserBlock): String = "${block.origin ?: "?"}:${block.rev}:${block.updatedMs}"
}
