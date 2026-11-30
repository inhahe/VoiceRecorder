package com.lithic.voicerecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

class CardFilesTest {

    @get:Rule val tmp = TemporaryFolder()

    // --- which card ---------------------------------------------------------------------------

    @Test
    fun aCardsIdIsItsFolderUnderStorage() {
        assertEquals("1234-ABCD", CardFiles.volumeId("/storage/1234-ABCD/DCIM/Video recorder"))
        assertEquals("1234-ABCD", CardFiles.volumeId("/storage/1234-ABCD"))
        assertEquals("1234-ABCD", CardFiles.volumeId("/storage/1234-ABCD/"))
    }

    @Test
    fun thePhonesOwnStorageHasNoCardId() {
        assertNull(CardFiles.volumeId("/storage/emulated/0/Movies"))
        assertNull(CardFiles.volumeId("/storage/self/primary"))
        assertNull(CardFiles.volumeId("/sdcard/Movies"))
        assertNull(CardFiles.volumeId("/storage"))
        assertNull(CardFiles.volumeId("storage/1234-ABCD"))
    }

    // --- what the mount table says --------------------------------------------------------------

    /** A line of `/proc/self/mountinfo` mounting [type] from [source] at [point]. */
    private fun mount(point: String, type: String, options: String = "rw,dirsync,uid=1023,gid=1023", source: String = "/dev/block/vold/public:179,65") =
        "1203 1076 179:65 / $point rw,nosuid,nodev,noexec,noatime master:52 - $type $source $options"

    /** As Android 11 and later list a card: its own mount, and the FUSE layer apps see it through. */
    private fun card(type: String, options: String = "rw,dirsync,uid=1023,gid=1023", id: String = "1234-ABCD") = listOf(
        "22 1 253:5 / / ro,relatime shared:1 - ext4 /dev/block/dm-5 ro,seclabel",
        mount("/mnt/media_rw/$id", type, options),
        mount("/storage/$id", "fuse", "rw,lazytime,user_id=0,group_id=0,allow_other", source = "/dev/fuse"),
        mount("/mnt/user/0/$id", "fuse", "rw,lazytime,user_id=0,group_id=0,allow_other", source = "/dev/fuse"),
    ).joinToString("\n")

    @Test
    fun theCardsOwnMountSaysItsType() {
        assertEquals("vfat", CardFiles.typeFromMountInfo(card("vfat"), "1234-ABCD"))
        assertEquals("exfat", CardFiles.typeFromMountInfo(card("exfat"), "1234-ABCD"))
    }

    @Test
    fun anotherCardsMountSaysNothing() {
        assertNull(CardFiles.typeFromMountInfo(card("vfat", id = "5678-EF01"), "1234-ABCD"))
        // Nor one whose id merely ends the same way.
        assertNull(CardFiles.typeFromMountInfo(mount("/mnt/pass_through/0/X1234-ABCD", "vfat"), "1234-ABCD"))
    }

    @Test
    fun aLayerOverTheCardSaysNothing() {
        val layers = listOf(
            mount("/storage/1234-ABCD", "fuse", source = "/dev/fuse"),
            mount("/mnt/runtime/write/1234-ABCD", "sdcardfs", source = "/mnt/media_rw/1234-ABCD"),
        ).joinToString("\n")
        assertNull(CardFiles.typeFromMountInfo(layers, "1234-ABCD"))
    }

    @Test
    fun withoutItsOwnMountAnotherOfTheCardSays() {
        val bound = listOf(
            mount("/storage/1234-ABCD", "fuse", source = "/dev/fuse"),
            mount("/mnt/pass_through/0/1234-ABCD", "exfat"),
        ).joinToString("\n")
        assertEquals("exfat", CardFiles.typeFromMountInfo(bound, "1234-ABCD"))
    }

    @Test
    fun samsungsSdfatSaysWhatItServes() {
        val options = "rw,dirsync,fs=%s,uid=1023,gid=1023,fmask=0007,dmask=0007"
        assertEquals("exfat", CardFiles.typeFromMountInfo(card("sdfat", options.format("exfat")), "1234-ABCD"))
        assertEquals("vfat", CardFiles.typeFromMountInfo(card("sdfat", options.format("vfat:32")), "1234-ABCD"))
        assertEquals("sdfat", CardFiles.typeFromMountInfo(card("sdfat", "rw,dirsync,uid=1023"), "1234-ABCD"))
    }

    @Test
    fun linesThatArentMountsAreSkipped() {
        val table = "\n\ngarbage\n1 2 3 - \n" + card("exfat")
        assertEquals("exfat", CardFiles.typeFromMountInfo(table, "1234-ABCD"))
    }

