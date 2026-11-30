package com.lithic.voicerecorder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A sink that consumes raw 16-bit interleaved PCM and finalises a file in some container/codec.
 *
 * The single [AudioRecord] capture loop in [PcmRecorder] owns the PCM stream and pushes it to one of
 * these; that way every format shares the same capture path and can be tapped by the analyzer.
 */
interface PcmEncoder {
    /**
     * Open the output file / codec. Throws on failure, having kept whatever it acquired, so that
     * [abort] lets go of it (the caller's job).
     */
    fun start()

    /** Encode/append one PCM buffer ([len] valid bytes). Called only from the capture thread. */
    fun encode(data: ByteArray, len: Int)

    /**
     * The files written, in order: one, unless a WAV went on in parts ([WavPartsEncoder]). From
     * any thread.
     */
    val files: List<File>

    /** Flush and finalise the output file. A second call does nothing. */
    fun finish()

    /**
     * Best-effort abort that deletes any partial output. Only for a take with nothing worth
     * keeping; see [endTake].
     */
    fun abort()
}

/**
 * Ends a take on [encoder]. Whatever was captured is finalised even when capture broke partway, so
 * an error costs the rest of the recording rather than all of it. Only a take that failed before
 * capturing anything is discarded, because there is nothing in it to keep.
 *
 * Returns the error to report: the capture [failure] if there was one, otherwise any failure to
 * finalise. A failure to finalise never deletes the file: a part-written file can still be
 * recovered, and a deleted one can't.
 */
fun endTake(encoder: PcmEncoder, failure: Throwable?, capturedBytes: Long): Throwable? {
    try {
        if (failure == null || capturedBytes > 0) encoder.finish() else encoder.abort()
    } catch (t: Throwable) {
        return failure ?: t
    }
    return failure
}

object PcmEncoderFactory {
    /**
     * The encoder for a take of [spec] into [outputFile]. A WAV on a removable card ([card] not
     * null: what the take knows of it) goes on in parts past 4 GiB if the card is FAT32, which
     * holds no bigger file ([WavPartsEncoder]; [onNewPart] is told of each); else, and
     * elsewhere, it is one file, RF64 past 4 GiB.
     */
    fun create(spec: AudioFormatSpec, outputFile: File, card: CardAnswer?, onNewPart: (File) -> Unit = {}): PcmEncoder = when (spec.format) {
        AudioFormat.WAV -> WavPartsEncoder(spec, outputFile, card, onNewPart)
        AudioFormat.M4A -> MediaCodecPcmEncoder(
            spec, outputFile,
            mime = requireNotNull(AudioFormat.M4A.mime),
            muxerOutputFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        )
        AudioFormat.OPUS -> MediaCodecPcmEncoder(
            spec, outputFile,
            mime = requireNotNull(AudioFormat.OPUS.mime),
            // OGG muxing (required for Opus) is API 29+; the format itself is already gated there.
            muxerOutputFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
        )
    }
}

/**
 * Lossless 16-bit PCM to .wav. Writes a complete RIFF/WAVE header up front with both sizes marked
 * unknown, streams samples after it, and fills in the real sizes on [finish]: as RIFF's 32-bit
 * ones, or past 4 GiB as RF64's 64-bit ones ([header]).
 *
 * The up-front header is what keeps a take that never reaches [finish] readable: if the app is
 * killed or the phone dies mid-recording, ffmpeg, libsndfile and Media3 read the unknown sizes as
 * "to the end of the file". (A header of zeros, to be filled in later, isn't recognised as WAV at
 * all.) Past 4 GiB that no longer does: the unknown size is a size too, 0xFFFFFFFF, and Media3 and
 * libsndfile stop there. So from there the header is rewritten as RF64 with the sizes so far,
 * every second of sound ([keepHeaderCurrent]): a take cut off past 4 GiB is RF64 already, all but
 * its last second.
 *
 * @param riffLimit the largest size RIFF's 32-bit fields can say, past which the file is RF64:
 *   [RIFF_LIMIT], or less in the tests, which can't write 4 GiB.
 * @param fat32Limit what FAT32 holds in a file, which [canGrowPastFat32] tries to grow past:
 *   [CardFiles.FAT32_MAX_FILE], less in the tests.
 * @param usableSpace the free space where the file is, which [canGrowPastFat32] wants enough of.
 * @param openFile opens the file for writing: as it is, or one that fails as asked in the tests.
 */
