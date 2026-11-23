package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Test

class FarCaptureProofTest {
    private class MemStore : FarCaptureProof.Store {
        val set = HashSet<String>()
        override fun has(pkg: String) = pkg in set
        override fun add(pkg: String) { set += pkg }
        override fun remove(pkg: String) { set -= pkg }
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

    @Test
    fun `a later call the user spoke on with the far side never heard clears the proof and says so`() {
        val store = MemStore().apply { set += "line" }
        val result = FarCaptureProof.noteCallEnded(store, "line", wasNormalMode = true, farMeasured = true, farHeard = false, nearSpoke = true)
        assertEquals(false, store.has("line"))
        assertEquals(FarCaptureProof.Change.CLEARED, result)
    }

    @Test
    fun `silence without proof of an answer, an unmeasured far side or a mode-path call never clears it`() {
        for ((measured, normal, spoke) in listOf(Triple(true, true, false), Triple(false, true, true), Triple(true, false, true))) {
            val store = MemStore().apply { set += "line" }
            FarCaptureProof.noteCallEnded(store, "line", wasNormalMode = normal, farMeasured = measured, farHeard = false, nearSpoke = spoke)
            assertEquals(true, store.has("line"))
        }
    }

    @Test
    fun `hearing the far side again proves it and reports it`() {
        val store = MemStore()
        assertEquals(FarCaptureProof.Change.PROVEN, FarCaptureProof.noteCallEnded(store, "line", true, true, true))
        assertEquals(FarCaptureProof.Change.NONE, FarCaptureProof.noteCallEnded(store, "line", true, true, true))
    }
}