    @Test
    fun whatATypeSaysOfBigFiles() {
        for (type in listOf("vfat", "msdos", "VFAT")) assertEquals(type, false, CardFiles.holdsBigFiles(type))
        for (type in listOf("exfat", "texfat", "ext4", "f2fs", "ntfs3")) assertEquals(type, true, CardFiles.holdsBigFiles(type))
        for (type in listOf("sdfat", "fuseblk", "unknown", null)) assertNull("$type", CardFiles.holdsBigFiles(type))
    }

    // --- the try -------------------------------------------------------------------------------

    /**
     * A file that records the lengths it is set to. The first, growing it, can fail as FAT32 refuses
     * ([refuse]) or as a failing card does ([broken]), or be swallowed; the second can fail.
     */
    private class Watched(
        file: File,
        val refuse: Boolean = false,
        val broken: Boolean = false,
        val swallow: Boolean = false,
        val failBack: Boolean = false,
    ) : RandomAccessFile(file, "rw") {
        val lengths = ArrayList<Long>()

        override fun setLength(newLength: Long) {
            lengths.add(newLength)
            when {
                lengths.size == 1 && refuse -> throw IOException("ftruncate failed: EFBIG (File too large)")
                lengths.size == 1 && broken -> throw IOException("ftruncate failed: EIO (I/O error)")
                lengths.size == 1 && swallow -> return
                lengths.size == 2 && failBack -> throw IOException("ftruncate failed: EIO (I/O error)")
            }
            super.setLength(newLength)
        }
    }

    /** A [Watched] file of 1000 bytes, about to be written at byte 600. */
    private fun watched(refuse: Boolean = false, broken: Boolean = false, swallow: Boolean = false, failBack: Boolean = false): Watched {
        val f = Watched(tmp.newFile(), refuse, broken, swallow, failBack)
        f.write(ByteArray(1000))
        f.seek(600)
        return f
    }

    private fun Watched.isAsItWas() {
        assertEquals(1000L, length())
        assertEquals(600L, filePointer)
    }

    @Test
    fun aFileThatCanGrowPastTheLimitIsPutBackAsItWas() {
        watched().use { f ->
            var growth = -1L
            assertEquals(true, CardFiles.canGrowPast(f, limit = 5000) { growth = it; true })
            assertEquals(4001L, growth)
            assertEquals(listOf(5001L, 1000L), f.lengths)
            f.isAsItWas()
        }
    }

    @Test
    fun aRefusalIsANo() {
        watched(refuse = true).use { f ->
            assertEquals(false, CardFiles.canGrowPast(f, limit = 5000) { true })
            f.isAsItWas()
            assertEquals("not set again: it didn't grow", listOf(5001L), f.lengths)
        }
    }

    @Test
    fun aFailedTryIsNotMadeWorseByPuttingBackWhatDidntChange() {
        // The card failing: the grow fails, and setting the length again would fail as well.
        watched(broken = true, failBack = true).use { f ->
            assertNull(CardFiles.canGrowPast(f, limit = 5000) { true })
            f.isAsItWas()
        }
    }

    @Test
    fun aCardFailingSaysNothingOfIt() {
        // Not FAT32's refusal: no answer, so nothing is kept for the card.
        watched(broken = true).use { f ->
            assertNull(CardFiles.canGrowPast(f, limit = 5000) { true })
            f.isAsItWas()
        }
    }

    @Test
    fun aRefusalSwallowedIsStillANo() {
        // A storage layer that reports success but leaves the length alone.
        watched(swallow = true).use { f ->
            assertEquals(false, CardFiles.canGrowPast(f, limit = 5000) { true })
            f.isAsItWas()
        }
    }

    @Test
    fun aTryNotAllowedIsNoAnswerAndLeavesTheFileAlone() {
        watched().use { f ->
            assertNull(CardFiles.canGrowPast(f, limit = 5000) { false })
            assertTrue(f.lengths.isEmpty())
            f.isAsItWas()
        }
    }

    @Test
    fun aCallerThatCanLiveWithAFileLeftGrownGetsTheAnswer() {
        // A WAV's part, grown by less than a frame: the next write covers it.
        watched(failBack = true).use { f ->
            var stuck: IOException? = null
            assertEquals(true, CardFiles.canGrowPast(f, limit = 5000, stuck = { stuck = it }) { true })
            assertTrue(stuck != null)
        }
    }

    @Test
    fun aFileThatCantBePutBackFailsTheTry() {
        watched(failBack = true).use { f ->
            val error = runCatching { CardFiles.canGrowPast(f, limit = 5000) { true } }.exceptionOrNull()
            assertTrue("$error", error is IOException)
        }
    }

