/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.ChannelFieldsMissing
import com.baba.callvault.server.ScrcpyJarRefused
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.NamedFailureClass
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass

/**
 * The failure classes the recorder can report on the capture route (BabApps #484, R1 round 2): the closed table behind
 * [RouteRead.arg]. The recorder sends the class as `FailureText.render` words it: the full name cut after its last dot, so a nested
 * class keeps its `$` (`MediaCodec$CodecException`). The key is built from the class itself, so an entry cannot misspell it. A name
 * not in the table is `unrecognised` and counted ([noteUnknown]); no class is ever looked up by name.
 *
 * What is listed, from the code: DirectAudioRecorderSession.startInternal (`UnsupportedOperationException`, `IllegalStateException`,
 * the codec and muxer calls), EncoderOpener (`IllegalStateException` wrapping the last refusal; the refusal itself, from
 * `MediaCodec.createByCodecName` / `createEncoderByType` / `configure`), MediaMuxer, `AudioRecord.startRecording`, and the reflective
 * rebuild in BypassedAudioRecord (`ChannelFieldsMissing` and the reflection and linkage failures). ReportedFailureClassesTest scans
 * those files and the recorder package for a class that is missing here.
 */
internal object ReportedFailureClasses {

    private val classes: List<KClass<*>> = listOf(
        // java.lang
        RuntimeException::class, Exception::class, IllegalStateException::class, IllegalArgumentException::class,
        UnsupportedOperationException::class, NullPointerException::class, SecurityException::class, ClassCastException::class,
        IndexOutOfBoundsException::class, ArrayIndexOutOfBoundsException::class, NumberFormatException::class, ArithmeticException::class,
        NegativeArraySizeException::class, InterruptedException::class, OutOfMemoryError::class,
        // reflection (the constructor-free AudioRecord rebuild)
        ReflectiveOperationException::class, NoSuchFieldException::class, NoSuchMethodException::class, ClassNotFoundException::class,
        IllegalAccessException::class, InstantiationException::class, java.lang.reflect.InvocationTargetException::class,
        // linkage (a ROM that renamed what the rebuild reads)
        LinkageError::class, NoSuchFieldError::class, NoSuchMethodError::class, NoClassDefFoundError::class,
        ExceptionInInitializerError::class, IncompatibleClassChangeError::class, IllegalAccessError::class, UnsatisfiedLinkError::class,
        AbstractMethodError::class, VerifyError::class, InstantiationError::class,
        // java.io, java.util
        java.io.IOException::class, java.io.FileNotFoundException::class, java.io.EOFException::class,
        NoSuchElementException::class, ConcurrentModificationException::class,
        java.util.concurrent.TimeoutException::class, java.util.concurrent.ExecutionException::class,
        java.util.concurrent.CancellationException::class,
        // android
        android.media.MediaCodec.CodecException::class, android.media.MediaCodec.CryptoException::class,
        android.os.RemoteException::class, android.os.DeadObjectException::class, android.system.ErrnoException::class,
        // kotlin
        NotImplementedError::class, UninitializedPropertyAccessException::class, NoWhenBranchMatchedException::class,
        // ours (recorder package)
        ChannelFieldsMissing::class, ScrcpyJarRefused::class,
        com.baba.callvault.server.SuccessorArrival.OldRecorderAlive::class,
    )

    /**
     * The class name as the recorder sends it (after the last dot, `$` kept) to its class.
     *
     * Simple-name collision (BabApps #484 F-end): the recorder sends only the simple name, so two LISTED classes with one simple name
     * could not be told apart here. None share one today, and the `check` below fails at class load if a listed class ever does; the
     * disambiguation is then to list only one of them on this wire path. A stored marker carries the FULL name and is keyed by it
     * ([storedArg], [byFullName]), so a foreign class that merely shares a listed simple name is never taken for it.
     */
    val table: Map<String, KClass<*>> = classes.associateBy { it.java.name.substringAfterLast('.') }.also {
        check(it.size == classes.size) { "two failure classes share one reported name" }
    }

    private val byFullName: Map<String, KClass<*>> = classes.associateBy { it.java.name }

    /**
     * A failure class stored by its FULL name (a refusal marker a dead process left): matched on the full name, so a foreign class that
     * shares a listed simple name is not mistaken for it, and the Android 12+ refusals are named without loading them. Null when unlisted.
     */
    fun storedArg(fullName: String): Arg? {
        byFullName[fullName]?.let { return Arg.cls(it) }
        return NamedFailureClass.byFullName(fullName)?.let { Arg.cls(it) }
    }

    private val unknownSeen = AtomicInteger()

    fun resolve(reported: String): KClass<*>? = table[reported]

    /** One more unknown class was read from a route line; returns how many have been seen since this process started (never reset per call, #183). */
    fun noteUnknown(): Int = unknownSeen.incrementAndGet()

    /** [reported] as a class argument; a name the table lacks reads `unrecognised`, with a count (no class is loaded by name). */
    fun arg(reported: String): Arg =
        resolve(reported)?.let { Arg.cls(it) }
            ?: Arg.line(SafeLine.of(CallLines.ROUTE_UNKNOWN_CLASS, Arg.count(noteUnknown())))

    internal fun resetForTest() = unknownSeen.set(0)
}
