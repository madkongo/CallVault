/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

/**
 * G12-B round 2 (review S-M3, L2): an always-on line names a failure by its class and its errno, never its message, which
 * holds the path and so the call's title.
 */
class FailureClassTest {

    @Test
    fun theClassAndTheErrnoOnly() {
        val full = IOException("write failed: ENOSPC (No space left on device) /storage/emulated/0/Recordings/Call with Dana.ogg")
        assertEquals("IOException (errno 28 ENOSPC)", CallEndLog.failureClass(full))
        assertEquals("IOException (errno 28 ENOSPC)", CallEndLog.describe(full))
        val wrapped = IllegalStateException("copy of Dana's call", FileNotFoundException("/x/Dana.ogg: open failed: EACCES (Permission denied)"))
        assertEquals("IllegalStateException (errno 13 EACCES)", CallEndLog.failureClass(wrapped))
        // Round 3: not an I/O failure, so describe() gives our first frame instead of the message.
        val ours = CallEndLog.describe(IllegalStateException("Dana Cohen 0544557278"))
        assertTrue(ours, ours.startsWith("IllegalStateException (at FailureClassTest.theClassAndTheErrnoOnly:"))
        assertFalse(ours, ours.contains("Dana") || ours.contains("0544557278"))
        // A word that only looks like an errno is not one.
        assertEquals("IOException", CallEndLog.failureClass(IOException("EDANA happened")))
    }

    /** Round 3 (G R2-M2): a linkage failure names what was missing only when it is a known class; never the message. */
    @Test
    fun aLinkageFailureNamesAKnownMissingClassOnly() {
        val known = CallEndLog.describe(NoClassDefFoundError("Failed resolution of: Landroid/media/AudioManager\$OnModeChangedListener;"))
        assertTrue(known, known.startsWith("NoClassDefFoundError (android.media.AudioManager\$OnModeChangedListener, at FailureClassTest."))
        val unknown = CallEndLog.describe(UnsatisfiedLinkError("dlopen failed: library \"libDanaCohen.so\" not found"))
        assertTrue(unknown, unknown.startsWith("UnsatisfiedLinkError ([name], at "))
        assertFalse(unknown, unknown.contains("Dana"))
        // Round 4 (R3-L1, S-L6): the message's known shapes only, the method and its class; never an argument type or a path.
        val method = CallEndLog.describe(NoSuchMethodError("No virtual method foo(Landroid/media/AudioDeviceInfo;)Z in class Landroid/media/AudioRecord; or its super classes"))
        assertTrue(method, method.startsWith("NoSuchMethodError (android.media.AudioRecord.foo, at "))
        val notFound = CallEndLog.describe(ClassNotFoundException("Didn't find class \"com.secret.Dana\" on path: DexPathList[[zip file \"/data/app/com.baba.callvault-1/base.apk\"]]"))
        assertTrue(notFound, notFound.startsWith("ClassNotFoundException ([name]"))
        val dlopen = CallEndLog.describe(UnsatisfiedLinkError("dlopen failed: /data/data/com.google.x/files/DanaCohen.so"))
        assertTrue(dlopen, dlopen.startsWith("UnsatisfiedLinkError ([name]") && !dlopen.contains("Dana"))
        // An I/O failure keeps the class and errno only.
        assertEquals("IOException (errno 13 EACCES)", CallEndLog.describe(IOException("open /x/Dana.ogg failed: EACCES")))
    }

    /** Round 3: a platform failure (thrown in android.media) still says where in OUR code it surfaced. */
    @Test
    fun aPlatformFailureSaysWhereInOurCode() {
        val t = IllegalStateException("stop() called on an uninitialized AudioRecord").apply {
            stackTrace = arrayOf(
                StackTraceElement("android.media.AudioRecord", "stop", "AudioRecord.java", 1200),
                StackTraceElement("com.baba.callvault.server.OrphanRecorderSession", "stopNow", "OrphanRecorderSession.kt", 189),
            )
        }
        assertEquals("IllegalStateException (at OrphanRecorderSession.stopNow:189)", CallEndLog.describe(t))
    }
}
