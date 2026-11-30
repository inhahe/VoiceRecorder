package com.lithic.voicerecorder

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import java.io.File
import kotlin.concurrent.thread

/**
 * The single capture engine behind every format.
 *
 * A dedicated [AudioRecord] reads 16-bit PCM from the mic on a worker thread and tees each buffer to
 * two consumers: the format-specific [PcmEncoder] that writes the file, and (optionally) a
 * [SpectrumAnalyzer] that powers the live recording spectrum. Owning the PCM ourselves — rather than
 * handing the mic to MediaRecorder — is what lets the analyzer work for compressed formats too.
 */
class PcmRecorder(
    private val spec: AudioFormatSpec,
    private val outputFile: File,
    private val analyzer: SpectrumAnalyzer?,
    initialGainDb: Int = 0,
    initialInput: AudioDeviceInfo? = null,
    /** `MediaRecorder.AudioSource` constant; fixed for the life of the AudioRecord. */
    private val audioSource: Int = MediaRecorder.AudioSource.MIC,
    /**
     * What the take knows of whether its card holds files of 4 GiB; null off a removable card.
     * Asked for, not defaulted: a WAV on a card left without it would fail at 4 GiB on FAT32.
     */
    private val card: CardAnswer?,
) : Recorder {

    /** Cached linear multiplier so the capture loop never does a pow() per buffer. */
    @Volatile private var gainLinear: Float = Gain.linear(initialGainDb)

    @Volatile private var _gainDb: Int = initialGainDb
    override var gainDb: Int
        get() = _gainDb
        set(value) {
            val clamped = value.coerceIn(Gain.MIN_DB, Gain.MAX_DB)
            _gainDb = clamped
            gainLinear = Gain.linear(clamped)
        }

    @Volatile private var _preferredInput: AudioDeviceInfo? = initialInput
    override var preferredInput: AudioDeviceInfo?
        get() = _preferredInput
        set(value) {
            _preferredInput = value
            // AudioRecord accepts this on a running stream, so a change mid-recording re-routes
            // capture without interrupting the file (null = clear the preference).
            try { audioRecord?.setPreferredDevice(value) } catch (_: Throwable) {}
        }

    override val routedInputLabel: String?
        get() = audioRecord?.routedDevice?.let { InputDevices.optionFor(it).label }

    /** Written only by the capture thread, one whole new record at a time. */
    @Volatile override var clips: ClipRecord = ClipRecord.NONE
        private set

    @Volatile override var onCaptureFailed: (() -> Unit)? = null

    @Volatile override var onNewPart: ((File) -> Unit)? = null

    override val files: List<File> get() = encoder?.files ?: listOf(outputFile)

    @Volatile private var recording = false
    @Volatile private var paused = false
    private var worker: Thread? = null
    private var audioRecord: AudioRecord? = null
    /** The take's encoder, from [start]: kept after [stop], for [files]. */
    @Volatile private var encoder: PcmEncoder? = null
    @Volatile private var failure: Throwable? = null

    private val channelMask = if (spec.channels >= 2) {
        AndroidAudioFormat.CHANNEL_IN_STEREO
    } else {
        AndroidAudioFormat.CHANNEL_IN_MONO
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO is validated before recording starts.
    override fun start() {
        val minBuffer = AudioRecord.getMinBufferSize(
            spec.sampleRate, channelMask, AndroidAudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer == AudioRecord.ERROR || minBuffer == AudioRecord.ERROR_BAD_VALUE) {
            throw IllegalStateException("Sample rate ${spec.sampleRate} not supported for PCM capture")
        }
        // A second of buffer at least: the input must outlast a stall of the thread that reads it
        // (the encoding and writing are on a thread of their own, but a phone can still stall
        // it), or the sound lost there is a gap in the take.
        val bufferSize = maxOf(minBuffer * 2, spec.sampleRate * spec.frameBytes)

        val ar = AudioRecord(
            audioSource,
            spec.sampleRate,
            channelMask,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
            bufferSize
        )
        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            throw IllegalStateException("AudioRecord failed to initialise")
        }
        // Route to the chosen mic (USB interface, headset, …) before capture starts. It's only a
        // hint — the UI reports routedDevice so the user can see what actually happened.
        _preferredInput?.let { ar.setPreferredDevice(it) }
        audioRecord = ar

        val enc = PcmEncoderFactory.create(spec, outputFile, card) { part -> onNewPart?.invoke(part) }
        encoder = enc
        try {
            enc.start()
        } catch (t: Throwable) {
            // Whatever it got as far as (a file, a codec, a muxer) goes with it.
            try { enc.abort() } catch (_: Throwable) {}
            ar.release()
            audioRecord = null
            throw t
        }

        // Before the capture thread exists, so this is the only thread touching the analyzer.
        analyzer?.reset()
        recording = true
        ar.startRecording()

        // The encoding and the writing, on a thread of their own: the capture thread copies each
        // buffer, hands it over and goes back to the microphone, so that neither a codec falling
        // behind nor the card's stalls (a WAV part's close writing back through the storage
        // layer, a busy card) hold it up. A failure there fails the take at the next hand-over.
        val disk = WriteQueue("pcm-encode", QUEUED_SECONDS.toLong() * spec.sampleRate * spec.frameBytes)
        // Bytes the encoder has taken: what the take holds, as endTake must know (read once the
        // queue's thread has ended).
        var encoded = 0L

        val loop = CaptureLoop(
            buffer = ByteArray(CaptureLoop.readBytes(spec.sampleRate, spec.channels, bufferSize)),
            read = { ar.read(it, 0, it.size) },
            deliver = { buffer, read ->
                // Gain first, so the file, the meter and the clip warnings all agree.
                val clipped = Gain.apply(buffer, read, gainLinear)
                if (clipped.any) clips = clips.add(clipped, SystemClock.elapsedRealtime())
                val sound = buffer.copyOf(read)
                disk.submit(read.toLong()) {
                    enc.encode(sound, read)
                    encoded += read
                }
                analyzer?.push(buffer, read, spec.channels, spec.sampleRate)
            },
            clearMeter = { analyzer?.reset() },
            isRecording = { recording },
            isPaused = { paused },
        )
        worker = thread(name = "pcm-capture") {
            try {
                loop.run()
            } catch (t: Throwable) {
                failure = t
            }
            // What was handed over is encoded first: the take ends with all of it, or with what
            // failed there.
            disk.finish()
            try {
                disk.await()
            } catch (t: Throwable) {
                if (failure == null) failure = t
            }
            // Finalise what was encoded, error or not. Only a take that failed before the encoder
            // took anything is thrown away. (resume() can also have set `failure`, from the main
            // thread.)
            failure = endTake(enc, failure, encoded)
            // Tell the owner straight away, rather than leave the screen saying "Recording…" over a
            // stream that has stopped.
            if (failure != null) onCaptureFailed?.invoke()
        }
    }

    override fun pause() {
        if (!recording || paused) return
        paused = true
        // Stop the mic stream so its buffer doesn't fill up while we're not draining it. The capture
        // thread clears the meter once it sees the pause.
        try { audioRecord?.stop() } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO was validated in start().
    override fun resume() {
        if (!recording || !paused) return
        try {
            audioRecord?.startRecording()
        } catch (t: Throwable) {
            failure = t
            recording = false
            return
        }
        paused = false
    }

    override fun stop() {
        recording = false
        paused = false
        worker?.join()
        worker = null
        releaseAudioRecord()
        analyzer?.reset()
        failure?.let { throw it }
    }

    override fun cancel() {
        recording = false
        paused = false
        worker?.join()
        worker = null
        releaseAudioRecord()
        // The worker has already finished the file on its way out; a cancel discards it anyway.
        try { encoder?.abort() } catch (_: Throwable) {}
        analyzer?.reset()
        for (f in files) f.delete()
    }

    private companion object {
        /** How many seconds of sound may wait to be encoded and written: past that the card isn't slow but gone. */
        const val QUEUED_SECONDS = 15
    }

    private fun releaseAudioRecord() {
        audioRecord?.let {
            try { it.stop() } catch (_: Exception) {}
            it.release()
        }
        audioRecord = null
    }
}
