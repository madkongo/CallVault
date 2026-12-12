/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process

/**
 * Reads the carrier uid set on the phone (G02-D3, design r1.1 §2.3, R1-M4, F4). Runs on `cv-route`, never the main thread.
 *
 * Android 11+ hides other packages from the app unless the manifest declares a `<queries>` entry for them. The ImsService intent action is declared
 * there (F4; CarrierUidSourcesManifestTest holds it): without it `queryIntentServices` finds nothing, `imsFound` would read false, and a phone whose IMS
 * package runs under an app uid would be told APP_VC_PLAYER. The phone's own uid is [Process.PHONE_UID], a constant, so no package query is needed for it.
 */
object CarrierUidSources {
    /** `android.telephony.ims.ImsService.SERVICE_INTERFACE`; the string, so it needs no API-30 class. */
    const val IMS_SERVICE_ACTION = "android.telephony.ims.ImsService"

    /** The uids of every system package that serves the ImsService interface; null when the PackageManager read throws (never an empty guess). */
    fun imsPackageUids(pm: PackageManager): Set<Int>? = runCatching {
        @Suppress("DEPRECATION")
        pm.queryIntentServices(Intent(IMS_SERVICE_ACTION), PackageManager.MATCH_SYSTEM_ONLY)
            .mapNotNull { it.serviceInfo?.applicationInfo?.uid }
            .toSet()
    }.getOrNull()

    fun read(context: Context, appCallCandidateUids: Set<Int> = emptySet()): CarrierUidSet =
        CarrierUidSet.build(Process.SYSTEM_UID, Process.PHONE_UID, imsPackageUids(context.packageManager), appCallCandidateUids)
}
