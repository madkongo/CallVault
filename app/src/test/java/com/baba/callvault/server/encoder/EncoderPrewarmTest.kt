package com.baba.callvault.server.encoder

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** BabApps #432 (#327): the recorder pre-warms the codec list once at start, and a failing step costs nothing. */
class EncoderPrewarmTest {

    @Test
    fun `every step runs once, in order, and a throwing one does not stop the rest`() {
        val seen = mutableListOf<Int>()
        val done = EncoderPrewarm.run(listOf({ seen += 1 }, { seen += 2; throw IllegalStateException("no codecs") }, { seen += 3 }))
        assertEquals(listOf(1, 2, 3), seen)
        assertEquals(2, done)
    }

    @Test
    fun `the recorder posts the pre-warm when it starts`() {
        val f = listOf(File("src/main/java/com/baba/callvault/server/RecorderServiceImpl.kt"), File("app/src/main/java/com/baba/callvault/server/RecorderServiceImpl.kt")).first { it.isFile }
        val init = f.readText().substringAfter("init {").substringBefore("\n    }\n")
        assertEquals(true, init.contains("EncoderPrewarm.run()"))
    }
}
