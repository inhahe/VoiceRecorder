package com.lithic.voicerecorder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * JVM checks for what a recording leaves on disk when it doesn't end cleanly:
 *
 * - a capture that fails partway keeps a finished file of what it got ([endTake]), rather than
 *   deleting the lot, which is what used to happen;
 * - a WAV is readable even if it never reaches finish() at all (the app killed mid-take).
 *
 * [WavPcmEncoder] is plain java.io, so it runs here for real. The MediaCodec encoder can't.
 */
class PartialRecordingTest {

    @get:Rule val tmp = TemporaryFolder()

    private val spec = AudioFormatSpec(AudioFormat.WAV, 44100, 128, 1)

    /** 0.1 s of mono 16-bit PCM, patterned so a mangled byte would show. */
    private val chunk = ByteArray(8820) { (it % 251).toByte() }

    private val file get() = File(tmp.root, "take.wav")

    /** A WAV take as the app writes one ([PcmEncoderFactory]: a [WavPartsEncoder]), started. */
    private fun startedWav() = WavPartsEncoder(spec, file, card = null).also { it.start() }

    /** The header fields a player relies on, read straight off the disk. */
    private data class Header(val riffSize: Long, val dataSize: Long, val channels: Int, val rate: Int)

    private fun header(): Header {
        val w = WavFields.read(file.readBytes())
        assertEquals("RIFF", w.form)
        assertEquals("JUNK", w.firstChunk) // held for RF64's ds64
        return Header(riffSize = w.riffSize, dataSize = w.dataSize, channels = w.channels, rate = w.sampleRate)
    }

    @Test fun `a capture that fails partway keeps a finished file of what it got`() {
        val enc = startedWav()
        repeat(3) { enc.encode(chunk, chunk.size) }
        val readError = IllegalStateException("AudioRecord.read error -6")

        val reported = endTake(enc, readError, capturedBytes = 3L * chunk.size)

        assertSame("the capture error is what gets reported", readError, reported)
        assertTrue("the partial file must survive the error", file.exists())
        assertEquals(Header(72L + 3 * chunk.size, 3L * chunk.size, 1, 44100), header())
        val bytes = file.readBytes()
        val audio = bytes.copyOfRange(WavFields.read(bytes).dataOffset, bytes.size)
        assertArrayEquals(chunk + chunk + chunk, audio)
    }

    @Test fun `a take that fails before capturing anything is discarded`() {
        val enc = startedWav()
        val reported = endTake(enc, IllegalStateException("AudioRecord.read error -3"), capturedBytes = 0)
        assertFalse("nothing was captured, so there's nothing to keep", file.exists())
        assertEquals("AudioRecord.read error -3", reported?.message)
    }

    @Test fun `a clean stop finishes the file and reports nothing`() {
        val enc = startedWav()
        enc.encode(chunk, chunk.size)
        assertNull(endTake(enc, null, capturedBytes = chunk.size.toLong()))
        assertEquals(Header(72L + chunk.size, chunk.size.toLong(), 1, 44100), header())
    }

    @Test fun `a failure to finish never deletes the file`() {
        // A part-written file can still be recovered with tools; a deleted one can't.
        val enc = FakeEncoder(finishError = IllegalStateException("muxer stop failed"))
        val reported = endTake(enc, null, capturedBytes = 100)
        assertFalse(enc.aborted)
        assertEquals("muxer stop failed", reported?.message)
    }

    @Test fun `when finishing fails too, the capture error is still the one reported`() {
        // The root cause is what the user needs to see, not the knock-on failure.
        val enc = FakeEncoder(finishError = IllegalStateException("muxer stop failed"))
        val readError = IllegalStateException("AudioRecord.read error -6")
        assertSame(readError, endTake(enc, readError, capturedBytes = 100))
        assertFalse(enc.aborted)
    }

