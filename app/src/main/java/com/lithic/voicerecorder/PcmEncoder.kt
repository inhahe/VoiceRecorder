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
     * The encoder for a take of [spec] into [outputFile]. A WAV on a removable card, which may be
     * FAT32, goes on in parts past 4 GiB ([WavPartsEncoder]; [onNewPart] is told of each);
     * elsewhere it is one file, RF64 past 4 GiB.
     */
    fun create(spec: AudioFormatSpec, outputFile: File, onNewPart: (File) -> Unit = {}): PcmEncoder = when (spec.format) {
        AudioFormat.WAV -> WavPartsEncoder(
            spec, outputFile,
            partBytes = if (StorageUtil.onRemovableStorage(outputFile.absoluteFile.parentFile ?: outputFile)) WavPartsEncoder.FAT32_PART_BYTES else Long.MAX_VALUE,
            onNewPart = onNewPart,
        )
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
 */
class WavPcmEncoder internal constructor(
    private val spec: AudioFormatSpec,
    private val outputFile: File,
    private val riffLimit: Long,
) : PcmEncoder {

    constructor(spec: AudioFormatSpec, outputFile: File) : this(spec, outputFile, RIFF_LIMIT)

    init {
        // More than 32 bits can say, and a RIFF header's sizes would wrap.
        require(riffLimit in 0..RIFF_LIMIT) { "riffLimit $riffLimit is past what RIFF can say" }
    }

    private var raf: RandomAccessFile? = null

    /** One frame's bytes, all channels. */
    private val blockAlign = spec.channels * BITS_PER_SAMPLE / 8

    /** Bytes of sound a second: the `fmt ` chunk's byte rate, and how often the header is kept current. */
    private val byteRate = spec.sampleRate.toLong() * blockAlign

    /** Bytes of samples written so far. */
    private var written = 0L

    /** [written] when the header last said it (RF64, past 4 GiB); -1 while it says "unknown". */
    private var headerSays = -1L

    override fun start() {
        val f = RandomAccessFile(outputFile, "rw")
        raf = f
        f.setLength(0)
        f.write(header(dataBytes = null))
    }

    override val files: List<File> get() = listOf(outputFile)

    override fun encode(data: ByteArray, len: Int) = write(data, 0, len)

    /** Appends [length] bytes of [data] from [offset]: whole frames. */
    internal fun write(data: ByteArray, offset: Int, length: Int) {
        val f = raf ?: return
        f.write(data, offset, length)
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
            // The file's own length, not [written]: what really reached the file.
            f.seek(0)
            f.write(header(f.length() - HEADER_BYTES))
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
        private const val BITS_PER_SAMPLE = 16

        /** The largest size RIFF's 32-bit fields can say. */
        const val RIFF_LIMIT = 0xFFFFFFFFL

        /** Whether [dataBytes] of samples make the file too large for RIFF's sizes ([riffLimit]): RF64. */
        private fun needsRf64(dataBytes: Long, riffLimit: Long): Boolean = dataBytes + HEADER_BYTES - 8 > riffLimit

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
            val blockAlign = channels * BITS_PER_SAMPLE / 8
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

/**
 * A WAV in parts, for a card that may be FAT32, which holds no file of 4 GiB or more: [first],
 * then `<name>_part2.wav`, `_part3`, ... ([files]), each a whole WAV of its own holding at most
 * [partBytes] of sound and finished as the next begins, so that a take longer than that goes on
 * rather than ending at 4 GiB. Below [partBytes] it is [first] alone, as [WavPcmEncoder] writes
 * it. A part that can't be made fails the take there, as a failed write does: what came before
 * is kept.
 *
 * @param partBytes the most sound one part may hold: [FAT32_PART_BYTES] on a card that may be
 *   FAT32 (`StorageUtil.onRemovableStorage`), else no limit.
 * @param onNewPart told of each part after the first, on the capture thread, as it is made.
 */
class WavPartsEncoder(
    private val spec: AudioFormatSpec,
    private val first: File,
    partBytes: Long = Long.MAX_VALUE,
    private val onNewPart: (File) -> Unit = {},
) : PcmEncoder {

    private val frameBytes = spec.channels * 2
    private val partFrames = partBytes / frameBytes
    private var current: WavPcmEncoder? = null

    init {
        // A part must hold a frame, or every frame would want a part of its own, for ever.
        require(partFrames > 0) { "a part of $partBytes bytes holds no $frameBytes-byte frame" }
    }
    private var framesInPart = 0L
    private val made = ArrayList<File>()

    override val files: List<File> get() = synchronized(made) { made.toList() }

    override fun start() = open(first)

    /** Makes [file] the part being written: held before it starts, so [abort] takes it away. */
    private fun open(file: File) {
        synchronized(made) { made.add(file) }
        val part = WavPcmEncoder(spec, file)
        current = part
        framesInPart = 0
        part.start()
    }

    override fun encode(data: ByteArray, len: Int) {
        var offset = 0
        var left = (len / frameBytes).toLong()
        while (left > 0) {
            val part = current ?: return
            if (framesInPart >= partFrames) {
                // Full: finished as a WAV of its own, and the take goes on in the next.
                part.finish()
                current = null
                val dir = first.absoluteFile.parentFile ?: first
                val next = StorageUtil.uniqueFile(dir, "${first.nameWithoutExtension}_part${files.size + 1}", "wav")
                onNewPart(next)
                try {
                    open(next)
                } catch (t: Throwable) {
                    current?.abort() // a part that couldn't start holds nothing
                    current = null
                    throw t
                }
                continue
            }
            val n = minOf(left, partFrames - framesInPart)
            val bytes = (n * frameBytes).toInt()
            part.write(data, offset, bytes)
            framesInPart += n
            offset += bytes
            left -= n
        }
    }

    override fun finish() {
        val part = current ?: return
        current = null
        part.finish()
    }

    /** Deletes every part: only for a take with nothing worth keeping ([endTake]). */
    override fun abort() {
        current?.abort()
        current = null
        for (f in files) f.delete()
    }

    companion object {
        /** The most sound a part on FAT32 holds: the file, header and all, under 4 GiB. */
        const val FAT32_PART_BYTES = 0xFFFFFFFFL - WavPcmEncoder.HEADER_BYTES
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

    private val bytesPerFrame = 2 * spec.channels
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