class WavPcmEncoder internal constructor(
    private val spec: AudioFormatSpec,
    private val outputFile: File,
    private val riffLimit: Long,
    private val fat32Limit: Long = CardFiles.FAT32_MAX_FILE,
    private val usableSpace: () -> Long = { CardFiles.freeSpaceBeside(outputFile) },
    private val openFile: (File) -> RandomAccessFile = { RandomAccessFile(it, "rw") },
) : WavPart {

    constructor(spec: AudioFormatSpec, outputFile: File) : this(spec, outputFile, RIFF_LIMIT)

    init {
        checkRiffLimit(riffLimit)
    }

    private var raf: RandomAccessFile? = null

    /** One frame's bytes, all channels. */
    private val blockAlign = spec.frameBytes

    /** Bytes of sound a second: the `fmt ` chunk's byte rate, and how often the header is kept current. */
    private val byteRate = spec.sampleRate.toLong() * blockAlign

    /** Bytes of samples written so far. */
    private var written = 0L

    /** [written] when the header last said it (RF64, past 4 GiB); -1 while it says "unknown". */
    private var headerSays = -1L

    override fun start() {
        val f = openFile(outputFile)
        raf = f
        f.setLength(0)
        f.write(header(dataBytes = null))
    }

    /**
     * Whether this file can grow past what FAT32 holds ([CardFiles.FAT32_MAX_FILE]), tried by
     * making it that long and a byte more for a moment, then as it was ([CardFiles.canGrowPast]):
     * what the card's mount didn't say. Asked of a part about to reach that size, so it grows by a
     * few bytes at most. Null if that can't be told: the file isn't open, the card is too full
     * for the try ([TRY_FREE_MARGIN_BYTES]), or the try fails other than as FAT32 refuses. The file
     * is left as it was: its length, and where the next write goes.
     */
    override fun canGrowPastFat32(): Boolean? {
        val f = raf ?: return null
        // Asked at a part's end, a WAV grows by less than a frame: left grown, the next write
        // covers it after a yes, and finish() keeps the header to what was written after a no.
        return CardFiles.canGrowPast(f, fat32Limit, stuck = {}) { growth -> usableSpace() >= growth + TRY_FREE_MARGIN_BYTES }
    }

    /**
     * Appends [length] bytes of [data] from [offset]: whole frames. One that fails leaves the next
     * write where this one began: what it got partly written is overwritten, or left past the sound.
     */
    override fun write(data: ByteArray, offset: Int, length: Int) {
        val f = raf ?: return
        try {
            f.write(data, offset, length)
        } catch (e: java.io.IOException) {
            runCatching { f.seek(HEADER_BYTES + written) }
            throw e
        }
        written += length
        keepHeaderCurrent(f)
    }

    /**
     * Past [riffLimit], has the header say the sizes so far, as RF64, at most a second of sound
     * behind: there the unknown sizes no longer reach the end. Below it they stand.
     */
    private fun keepHeaderCurrent(f: RandomAccessFile) {
        if (!needsRf64(written, riffLimit)) return
        if (headerSays >= 0 && written - headerSays < byteRate) return
        f.seek(0)
        f.write(header(written))
        f.seek(HEADER_BYTES + written)
        headerSays = written
    }

    override fun finish() {
        val f = raf ?: return
        try {
            // What was written, and no more than reached the file: bytes past it (a try of the
            // card that couldn't put the file back) aren't sound.
            val dataBytes = minOf(f.length() - HEADER_BYTES, written)
            f.seek(0)
            f.write(header(dataBytes))
            // Then those bytes go if they can: the header says where the sound ends either way.
            try {
                if (f.length() > HEADER_BYTES + dataBytes) f.setLength(HEADER_BYTES + dataBytes)
            } catch (_: java.io.IOException) {
            }
        } finally {
            f.close()
            raf = null
        }
    }

    override fun abort() {
        try {
            raf?.close()
        } catch (_: Exception) {
        }
        raf = null
        outputFile.delete()
    }

    /** The header for [dataBytes] of this file's sound (null: not known yet): see the companion's [header]. */
    internal fun header(dataBytes: Long?): ByteArray = header(spec.sampleRate, spec.channels, dataBytes, riffLimit)

    companion object {
        const val HEADER_BYTES = 80
        private const val BITS_PER_SAMPLE = AudioFormatSpec.BYTES_PER_SAMPLE * 8

        /** The largest size RIFF's 32-bit fields can say. */
        const val RIFF_LIMIT = 0xFFFFFFFFL

        /** Whether [dataBytes] of samples make the file too large for RIFF's sizes ([riffLimit]): RF64. */
        private fun needsRf64(dataBytes: Long, riffLimit: Long): Boolean = dataBytes + HEADER_BYTES - 8 > riffLimit

        /** Free space [canGrowPast] wants beyond the growth: a cluster, exFAT's largest. */
        private const val TRY_FREE_MARGIN_BYTES = 32L shl 20

        /** More than 32 bits can say, and a RIFF header's sizes would wrap. */
        private fun checkRiffLimit(riffLimit: Long) =
            require(riffLimit in 0..RIFF_LIMIT) { "riffLimit $riffLimit is past what RIFF can say" }

        /**
         * The 80-byte header for [dataBytes] of [channels]-channel 16-bit PCM at [sampleRate]:
         * `RIFF`, a `JUNK` chunk held for RF64, `fmt `, `data`. While [dataBytes] isn't known yet
         * (null), both sizes are [UNKNOWN_SIZE].
         *
         * RIFF's sizes are 32-bit, so past 4 GiB ([riffLimit]) the file is RF64 (EBU Tech 3306): `RF64`
         * for `RIFF`, the `JUNK` chunk turned `ds64` holding the true 64-bit sizes, and both 32-bit
         * sizes 0xFFFFFFFF. Readers that walk a WAV's chunks, as the format asks (ffmpeg, libsndfile,
         * Media3, Python's `wave`), skip a `JUNK` chunk, so a file that never needs RF64 is an ordinary
         * WAV to them; one that assumes the simplest WAV's 44-byte layout misreads it. The `ds64`
         * chunk must come first, so its place is held in every file. The header is built in memory and
         * written in one call, so it is never left half-updated.
         */
        internal fun header(sampleRate: Int, channels: Int, dataBytes: Long?, riffLimit: Long = RIFF_LIMIT): ByteArray {
            checkRiffLimit(riffLimit)
            val blockAlign = AudioFormatSpec.frameBytes(channels)
            val riffSize = dataBytes?.let { it + HEADER_BYTES - 8 }
            val rf64 = dataBytes != null && needsRf64(dataBytes, riffLimit)
            return ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
                put((if (rf64) "RF64" else "RIFF").toByteArray(Charsets.US_ASCII))
                putInt(if (riffSize == null || rf64) UNKNOWN_SIZE else riffSize.toInt())
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put((if (rf64) "ds64" else "JUNK").toByteArray(Charsets.US_ASCII))
                putInt(DS64_BYTES)
                if (rf64) {
                    putLong(riffSize!!)
                    putLong(dataBytes!!)
                    putLong(dataBytes / blockAlign) // sample frames
                    putInt(0) // no table of other chunks' sizes
                } else {
                    put(ByteArray(DS64_BYTES))
                }
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16) // fmt chunk size
                putShort(1) // PCM
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(sampleRate * blockAlign) // byte rate
                putShort(blockAlign.toShort())
                putShort(BITS_PER_SAMPLE.toShort())
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(if (dataBytes == null || rf64) UNKNOWN_SIZE else dataBytes.toInt())
            }.array()
        }

        /** The `ds64` chunk's payload, and so the `JUNK` chunk's that holds its place. */
        private const val DS64_BYTES = 28

        /**
         * 0xFFFFFFFF, in both 32-bit size fields: while the sizes aren't known, "unknown", which
         * ffmpeg, libsndfile and Media3 read as "to the end of the file" (a size of 0 would not
         * do: libsndfile reads that as an empty file); and in an RF64 file, for good, "see
         * `ds64`".
         */
        private const val UNKNOWN_SIZE = -1
    }
}

