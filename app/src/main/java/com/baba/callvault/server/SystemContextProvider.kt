/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context

/**
 * The system context of the recorder process (a shell or root process, not an app): `ActivityThread`'s system context, reached by
 * reflection like every hidden API here. The current thread is reused when one exists (the first delivery made it), so a read never
 * creates a second activity thread; otherwise `systemMain` makes it once. Null when neither works. Used for package reads only.
 */
internal object SystemContextProvider {
    @Volatile
    private var cached: Context? = null

    fun get(): Context? {
        cached?.let { return it }
        val ctx = BinderDelivery.systemContext()
        if (ctx != null) cached = ctx
        return ctx
    }
}
