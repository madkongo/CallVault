package com.baba.callvault.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderCallerPolicyTest {

    private val ownUid = 10249

    @Test
    fun `the shell daemon, root and the app itself are trusted`() {
        assertTrue(RecorderCallerPolicy.isTrusted(2000, ownUid))
        assertTrue(RecorderCallerPolicy.isTrusted(0, ownUid))
        assertTrue(RecorderCallerPolicy.isTrusted(ownUid, ownUid))
    }

    /** W3-G13 §2.4: "`RecorderCallerPolicy.isTrusted` drops `SYSTEM_UID` (3907971ec gave no use for it)". Trusted: shell, root, our own uid. */
    @Test
    fun `the system uid is not trusted`() {
        assertFalse(RecorderCallerPolicy.isTrusted(1000, ownUid))
    }

    @Test
    fun `any other app is refused`() {
        assertFalse(RecorderCallerPolicy.isTrusted(10250, ownUid))
        assertFalse(RecorderCallerPolicy.isTrusted(10123, ownUid))
        assertFalse(RecorderCallerPolicy.isTrusted(1001, ownUid)) // phone, not system
    }
}
