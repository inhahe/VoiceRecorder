package com.lithic.voicerecorder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** A WAV that goes on in parts, as on a card that may be FAT32, with the parts made small. */
class WavPartsEncoderTest {

    @get:Rule val tmp = TemporaryFolder()

    private val spec = AudioFormatSpec(AudioFormat.WAV, 8_000, 0, 2) // 4-byte frames

    /** [frames] frames, each frame's bytes its own index (mod 256), so a split frame would show. */
    private fun sound(from: Int, frames: Int) = ByteArray(frames * 4) { ((from + it / 4) and 0xFF).toByte() }

    private fun samples(file: File): ByteArray {
        val bytes = file.readBytes()
        val w = WavFields.read(bytes)
        assertEquals("RIFF", w.form)
        assertEquals(bytes.size - w.dataOffset.toLong(), w.dataSize) // finished: its true size
        return bytes.copyOfRange(w.dataOffset, bytes.size)
    }

    @Test
    fun aTakeLongerThanAPartGoesOnInTheNextAtAFrame() {
        val first = File(tmp.root, "Take.wav")
        val told = ArrayList<File>()
        // 1 000 bytes a part: 250 frames.
        val enc = WavPartsEncoder(spec, first, partBytes = 1_002) { told.add(it) }
        enc.start()
        var at = 0
        for (n in listOf(100, 300, 7, 250)) { // 657 frames, in buffers across the splits
            enc.encode(sound(at, n), n * 4)
            at += n
        }
        enc.finish()
        val parts = listOf(first, File(tmp.root, "Take_part2.wav"), File(tmp.root, "Take_part3.wav"))
        assertEquals(parts, enc.files)
        assertEquals(parts.drop(1), told)
        // Each part a whole WAV of its own; together, the take, frame for frame.
        assertEquals(listOf(1_000, 1_000, 628), parts.map { samples(it).size })
        assertArrayEquals(sound(0, 657), parts.map { samples(it) }.reduce { a, b -> a + b })
    }

    @Test
    fun aTakeThatFitsIsOneFile() {
        val first = File(tmp.root, "Short.wav")
        val enc = WavPartsEncoder(spec, first, partBytes = 1_000)
        enc.start()
        enc.encode(sound(0, 250), 1_000) // exactly full: nothing more, no second part
        enc.finish()
        assertEquals(listOf(first), enc.files)
        assertEquals(1_000, samples(first).size)
    }

    @Test
    fun aNameAlreadyTakenIsPassedOver() {
        val first = File(tmp.root, "Take.wav")
        File(tmp.root, "Take_part2.wav").writeText("someone else's")
        val enc = WavPartsEncoder(spec, first, partBytes = 400)
        enc.start()
        enc.encode(sound(0, 150), 600)
        enc.finish()
        assertEquals(listOf(first, File(tmp.root, "Take_part2_2.wav")), enc.files)
        assertEquals("someone else's", File(tmp.root, "Take_part2.wav").readText())
    }

    @Test
    fun aPartTooSmallForAFrameIsRefused() {
        assertTrue(runCatching { WavPartsEncoder(spec, File(tmp.root, "x.wav"), partBytes = 3) }.isFailure)
    }

    @Test
    fun abortTakesAwayEveryPart() {
        val first = File(tmp.root, "Gone.wav")
        val enc = WavPartsEncoder(spec, first, partBytes = 400)
        enc.start()
        enc.encode(sound(0, 150), 600)
        enc.abort()
        assertTrue(enc.files.size == 2)
        assertFalse(enc.files.any { it.exists() })
    }
}
