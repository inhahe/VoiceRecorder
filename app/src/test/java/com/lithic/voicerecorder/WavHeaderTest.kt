package com.lithic.voicerecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class WavHeaderTest {

    private val wav = WavPcmEncoder(AudioFormatSpec(AudioFormat.WAV, 48_000, 192, 2), File("unused.wav"))

    /** The header for [dataBytes], as a reader finds it; the samples start right after it. */
    private fun read(dataBytes: Long?): WavFields {
        val bytes = wav.header(dataBytes)
        assertEquals(WavPcmEncoder.HEADER_BYTES, bytes.size)
        return WavFields.read(bytes).also { assertEquals(WavPcmEncoder.HEADER_BYTES, it.dataOffset) }
    }

    @Test
    fun aWavUpTo4GiBIsPlainRiffWithAJunkChunk() {
        val small = read(1_000L)
        assertEquals("RIFF", small.form)
        assertEquals("JUNK", small.firstChunk)
        assertEquals(1_072L, small.riffSize)
        assertEquals(1_000L, small.dataSize)
        assertNull(small.ds64Data)
    }

    @Test
    fun theEdgeIsRiffsOwnSize() {
        // The largest data whose RIFF size (the file less 8) still fits in 32 bits stays RIFF...
        val edge = read(0xFFFFFFFFL - 72)
        assertEquals("RIFF", edge.form)
        assertEquals(0xFFFFFFFFL, edge.riffSize)
        assertEquals(0xFFFFFFFFL - 72, edge.dataSize)
        // ...one more byte, and it is RF64.
        assertEquals("RF64", read(0xFFFFFFFFL - 71).form)
    }

    @Test
    fun pastThatItIsRf64WithTheTrueSizesInDs64() {
        // Six and a half hours of 48 kHz stereo.
        val big = read(4_500_000_000L)
        assertEquals("RF64", big.form)
        assertEquals("ds64", big.firstChunk)
        assertEquals(0xFFFFFFFFL, big.riffSize)
        assertEquals(0xFFFFFFFFL, big.dataSize)
        assertEquals(4_500_000_072L, big.ds64Riff)
        assertEquals(4_500_000_000L, big.ds64Data)
        assertEquals(4_500_000_000L / 4, big.ds64Frames)
    }

    @Test
    fun whileUnknownBothSizesSayToTheEnd() {
        val open = read(null)
        assertEquals("RIFF", open.form)
        assertEquals(0xFFFFFFFFL, open.riffSize)
        assertEquals(0xFFFFFFFFL, open.dataSize)
    }
}
