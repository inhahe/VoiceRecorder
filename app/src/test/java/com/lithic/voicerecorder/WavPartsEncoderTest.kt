package com.lithic.voicerecorder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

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

    /**
     * A real part, but one that answers [grows] for the card (null: can't tell), counting the tries
     * in [asked], and fails to finish with [finishError]; refuses writes past [refuseFrom] bytes,
     * as FAT32 refuses a file of 4 GiB; and waits on [stall] before writing, a card stalled.
     */
    private class Part(
        spec: AudioFormatSpec,
        file: File,
        private val grows: Boolean?,
        private val asked: IntArray,
        private val finishError: Throwable? = null,
        private val refuseFrom: Int? = null,
        private val stall: java.util.concurrent.CountDownLatch? = null,
        /** Past this many bytes, writes fail as on a full card. */
        private val failFrom: Int? = null,
    ) : WavPart {
        private val real = WavPcmEncoder(spec, file)
        private var written = 0
        override fun start() = real.start()
        override fun write(data: ByteArray, offset: Int, length: Int) {
            stall?.await()
            if (refuseFrom != null && written + length > refuseFrom) throw IOException("write failed: EFBIG (File too large)")
            if (failFrom != null && written + length > failFrom) throw IOException("write failed: ENOSPC (No space left on device)")
            real.write(data, offset, length)
            written += length
        }
        override fun canGrowPastFat32(): Boolean? {
            asked[0]++
            return grows
        }
        override fun finish() {
            real.finish()
            finishError?.let { throw it }
        }
        override fun abort() = real.abort()
    }

    /**
     * Parts of [partBytes], on a card that is FAT32 unless it [grows] past that ([told] of each
     * new part; [asked] counts the tries; [card] what the take knows of it), made by [make].
     */
    private fun parts(
        first: File,
        partBytes: Long,
        told: MutableList<File> = ArrayList(),
        grows: Boolean? = false,
        asked: IntArray = IntArray(1),
        card: CardAnswer? = CardAnswer(null),
        make: (AudioFormatSpec, File) -> WavPart = { s, f -> Part(s, f, grows, asked) },
    ) = WavPartsEncoder(spec, first, card, { told.add(it) }, partBytes, make)

    @Test
    fun aTakeLongerThanAPartGoesOnInTheNextAtAFrame() {
        val first = File(tmp.root, "Take.wav")
        val told = ArrayList<File>()
        // 1 000 bytes a part: 250 frames.
        val enc = parts(first, partBytes = 1_002, told)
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
    fun aCardThatHoldsBigFilesKeepsTheTakeInOne() {
        // exFAT: the first part, about to be full, can grow past FAT32's limit. Asked once.
        val first = File(tmp.root, "Long.wav")
        val asked = IntArray(1)
        val remembered = ArrayList<Boolean>()
        val card = CardAnswer(null) { remembered.add(it) }
        val enc = parts(first, partBytes = 1_000, grows = true, asked = asked, card = card)
        enc.start()
        repeat(4) { enc.encode(sound(it * 200, 200), 800) } // 3 200 bytes: three parts' worth
        enc.finish()
        assertEquals(listOf(first), enc.files)
        assertEquals(1, asked[0])
        assertArrayEquals(sound(0, 800), samples(first))
        // What it found is kept for the card's later takes.
        assertEquals(listOf(true), remembered)
    }

    @Test
    fun offACardTheWavIsOneFile() {
        val first = File(tmp.root, "Phone.wav")
        val asked = IntArray(1)
        val enc = parts(first, partBytes = 400, asked = asked, card = null)
        enc.start()
        enc.encode(sound(0, 250), 1_000)
        enc.finish()
        assertEquals(listOf(first), enc.files)
        assertEquals(0, asked[0])
    }

    @Test
    fun aCardKnownToHoldBigFilesIsNotTried() {
        // Its mount said so, or an earlier take found out.
        val first = File(tmp.root, "Known.wav")
        val asked = IntArray(1)
        val enc = parts(first, partBytes = 1_000, asked = asked, card = CardAnswer(true))
        enc.start()
        repeat(4) { enc.encode(sound(it * 200, 200), 800) }
        enc.finish()
        assertEquals(listOf(first), enc.files)
        assertEquals(0, asked[0])
    }

    @Test
    fun aCardKnownToBeFat32IsNotTriedAndSplits() {
        val first = File(tmp.root, "Fat.wav")
        val asked = IntArray(1)
        val enc = parts(first, partBytes = 400, grows = true, asked = asked, card = CardAnswer(false))
        enc.start()
        enc.encode(sound(0, 250), 1_000)
        enc.finish()
        assertEquals(3, enc.files.size)
        assertEquals(0, asked[0])
    }

    @Test
    fun aTryThatCantTellSplitsAndIsMadeAgainAtTheNextPart() {
        val first = File(tmp.root, "Unsure.wav")
        val asked = IntArray(1)
        val whys = ArrayList<String>()
        val card = CardAnswer(null, noAnswer = { whys.add(it) })
        val enc = parts(first, partBytes = 400, grows = null, asked = asked, card = card)
        enc.start()
        enc.encode(sound(0, 250), 1_000) // three parts: two full ones, each tried
        enc.finish()
        assertEquals(3, enc.files.size)
        assertEquals(2, asked[0])
        assertEquals(null, card.bigFiles)
        assertEquals("the log told each time", 2, whys.size)
    }

    @Test
    fun aTakeThatFitsIsOneFile() {
        val first = File(tmp.root, "Short.wav")
        val asked = IntArray(1)
        val enc = parts(first, partBytes = 1_000, asked = asked)
        enc.start()
        enc.encode(sound(0, 250), 1_000) // exactly full: nothing more, no second part
        enc.finish()
        assertEquals(listOf(first), enc.files)
        assertEquals(1_000, samples(first).size)
        assertEquals(0, asked[0]) // the card is tried only when the take must go on past a part
    }

    @Test
    fun aNameAlreadyTakenIsPassedOver() {
        val first = File(tmp.root, "Take.wav")
        File(tmp.root, "Take_part2.wav").writeText("someone else's")
        val enc = parts(first, partBytes = 400)
        enc.start()
        enc.encode(sound(0, 150), 600)
        enc.finish()
        assertEquals(listOf(first, File(tmp.root, "Take_part2_2.wav")), enc.files)
        assertEquals("someone else's", File(tmp.root, "Take_part2.wav").readText())
    }

    @Test
    fun aPartThatCantBeMadeEndsTheTakeKeepingWhatCameBefore() {
        val first = File(tmp.root, "Broken.wav")
        val full = IOException("No space left on device")
        val enc = parts(first, partBytes = 400, make = { s, f -> if (f == first) Part(s, f, false, IntArray(1)) else throw full })
        enc.start()
        enc.encode(sound(0, 150), 600) // handed over: the part is made on the writing's thread
        // Told at the next encode, or the end: as the capture thread ends a take that failed,
        // what it got is finished, the error told.
        val thrown = runCatching { enc.encode(sound(150, 1), 4); enc.finish() }.exceptionOrNull()
        assertSame(full, thrown?.cause)
        assertSame(thrown, endTake(enc, thrown, capturedBytes = 604))
        assertEquals(400, samples(first).size)
        assertFalse(File(tmp.root, "Broken_part2.wav").exists())
    }

    @Test
    fun aFullPartThatFailsToFinishFailsTheTake() {
        val first = File(tmp.root, "Unfinished.wav")
        val removed = IOException("the card was removed")
        val enc = parts(first, partBytes = 400, make = { s, f -> Part(s, f, false, IntArray(1), finishError = removed.takeIf { f == first }) })
        enc.start()
        enc.encode(sound(0, 150), 600)
        val thrown = runCatching { enc.finish() }.exceptionOrNull()
        assertSame(removed, thrown?.cause)
        assertEquals("no part after it", listOf(first), enc.files)
        // As the capture thread ends a take that failed: the error told, what it got kept.
        assertSame(thrown, endTake(enc, thrown, capturedBytes = 600))
        assertEquals(400, samples(first).size)
    }

    @Test
    fun aStalledCardDoesntHoldUpTheCapture() {
        // The capture thread hands the sound over and goes back to the microphone; the card catches up.
        // (The card comes back by itself after a while, so that a WAV written in place can't hang.)
        val first = File(tmp.root, "Slow.wav")
        val stall = java.util.concurrent.CountDownLatch(1)
        val cameBack = java.util.concurrent.atomic.AtomicBoolean(false)
        kotlin.concurrent.thread(isDaemon = true) {
            Thread.sleep(2_000)
            cameBack.set(true)
            stall.countDown()
        }
        val enc = parts(first, partBytes = 4_000, make = { s, f -> Part(s, f, false, IntArray(1), stall = stall) })
        enc.start()
        repeat(3) { enc.encode(sound(it * 100, 100), 400) }
        assertFalse("handed over without waiting for the card", cameBack.get())
        stall.countDown()
        enc.finish()
        assertArrayEquals(sound(0, 300), samples(first))
    }

    @Test
    fun aWriteThatFailsKeepsWhatCameBefore() {
        // The card full: the take fails at its next buffer, and the part keeps what it got.
        val first = File(tmp.root, "Full.wav")
        val enc = parts(first, partBytes = 4_000, make = { s, f -> Part(s, f, false, IntArray(1), failFrom = 400) })
        enc.start()
        enc.encode(sound(0, 100), 400)
        enc.encode(sound(100, 100), 400) // fails, on the writing's thread
        // Told at the next encode or, as here, the end.
        val thrown = runCatching { enc.finish() }.exceptionOrNull()
        assertTrue("$thrown", thrown is IOException)
        assertSame(thrown, endTake(enc, thrown, capturedBytes = 800))
        assertArrayEquals(sound(0, 100), samples(first))
    }

    @Test
    fun aCardWronglyBelievedToHoldBigFilesGoesBackToParts() {
        // Believed (a memory gone wrong, say), but its part is refused past FAT32's size.
        val first = File(tmp.root, "Wrong.wav")
        val remembered = ArrayList<Boolean>()
        val card = CardAnswer(true) { remembered.add(it) }
        val enc = parts(first, partBytes = 400, card = card, make = { s, f -> Part(s, f, true, IntArray(1), refuseFrom = 400) })
        enc.start()
        enc.encode(sound(0, 250), 1_000)
        enc.finish()
        assertEquals(3, enc.files.size)
        assertArrayEquals(sound(0, 250), enc.files.map { samples(it) }.reduce { a, b -> a + b })
        assertEquals(false, card.bigFiles)
        assertEquals("kept so for the card's later takes", listOf(false), remembered)
    }

    @Test
    fun aFrameSplitBetweenBuffersIsWrittenWhole() {
        // 1.5 frames, then 1.5 more: two whole frames, in order, and across a part's end too.
        val first = File(tmp.root, "Odd.wav")
        val enc = parts(first, partBytes = 4)
        enc.start()
        val two = sound(0, 3)
        enc.encode(two.copyOfRange(0, 6), 6)
        enc.encode(two.copyOfRange(6, 12), 6)
        enc.finish()
        assertArrayEquals(sound(0, 1), samples(first))
        assertArrayEquals(sound(1, 1), samples(File(tmp.root, "Odd_part2.wav")))
        assertArrayEquals(sound(2, 1), samples(File(tmp.root, "Odd_part3.wav")))
    }

    @Test
    fun aPartTooSmallForAFrameIsRefused() {
        assertTrue(runCatching { parts(File(tmp.root, "x.wav"), partBytes = 3) }.isFailure)
    }

    @Test
    fun abortTakesAwayEveryPart() {
        val first = File(tmp.root, "Gone.wav")
        val enc = parts(first, partBytes = 400)
        enc.start()
        enc.encode(sound(0, 150), 600)
        enc.abort()
        assertTrue(enc.files.size == 2)
        assertFalse(enc.files.any { it.exists() })
    }

    @Test
    fun aFullFat32PartIsAWholeRiffWavUnder4GiB() {
        assertTrue(WavPcmEncoder.HEADER_BYTES + WavPartsEncoder.FAT32_PART_BYTES <= CardFiles.FAT32_MAX_FILE)
        for (channels in listOf(1, 2)) {
            val frame = AudioFormatSpec.frameBytes(channels)
            val data = WavPartsEncoder.FAT32_PART_BYTES / frame * frame
            assertEquals("RIFF", WavFields.read(WavPcmEncoder.header(48_000, channels, data)).form)
        }
    }

    @Test
    fun aPartsNameFitsWhereTheTakesDid() {
        assertEquals("Take_part2", WavPartsEncoder.partBase("Take", 2, "wav"))
        // A take named as long as a name may be: its parts' names are shortened to fit, with
        // room for a "_2" should one be taken.
        val long = "é".repeat(125) // 250 bytes: room for its own ".wav", not for "_part12" too
        val part = WavPartsEncoder.partBase(long, 12, "wav")
        assertTrue(part.endsWith("_part12"))
        assertTrue((part + "_99.wav").toByteArray(Charsets.UTF_8).size <= WavPartsEncoder.MAX_NAME_BYTES)
        assertTrue(part.startsWith("é".repeat(100)))
        // An emoji, two UTF-16 units, is never cut in half.
        val emoji = "\uD83C\uDFB5".repeat(64) // 256 bytes
        val cut = WavPartsEncoder.partBase(emoji, 2, "wav").removeSuffix("_part2")
        assertTrue(cut.isNotEmpty() && cut.length % 2 == 0 && cut.all { Character.isSurrogate(it) })
        assertTrue(Character.isHighSurrogate(cut[cut.length - 2]) && Character.isLowSurrogate(cut.last()))
    }
}
