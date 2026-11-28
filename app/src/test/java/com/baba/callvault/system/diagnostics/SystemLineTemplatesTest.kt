/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.utils.Redaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * G12-B (design W3-G12 §3.9, security R2-11; the row read with revisions 3-5): a template rebuilds only its typed fields;
 * a name in a free-text tail keeps none of itself; a line no template knows becomes a SKELETON, counted per family; no
 * line of the archived reports reaches the output raw.
 */
class SystemLineTemplatesTest {

    private val clean: (String) -> String = { Redaction.clean(it, Redaction.Target.EXPORT, "0123456789abcdef") }
    private val vocabulary = setOf("excessive", "cpu", "for", "service", "connected", "started", "low", "memory")
    private val skeleton = LineSkeleton(vocabulary, ReportPackages.kept("com.baba.callvault"))
    private fun rebuild(tag: String, msg: String) = SystemLineTemplates.rebuild(tag, clean(msg), { skeleton.of(tag, it) }, clean)

    @Test
    fun eachTemplateRebuildsItsTypedFields() {
        assertEquals(
            "Process com.baba.callvault:drive (pid 4242) has died: fg FGS",
            rebuild("ActivityManager", "Process com.baba.callvault:drive (pid 4242) has died: fg  FGS"),
        )
        assertEquals(
            "AudioPolicyService releasing active client portId 87",
            rebuild("AudioPolicyInterfaceImpl", "AudioPolicyService releasing active client portId 87"),
        )
        assertEquals("received crash request for pid 4250", rebuild("tombstoned", "received crash request for pid 4250"))
        assertEquals(
            "Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR)<word> <word> <word>",
            rebuild("libc", "Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR)Dana Cohen phone"),
        )
    }

    /** Round 2 (G-M2): the DEBUG tombstone lines a shell or root recorder's native crash leaves only in logcat. */
    @Test
    fun debuggerdTombstoneLinesKeepTheirTypedFields() {
        val raw: (String, String) -> String? = { tag, msg -> SystemLineTemplates.rebuild(tag, msg, { skeleton.of(tag, clean(it)) }, clean) }
        assertEquals(
            "      #00 pc 4e8f0  /apex/com.android.runtime/lib64/bionic/libc.so (abort+164) (BuildId: a87e1c3f5b2d4e6f8091a2b3c4d5e6f708192a3b)",
            raw("DEBUG", "      #00 pc 000000000004e8f0  /apex/com.android.runtime/lib64/bionic/libc.so (abort+164) (BuildId: a87e1c3f5b2d4e6f8091a2b3c4d5e6f708192a3b)"),
        )
        assertEquals(
            "      #03 pc 1234  libcallvault.so (_ZN8callvault8Recorder5startEv+32)",
            raw("DEBUG", "      #03 pc 0000000000001234  /data/app/~~Zx==/com.baba.callvault-1/lib/arm64/libcallvault.so (_ZN8callvault8Recorder5startEv+32)"),
        )
        // Another app's library is never named.
        assertEquals("      #04 pc 99  [path]", raw("DEBUG", "      #04 pc 0000000000000099  /data/app/~~Q==/com.secret.dating-2/lib/arm64/libdate.so"))
        assertEquals("Cmdline: app_process (CallVault's recorder)", raw("DEBUG", "Cmdline: app_process / com.baba.callvault.server.RecorderServer --x"))
        assertEquals("Cmdline: [other]", raw("DEBUG", "Cmdline: com.secret.dating"))
        assertEquals("pid: 4242, tid: 4250, name: <word>  >>> com.baba.callvault <<<", raw("DEBUG", "pid: 4242, tid: 4250, name: DanaThread  >>> com.baba.callvault <<<"))
        assertEquals("pid: 5, tid: 6, name: <word>  >>> <pkg> <<<", raw("DEBUG", "pid: 5, tid: 6, name: x  >>> com.secret.dating <<<"))
        assertEquals(
            "signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0",
            raw("DEBUG", "signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0000000000000000"),
        )
    }

