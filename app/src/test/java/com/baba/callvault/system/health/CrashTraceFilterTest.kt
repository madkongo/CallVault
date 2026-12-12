/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/** BabApps item 104 review (L3, privacy): only a tombstone's header and backtrace are kept, and reading it is bounded. */
class CrashTraceFilterTest {
    private val tombstone = """
        *** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***
        Build fingerprint: 'OnePlus/CPH2653/OP5958L1:16/BP2A/1:user/release-keys'
        ABI: 'arm64'
        Timestamp: 2026-11-12 18:00:00.000000000+0200
        pid: 1234, tid: 1250, name: cv-handoff-drain  >>> com.baba.callvault <<<
        signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0000007b00000010
        Abort message: 'none'
            x0  0000007b00000010  x1  0000000000000001
        backtrace:
              #00 pc 0000000000012345  /system/lib64/libaudioclient.so (android::AudioRecord::~AudioRecord()+12)
              #01 pc 0000000000054321  /system/lib64/libbinder.so (android::BpBinder::~BpBinder()+88)

        memory near x0:
            0000007b00000000 6a6f686e2e646f65 john.doe@example.com
        open files:
            fd 5: /data/user/0/com.baba.callvault/files/recordings/Alice Cohen 052.ogg
        --- log lines ---
        11-12 18:00:00 I CallVault: calling +972501234567
    """.trimIndent()

    @Test
    fun the_header_and_the_backtrace_are_kept() {
        val kept = CrashTraceFilter.headerAndBacktrace(tombstone)
        assertTrue(kept, kept.contains("signal 11 (SIGSEGV)"))
        assertTrue(kept, kept.contains("#00 pc 0000000000012345"))
        assertTrue(kept, kept.contains("#01 pc 0000000000054321"))
    }

    @Test
    fun registers_memory_open_files_and_log_lines_are_dropped() {
        val kept = CrashTraceFilter.headerAndBacktrace(tombstone)
        listOf("x0 ", "memory near", "john.doe", "Alice", "open files", "972501234567", "log lines").forEach {
            assertFalse("kept '$it' in: $kept", kept.contains(it))
        }
    }

    @Test
    fun reading_stops_at_the_bound() {
        val big = "x".repeat(1_000_000)
        val read = CrashTraceFilter.readBounded(ByteArrayInputStream(big.toByteArray()), 1_000)
        assertEquals(1_000, read.length)
    }
}
