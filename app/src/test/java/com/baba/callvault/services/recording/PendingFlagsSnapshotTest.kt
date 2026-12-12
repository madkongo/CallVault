/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * N2-007 / #279: the marks of a call are taken once, at its stop, and travel with the call. Back-to-back calls A (2 marks) and
 * B (1 mark): A keeps its 2, B gets its 1, and nothing after the stop reads the live buffer.
 */
class PendingFlagsSnapshotTest {

    @After
    fun reset() = PendingFlags.beginCall()

    @Test
    fun back_to_back_calls_keep_their_own_marks() {
        PendingFlags.beginCall()
        PendingFlags.add(1_000L)
        PendingFlags.add(2_500L)
        val callA = PendingFlags.drain() // A's stop

        PendingFlags.beginCall() // B starts while A is still saving
        PendingFlags.add(700L)

        assertEquals("A keeps both its marks, whatever B does", listOf(1_000L, 2_500L), callA)
        assertEquals("B has only its own", listOf(700L), PendingFlags.drain())
    }

    @Test
    fun a_call_starting_after_a_stop_without_a_save_does_not_inherit_the_marks() {
        PendingFlags.beginCall()
        PendingFlags.add(900L)
        PendingFlags.drain()
        PendingFlags.beginCall()
        assertEquals(0, PendingFlags.count())
    }

    @Test
    fun nothing_but_the_two_stop_paths_drains_the_live_buffer() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val drains = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .flatMap { f -> f.readLines().mapIndexedNotNull { i, line -> if ("PendingFlags.drain()" in line && !line.trim().startsWith("*") && !line.trim().startsWith("//")) "${f.name}:${i + 1}" else null }.asSequence() }
            .toList()
        assertEquals(
            "PendingFlags.drain() belongs at the stop of the carrier path and of the VoIP path only: $drains",
            listOf("RecordingForegroundService.kt", "VoipRecordingCoordinator.kt"),
            drains.map { it.substringBefore(':') }.sorted(),
        )
    }
}
