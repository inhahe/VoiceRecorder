package com.lithic.voicerecorder

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * How long a PCM WAV plays, read from its header, for the recordings list. A data size left
 * unknown (0xFFFFFFFF: what this app writes until a take finishes, so one cut off by the app being
 * killed still has it), or one larger than the file, counts as "to the end of the file", in whole
 * frames, which is what ffmpeg and libsndfile do with such a file. An RF64 file (past 4 GiB) has
 * its true size in its `ds64` chunk.
 *
 * @property byteRate the bytes of samples a second.
 * @property dataBytes how many bytes of samples are there to play, in whole frames.
 */
data class WavLayout(
    val byteRate: Long,
    val dataBytes: Long,
) {
    val durationMs: Long get() = dataBytes * 1000 / byteRate

    companion object {
        private const val UNKNOWN_SIZE = 0xFFFFFFFFL

        /** The layout of [file], or null if it isn't a PCM WAV this reads. */
        fun read(file: File): WavLayout? {
            val f = try {
                RandomAccessFile(file, "r")
            } catch (e: IOException) {
                return null
            }
            try {
                val length = f.length()
                if (length < 12) return null
                val header = ByteArray(12)
                f.readFully(header)
                val form = String(header, 0, 4, Charsets.US_ASCII)
                if ((form != "RIFF" && form != "RF64") || String(header, 8, 4, Charsets.US_ASCII) != "WAVE") return null
                var byteRate = 0L // from the fmt chunk, which comes before the data
                var blockAlign = 0
                var ds64Data = -1L // RF64's 64-bit data size, from the ds64 chunk that comes first
                var at = 12L
                val chunk = ByteArray(8)
                while (at + 8 <= length) {
                    f.seek(at)
                    f.readFully(chunk)
                    val id = String(chunk, 0, 4, Charsets.US_ASCII)
                    val size = le32(chunk, 4)
                    when {
                        id == "data" -> {
                            if (byteRate <= 0 || blockAlign <= 0) return null
                            val start = at + 8
                            val declared = if (size == UNKNOWN_SIZE && ds64Data >= 0) ds64Data else size
                            val claimed = if (declared == UNKNOWN_SIZE || start + declared > length) length - start else declared
                            return WavLayout(byteRate, claimed / blockAlign * blockAlign)
                        }
                        size == UNKNOWN_SIZE -> return null // only the data chunk can run to the end
                        id == "ds64" && size >= 16 -> {
                            val ds64 = ByteArray(16)
                            f.readFully(ds64)
                            ds64Data = le64(ds64, 8)
                        }
                        id == "fmt " && size >= 16 -> {
                            val fmt = ByteArray(16)
                            f.readFully(fmt)
                            byteRate = le32(fmt, 8)
                            blockAlign = (fmt[12].toInt() and 0xFF) or ((fmt[13].toInt() and 0xFF) shl 8)
                        }
                    }
                    at += 8 + size + (size and 1) // chunks are padded to an even length
                }
                return null
            } catch (e: IOException) {
                return null
            } finally {
                f.close()
            }
        }

        private fun le64(b: ByteArray, at: Int): Long = le32(b, at) or (le32(b, at + 4) shl 32)

        internal fun le32(b: ByteArray, at: Int): Long =
            (b[at].toLong() and 0xFF) or ((b[at + 1].toLong() and 0xFF) shl 8) or
                ((b[at + 2].toLong() and 0xFF) shl 16) or ((b[at + 3].toLong() and 0xFF) shl 24)
    }
}
