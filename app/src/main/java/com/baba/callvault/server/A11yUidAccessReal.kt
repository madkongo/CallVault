/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.AppLogger

/**
 * The real list access (BabApps #522): the dump from `dumpsys media.audio_policy`, bounded and never parsed when cut short, and the write through
 * `android.media.AudioSystem.setA11yServicesUids(int[])` by reflection. The reflection route needs no transaction code, so it does not depend on the
 * Android version (a wrong code can hit another method silently; measured on A17, 2026-12-06). The shell (uid 2000) may call it; no root, no prompt.
 */
internal object A11yUidAccessReal : A11yUidAccess {
    private const val TAG = "CV:A11yUid"
    private const val DUMPSYS = "/system/bin/dumpsys"

    /** One bound read of the dump: a timed-out read is dropped by [BoundedProcess], so a cut-short list is never parsed. */
    const val READ_MS = 1_000L

    override fun readDump(): String? = try {
        BoundedProcess.runText(arrayOf(DUMPSYS, "media.audio_policy"), READ_MS, TAG)
    } catch (e: java.io.IOException) {
        AppLogger.w(TAG, "media.audio_policy could not be read: ${e.javaClass.simpleName}")
        null
    }

    /** The hidden `android.media.AudioSystem`, reached by name (the one place that does; the vendor-list read in the capture session asks here too). */
    fun audioSystemClass(): Class<*> = Class.forName("android.media.AudioSystem")

    override fun write(uids: List<Int>): Int {
        val setter = audioSystemClass().getMethod("setA11yServicesUids", IntArray::class.java)
        return try {
            setter.invoke(null, uids.toIntArray()) as? Int ?: throw IllegalStateException("setA11yServicesUids answered no status")
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException ?: e
        }
    }
}

/** The real marker: a file in the shell's own temp directory. Set before our uid is added to the list, cleared when it is taken off. */
internal object A11yMarkerFile : A11yMarker {
    private val file = java.io.File("/data/local/tmp/callvault-a11y-uid-2000")

    override fun isSet(): Boolean = runCatching { file.exists() && file.readText().trim() == "1" }.getOrDefault(false)
    override fun set(): Boolean = runCatching { file.writeText("1"); true }.getOrDefault(false)
    /** Cleared by writing "0", never by deleting: the file stays our own tiny marker (no delete sink, G09-A). */
    override fun clear() { runCatching { file.writeText("0") } }
}