/** One file of a WAV in parts ([WavPartsEncoder]): [WavPcmEncoder] in the app, a fake in the tests. */
interface WavPart {
    /** Makes the file and writes the header. */
    fun start()

    /** Appends [length] bytes of [data] from [offset]: whole frames. */
    fun write(data: ByteArray, offset: Int, length: Int)

    /** Whether the file can grow past what FAT32 holds ([WavPcmEncoder.canGrowPastFat32]); null if that can't be told. */
    fun canGrowPastFat32(): Boolean?

    /** Writes the sizes into the header and closes the file. */
    fun finish()

    /** Closes and deletes the file. */
    fun abort()
}

/**
 * A WAV on a card, in parts where the card needs them: one that may be FAT32 holds no file of
 * 4 GiB or more, so a take longer than that goes on in `<name>_part2.wav`, `_part3`, ...
 * ([files]), each a whole WAV of its own holding at most [partBytes] of sound, rather than ending
 * there. Whether the card does need them is what the take knows of it ([card]: its mount, or an
 * earlier take's finding), else what the first part finds as it is about to reach that size
 * ([WavPart.canGrowPastFat32], told to [card]): an exFAT card, which most cards over 32 GB are,
 * holds files of any size, and the take stays one file, RF64 past 4 GiB, as it is on the phone's
 * own storage. Below [partBytes] it is [first] alone, as [WavPcmEncoder] writes it.
 *
 * A card believed to hold big files that refuses a part past FAT32's size after all is taken
 * back to parts ([CardAnswer.refutedBy]).
 *
 * The writing is done on a thread of its own ([WriteQueue]): the sound handed over is copied and
 * written after what came before, parts finished and made there too, so that the card's stalls
 * (a part's close writing back through Android's storage layer, a busy card) never hold up the
 * capture thread, whose microphone buffer holds a second ([PcmRecorder]). A write that fails, or
 * a part that can't be made or finished, fails the take at the next [encode] (or [finish]), as a
 * failed write did: what came before is kept.
 *
 * @param card what the take knows of whether its removable card holds files of 4 GiB
 *   ([CardFiles]); null for storage that isn't one, where the WAV is one file.
 * @param onNewPart told of each part after the first, on the capture thread, as it is made.
 * @param partBytes the most sound one part on [card] may hold until it is known to hold big
 *   files: [FAT32_PART_BYTES], less in the tests.
 * @param makePart one part's file: a [WavPcmEncoder]; the tests' fakes don't grow to 4 GiB to
 *   answer [WavPart.canGrowPastFat32], or fail as asked.
 */