    @Test fun `finishing a WAV twice keeps the file`() {
        val enc = startedWav()
        enc.encode(chunk, chunk.size)
        enc.finish()
        enc.finish()
        assertEquals(chunk.size.toLong(), header().dataSize)
    }

    @Test fun `a WAV cut off before finish still has a readable header`() {
        // What the app being killed mid-take leaves behind: finish() never runs. Both sizes read
        // as "unknown" (0xFFFFFFFF), which ffmpeg and libsndfile take as "to the end of the file".
        val enc = startedWav()
        repeat(2) { enc.encode(chunk, chunk.size) }
        try {
            assertEquals(Header(0xFFFFFFFFL, 0xFFFFFFFFL, 1, 44100), header())
            assertEquals(WavPcmEncoder.HEADER_BYTES + 2L * chunk.size, file.length())
        } finally {
            enc.abort() // release the handle so the temporary folder can be cleaned up
        }
    }

    @Test fun `a WAV cut off past 4 GiB is RF64 already, all but its last second`() {
        // 4 GiB can't be written here: the limit is put at 10 000 bytes instead. 0.1 s chunks.
        val enc = WavPcmEncoder(spec, file, riffLimit = 10_000)
        enc.start()
        try {
            repeat(15) { enc.write(chunk, 0, chunk.size) }
            // Past the limit at the second chunk (17 640 bytes), then every second of sound
            // (88 200 bytes): last at the twelfth, 105 840.
            val cut = WavFields.read(file.readBytes())
            assertEquals("RF64", cut.form)
            assertEquals(105_840L, cut.ds64Data)
            assertEquals(105_840L / 2, cut.ds64Frames)
            assertEquals(1_200L, WavLayout.read(file)!!.durationMs)
            enc.finish()
            assertEquals(15L * chunk.size, WavFields.read(file.readBytes()).ds64Data)
        } finally {
            enc.abort()
        }
    }

    @Test fun `a limit past what RIFF can say is refused`() {
        // RIFF headers past 32 bits would have wrapped sizes.
        assertTrue(runCatching { WavPcmEncoder(spec, file, riffLimit = WavPcmEncoder.RIFF_LIMIT + 1) }.isFailure)
        assertTrue(runCatching { WavPcmEncoder(spec, file, riffLimit = -1) }.isFailure)
    }

    @Test fun `below the limit a WAV cut off keeps its sizes unknown`() {
        val enc = WavPcmEncoder(spec, file, riffLimit = 1_000_000)
        enc.start()
        try {
            repeat(15) { enc.write(chunk, 0, chunk.size) }
            val cut = WavFields.read(file.readBytes())
            assertEquals("RIFF", cut.form)
            assertEquals(0xFFFFFFFFL, cut.dataSize)
        } finally {
            enc.abort()
        }
    }

    @Test fun `trying the card leaves the file as it was`() {
        // As at a part's end on a card, with the limit put low: grown past it, then back.
        // Room enough, whatever the temporary folder's disk has.
        val enc = WavPcmEncoder(spec, file, WavPcmEncoder.RIFF_LIMIT, fat32Limit = 1_000_000, usableSpace = { Long.MAX_VALUE })
        enc.start()
        try {
            enc.write(chunk, 0, chunk.size)
            assertEquals(true, enc.canGrowPastFat32())
            assertEquals(80L + chunk.size, file.length())
            enc.write(chunk, 0, chunk.size) // and the next write goes where it would have
            enc.finish()
            assertArrayEquals(chunk + chunk, file.readBytes().copyOfRange(80, file.length().toInt()))
        } finally {
            enc.abort()
        }
    }

    @Test fun `a card too full to try is not tried`() {
        // It would refuse for want of room: that says nothing of the card.
        val enc = WavPcmEncoder(spec, file, WavPcmEncoder.RIFF_LIMIT, fat32Limit = 1_000_000, usableSpace = { 1L shl 20 })
        enc.start()
        try {
            enc.write(chunk, 0, chunk.size)
            assertNull(enc.canGrowPastFat32())
        } finally {
            enc.abort()
        }
    }

