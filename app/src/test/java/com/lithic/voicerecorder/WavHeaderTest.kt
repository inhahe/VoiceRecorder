package com.lithic.voicerecorder

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavHeaderTest {

    private val wav = WavPcmEncoder(AudioFormatSpec(AudioFormat.WAV, 48_000, 192, 2), File("unused.wav"))

    private class Header(val form: String, val riffSize: Long, val chunk: String, val dataSize: Long, val ds64Riff: Long, val ds64Data: Long, val ds64Frames: Long)

    private fun read(dataBytes: Long?): Header {
        val bytes = wav.header(dataBytes)
        assertEquals(80, bytes.size)
        val h = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
        assertEquals(28, h.getInt(16))
        assertEquals("fmt ", String(bytes, 48, 4, Charsets.US_ASCII))
        assertEquals("data", String(bytes, 72, 4, Charsets.US_ASCII))
        return Header(
            form = String(bytes, 0, 4, Charsets.US_ASCII),
            riffSize = h.getInt(4).toLong() and 0xFFFFFFFFL,
            chunk = String(bytes, 12, 4, Charsets.US_ASCII),
            dataSize = h.getInt(76).toLong() and 0xFFFFFFFFL,
            ds64Riff = h.getLong(20),
            ds64Data = h.getLong(28),
            ds64Frames = h.getLong(36),
        )
    }

    @Test
    fun aWavUpTo4GiBIsPlainRiffWithAJunkChunk() {
        val small = read(1_000L)
        assertEquals("RIFF", small.form)
        assertEquals("JUNK", small.chunk)
        assertEquals(1_072L, small.riffSize)
        assertEquals(1_000L, small.dataSize)
        assertEquals(0L, small.ds64Data) // the JUNK chunk is zeros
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
        assertEquals("ds64", big.chunk)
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
