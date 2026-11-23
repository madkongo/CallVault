package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Test

class FarCaptureProofTest {
    private class MemStore : FarCaptureProof.Store {
        val set = HashSet<String>()
        override fun has(pkg: String) = pkg in set
        override fun add(pkg: String) { set += pkg }
    }

    @Test
    fun `a normal-mode call whose far side was measured and heard proves that package`() {
        val store = MemStore()
        FarCaptureProof.noteCallEnded(store, "jp.naver.line.android", wasNormalMode = true, farMeasured = true, farHeard = true)
        assertEquals(true, FarCaptureProof.isProven(store, "jp.naver.line.android"))
        assertEquals(false, FarCaptureProof.isProven(store, "org.telegram.messenger"))
    }

    @Test
    fun `an unmeasured, silent or mode-path call proves nothing`() {
        val store = MemStore()
        FarCaptureProof.noteCallEnded(store, "a", wasNormalMode = true, farMeasured = false, farHeard = true)
        FarCaptureProof.noteCallEnded(store, "b", wasNormalMode = true, farMeasured = true, farHeard = false)
        FarCaptureProof.noteCallEnded(store, "c", wasNormalMode = false, farMeasured = true, farHeard = true)
        FarCaptureProof.noteCallEnded(store, null, wasNormalMode = true, farMeasured = true, farHeard = true)
        assertEquals(emptySet<String>(), store.set)
    }
}