    /** Round 3 (G R2-M1): real debuggerd shapes: demangled C++, templates, anonymous namespaces, APK offsets. */
    @Test
    fun demangledAndApkMappedFramesKeepTheirSymbolOnlyForSystemAndOurLibraries() {
        val raw: (String) -> String? = { msg -> SystemLineTemplates.rebuild("DEBUG", msg, { skeleton.of("DEBUG", clean(it)) }, clean) }
        val bid = "a87e1c3f5b2d4e6f8091a2b3c4d5e6f708192a3b"
        assertEquals(
            "      #00 pc 4e8f0  /system/lib64/libaudioclient.so (android::AudioRecord::start(android::AudioSystem::sync_event_t, audio_session_t)+120) (BuildId: $bid)",
            raw("      #00 pc 000000000004e8f0  /system/lib64/libaudioclient.so (android::AudioRecord::start(android::AudioSystem::sync_event_t, audio_session_t)+120) (BuildId: $bid)"),
        )
        assertEquals(
            "      #01 pc 1000  /apex/com.android.art/lib64/libart.so (art::JNI<true>::CallVoidMethodV(_JNIEnv*, _jobject*, _jmethodID*, std::__va_list)+484)",
            raw("      #01 pc 0000000000001000  /apex/com.android.art/lib64/libart.so (art::JNI<true>::CallVoidMethodV(_JNIEnv*, _jobject*, _jmethodID*, std::__va_list)+484)"),
        )
        assertEquals(
            "      #02 pc 12340  libcallvault.so (offset 0x2a000) ((anonymous namespace)::Recorder::run()+44) (BuildId: $bid)",
            raw("      #02 pc 0000000000012340  /data/app/~~a==/com.baba.callvault-1/base.apk!libcallvault.so (offset 0x2a000) ((anonymous namespace)::Recorder::run()+44) (BuildId: $bid)"),
        )
        // Round 4 (R3-L4): a look-alike of our package is another app.
        assertEquals("      #05 pc 10  [path]", raw("      #05 pc 0000000000000010  /data/app/~~c==/com.baba.callvault.fake-1/lib/arm64/libx.so (x()+1)"))
        assertEquals(
            "      #03 pc 2000  [path] (offset 0x1000)",
            raw("      #03 pc 0000000000002000  /data/app/~~b==/com.secret.dating-2/base.apk!libdate.so (offset 0x1000) (DanaCohen::secret()+8) (BuildId: $bid)"),
        )
    }

    /** Round 2 (G-M2): SELinux denials keep the contexts, class and permission; names and paths go to the skeleton. */
    @Test
    fun avcDenialsKeepTheirLabels() {
        val out = SystemLineTemplates.rebuild(
            "avc",
            "avc: denied { read write } for pid=4242 comm=\"Dana Cohen\" name=\"Sara.ogg\" dev=\"dm-5\" ino=1234 scontext=u:r:shell:s0 tcontext=u:object_r:system_data_file:s0 tclass=file permissive=0 app=com.secret.dating",
            { skeleton.of("avc", clean(it)) }, clean,
        )!!
        assertTrue(out, out.startsWith("avc: denied { read write } for pid=4242 scontext=u:r:shell:s0 tcontext=u:object_r:system_data_file:s0 tclass=file permissive=0 "))
        listOf("Dana", "Cohen", "Sara", "secret", "dating").forEach { assertFalse("kept '$it': $out", out.contains(it)) }
        val tagged = SystemLineTemplates.rebuild(
            "app_process",
            "type=1400 audit(0.0:123): avc:  denied { open } for pid=5000 scontext=u:r:shell:s0 tcontext=u:r:untrusted_app:s0:c512,c768 tclass=dir permissive=1",
            { skeleton.of("app_process", clean(it)) }, clean,
        )
        assertEquals("avc: denied { open } for pid=5000 scontext=u:r:shell:s0 tcontext=u:r:untrusted_app:s0:c512,c768 tclass=dir permissive=1", tagged)
    }

