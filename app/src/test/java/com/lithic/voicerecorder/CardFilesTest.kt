package com.lithic.voicerecorder

import org.junit.Assert.assertEquals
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
    fun aFileThatCantBePutBackFailsTheTry() {
        watched(failBack = true).use { f ->
            val error = runCatching { CardFiles.canGrowPast(f, limit = 5000) { true } }.exceptionOrNull()
            assertTrue("$error", error is IOException)
        }
    }

    // --- what a take knows of its card ------------------------------------------------------------

    /** What [CardFiles.answerFor] was handed to keep, as "id=answer". */
    private val kept = ArrayList<String>()

    private fun answerFor(dir: String, mountInfo: String?, remembered: Boolean?) =
        CardFiles.answerFor(dir, mountInfo, { id -> remembered.takeIf { id == "1234-ABCD" } }) { id, big -> kept.add("$id=$big") }

    @Test
    fun theMountIsBelievedBeforeWhatWasRemembered() {
        assertEquals(false, answerFor("/storage/1234-ABCD/Movies", card("vfat"), remembered = true).bigFiles)
        assertEquals(true, answerFor("/storage/1234-ABCD/Movies", card("exfat"), remembered = false).bigFiles)
    }

    @Test
    fun withoutTheMountWhatWasRememberedOfTheCardIsUsed() {
        assertEquals(true, answerFor("/storage/1234-ABCD/Movies", mountInfo = null, remembered = true).bigFiles)
        assertEquals(false, answerFor("/storage/1234-ABCD/Movies", card("sdfat", "rw"), remembered = false).bigFiles)
    }

    @Test
    fun whatATakeFindsIsKeptByTheCardsId() {
        val card = answerFor("/storage/1234-ABCD/Movies", mountInfo = null, remembered = null)
        assertNull(card.bigFiles)
        card.learnt(true)
        assertEquals(listOf("1234-ABCD=true"), kept)
    }

    @Test
    fun aCardWithoutAnIdIsFoundOutAfreshEachTake() {
        val card = answerFor("/mnt/media_rw/1234-ABCD/Movies", card("vfat"), remembered = true)
        assertNull(card.bigFiles)
        card.learnt(false)
        assertTrue(kept.isEmpty())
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

    @Test
    fun aCardsAnswerKnownAtTheStartIsNotRememberedAgain() {
        val remembered = ArrayList<Boolean>()
        val card = CardAnswer(false) { remembered.add(it) }
        card.learnt(true)
        assertEquals(false, card.bigFiles)
        assertTrue(remembered.isEmpty())
    }
}