    // --- what a take knows of its card ------------------------------------------------------------

    /** What [CardFiles.answerFor] was told takes found, as "key=answer" (a null key: nothing to keep it under). */
    private val kept = ArrayList<String>()

    private val size = 63_864_569_856L // a 64 GB card

    /** What takes have kept, as Settings keeps it. */
    private val memory = HashMap<String, Boolean>()

    /**
     * What a take in [dir] knows of its card of [totalBytes], [memory] holding [remembered] (if
     * any) for 1234-ABCD of [size] and whatever earlier takes here found.
     */
    private fun answerFor(dir: String, mountInfo: String?, remembered: Boolean?, totalBytes: Long = size): CardAnswer {
        remembered?.let { memory["1234-ABCD/$size"] = it }
        return CardFiles.answerFor(CardFiles.knownOf(dir, totalBytes, mountInfo, memory::get)) { key, big ->
            kept.add("$key=$big")
            if (key != null) memory[key] = big
        }
    }

    @Test
    fun theMountIsBelievedBeforeWhatWasRemembered() {
        val vfat = answerFor("/storage/1234-ABCD/Movies", card("vfat"), remembered = true)
        assertEquals(false, vfat.bigFiles)
        assertEquals("its mount says vfat", vfat.from)
        assertEquals(true, answerFor("/storage/1234-ABCD/Movies", card("exfat"), remembered = null).bigFiles)
    }

    @Test
    fun aRefusalRememberedOutranksTheMountsYes() {
        // A take on this card was refused a file of 4 GiB, its mount saying exfat all the same.
        val got = answerFor("/storage/1234-ABCD/Movies", card("exfat"), remembered = false)
        assertEquals(false, got.bigFiles)
        assertTrue(got.from, got.from.contains("refuses"))
    }

    @Test
    fun whatATryFindsIsLearntOrTakesBackABelievedYes() {
        val remembered = ArrayList<Boolean>()
        CardAnswer(null) { remembered.add(it) }.also { it.found(true) }.let { assertEquals(true, it.bigFiles) }
        val believed = CardAnswer(true) { remembered.add(it) }
        believed.found(false)
        assertEquals(false, believed.bigFiles)
        // A believed no isn't overturned by a try (FAT32 can't hold such a file at all).
        val no = CardAnswer(false) { remembered.add(it) }
        no.found(true)
        assertEquals(false, no.bigFiles)
        assertEquals(listOf(true, false), remembered)
    }

    @Test
    fun withoutTheMountWhatWasRememberedOfTheCardIsUsed() {
        val got = answerFor("/storage/1234-ABCD/Movies", mountInfo = null, remembered = true)
        assertEquals(true, got.bigFiles)
        assertTrue(got.from, got.from.startsWith("remembered"))
        assertEquals(false, answerFor("/storage/1234-ABCD/Movies", card("sdfat", "rw"), remembered = false).bigFiles)
    }

    @Test
    fun whatATakeFindsIsKeptByTheCardsSerialAndSize() {
        val got = answerFor("/storage/1234-ABCD/Movies", mountInfo = null, remembered = null)
        assertNull(got.bigFiles)
        assertTrue(got.from, got.from.endsWith("to be tried"))
        got.learnt(true)
        assertEquals(listOf("1234-ABCD/$size=true"), kept)
    }

    @Test
    fun theNextTakeOnTheCardKnowsWhatTheLastFound() {
        answerFor("/storage/1234-ABCD/Movies", mountInfo = null, remembered = null).learnt(true)
        assertEquals(true, answerFor("/storage/1234-ABCD/DCIM", mountInfo = null, remembered = null).bigFiles)
    }

    @Test
    fun anotherCardWithTheSameSerialIsNotTakenForIt() {
        // A formatter that writes the same serial on every card: a FAT32 card of 32 GB must not
        // inherit the exFAT card's yes, or its take would run into 4 GiB and fail.
        answerFor("/storage/1234-ABCD/Movies", mountInfo = null, remembered = null).learnt(true)
        assertNull(answerFor("/storage/1234-ABCD/Movies", mountInfo = null, remembered = null, totalBytes = 31_902_400_512L).bigFiles)
    }

    @Test
    fun aVolumeNamedWithoutASerialIsNotRemembered() {
        // Every such card in the slot has that name: the next one there finds out afresh.
        val got = answerFor("/storage/public:179,65/Movies", mountInfo = null, remembered = null)
        assertTrue(got.from, got.from.contains("isn't a serial"))
        got.learnt(true)
        assertEquals("told, for the log, with nothing to keep it under", listOf("null=true"), kept)
        assertNull(answerFor("/storage/public:179,65/Movies", mountInfo = null, remembered = null).bigFiles)
    }