    @Test
    fun aNameInAFreeTextTailKeepsNoneOfIt() {
        val out = rebuild("ActivityManager", "Killing 4242:com.baba.callvault/u0a234 (adj 900): excessive cpu for Dana Cohen")!!
        assertEquals("Killing 4242:com.baba.callvault/u0a234 (adj 900): excessive cpu for <word> <word>", out)
        assertFalse(out, out.contains("Dana") || out.contains("Cohen"))
    }

    @Test
    fun anotherAppsLineHasNoTemplateAndBecomesASkeleton() {
        assertEquals(null, rebuild("ActivityManager", "Process com.secret.dating (pid 4242) has died: fg  FGS"))
        val out = SystemLineRender(skeleton, clean, 10234, emptySet()).render(
            listOf(
                "11-28 10:00:00.000  1000  900  901 I ActivityManager: Process com.secret.dating (pid 4242) has died: fg  FGS",
                "11-28 10:00:01.000  1000  900  901 I ActivityManager: Process com.secret.other (pid 4300) has died: fg  FGS",
            ),
        )
        assertEquals(listOf("11-28 10:00:00.000  900  901 I ActivityManager: <word> <pkg> (<word> <num>) <word> <word>: <word> <word> ×2, 10:00:00-10:00:01"), out.lines)
        assertTrue(out.header, out.header.startsWith("skeletons: 2 lines in 1 families; per tag: ActivityManager: 2, other: 0"))
    }

    /**
     * Every system line of the three archived reports (private, outside the repository: run where they exist) is
     * classified, and none of their words reaches the output unless it is in the vocabulary, a placeholder or a typed field.
     */
    @Test
    fun noArchivedReportLineIsCopiedRaw() {
        val dir = File(System.getProperty("user.home"), "Archive/callvault/code-review-2026-11-18")
        val reports = dir.listFiles { f -> f.name.startsWith("callvault_report_") && f.name.endsWith(".txt") }.orEmpty()
        assumeTrue("the archived reports are not on this machine", reports.isNotEmpty())
        val lines = reports.flatMap { it.readLines() }.filter { SystemLogFilter.partsOf(it)?.tag?.startsWith("CV:") == false }
        assumeTrue(lines.isNotEmpty())
        // Round 1b: against the REAL bundled vocabulary.
        val realWords = FrameworkVocabulary.parse(File(com.baba.callvault.guards.GuardKit.moduleDir, "src/main/res/raw/framework_vocabulary.txt").readLines().asSequence())
        val vocabulary = realWords
        val out = SystemLineRender(LineSkeleton(realWords, ReportPackages.kept("com.baba.callvault")), clean, 10234, emptySet()).render(lines)
        val placeholder = Regex("""<[a-z]{1,4}(?::[+\-]?\d{1,4})?>|\[[A-Za-z_:0-9]{1,48}]""")
        val typedField = Regex("""^(?:[A-Z][A-Z0-9_]{1,23}|[a-z]{1,8}|u\d{1,4}a\d{1,5})$""")
        var checked = 0
        for (line in out.lines) {
            val message = line.substringAfter(": ", "").replace(placeholder, " ")
            for (word in Regex("""[A-Za-z][A-Za-z0-9_']*""").findAll(message).map { it.value.trimEnd('\'') }) {
                checked++
                val ok = word in vocabulary || word in TYPED_WORDS || typedField.matches(word) ||
                    ReportPackages.KNOWN_CALLING_APPS.any { word in it.split('.') }
                assertTrue("'$word' reached the output: $line", ok)
            }
        }
        assertTrue(out.header, out.header.startsWith("skeletons: "))
    }

    private companion object {
        /** The fixed text of the templates. */
        val TYPED_WORDS = setOf(
            "Process", "pid", "has", "died", "Killing", "adj", "Start", "proc", "releasing", "active", "client", "portId",
            "Fatal", "signal", "code", "received", "crash", "request", "connection", "transport", "baba", "callvault", "com",
            "drive", "recorder", "Cmdline", "BuildId", "pc", "fault", "addr", "name", "tid", "avc", "denied", "granted", "for",
            "scontext", "tcontext", "tclass", "permissive", "other", "path", "app", "process", "CallVault's", "Revision", "ABI",
        )
    }
}
