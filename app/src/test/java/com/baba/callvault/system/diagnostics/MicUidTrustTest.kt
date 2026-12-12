/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.server.IRecorderService
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G12-B (design W3-G12 §3.6, review L8, checklist Q4): a recorder too old for `hostUid` reads 0 from the empty reply, so 0
 * names a root recorder only together with `recorderApiLevel() >= 1`; a battery header that disagrees is unknown.
 */
class MicUidTrustTest {

    private class Recorder(private val host: () -> Int, private val level: () -> Int) : IRecorderService.Default() {
        override fun hostUid(): Int = host()
        override fun recorderApiLevel(): Int = level()
    }

    @Test
    fun zeroAloneIsNotTrusted() {
        assertEquals(RecorderUid.UNKNOWN, RecorderUid.read(Recorder({ 0 }, { 0 })))
        assertEquals(RecorderUid.UNKNOWN, RecorderUid.read(Recorder({ 0 }, { throw android.os.RemoteException() })))
        assertEquals(RecorderUid.ROOT, RecorderUid.read(Recorder({ 0 }, { 1 })))
        assertEquals(RecorderUid.SHELL, RecorderUid.read(Recorder({ 2000 }, { 0 })))
    }

    @Test
    fun anythingElseIsUnknown() {
        assertEquals(RecorderUid.UNKNOWN, RecorderUid.read(null))
        assertEquals(RecorderUid.UNKNOWN, RecorderUid.read(Recorder({ 10234 }, { 3 })))
        assertEquals(RecorderUid.UNKNOWN, RecorderUid.read(Recorder({ throw android.os.DeadObjectException() }, { 3 })))
    }

    @Test
    fun aBatteryHeaderThatDisagreesIsUnknown() {
        assertEquals(RecorderUid.UNKNOWN, RecorderUid.fromCutHeader(0, RecorderUid.SHELL))
        assertEquals(RecorderUid.UNKNOWN, RecorderUid.fromCutHeader(2000, RecorderUid.ROOT))
        assertEquals(RecorderUid.UNKNOWN, RecorderUid.fromCutHeader(null, RecorderUid.SHELL))
        assertEquals(RecorderUid.ROOT, RecorderUid.fromCutHeader(0, RecorderUid.ROOT))
        // The header is the recorder's own Process.myUid(): with nothing to compare it to, it stands.
        assertEquals(RecorderUid.ROOT, RecorderUid.fromCutHeader(0, RecorderUid.UNKNOWN))
        assertEquals(RecorderUid.SHELL, RecorderUid.fromCutHeader(2000, RecorderUid.UNKNOWN))
    }
}
