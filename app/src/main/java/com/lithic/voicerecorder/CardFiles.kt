package com.lithic.voicerecorder

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Whether a folder's storage holds files of 4 GiB or more. FAT32, which a removable card may be
 * (as a rule one of 32 GB or less), holds none; exFAT (most cards above 32 GB), and the file
 * systems a USB drive may have, hold files of any size; the phone's own storage too. Android's
 * API can't say which a card is. The mount table usually does ([typeFromMountInfo]: the card's
 * own mount, `/mnt/media_rw/<its id>`, with its type); where it doesn't (the mount isn't listed,
 * or its type says nothing, as a FUSE driver's doesn't), a file about to reach 4 GiB is tried
 * ([canGrowPast]). What a try finds is kept for the card ([memoryKey], [answerFor]), so a card is
 * tried once, unless its tries can't tell (a card too full, or failing) or it can't be told from
 * others. Shared with the video recorder. Pure, apart from [readMountInfo].
 */
object CardFiles {

    /** The most FAT32 holds in one file: 4 GiB less a byte. */
    const val FAT32_MAX_FILE = 0xFFFFFFFFL

    /**
     * The id of the removable volume [dir] is on (`1234-ABCD` in `/storage/1234-ABCD/...`), or
     * null for the phone's own storage (`/storage/emulated/...`) and anything not under
     * `/storage`. [dir] as its canonical path.
     */
    fun volumeId(dir: String): String? {
        val parts = dir.trimEnd('/').split('/')
        if (parts.size < 3 || parts[0].isNotEmpty() || parts[1] != "storage") return null
        val id = parts[2]
        return id.takeIf { it.isNotEmpty() && it != "emulated" && it != "self" }
    }

    /**
     * The file system [mountInfo] (as `/proc/self/mountinfo` reads) gives the volume [id]: its
     * own mount, `/mnt/media_rw/<id>`, or failing that any mount at a path ending `/<id>` whose
     * type isn't a layer over another (FUSE, sdcardfs and the like, which say nothing of the
     * card); null if none is listed. Samsung's `sdfat`, which serves FAT and exFAT alike, is
     * what its `fs=` option says it is serving (`fs=exfat`, `fs=vfat:32`): `exfat`, `vfat`.
     */
    fun typeFromMountInfo(mountInfo: String, id: String): String? {
        var fallback: String? = null
        for (line in mountInfo.lineSequence()) {
            // <id> <parent> <dev> <root> <mount point> <options> [optional...] - <type> <source> <options>
            val sep = line.indexOf(" - ")
            if (sep < 0) continue
            val left = line.substring(0, sep).split(' ')
            val right = line.substring(sep + 3).split(' ')
            if (left.size < 5 || right.isEmpty()) continue
            val point = left[4]
            val type = right[0].let { if (it == "sdfat") servedBySdfat(right.getOrNull(2)) else it }
            if (point == "/mnt/media_rw/$id") return type
            if (fallback == null && point.endsWith("/$id") && type !in LAYERS) fallback = type
        }
        return fallback
    }

    /** What an `sdfat` mount with [options] serves (its `fs=` option, `vfat:32` read as `vfat`), or `sdfat` if they don't say. */
    private fun servedBySdfat(options: String?): String =
        options?.split(',')?.firstOrNull { it.startsWith("fs=") }?.removePrefix("fs=")?.substringBefore(':')
            ?.takeIf { it.isNotEmpty() } ?: "sdfat"

    /** The mount table's types that are layers over another file system: they say nothing of it. */
    private val LAYERS = setOf("fuse", "fuseblk", "sdcardfs", "esdfs", "tmpfs", "overlay")

    /** What a file system type says of files of 4 GiB: yes, no, or null (it can't say). */
    fun holdsBigFiles(type: String?): Boolean? = when (type?.lowercase()) {
        "vfat", "msdos", "fat", "fat32", "umsdos" -> false
        "exfat", "texfat", "ext4", "ext3", "f2fs", "ntfs", "ntfs3", "btrfs", "xfs" -> true
        else -> null // a FUSE driver (fuseblk), an sdfat that didn't say, or not listed
    }

