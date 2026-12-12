package com.baba.callvault.server

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * W3-G13 §4.2 (N2-053): the scrcpy server jar is hash-checked on every use from its own open descriptor, extracted again through a temp
 * file, kept in a root-only folder on a root host (refused when that folder cannot be had), and older copies go only from our folder.
 * The rules run over a fake file system with owners and modes; the real one is the OP9 run (PIN-2).
 */
class ScrcpyJarTest {

    private val good = "the real scrcpy server".toByteArray()
    private val goodHash = ScrcpyJar.sha256(good)
    private val name = "cv-scrcpy-3.3.4-${goodHash.take(12)}.bin"
    private val lines = mutableListOf<String>()

    /** An in-memory file system: path to (content, stat). */
    private class FakeFs(var uid: Int, existingRoot: Boolean = false) : JarFs {
        class Entry(var bytes: ByteArray?, var stat: JarFs.Stat)
        val files = linkedMapOf<String, Entry>()
        var failMkdir = false
        var hashOpens = 0
        var writes = 0
        val writeModes = mutableListOf<Int?>()
        val deleted = mutableListOf<String>()

        init {
            dir("/data/local/tmp", uid = 2000, mode = 0b111_111_111)
            dir("/data/local", uid = 0, mode = 0b111_101_001)
            if (existingRoot) dir("/data/local/cv-scrcpy", uid = 0, mode = 0b111_000_000)
        }

        fun dir(path: String, uid: Int, mode: Int, link: Boolean = false) {
            files[path] = Entry(null, JarFs.Stat(isDir = !link, isFile = false, isLink = link, uid = uid, mode = mode))
        }

        fun file(path: String, bytes: ByteArray, uid: Int, mode: Int) {
            files[path] = Entry(bytes, JarFs.Stat(isDir = false, isFile = true, isLink = false, uid = uid, mode = mode))
        }

        override fun uid() = uid
        override fun lstat(path: String) = files[path]?.stat
        override fun mkdir(path: String, mode: Int) {
            if (failMkdir) throw IOException("read-only")
            dir(path, uid = uid, mode = mode)
        }
        override fun chown(path: String, uid: Int, gid: Int) { files[path]!!.stat = files[path]!!.stat.copy(uid = uid) }
        override fun chmod(path: String, mode: Int) { files[path]!!.stat = files[path]!!.stat.copy(mode = mode) }
        override fun hashOpen(path: String): Pair<String, Long>? {
            hashOpens++
            val b = files[path]?.bytes ?: return null
            return ScrcpyJar.sha256(b) to b.size.toLong()
        }
        override fun writeNew(path: String, mode: Int?, source: InputStream) {
            check(path !in files) { "exclusive create over an existing file" }
            writes++
            writeModes += mode
            file(path, source.readBytes(), uid = uid, mode = mode ?: 0b110_100_100)
        }
        override fun rename(from: String, to: String) { files[to] = files.remove(from)!! }
        override fun list(dir: String) = files.keys.filter { it.startsWith("$dir/") && '/' !in it.removePrefix("$dir/") }.map { it.substringAfterLast('/') }
        override fun delete(path: String) { files.remove(path); deleted += path }
    }

    private fun jar(fs: FakeFs, expected: String = goodHash) =
        ScrcpyJar(fs, version = "3.3.4", expectedSha256 = expected, pid = 4242, log = { lines += it.render() })

    private fun source(bytes: ByteArray = good): () -> InputStream = { ByteArrayInputStream(bytes) }

    @Test
    fun the_name_carries_the_version_and_twelve_hex_of_the_hash() {
        assertEquals(name, jar(FakeFs(2000)).jarName())
        assertEquals("cv-scrcpy-3.3.4_x-${goodHash.take(12)}.bin", ScrcpyJar(FakeFs(2000), "3.3.4/x", goodHash, 1) {}.jarName())
    }

