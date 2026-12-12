package com.baba.callvault.system.storage.repair

import java.io.ByteArrayOutputStream

/** MPEG4Writer's real streaming layout (§1, L2), around real AAC access units from [RepairFixtures]. */
object Mp4Fixtures {
    private fun box(type: String, body: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        val size = 8 + body.size
        write(byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()))
        write(type.toByteArray(Charsets.ISO_8859_1)); write(body)
    }.toByteArray()

    val FTYP: ByteArray = box("ftyp", "mp42".toByteArray() + byteArrayOf(0, 0, 0, 0) + "isommp42".toByteArray())

    /** The moov reservation: a `free` box whose body is the character '0'. */
    fun free(bodyBytes: Int = 3000): ByteArray = box("free", ByteArray(bodyBytes) { '0'.code.toByte() })

    /** `00 00 00 01 'mdat' '????????'`: size=1 and the unpatched largesize placeholder. */
    val MDAT_HEADER: ByteArray = byteArrayOf(0, 0, 0, 1) + "mdat".toByteArray() + ByteArray(8) { '?'.code.toByte() }

    /** A cut-off MPEG4Writer file: ftyp, free (optional), the placeholder mdat, then [payload]. */
    fun cutOff(payload: ByteArray, withFree: Boolean = true): ByteArray =
        FTYP + (if (withFree) free() else ByteArray(0)) + MDAT_HEADER + payload

    fun headerBytes(withFree: Boolean = true): Int = FTYP.size + (if (withFree) free().size else 0) + MDAT_HEADER.size

    /** A finished layout: the mdat size patched, and a moov after it. */
    fun finished(payload: ByteArray): ByteArray {
        val mdat = box("mdat", payload)
        return FTYP + mdat + box("moov", ByteArray(64))
    }
}