    /**
     * What is known of the card [dir] is on (a canonical path on a removable card of
     * [totalBytes]) before a take: what its mount in [mountInfo] says, else what [remembered] has
     * under its [memoryKey] from an earlier take (a no remembered outranking the mount's yes),
     * else nothing yet. For a take ([answerFor]) and the settings screen alike.
     */
    fun knownOf(dir: String, totalBytes: Long, mountInfo: String?, remembered: (key: String) -> Boolean?): CardKnown {
        val id = volumeId(dir) ?: return CardKnown(null, null, null, null, CardKnown.Source.NONE, "no volume id in $dir: to be tried")
        val type = mountInfo?.let { typeFromMountInfo(it, id) }
        val mounted = holdsBigFiles(type)
        val key = memoryKey(id, totalBytes)
        // A no a take found outranks the mount's yes (a card that refused a file of 4 GiB through
        // its storage layer); the mount's no, a yes remembered.
        val memory = if (mounted != false && key != null) remembered(key) else null
        val refused = memory == false && mounted == true
        val source = when {
            refused -> CardKnown.Source.REFUSED
            mounted != null -> CardKnown.Source.MOUNT
            memory != null -> CardKnown.Source.MEMORY
            else -> CardKnown.Source.NONE
        }
        val log = when (source) {
            CardKnown.Source.REFUSED -> "its mount says $type, but a take found it refuses files of 4 GiB (remembered under $key)"
            CardKnown.Source.MOUNT -> "its mount says $type"
            CardKnown.Source.MEMORY -> "remembered under $key"
            CardKnown.Source.NONE -> "its mount says ${type ?: if (mountInfo == null) "nothing (unreadable)" else "nothing"}: to be tried" +
                when {
                    key != null -> ""
                    totalBytes <= 0 -> ", and not remembered (its size unreadable)"
                    else -> ", and not remembered ($id isn't a serial)"
                }
        }
        return CardKnown(id, type, key, if (refused) false else mounted ?: memory, source, log)
    }

    /**
     * What a take starts out [known]ing of its card ([knownOf]), shared by its files. What the take
     * then finds is handed to [learnt] with the card's [CardKnown.key], to keep under it; null if
     * it has none, when the card finds out afresh each take. A try that can't tell tells
     * [noAnswer] why.
     */
    fun answerFor(
        known: CardKnown,
        noAnswer: (why: String) -> Unit = {},
        learnt: (key: String?, bigFiles: Boolean) -> Unit,
    ): CardAnswer = CardAnswer(known.bigFiles, known.log, noAnswer) { learnt(known.key, it) }

    /**
     * The file system [type] as a person would name it: `vfat` is FAT32 (or FAT16 on a small
     * card, which holds no file of 4 GiB either), `exfat` exFAT; others as they are.
     */
    fun typeName(type: String): String = when (type.lowercase()) {
        "vfat", "msdos", "fat", "fat32" -> "FAT32"
        "exfat", "texfat" -> "exFAT"
        "ntfs", "ntfs3" -> "NTFS"
        else -> type
    }

    /**
     * What a card's answer is kept under: its volume [id] and its size, [totalBytes]; null if
     * that wouldn't tell it from other cards. A remembered yes lets a FAT32 card's take run into
     * 4 GiB and fail, so the key must be the card's own. The id must be its file system's serial
     * (`1234-ABCD` for FAT and exFAT, a UUID for others), not the name Android gives a volume
     * without one (`public:179,65`, the same for every such card in the slot); and the size keeps
     * apart two cards a formatter gave the same serial, a FAT32 card being one of 32 GB or less.
     */
    fun memoryKey(id: String, totalBytes: Long): String? =
        if (totalBytes > 0 && FILE_SYSTEM_ID.matches(id)) "$id/$totalBytes" else null

    /** A file system's serial or UUID, as Android names a volume by it: hex, in groups. */
    private val FILE_SYSTEM_ID = Regex("[0-9A-Fa-f]{4,}(-[0-9A-Fa-f]{4,})*")

    /** The free space where [file] is: what a try must leave enough of. */
    fun freeSpaceBeside(file: File): Long = (file.absoluteFile.parentFile ?: file).usableSpace