    @Test
    fun a_shell_host_extracts_into_the_shared_tmp_folder_and_hashes_the_result() {
        val fs = FakeFs(2000)
        val path = jar(fs).ensure(source())
        assertEquals("/data/local/tmp/$name", path)
        assertTrue(fs.files[path]!!.bytes!!.contentEquals(good))
        assertNull("the temp file is gone", fs.files["$path.tmp-4242"])
        assertNull("the root folder is not touched", fs.files["/data/local/cv-scrcpy"])
        assertEquals(listOf<Int?>(null), fs.writeModes)
    }

    @Test
    fun a_good_jar_is_verified_on_every_use_and_not_written_again() {
        val fs = FakeFs(2000)
        jar(fs).ensure(source())
        fs.writes = 0
        fs.hashOpens = 0
        jar(fs).ensure(source())
        assertEquals(0, fs.writes)
        assertEquals("hashed once, from one open file", 1, fs.hashOpens)
    }

    @Test
    fun a_truncated_or_swapped_jar_is_extracted_again_through_a_temp_file() {
        val fs = FakeFs(2000)
        val path = "/data/local/tmp/$name"
        fs.file(path, good.copyOf(5), uid = 2000, mode = 0b110_100_100)
        assertEquals(path, jar(fs).ensure(source()))
        assertTrue(fs.files[path]!!.bytes!!.contentEquals(good))
        fs.file(path, "evil".toByteArray(), uid = 2000, mode = 0b110_100_100)
        jar(fs).ensure(source())
        assertTrue(fs.files[path]!!.bytes!!.contentEquals(good))
        assertEquals(2, fs.writes)
    }

    @Test
    fun an_extract_that_does_not_hash_is_never_renamed_into_place() {
        val fs = FakeFs(2000)
        try {
            jar(fs).ensure(source("corrupted asset".toByteArray()))
            fail("expected the hash failure")
        } catch (expected: IOException) {
            assertFalse(expected is ScrcpyJarRefused)
        }
        assertNull(fs.files["/data/local/tmp/$name"])
        assertNull("the temp file is deleted", fs.files["/data/local/tmp/$name.tmp-4242"])
    }

    @Test
    fun a_root_host_makes_its_own_root_only_folder_and_keeps_the_jar_in_it() {
        val fs = FakeFs(0)
        val path = jar(fs).ensure(source())
        assertEquals("/data/local/cv-scrcpy/$name", path)
        assertEquals(JarFs.Stat(isDir = true, isFile = false, isLink = false, uid = 0, mode = 0b111_000_000), fs.files["/data/local/cv-scrcpy"]!!.stat)
        assertEquals(0b110_000_000, fs.files[path]!!.stat.mode)
        assertEquals(0, fs.files[path]!!.stat.uid)
        assertEquals("the jar is created owner-only", listOf<Int?>(0b110_000_000), fs.writeModes)
        assertTrue("nothing went to the shared folder", fs.files.keys.none { it.startsWith("/data/local/tmp/") })
    }

    @Test
    fun a_root_host_refuses_when_the_folder_cannot_be_made() {
        val fs = FakeFs(0).apply { failMkdir = true }
        val refused = try { jar(fs).ensure(source()); null } catch (e: ScrcpyJarRefused) { e }
        assertNotNull(refused)
        assertEquals(ScrcpyRefusal.NO_ROOT_FOLDER, refused!!.refusal)
        assertEquals(0, fs.writes)
        assertTrue("never the shared folder", fs.files.keys.none { it.startsWith("/data/local/tmp/") })
        assertTrue(lines.toString(), lines.any { it.contains("scrcpy refused") })
    }

    private fun refusedWith(configure: (FakeFs) -> Unit): ScrcpyRefusal {
        val fs = FakeFs(0, existingRoot = true).also(configure)
        val before = fs.files.keys.toSet()
        val e = try { jar(fs).ensure(source()); fail("expected a refusal"); throw AssertionError() } catch (r: ScrcpyJarRefused) { r }
        assertEquals("nothing is written", 0, fs.writes)
        assertEquals(before, fs.files.keys.toSet())
        return e.refusal
    }

