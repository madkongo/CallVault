/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

/** A native abort flag a JVM test can read and set, standing in for whisper.cpp / llama.cpp's `g_abort`. */
class FakeNativeAbort : NativeAbort {
    @Volatile var flag = false
    @Volatile var resets = 0
    @Volatile var requests = 0
    /** Runs just before [request] writes, so a test can interleave another thread's step there. */
    @Volatile var beforeRequest: () -> Unit = {}

    override fun reset() { resets++; flag = false }
    override fun request() { beforeRequest(); requests++; flag = true }
    override fun wasSet(): Boolean = flag

    companion object {
        /** Installs fresh fakes on both libraries and clears every live token; returns (whisper, llama). */
        fun install(): Pair<FakeNativeAbort, FakeNativeAbort> {
            val w = FakeNativeAbort()
            val l = FakeNativeAbort()
            EngineRuns.whisper.native = w
            EngineRuns.llama.native = l
            EngineRuns.clearForTest()
            return w to l
        }
    }
}