    /** `/proc/self/mountinfo`, or null if it can't be read. */
    fun readMountInfo(): String? = try {
        File("/proc/self/mountinfo").readText()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    /**
     * Whether [f] can be made [limit] and a byte long, tried and then put back as it was: its
     * length, and where its next write goes (`setLength` leaves the position alone unless it
     * shortens the file past it, which putting it back doesn't). Yes only if the file then is
     * that long: a storage layer that swallows a refusal mustn't pass for one that holds big
     * files. It grows by what lies between its length and [limit] for that moment (on exFAT
     * those clusters are taken, and older drivers write zeros into them), so it is asked close to
     * [limit], and only if [mayGrowBy] allows that growth: room enough on the card, since a card
     * too full to take the bytes would refuse for that reason. Null if the try isn't made (not
     * allowed, or the length unreadable), leaving the file alone, or fails other than as FAT32
     * refuses ([refusedForSize]): that says nothing of the card. A file the try grew and can't put
     * back is handed to [stuck], which throws unless the caller can live with the stray bytes
     * (what is written next stopping short of them, an MP4's take would end in them). One that
     * didn't grow (the try refused) is left as it is, not set again.
     */
    fun canGrowPast(
        f: RandomAccessFile,
        limit: Long,
        stuck: (IOException) -> Unit = { throw it },
        mayGrowBy: (Long) -> Boolean,
    ): Boolean? {
        val length = try {
            f.length()
        } catch (_: IOException) {
            return null
        }
        if (!mayGrowBy(maxOf(0L, limit + 1 - length))) return null
        val grew = try {
            f.setLength(maxOf(length, limit + 1))
            f.length() > limit
        } catch (e: IOException) {
            // FAT32's refusal; any other (the card failing) says nothing of the card.
            if (refusedForSize(e)) false else null
        }
        // Back as it was, if it isn't (a length that can't be read is taken as grown).
        if (runCatching { f.length() }.getOrNull() != length) {
            try {
                f.setLength(length)
            } catch (e: IOException) {
                stuck(e)
            }
        }
        return grew
    }

    /**
     * Whether [e] is a file system's refusal of a file that size (EFBIG). Android's says so in its
     * message (`ftruncate failed: EFBIG (File too large)`), as the errno's name and its text.
     */
    internal fun refusedForSize(e: IOException): Boolean =
        e.message?.let { "EFBIG" in it || "File too large" in it } == true
}

/**
 * What is known of a card before a take ([CardFiles.knownOf]): whether it holds files of 4 GiB
 * ([bigFiles], null if not known) and how that is known ([source]), from its volume [id], what its
 * mount says ([type]), and the [key] a take's finding is kept under ([CardFiles.memoryKey], null
 * if it can't be). [log] says it all in a line.
 */
class CardKnown(
    val id: String?,
    val type: String?,
    val key: String?,
    val bigFiles: Boolean?,
    val source: Source,
    val log: String,
) {
    enum class Source {
        /** Its mount says. */
        MOUNT,
        /** An earlier take found out. */
        MEMORY,
        /** Its mount says it holds big files, but an earlier take was refused one. */
        REFUSED,
        /** Not known: the first take to reach 4 GiB finds out. */
        NONE,
    }
}

/**
 * What a take's files know of whether their card holds files of 4 GiB or more ([CardFiles]),
 * shared by all of them (the video recorder's MP4 and WAV): [bigFiles] from the start if the
 * card's answer was remembered or its mount says, else null until a file about to reach 4 GiB
 * has been tried, when [learnt] is told (and [remember] keeps it, for the card's later takes); a
 * try that can't tell says why ([couldNotTell], to [noAnswer]). A yes a file's refusal belies is
 * taken back ([refutedBy]). [from] says how the take started out knowing what it did, for the
 * log. Thread-safe: the threads that write the take's files may each ask and tell.
 */
class CardAnswer(
    initial: Boolean?,
    val from: String = "",
    private val noAnswer: (why: String) -> Unit = {},
    private val remember: (Boolean) -> Unit = {},
) {
    @Volatile
    var bigFiles: Boolean? = initial
        private set

    /** The card turned out to hold big files ([big]) or not: kept, once. From any thread. */
    @Synchronized
    fun learnt(big: Boolean) {
        if (bigFiles != null) return
        bigFiles = big
        keep(big)
    }

    /**
     * What a try of the card found ([big]): learnt, if nothing was known; and a no takes back a yes
     * believed (from the mount or a memory), the try being the card's own word.
     */
    @Synchronized
    fun found(big: Boolean) {
        when (bigFiles) {
            null -> learnt(big)
            true -> if (!big) takeBack()
            false -> {}
        }
    }

    /**
     * Takes back a yes that [error] belies: a file on the card refused to grow past FAT32's size
     * (EFBIG, [CardFiles.refusedForSize], anywhere among its causes). The card holds no big files
     * after all, for this take and, kept so, its later ones. Whether that was the case: once.
     */
    @Synchronized
    fun refutedBy(error: Throwable): Boolean {
        if (bigFiles != true) return false
        if (generateSequence(error) { it.cause }.none { it is IOException && CardFiles.refusedForSize(it) }) return false
        takeBack()
        return true
    }

    /** The card holds no big files after all: so for this take, and kept so. */
    private fun takeBack() {
        bigFiles = false
        keep(false)
    }

    /** Keeps [big] for later takes: a convenience, which a take mustn't fail over (it runs on a thread that writes it). */
    private fun keep(big: Boolean) {
        try {
            remember(big)
        } catch (_: Exception) {
        }
    }

    /** A try of the card couldn't tell, for the reason [why]: told to the log, nothing learnt. */
    fun couldNotTell(why: String) {
        try {
            noAnswer(why)
        } catch (_: Exception) {
        }
    }
}
