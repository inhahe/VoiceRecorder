package com.lithic.voicerecorder

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A WAV's header as a reader finds it, walking its chunks: the one place the tests know the
 * layout, so a change to it is a change here. Sizes are unsigned; the `ds64` fields are null in a
 * file without that chunk.
 */
internal data class WavFields(
    val form: String,
    val riffSize: Long,
    /** The first chunk's id: `JUNK` holding `ds64`'s place, or `ds64` itself. */
    val firstChunk: String,
    val ds64Riff: Long?,
    val ds64Data: Long?,
    val ds64Frames: Long?,
    val formatTag: Int,
    val channels: Int,
    val sampleRate: Int,
    val byteRate: Int,
    val blockAlign: Int,
    val bitsPerSample: Int,
    /** Where the samples start. */
    val dataOffset: Int,
    /** The data chunk's own 32-bit size. */
    val dataSize: Long,
) {
    companion object {
        /** The fields of the WAV whose bytes (all, or its header at least) are [bytes]. */
        fun read(bytes: ByteArray): WavFields {
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val form = String(bytes, 0, 4, Charsets.US_ASCII)
            check(String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") { "not a WAVE file" }
            var firstChunk: String? = null
            var ds64: LongArray? = null
            var fmt: IntArray? = null
            var at = 12
            while (at + 8 <= bytes.size) {
                val id = String(bytes, at, 4, Charsets.US_ASCII)
                val size = b.getInt(at + 4).toLong() and 0xFFFFFFFFL
                if (firstChunk == null) firstChunk = id
                when (id) {
                    "ds64" -> ds64 = longArrayOf(b.getLong(at + 8), b.getLong(at + 16), b.getLong(at + 24))
                    "fmt " -> fmt = intArrayOf(
                        b.getShort(at + 8).toInt(), b.getShort(at + 10).toInt(), b.getInt(at + 12),
                        b.getInt(at + 16), b.getShort(at + 20).toInt(), b.getShort(at + 22).toInt(),
                    )
                    "data" -> {
                        val f = checkNotNull(fmt) { "data before fmt" }
                        return WavFields(
                            form, b.getInt(4).toLong() and 0xFFFFFFFFL, firstChunk,
                            ds64?.get(0), ds64?.get(1), ds64?.get(2),
                            f[0], f[1], f[2], f[3], f[4], f[5],
                            dataOffset = at + 8, dataSize = size,
                        )
                    }
                }
                at += 8 + size.toInt() + (size.toInt() and 1)
            }
            error("no data chunk")
        }

        /** Sets the `ds64` chunk's data size in [header] (an RF64 header) to [bytes]. */
        fun setDs64Data(header: ByteArray, bytes: Long) {
            val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            check(String(header, 12, 4, Charsets.US_ASCII) == "ds64") { "not an RF64 header" }
            b.putLong(12 + 8 + 8, bytes) // ds64: the RIFF size, then the data size
        }
    }
}