    /** A file whose next write ([failNext]) gets half its bytes in, then fails: as a card filling, or refusing. */
    private class HalfWrite(f: File) : java.io.RandomAccessFile(f, "rw") {
        var failNext = false

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (!failNext) return super.write(b, off, len)
            failNext = false
            super.write(b, off, len / 2)
            throw java.io.IOException("write failed: EFBIG (File too large)")
        }
    }

    @Test fun `a write that fails partway leaves the next where it began`() {
        lateinit var raf: HalfWrite
        val enc = WavPcmEncoder(spec, file, WavPcmEncoder.RIFF_LIMIT, openFile = { HalfWrite(it).also { f -> raf = f } })
        enc.start()
        try {
            val other = ByteArray(chunk.size) { 7 }
            enc.write(chunk, 0, chunk.size)
            raf.failNext = true
            assertTrue(runCatching { enc.write(other, 0, other.size) }.isFailure)
            enc.write(chunk, 0, chunk.size)
            enc.finish()
            val bytes = file.readBytes()
            assertArrayEquals(chunk + chunk, bytes.copyOfRange(80, 80 + 2 * chunk.size))
            assertEquals(2L * chunk.size, WavFields.read(bytes).dataSize)
        } finally {
            enc.abort()
        }
    }

    /** A file that can't be made shorter: as a failing card refuses to cut stray bytes away. */
    private class NoShrink(f: File) : java.io.RandomAccessFile(f, "rw") {
        override fun setLength(newLength: Long) {
            if (newLength < length()) throw java.io.IOException("ftruncate failed: EIO (I/O error)")
            super.setLength(newLength)
        }
    }

    @Test fun `the header is written even if the stray bytes can't be cut`() {
        // The card failing as a try put the file back, and again as finish() cuts the rest.
        val enc = WavPcmEncoder(spec, file, WavPcmEncoder.RIFF_LIMIT, openFile = ::NoShrink)
        enc.start()
        try {
            enc.write(chunk, 0, chunk.size)
            java.io.RandomAccessFile(file, "rw").use { it.setLength(it.length() + 1_000) }
            enc.finish()
            // The sizes say the sound, the stray bytes past it, where readers stop.
            assertEquals(chunk.size.toLong(), WavFields.read(file.readBytes()).dataSize)
            assertEquals(80L + chunk.size + 1_000, file.length())
        } finally {
            enc.abort()
        }
    }

    @Test fun `bytes past the sound are not counted as sound`() {
        // As a try of the card that couldn't put the file back would leave it: longer than written.
        val enc = WavPcmEncoder(spec, file)
        enc.start()
        try {
            enc.write(chunk, 0, chunk.size)
            java.io.RandomAccessFile(file, "rw").use { it.setLength(it.length() + 1_000) }
            enc.finish()
            assertEquals(80L + chunk.size, file.length())
            assertEquals(chunk.size.toLong(), WavFields.read(file.readBytes()).dataSize)
        } finally {
            enc.abort()
        }
    }

    @Test fun `the header describes stereo correctly`() {
        val stereo = WavPcmEncoder(spec.copy(channels = 2, sampleRate = 48000), file)
        stereo.start()
        stereo.write(chunk, 0, chunk.size)
        stereo.finish()
        val w = WavFields.read(file.readBytes())
        assertEquals(1, w.formatTag) // PCM
        assertEquals(2, w.channels)
        assertEquals(48000, w.sampleRate)
        assertEquals(48000 * 4, w.byteRate)
        assertEquals(4, w.blockAlign)
        assertEquals(16, w.bitsPerSample)
    }

    private class FakeEncoder(private val finishError: Throwable? = null) : PcmEncoder {
        var aborted = false
        override val files: List<File> = emptyList()
        override fun start() {}
        override fun encode(data: ByteArray, len: Int) {}
        override fun finish() { finishError?.let { throw it } }
        override fun abort() { aborted = true }
    }
}
