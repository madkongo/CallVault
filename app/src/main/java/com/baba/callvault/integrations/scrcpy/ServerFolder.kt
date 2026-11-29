/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.scrcpy

import android.content.Context
import java.io.File

/**
 * Which of our own folders holds the scrcpy server jar ([ScrcpyConfig.getServerPath] picks the external files folder, else the external cache
 * folder), so the setup lines name the folder by a closed word instead of printing a path (BabApps #484 SJ1 round 2).
 */
enum class ServerFolder {
    FILES, CACHE, OTHER;

    companion object {
        fun of(file: File, context: Context): ServerFolder {
            val parent = file.parentFile?.absolutePath ?: return OTHER
            return when (parent) {
                context.getExternalFilesDir(null)?.absolutePath -> FILES
                context.externalCacheDir?.absolutePath -> CACHE
                else -> OTHER
            }
        }
    }
}
