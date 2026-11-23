package com.baba.callvault.services.recording

/**
 * The service fields a finished call reads (the recorder was lost, when its capture started), snapshotted when the call
 * ENDS. Routing can run seconds later (the self-managed call-log poll), and a new call resets the live fields meanwhile;
 * the delayed path must use the snapshot only. A null snapshot (a caller that took none) reads the live value.
 */
object EndSnapshot {
    fun <T> pick(snapshot: T?, live: T): T = snapshot ?: live
}