    @Test
    fun a_root_host_refuses_a_folder_that_is_not_root_only() {
        assertEquals(ScrcpyRefusal.ROOT_FOLDER_UNSAFE, refusedWith { it.dir("/data/local/cv-scrcpy", uid = 2000, mode = 0b111_000_000) })
        assertEquals(ScrcpyRefusal.ROOT_FOLDER_UNSAFE, refusedWith { it.dir("/data/local/cv-scrcpy", uid = 0, mode = 0b111_111_101) })
        assertEquals(ScrcpyRefusal.ROOT_FOLDER_UNSAFE, refusedWith { it.dir("/data/local/cv-scrcpy", uid = 0, mode = 0b111_111_000) })
    }

    @Test
    fun a_root_host_refuses_a_link_or_a_plain_file_in_place_of_the_folder() {
        assertEquals(ScrcpyRefusal.ROOT_FOLDER_UNSAFE, refusedWith { it.dir("/data/local/cv-scrcpy", uid = 0, mode = 0b111_000_000, link = true) })
        assertEquals(ScrcpyRefusal.ROOT_FOLDER_UNSAFE, refusedWith { it.file("/data/local/cv-scrcpy", ByteArray(1), uid = 0, mode = 0b111_000_000) })
    }

    @Test
    fun a_root_host_does_not_trust_a_jar_another_user_could_have_written() {
        val fs = FakeFs(0, existingRoot = true)
        val path = "/data/local/cv-scrcpy/$name"
        fs.file(path, good, uid = 2000, mode = 0b110_000_000) // right bytes, wrong owner
        jar(fs).ensure(source())
        assertEquals(1, fs.writes)
        assertEquals(0, fs.files[path]!!.stat.uid)
        fs.file(path, good, uid = 0, mode = 0b110_110_110) // right bytes, writable by others
        jar(fs).ensure(source())
        assertEquals(2, fs.writes)
        assertEquals(0b110_000_000, fs.files[path]!!.stat.mode)
    }

    @Test
    fun older_copies_go_only_from_our_own_folder() {
        val fs = FakeFs(2000)
        fs.file("/data/local/tmp/cv-scrcpy.bin", ByteArray(3), 2000, 0b110_100_100)
        fs.file("/data/local/tmp/cv-scrcpy-3.3.3-aaaaaaaaaaaa.bin", ByteArray(3), 2000, 0b110_100_100)
        fs.file("/data/local/tmp/cv-scrcpy-3.3.3-aaaaaaaaaaaa.bin.tmp-77", ByteArray(3), 2000, 0b110_100_100)
        fs.file("/data/local/tmp/scrcpy-server.jar", ByteArray(3), 2000, 0b110_100_100) // someone else's
        fs.file("/data/local/tmp/other.bin", ByteArray(3), 2000, 0b110_100_100)
        fs.file("/data/local/cv-scrcpy/cv-scrcpy-old.bin", ByteArray(3), 0, 0b110_000_000) // the root folder: not this host's folder
        jar(fs).ensure(source())
        assertEquals(
            setOf("/data/local/tmp/cv-scrcpy.bin", "/data/local/tmp/cv-scrcpy-3.3.3-aaaaaaaaaaaa.bin", "/data/local/tmp/cv-scrcpy-3.3.3-aaaaaaaaaaaa.bin.tmp-77"),
            fs.deleted.filter { !it.endsWith(".tmp-4242") }.toSet(),
        )
        assertNotNull(fs.files["/data/local/tmp/$name"])
        assertNotNull(fs.files["/data/local/tmp/scrcpy-server.jar"])
        assertNotNull(fs.files["/data/local/tmp/other.bin"])
        assertNotNull(fs.files["/data/local/cv-scrcpy/cv-scrcpy-old.bin"])
    }

    @Test
    fun the_refusal_has_a_route_line_the_app_reads() {
        assertEquals("path=scrcpy refused (no root-only folder)", CaptureRoute.scrcpyRefused())
        assertEquals("scrcpy refused (no root-only folder for the root recorder)", com.baba.callvault.services.recording.RouteRead.of(CaptureRoute.scrcpyRefused()))
    }

    @Test
    fun no_line_formats_a_path_or_a_hash() {
        val fs = FakeFs(0)
        jar(fs).ensure(source())
        assertTrue(lines.toString(), lines.none { it.contains("/data/") || it.contains(goodHash.take(12)) })
    }
}
