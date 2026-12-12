/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * Benchmarks and instrumented tests enter the engines like production does (G10 §0b Q14): with their own run token, and
 * on this phone inside the heavy-model permit. Kind TAP for transcription, SUMMARY for the summariser.
 */
object TestRuns {
    suspend fun <T> onDevice(block: suspend (RunToken) -> T): T {
        val token = RunToken(RunKind.TAP, "benchmark", RunEngine.ON_DEVICE)
        EngineRuns.register(token)
        try {
            return HeavyModelPermit.withPermit(token) { withContext(token) { block(token) } }
        } finally {
            EngineRuns.unregister(token)
        }
    }

    /** For a non-suspend caller, such as a test that drives [TranscriptionEngine.transcribeBuffer] directly. */
    fun <T> onDeviceBlocking(block: (RunToken) -> T): T = runBlocking { onDevice { block(it) } }

    suspend fun <T> summary(block: suspend () -> T): T {
        val token = RunToken(RunKind.SUMMARY, "benchmark", RunEngine.LLAMA)
        EngineRuns.register(token)
        try {
            return withContext(token) { block() }
        } finally {
            EngineRuns.unregister(token)
        }
    }
}
