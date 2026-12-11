/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

/**
 * Failure classes that exist only on newer Android (API 31 and later), listed by their exact full NAME so no class literal is
 * built and nothing is loaded by reflection: a class literal here would throw NoClassDefFoundError on API 26 to 30. They are what a
 * stored refusal marker may hold (`startForegroundService` on Android 12+ throws these). Closed: a name not listed is not one of them.
 */
enum class NamedFailureClass(val fullName: String) {
    FOREGROUND_SERVICE_START_NOT_ALLOWED("android.app.ForegroundServiceStartNotAllowedException"),
    BACKGROUND_SERVICE_START_NOT_ALLOWED("android.app.BackgroundServiceStartNotAllowedException"),
    SERVICE_START_NOT_ALLOWED("android.app.ServiceStartNotAllowedException");

    val simpleName: String get() = fullName.substringAfterLast('.')

    companion object {
        fun byFullName(name: String): NamedFailureClass? = entries.firstOrNull { it.fullName == name }
    }
}
