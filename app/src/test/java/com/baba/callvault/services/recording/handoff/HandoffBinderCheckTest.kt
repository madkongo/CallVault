package com.baba.callvault.services.recording.handoff

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #432 (N2-055), a source check of audiohandoff.cpp (the native probe cannot run on the JVM; the device run decides):
 * the jump buffer is per thread, a fault on a thread that is not probing goes to the previous handler, and a candidate binder
 * is wrapped only after its vtable is found inside libbinder. A refusal returns null, which the recorder turns into "no handoff",
 * and the call records direct.
 */
class HandoffBinderCheckTest {
    private val src: String = listOf(File("src/main/cpp/audiohandoff.cpp"), File("app/src/main/cpp/audiohandoff.cpp")).first { it.isFile }.readText()

    @Test
    fun `the jump buffer is thread local and a foreign fault is passed on`() {
        assertTrue(src.contains("thread_local sigjmp_buf g_hf"))
        assertTrue(src.contains("g_inProbe"))
    }

    @Test
    fun `the vtable is checked against libbinder before javaObjectForIBinder is called`() {
        val body = src.substringAfter("nativeExtractBinder(JNIEnv *env").substringBefore("\n}\n")
        val check = body.indexOf("vtableInLibbinder(")
        val wrap = body.indexOf("g_javaObjForIBinder(env")
        assertTrue("check present", check > 0)
        assertTrue("check before the wrap", check < wrap)
    }

    @Test
    fun `a refusal is said in the recorder's recovery log so it reaches the app`() {
        val f = listOf(File("src/main/java/com/baba/callvault/services/recording/handoff/HandoffSource.kt"), File("app/src/main/java/com/baba/callvault/services/recording/handoff/HandoffSource.kt")).first { it.isFile }
        assertTrue(f.readText().contains("CaptureRecoveryLog.current.note(\"handoff refused\""))
    }
}
