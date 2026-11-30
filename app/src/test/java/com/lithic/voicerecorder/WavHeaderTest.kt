package com.lithic.voicerecorder

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavHeaderTest {

    private val wav = WavPcmEncoder(AudioFormatSpec(AudioFormat.WAV, 48_000, 192, 2), File("unused.wav"))

    private fun sizes(dataBytes: Long?): Pair<Long, Long> {
        val h = ByteBuffer.wrap(wav.header(dataBytes)).order(ByteOrder.LITTLE_ENDIAN)
        return (h.getInt(4).toLong() and 0xFFFFFFFFL) to (h.getInt(40).toLong() and 0xFFFFFFFFL)
    }

    @Test
    fun sizesUpTo4GiBAreWritten() {
        assertEquals(1_036L to 1_000L, sizes(1_000L))
        // 3.5 GiB: past what a signed int holds, still a 32-bit size.
        val big = 3_758_096_384L
        assertEquals(big + 36 to big, sizes(big))
    }

    @Test
    fun theEdgeIsRiffsOwnSize() {
        // The largest data whose RIFF size (data + 36) still fits in 32 bits is written as it is.
        assertEquals(0xFFFFFFFFL to 0xFFFFFFDBL, sizes(0xFFFFFFFFL - 36))
        // One more, and RIFF's size wouldn't fit, though the data's still would: both unknown.
        assertEquals(0xFFFFFFFFL to 0xFFFFFFFFL, sizes(0xFFFFFFFFL - 35))
    }

    @Test
    fun pastWhatRiffCanSayTheSizesAreUnknownNotWrapped() {
        // Six and a half hours of 48 kHz stereo: a wrapped size would make it read as minutes.
        assertEquals(0xFFFFFFFFL to 0xFFFFFFFFL, sizes(4_500_000_000L))
        assertEquals(0xFFFFFFFFL to 0xFFFFFFFFL, sizes(null))
    }
}