class WavPartsEncoder internal constructor(
    private val spec: AudioFormatSpec,
    private val first: File,
    private val card: CardAnswer?,
    private val onNewPart: (File) -> Unit,
    partBytes: Long,
    private val makePart: (AudioFormatSpec, File) -> WavPart,
) : PcmEncoder {

    constructor(spec: AudioFormatSpec, first: File, card: CardAnswer?, onNewPart: (File) -> Unit = {}) :
        this(spec, first, card, onNewPart, FAT32_PART_BYTES, { s, f -> WavPcmEncoder(s, f) })

    private val frameBytes = spec.frameBytes
    /** The most frames a part on a card may hold until the card is known to hold big files. */
    private val cardPartFrames = partBytes / frameBytes
    private var partFrames = if (card != null) cardPartFrames else Long.MAX_VALUE

    init {
        // A part must hold a frame, or every frame would want a part of its own, for ever.
        require(cardPartFrames > 0) { "a part of $partBytes bytes holds no $frameBytes-byte frame" }
    }

    /** The writing, after [start]: every part's file is written, finished and made there. */
    private val disk = WriteQueue("wav-writer", MAX_QUEUED_BYTES)
    /** [finish] or [abort] has been called: the writing is over. */
    private var over = false

    private var current: WavPart? = null
    private var framesInPart = 0L
    private val made = ArrayList<File>()

    override val files: List<File> get() = synchronized(made) { made.toList() }

    override fun start() = open(first)

    /** Makes [file] the part being written: held before it starts, so [abort] takes it away. */
    private fun open(file: File) {
        synchronized(made) { made.add(file) }
        val part = makePart(spec, file)
        current = part
        framesInPart = 0
        part.start()
    }

    /** A frame begun at the end of the last buffer, if one was: completed by the next. */
    private val carry = ByteArray(frameBytes)
    private var carried = 0

    /** Hands the buffer over, copied, to be written after what came before; throws if the writing has failed. */
    override fun encode(data: ByteArray, len: Int) {
        val sound = data.copyOf(len)
        disk.submit(len.toLong()) { encodeNow(sound, len) }
    }

    /** [encode], on the writing's thread. */
    private fun encodeNow(data: ByteArray, len: Int) {
        // Written in whole frames, so that a part never ends in the middle of one; a buffer that
        // ends partway through one (AudioRecord's don't) leaves it for the next to complete.
        var offset = 0
        var length = len
        if (carried > 0) {
            val n = minOf(frameBytes - carried, length)
            System.arraycopy(data, 0, carry, carried, n)
            carried += n
            offset += n
            length -= n
            if (carried < frameBytes) return
            writeFrames(carry, 0, frameBytes)
            carried = 0
        }
        val whole = length / frameBytes * frameBytes
        writeFrames(data, offset, whole)
        if (length > whole) {
            carried = length - whole
            System.arraycopy(data, offset + whole, carry, 0, carried)
        }
    }

    /** Writes [length] bytes of [data] from [offset], whole frames, going on in a new part when one is full. */
    private fun writeFrames(data: ByteArray, from: Int, length: Int) {
        var offset = from
        var left = (length / frameBytes).toLong()
        while (left > 0) {
            val part = current ?: return
            if (framesInPart >= partFrames) {
                // Known, or tried now; a try that can't tell splits, as on FAT32, and is made
                // again at the next part's end.
                val onCard = checkNotNull(card) // a part has a limit only on a card
                val big = onCard.bigFiles ?: part.canGrowPastFat32().also {
                    if (it != null) onCard.learnt(it) else onCard.couldNotTell("a full WAV part's try: the card too full for it, or failing")
                }
                if (big == true) {
                    // Not FAT32 after all: one file, RF64 past 4 GiB.
                    partFrames = Long.MAX_VALUE
                    continue
                }
                goOnInNext(part)
                continue
            }
            val n = minOf(left, partFrames - framesInPart)
            val bytes = (n * frameBytes).toInt()
            try {
                part.write(data, offset, bytes)
            } catch (e: java.io.IOException) {
                // A card believed to hold big files, refusing a part past FAT32's size: it
                // doesn't after all. Parts again, from this one's last frame that fitted.
                if (card?.refutedBy(e) == true) {
                    partFrames = cardPartFrames
                    continue
                }
                throw e
            }
            framesInPart += n
            offset += bytes
            left -= n
        }
    }

    /** Ends the full [part] and goes on in the next. */
    private fun goOnInNext(part: WavPart) {
        // Let go of first: a part that fails to finish has closed its file, and fails the take.
        current = null
        part.finish()
        // Its own name, or (taken) the next free with a _2, _3, ...
        val canonical = partFile(first, files.size + 1)
        val next = StorageUtil.uniqueFile(canonical.parentFile ?: canonical, canonical.nameWithoutExtension, canonical.extension)
        onNewPart(next)
        try {
            open(next)
        } catch (t: Throwable) {
            current?.abort() // a part that couldn't start holds nothing
            current = null
            throw t
        }
    }

    /**
     * Waits for what was handed over to be written, then finishes the part being written: also
     * after the writing failed, keeping what it got. Throws what failed, if anything did.
     */
    override fun finish() {
        if (over) return
        val failure = endWriting()
        val part = current
        current = null
        try {
            part?.finish()
        } catch (t: Throwable) {
            if (failure == null) throw t
            failure.addSuppressed(t)
        }
        failure?.let { throw it }
    }

    /** Deletes every part: only for a take with nothing worth keeping ([endTake]). */
    override fun abort() {
        if (!over) endWriting()
        current?.abort()
        current = null
        for (f in files) f.delete()
    }

    /** Ends the writing, waiting for what is queued; what failed, if anything did. */
    private fun endWriting(): Throwable? {
        over = true
        disk.finish()
        return runCatching { disk.await() }.exceptionOrNull()
    }

    companion object {
        /** The most sound a part on FAT32 holds: the file, header and all, under 4 GiB. */
        const val FAT32_PART_BYTES = CardFiles.FAT32_MAX_FILE - WavPcmEncoder.HEADER_BYTES

        /** Sound that may wait to be written: over a minute of it at the highest rate offered. */
        private const val MAX_QUEUED_BYTES = 64L shl 20

        /** The most bytes a file name may have (the name alone, as UTF-8): Android's file systems' limit. */
        const val MAX_NAME_BYTES = 255

        /**
         * The base name of part [n] of the take [base]: `<base>_part<n>`, the base shortened (by
         * whole characters) if that, with `.`[extension] and a `_<k>` a taken name would get, had
         * no room in [MAX_NAME_BYTES]. A take whose name fits makes parts whose names fit too.
         */
        fun partBase(base: String, n: Int, extension: String): String {
            val suffix = "_part$n"
            // Room for ".ext" and a "_99" should the name be taken.
            val room = MAX_NAME_BYTES - suffix.length - (extension.length + 1) - 3
            var b = base
            // A whole character at a time: an emoji is two UTF-16 units, never to be parted.
            while (b.isNotEmpty() && b.toByteArray(Charsets.UTF_8).size > room) b = b.substring(0, b.offsetByCodePoints(b.length, -1))
            return b + suffix
        }

        /**
         * Part [n] (from 2) of the take whose first file is [first], as it is named: the one rule
         * for the encoder, the recordings screen's renaming and a new take's name.
         */
        fun partFile(first: File, n: Int): File =
            File(first.absoluteFile.parentFile, partBase(first.nameWithoutExtension, n, first.extension) + "." + first.extension)
    }
}

