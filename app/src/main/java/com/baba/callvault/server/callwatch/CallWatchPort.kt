/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import android.os.Bundle
import android.os.ParcelFileDescriptor

/**
 * The recorder side of the nine call-watch AIDL slots (design 2026-12-10 §5.9). [RecorderServiceImpl] forwards each slot here, so the
 * watch's logic lives outside that file. A recorder that does not run the watch answers every slot through [NotBuilt].
 */
interface CallWatchPort {
    fun arm(spares: Array<ParcelFileDescriptor>?, policy: String?): String
    fun disarm(why: String?): String
    /** [legacyStart] runs the existing startRecording2 path when the latch is free; null from it means the latch was busy. */
    fun startRecording3(callKey: Long, legacyStart: () -> Long?): String
    fun stopRecording2(sessionId: String?, legacyStop: () -> Unit): String
    fun noteCallDecision(callKey: Long, decision: String?)
    fun sessions(): String
    fun adopt(id: String?): Bundle
    fun discard(id: String?): String
    fun spares(): String
    /** Dump keys `call_watch` / `call_watch_log`; null for any other key. */
    fun dump(key: String): String? = null
    /** Design §5.5 (r2 H1): true while a watch session is owner=recorder; the legacy stopRecording() is then refused (and logged). */
    fun refusesLegacyStop(): Boolean = false
    /** A watch session holds the capture: no handoff or VoIP capture may open beside it (§5.18). */
    fun ownsCapture(): Boolean = false
    /** The app started its own capture (any start path): the episode is the app's (r4 M4). */
    fun onAppSession() = Unit

    /** Slice 0: every slot exists and refuses; nothing is armed, registered or recorded. */
    object NotBuilt : CallWatchPort {
        const val REFUSED = "REFUSED:not_built"
        override fun arm(spares: Array<ParcelFileDescriptor>?, policy: String?): String {
            spares?.forEach { runCatching { it.close() } }
            return REFUSED
        }
        override fun disarm(why: String?): String = REFUSED
        override fun startRecording3(callKey: Long, legacyStart: () -> Long?): String = REFUSED
        override fun stopRecording2(sessionId: String?, legacyStop: () -> Unit): String = REFUSED
        override fun noteCallDecision(callKey: Long, decision: String?) = Unit
        override fun sessions(): String = "v1;$REFUSED"
        override fun adopt(id: String?): Bundle = Bundle().apply { putString(CallWatchWire.KEY_REFUSED, "not_built") }
        override fun discard(id: String?): String = REFUSED
        override fun spares(): String = "v1;$REFUSED"
    }
}

/** Names shared by both sides of the watch's wire. */
object CallWatchWire {
    const val KEY_REFUSED = "refused"
    const val KEY_FACTS = "facts"
    const val KEY_AUDIO = "audio"
    const val KEY_JOURNAL = "journal"
    const val KEY_FACTS_FD = "facts_fd"
    const val STARTED = "STARTED"
    const val BUSY = "BUSY"
    const val WATCH_HAS_IT = "WATCH_HAS_IT"
    const val STOPPED = "STOPPED"
    const val NOT_RUNNING = "NOT_RUNNING"
    /** discardWatchSession on an ENDED spare the app took: the recorder has forgotten it (review H6). */
    const val RELEASED = "RELEASED"
    const val OK = "OK"
    const val LOCK_BUSY = "LOCK_BUSY"
    const val REFUSED_PREFIX = "REFUSED:"

    /** `WATCH_HAS_IT:<id>` → the id; null for any other answer. */
    fun watchHasIt(answer: String?): String? = answer?.takeIf { it.startsWith("$WATCH_HAS_IT:") }?.substringAfter(':')?.takeIf { it.isNotBlank() }
}
