/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.utils.AppLogger

/**
 * The two cheap watches that let the live call's accessibility-list dump slow down (BabApps #545 S1-H3, [A11yHold]):
 *  - [enabledUids]: the uids of the accessibility services AccessibilityManagerService has enabled, one in-process binder call (the source AudioService's
 *    list is fed from). A change of this set is the pre-harm signal for a service that was disabled, crashed or re-bound with no Settings change.
 *  - [watchAudioServer]: `linkToDeath` on the audio policy service; audioserver restarting re-pushes AudioService's own list, which never holds our uid.
 * Both are reflection on hidden API and either may be missing or refused on a phone: null/throw is "unavailable", and [A11yHold] then keeps the 3 s dump.
 * [A11yHold] only trusts them after the binder set agreed with a dump at the start of the call.
 */
internal object A11yWatchReal {
    private const val TAG = "CV:A11yWatch"
    private const val READ_MS = 300L
    private const val FEEDBACK_ALL_MASK = -1
    private const val USER_CURRENT = -2

    /** The enabled services' uids, bounded; null when it could not be read (timed out, busy, threw, no such service or method). */
    fun enabledUids(): Set<Int>? =
        (BoundedCall.run(BoundedName.A11Y_SET_READ, READ_MS, log = { AppLogger.d(TAG, it.render()) }) { read() } as? BoundedResult.Done)?.value

    private fun read(): Set<Int>? {
        val binder = VoipCallCandidatesReads.serviceBinder("accessibility") ?: return null
        val service = Class.forName("android.view.accessibility.IAccessibilityManager\$Stub")
            .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder) ?: return null
        val list = service.javaClass.getMethod("getEnabledAccessibilityServiceList", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(service, FEEDBACK_ALL_MASK, USER_CURRENT) as? List<*> ?: return null
        val uids = HashSet<Int>()
        for (info in list.filterNotNull()) {
            val resolve = info.javaClass.getMethod("getResolveInfo").invoke(info) ?: return null
            val serviceInfo = resolve.javaClass.getField("serviceInfo").get(resolve) ?: return null
            val app = serviceInfo.javaClass.getField("applicationInfo").get(serviceInfo) ?: return null
            uids += app.javaClass.getField("uid").getInt(app)
        }
        return uids
    }

    /** Links [onDeath] to the audio policy service's death; the closeable unlinks it. Null when there is no such binder or the link was refused. */
    fun watchAudioServer(onDeath: () -> Unit): AutoCloseable? = try {
        val binder = VoipCallCandidatesReads.serviceBinder("media.audio_policy")
        val recipient = android.os.IBinder.DeathRecipient { onDeath() }
        if (binder == null) null else { binder.linkToDeath(recipient, 0); AutoCloseable { runCatching { binder.unlinkToDeath(recipient, 0) } } }
    } catch (t: Throwable) {
        AppLogger.d(TAG, "audio server watch unavailable: ${t.javaClass.simpleName}")
        null
    }
}