/**
 * Encodes PCM to a compressed codec via [MediaCodec] and muxes it into a container with
 * [MediaMuxer]. Used for AAC-in-MP4 (.m4a) and Opus-in-OGG (.opus).
 *
 * This replaces the old MediaRecorder path so that a single AudioRecord capture loop feeds both the
 * encoder and the live spectrum analyzer.
 */
class MediaCodecPcmEncoder(
    private val spec: AudioFormatSpec,
    private val outputFile: File,
    private val mime: String,
    private val muxerOutputFormat: Int
) : PcmEncoder {

    override val files: List<File> get() = listOf(outputFile)

    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private val bufferInfo = MediaCodec.BufferInfo()

    private val bytesPerFrame = spec.frameBytes
    private var totalFramesFed = 0L
    private var sawInputEos = false
    private var sawOutputEos = false

    override fun start() {
        val format = MediaFormat.createAudioFormat(mime, spec.sampleRate, spec.channels).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrateKbps * 1000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
            if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
        }
        val c = createEncoderFor(format)
        codec = c
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        c.start()
        muxer = MediaMuxer(outputFile.absolutePath, muxerOutputFormat)
    }

    override fun encode(data: ByteArray, len: Int) {
        val c = codec ?: return
        var offset = 0
        while (offset < len) {
            drainOutput(endOfStream = false)
            val inIndex = c.dequeueInputBuffer(TIMEOUT_US)
            if (inIndex < 0) continue // no input buffer free yet; drain and retry
            val inBuf: ByteBuffer = c.getInputBuffer(inIndex) ?: continue
            inBuf.clear()
            val chunk = minOf(inBuf.remaining(), len - offset)
            inBuf.put(data, offset, chunk)
            val ptsUs = totalFramesFed * 1_000_000L / spec.sampleRate
            c.queueInputBuffer(inIndex, 0, chunk, ptsUs, 0)
            totalFramesFed += chunk / bytesPerFrame
            offset += chunk
        }
    }

    override fun finish() {
        val c = codec
        val m = muxer
        if (c == null || m == null) {
            // Already finished, or never fully started. Never delete from here. This used to call
            // abort(), so finishing twice threw away the file the first call had just saved.
            try { c?.release() } catch (_: Exception) {}
            codec = null
            return
        }
        try {
            signalEndOfStream()
            while (!sawOutputEos) drainOutput(endOfStream = true)
        } finally {
            // The muxer is stopped whatever happened above, even after a codec failure: stop()
            // writes the container's index (the MP4 moov), and without it nothing captured so far
            // would play.
            try { c.stop() } catch (_: Exception) {}
            try { c.release() } catch (_: Exception) {}
            try { if (muxerStarted) m.stop() } catch (_: Exception) {}
            try { m.release() } catch (_: Exception) {}
            codec = null
            muxer = null
        }
    }

    override fun abort() {
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
        try { muxer?.release() } catch (_: Exception) {}
        codec = null
        muxer = null
        outputFile.delete()
    }

    /**
     * Resolves the encoder through [MediaCodecList.findEncoderForFormat] — the same call
     * [SampleRateSupport] probes with — so the rate list the UI offers and the codec that actually
     * gets configured cannot disagree. Falls back to `createEncoderByType` if the lookup yields
     * nothing, matching the "permissive on failure" stance of the probe.
     */
    private fun createEncoderFor(format: MediaFormat): MediaCodec {
        val name = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
        } catch (_: Throwable) {
            null
        }
        return if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createEncoderByType(mime)
    }

    private fun signalEndOfStream() {
        val c = codec ?: return
        if (sawInputEos) return
        while (true) {
            val inIndex = c.dequeueInputBuffer(TIMEOUT_US)
            if (inIndex < 0) {
                drainOutput(endOfStream = true)
                continue
            }
            val ptsUs = totalFramesFed * 1_000_000L / spec.sampleRate
            c.queueInputBuffer(inIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            sawInputEos = true
            return
        }
    }

    /**
     * Moves whatever the codec has encoded into the muxer. While recording ([endOfStream] false) it
     * takes only what is ready and returns, rather than waiting up to [TIMEOUT_US] for more after
     * every buffer: the capture thread's time is better spent reading. (Feeding the codec can still
     * wait for a free input buffer, when it falls behind.) Only at the end of the stream does it
     * wait, for the rest.
     */
    private fun drainOutput(endOfStream: Boolean) {
        val c = codec ?: return
        val m = muxer ?: return
        val timeoutUs = if (endOfStream) TIMEOUT_US else 0L
        while (true) {
            val outIndex = c.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return // nothing pending; caller keeps feeding
                    // else keep polling until EOS arrives
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    check(!muxerStarted) { "Output format changed twice" }
                    trackIndex = m.addTrack(c.outputFormat)
                    m.start()
                    muxerStarted = true
                }
                outIndex >= 0 -> {
                    val outBuf = c.getOutputBuffer(outIndex)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        // Codec config is carried in the track format for the muxer; skip here.
                        bufferInfo.size = 0
                    }
                    if (bufferInfo.size > 0 && muxerStarted && outBuf != null) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        m.writeSampleData(trackIndex, outBuf, bufferInfo)
                    }
                    c.releaseOutputBuffer(outIndex, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        sawOutputEos = true
                        return
                    }
                }
            }
        }
    }

    companion object {
        private const val TIMEOUT_US = 10_000L
        private const val MAX_INPUT_SIZE = 1 shl 16
    }
}