    @Test
    fun aCardWhoseSizeCantBeReadIsNotRemembered() {
        val got = answerFor("/storage/1234-ABCD/Movies", mountInfo = null, remembered = true, totalBytes = 0)
        assertNull(got.bigFiles)
        assertTrue(got.from, got.from.contains("its size unreadable"))
    }

    @Test
    fun aCardWithoutAnIdIsFoundOutAfreshEachTake() {
        val got = answerFor("/mnt/media_rw/1234-ABCD/Movies", card("vfat"), remembered = true)
        assertNull(got.bigFiles)
        got.learnt(false)
        assertEquals(listOf("null=false"), kept)
    }

    @Test
    fun whatIsKnownSaysHowItIsKnown() {
        fun known(mountInfo: String?, remembered: Boolean?, dir: String = "/storage/1234-ABCD/Movies"): CardKnown {
            remembered?.let { memory["1234-ABCD/$size"] = it } ?: memory.clear()
            return CardFiles.knownOf(dir, size, mountInfo, memory::get)
        }
        known(card("exfat"), null).let {
            assertEquals(CardKnown.Source.MOUNT, it.source)
            assertEquals("exfat", it.type)
            assertEquals("1234-ABCD/$size", it.key)
        }
        assertEquals(CardKnown.Source.MEMORY, known(null, true).source)
        assertEquals(CardKnown.Source.REFUSED, known(card("exfat"), false).source)
        known(null, null).let {
            assertEquals(CardKnown.Source.NONE, it.source)
            assertNull(it.bigFiles)
        }
        known(null, null, dir = "/mnt/media_rw/1234-ABCD").let {
            assertEquals(CardKnown.Source.NONE, it.source)
            assertNull(it.id)
            assertNull(it.key)
        }
    }

    @Test
    fun fileSystemsAreNamedAsPeopleNameThem() {
        assertEquals("FAT32", CardFiles.typeName("vfat"))
        assertEquals("exFAT", CardFiles.typeName("exfat"))
        assertEquals("ext4", CardFiles.typeName("ext4"))
    }

    @Test
    fun aCardIsKeptByItsFileSystemsSerial() {
        assertEquals("1234-ABCD/1000", CardFiles.memoryKey("1234-ABCD", 1000))
        assertEquals("0123456789ABCDEF/1000", CardFiles.memoryKey("0123456789ABCDEF", 1000)) // NTFS
        assertEquals("6f3c2a1e-0b1d-4c2e-9f7a-1b2c3d4e5f60/1000", CardFiles.memoryKey("6f3c2a1e-0b1d-4c2e-9f7a-1b2c3d4e5f60", 1000))
        assertNull(CardFiles.memoryKey("public:179,65", 1000))
        assertNull(CardFiles.memoryKey("ABC", 1000))
        assertNull("no size, no telling it apart", CardFiles.memoryKey("1234-ABCD", 0))
    }

    @Test
    fun aCardsAnswerIsLearntOnceAndRemembered() {
        val remembered = ArrayList<Boolean>()
        val card = CardAnswer(null) { remembered.add(it) }
        assertNull(card.bigFiles)
        card.learnt(true)
        card.learnt(false) // the take's other file, later: the first answer stands
        assertEquals(true, card.bigFiles)
        assertEquals(listOf(true), remembered)
    }

    private val efbig = IOException("write failed: EFBIG (File too large)")

    @Test
    fun aYesBeliedByARefusalIsTakenBack() {
        val remembered = ArrayList<Boolean>()
        val card = CardAnswer(true) { remembered.add(it) }
        // As the MP4's writing hands it on: the refusal as the cause.
        assertTrue(card.refutedBy(IOException("write failed: EFBIG (File too large)", efbig)))
        assertEquals(false, card.bigFiles)
        assertEquals(listOf(false), remembered)
        assertFalse("once", card.refutedBy(efbig))
    }

    @Test
    fun onlyARefusalOfTheSizeBeliesAYes() {
        val card = CardAnswer(true)
        assertFalse(card.refutedBy(IOException("write failed: EIO (I/O error)")))
        assertEquals(true, card.bigFiles)
        // Nor is a no, or a card not known yet, taken for a yes to take back.
        assertFalse(CardAnswer(null).refutedBy(efbig))
        assertFalse(CardAnswer(false).refutedBy(efbig))
    }

    @Test
    fun aCardsAnswerKnownAtTheStartIsNotRememberedAgain() {
        val remembered = ArrayList<Boolean>()
        val card = CardAnswer(false) { remembered.add(it) }
        card.learnt(true)
        assertEquals(false, card.bigFiles)
        assertTrue(remembered.isEmpty())
    }
}
