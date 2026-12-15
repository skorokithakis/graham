package com.stavros.graham

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.PlaybackParams
import android.os.SystemClock
import android.util.Log
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "LiveAudio"

private const val BYTES_PER_SAMPLE = 2

private const val RECORDER_SAMPLE_RATE = 16_000

// One chunk is 40 ms of audio, the top of the range this mode streams in. Live mode sends the
// microphone for the whole conversation, so the chunk sets both how often a WebSocket message is
// built and how much audio a send that stalls takes with it; 40 ms keeps the messages at 25 per
// second.
private const val RECORDER_CHUNK_MILLISECONDS = 40
private const val RECORDER_CHUNK_SAMPLES = RECORDER_SAMPLE_RATE * RECORDER_CHUNK_MILLISECONDS / 1000

// How much audio the recorder may keep while the recording loop is not reading it. The loop hands
// every chunk to its callback on its own thread, so a send that takes a moment must not lose the
// audio that arrives meanwhile. A second is far more than any send takes and is 32,000 bytes.
private const val RECORDER_BUFFER_MILLISECONDS = 1000

private const val PLAYER_SAMPLE_RATE = 24_000

// How much audio the track may hold. It is the only buffer between the socket and the speaker, so
// it has to ride out the moments in which the socket delivers nothing. A flush discards it, so its
// length adds nothing to a barge-in; 120 ms is longer than the gap between two chunks of a working
// stream and short enough that the model's first words are not noticeably delayed.
private const val PLAYER_BUFFER_MILLISECONDS = 120

// The largest part of a chunk written by one call. A write blocks once the track is full, and the
// writing coroutine only looks at a flush between two slices, so this is how long a barge-in can
// wait for the track to take the one slice that is being written.
private const val WRITE_SLICE_MILLISECONDS = 10
private const val WRITE_SLICE_BYTES = PLAYER_SAMPLE_RATE * BYTES_PER_SAMPLE * WRITE_SLICE_MILLISECONDS / 1000

// AudioTrack rejects a byte buffer size that is not a whole number of frames, and scaling a byte
// count by a speed produces fractions.
private fun frameAlignedBytes(bytes: Int): Int =
    (bytes + BYTES_PER_SAMPLE - 1) / BYTES_PER_SAMPLE * BYTES_PER_SAMPLE

// How long a drain waits for the playback head to move before it gives up. The track does not always
// report the end of its buffer, as in the other modes' playback; the caller also has its own limit.
// The head counts source frames consumed by the server at the playback speed, so it keeps moving
// while the answer plays at any speed and this real-time stall check needs no scaling.
private const val DRAIN_PROGRESS_TIMEOUT_MILLISECONDS = 1_000L

/**
 * Records the microphone of Live mode, where the answer is played while the microphone is open.
 *
 * The source is VOICE_COMMUNICATION on every device, unlike chat mode's recorder, which only uses
 * it for a Bluetooth headset: the platform's echo canceller runs on that source, and it is what
 * keeps the model from hearing its own answer in the microphone signal. The canceller needs the
 * answer to arrive on the communication path for that, which is why [LiveAudioPlayer] uses the
 * same usage for playback.
 *
 * @param onAudioChunk called on the recording thread with each chunk of 40 ms of audio, as 16 kHz
 * mono 16-bit samples. It runs between two reads of the recorder, so it has to return quickly: an
 * OkHttp send queues the chunk and returns.
 * @param onRmsChanged called on the main thread with the loudness of the last chunk, on the 0-10
 * scale [WaveformIndicator] draws.
 * @param onError called on the main thread when recording stopped on its own.
 */
class LiveAudioRecorder(
    private val onAudioChunk: (ShortArray) -> Unit,
    private val onRmsChanged: (Float) -> Unit,
    private val onError: (String) -> Unit,
) {
    // The microphone to record from, set by the owner before [start] when a Bluetooth headset
    // carries the conversation. It is the device the call mode of the session selected, the same
    // one chat mode's recognizer is given.
    var preferredInputDevice: AudioDeviceInfo? = null

    // SupervisorJob so that a failed recording coroutine does not cancel the scope itself, like the
    // recognizer of the other two modes.
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null

    @Volatile private var isRecording = false

    /**
     * Returns true only when this call started the recorder. A failure is reported through
     * [onError] and returns false, so the caller can end the session without a microphone.
     */
    fun start(): Boolean {
        if (isRecording) {
            Log.w(TAG, "start() called while the recorder was already recording; ignoring")
            return false
        }

        val minBufferSize = AudioRecord.getMinBufferSize(
            RECORDER_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(
            minBufferSize,
            RECORDER_SAMPLE_RATE * BYTES_PER_SAMPLE * RECORDER_BUFFER_MILLISECONDS / 1000,
        )

        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            RECORDER_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize,
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            onError("AudioRecord failed to initialize")
            return false
        }

        preferredInputDevice?.let { device ->
            val accepted = record.setPreferredDevice(device)
            Log.d(TAG, "setPreferredDevice(${device.productName}, type=${device.type}, id=${device.id}) -> $accepted")
        }

        audioRecord = record
        isRecording = true
        record.startRecording()
        Log.d(TAG, "Recorder started; routedDevice=${record.routedDevice?.let { "${it.productName} type=${it.type}" } ?: "null"}")

        recordingJob = scope.launch { runRecordingLoop(record) }
        return true
    }

    // Reads the recorder for as long as it is recording. The read blocks until it has filled the
    // buffer, so a callback receives 40 ms of audio at once rather than a few samples; the copy is
    // made because the next read writes over the buffer.
    private suspend fun runRecordingLoop(record: AudioRecord) {
        val buffer = ShortArray(RECORDER_CHUNK_SAMPLES)
        try {
            while (isRecording) {
                val samplesRead = record.read(buffer, 0, buffer.size)
                if (samplesRead <= 0) continue

                val chunk = buffer.copyOf(samplesRead)
                onAudioChunk(chunk)
                val level = audioLevel(chunk)
                // The waveform is drawn by the screen, so the level is delivered where the screen
                // can read it, as the other two modes do.
                withContext(Dispatchers.Main) { onRmsChanged(level) }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            Log.e(TAG, "Recording loop error", exception)
            withContext(Dispatchers.Main) { onError(exception.message ?: "Unknown recording error") }
        }
    }

    /**
     * Stops the microphone and releases the recorder, so that the next conversation can start it
     * again. Nothing is reported afterwards: the loop ended because the session ended, not because
     * it failed.
     */
    fun stop() {
        Log.d(TAG, "Stopping the recorder")
        isRecording = false
        recordingJob?.cancel()
        recordingJob = null
        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null
    }
}

/**
 * Plays the model's answers for Live mode while the microphone is still recording.
 *
 * Playback is on the voice communication path on purpose. The echo canceller [LiveAudioRecorder]
 * turns on subtracts the answer from the microphone signal, and it only has an answer to subtract
 * if that answer travels on the communication path: with USAGE_MEDIA the model would hear itself
 * over the phone's speaker. That usage is also what a Bluetooth headset receives in the call mode
 * the session holds for the whole conversation, so the answer reaches the headset without the
 * player choosing a device of its own.
 *
 * The owner calls [start] once per conversation, [write] with every chunk the client decodes,
 * [flush] when the user talks over the answer, and [release] at the end of the conversation. Writes
 * are queued: a streaming [AudioTrack] blocks once its buffer is full, which would hold the
 * WebSocket's reader thread for as long as the buffer takes to drain. Everything the track is told
 * to do is done by the one coroutine that reads the queue, so the track is never released or
 * flushed by a thread that is writing to it.
 *
 * @param speechSpeed the PlaybackParams speed of the answer, with pitch kept at 1.0 so the voice
 * keeps its pitch; the Gemini Live API has no speaking-rate setting of its own.
 * @param onError called on the main thread when the track could not be opened or refused audio or
 * the speech speed, at which point nothing more is played.
 */
class LiveAudioPlayer(
    private val speechSpeed: Float,
    private val onError: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // The queue and the coroutine of the playback in progress, or null when none is. Live mode can be
    // stopped and started again without the screen going away, so the player serves one conversation
    // after another and makes both again in every start(). The queue is written on the main thread by
    // start() and read on the WebSocket's reader thread by write(), so it is volatile: without that,
    // a reader thread could keep seeing the queue of the previous conversation, or none at all.
    @Volatile private var queue: Channel<PlaybackMessage>? = null
    private var playbackJob: Job? = null

    // Bumped by every flush, and read by the writing coroutine. A chunk whose turn it was when the
    // flush arrived is dropped where it stands instead of played to its end, so that the answer the
    // user talked over stops within one slice rather than after the rest of the chunk, which is what
    // a chunk of a couple of hundred milliseconds would otherwise add to the barge-in.
    @Volatile private var flushGeneration = 0

    /**
     * Starts playing, and does nothing if the player is already started. The track is opened and
     * started before the first chunk arrives, because opening it takes long enough to be heard as
     * a delay before the beginning of the answer.
     */
    fun start() {
        if (queue != null) {
            Log.w(TAG, "start() called while the player was already started; ignoring")
            return
        }
        val newQueue = Channel<PlaybackMessage>(Channel.UNLIMITED)
        queue = newQueue
        playbackJob = scope.launch { runPlayback(newQueue) }
    }

    /**
     * Queues a chunk of 24 kHz mono 16-bit PCM, as the client decoded it from the model's message,
     * and returns without waiting for it to be played. The chunk has to hold a whole number of
     * samples. Audio that arrives while nothing is playing, which is any audio after [release], is
     * dropped.
     */
    fun write(chunk: ByteArray) {
        queue?.trySend(PlaybackMessage.Audio(chunk))
    }

    /**
     * Drops the answer at once, queued and buffered alike: what the user has talked over must stop
     * rather than play out. Only the barge-in does this; the answer that follows it is played as it
     * arrives.
     */
    fun flush() {
        val queue = queue ?: return
        flushGeneration++
        // The marker is what stops the answer while the writing coroutine is waiting for audio: the
        // rest of it is queued and would play as the writing coroutine consumed it otherwise.
        queue.trySend(PlaybackMessage.Flush)
    }

    /**
     * Suspends until every chunk queued before this call has been played, or the player is
     * released. The wait is ordered with the chunks themselves, so audio written while the drain
     * is queued is ahead of the sentinel and has been given to the track by the time the wait ends.
     */
    suspend fun awaitDrained() {
        val queue = queue ?: return
        val drained = CompletableDeferred<Unit>()
        if (queue.trySend(PlaybackMessage.Drain(drained)).isFailure) return
        drained.await()
    }

    /**
     * Stops the sound and releases the audio track. The queue is closed so that no chunk written
     * afterwards is played, and the playing coroutine stops and releases the track as it ends.
     */
    fun release() {
        playbackJob?.cancel()
        playbackJob = null
        queue?.close()
        queue = null
    }

    private suspend fun runPlayback(queue: Channel<PlaybackMessage>) {
        val minBufferSize = AudioTrack.getMinBufferSize(
            PLAYER_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        // The platform refuses a speed above 1.0 unless the buffer holds more than the speed times
        // the minimum buffer size, because the timestretcher needs that much source audio queued.
        val bufferSize = maxOf(
            minBufferSize,
            frameAlignedBytes(ceil(minBufferSize * speechSpeed).toInt()),
            PLAYER_SAMPLE_RATE * BYTES_PER_SAMPLE * PLAYER_BUFFER_MILLISECONDS / 1000,
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(PLAYER_SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            withContext(Dispatchers.Main) { onError("The audio output failed to initialize") }
            return
        }

        try {
            track.setPlaybackParams(PlaybackParams().setSpeed(speechSpeed).setPitch(1.0f))
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "The audio output refused the speech speed $speechSpeed", exception)
            track.release()
            withContext(Dispatchers.Main) { onError("The audio output refused the speech speed") }
            return
        }

        try {
            track.play()
            // The frames of the chunks written since the last flush, and the head position that
            // flush left, so a drain knows which head position the queued audio ends at. A flush
            // discards whatever the track still held, which is why the count starts again from the
            // head observed after it rather than from the frames written since the conversation began.
            var headBaseFrames = 0L
            var writtenFrames = 0L
            while (true) {
                // A closed queue ends the playback: release() has nothing left to play for.
                val message = queue.receiveCatching().getOrNull() ?: return
                val stillPlaying = when (message) {
                    is PlaybackMessage.Audio -> {
                        val frames = writeChunk(track, message.samples)
                        if (frames < 0) {
                            false
                        } else {
                            writtenFrames += frames
                            true
                        }
                    }
                    PlaybackMessage.Flush -> {
                        dropBufferedAudio(track)
                        headBaseFrames = track.headPositionFrames()
                        writtenFrames = 0L
                        true
                    }
                    is PlaybackMessage.Drain -> {
                        val stillPlaying = try {
                            drainPlayback(
                                track = track,
                                bufferSize = bufferSize,
                                headBaseFrames = headBaseFrames,
                                writtenFrames = writtenFrames,
                            )
                        } finally {
                            message.completed.complete(Unit)
                        }
                        if (!stillPlaying) return
                        true
                    }
                }
                if (!stillPlaying) return
            }
        } finally {
            // A drain that was still queued when playback ended has nothing left to wait for.
            while (true) {
                val message = queue.tryReceive().getOrNull() ?: break
                if (message is PlaybackMessage.Drain) message.completed.complete(Unit)
            }
            try {
                track.stop()
            } catch (_: IllegalStateException) {
                // The track was already stopped.
            } finally {
                // Releasing is what ends the sound at once rather than when the track has played
                // what it holds, which is what a conversation that ends needs.
                track.release()
            }
        }
    }

    // Writes one chunk, a slice at a time. The chunk belongs to the answer that was playing when it
    // was taken from the queue, so a flush that arrives while the track is full ends the rest of it
    // rather than being reached only after the whole chunk has been played. Returns the number of
    // frames written, or -1 when the track refused the audio.
    private suspend fun writeChunk(track: AudioTrack, samples: ByteArray): Int {
        val generation = flushGeneration
        var offset = 0
        var writtenFrames = 0
        while (offset < samples.size) {
            currentCoroutineContext().ensureActive()
            if (flushGeneration != generation) return writtenFrames
            val count = minOf(WRITE_SLICE_BYTES, samples.size - offset)
            val written = track.write(samples, offset, count)
            if (written <= 0) {
                Log.w(TAG, "The audio track refused $written bytes of the answer")
                withContext(Dispatchers.Main) { onError("The audio track refused the answer") }
                return -1
            }
            offset += written
            writtenFrames += written / BYTES_PER_SAMPLE
        }
        return writtenFrames
    }

    // Waits until the track has presented the queued audio. The streaming track only plays a short
    // tail once it holds a buffer's worth again, as in the other modes' playback, so a buffer of
    // silence is written to push the last of the answer out before the head is watched. The
    // playback head counts source frames consumed by the server, so the target is still the frames
    // written whatever the speech speed, and the wait lasts as long as the answer takes to play at
    // that speed. Returns false when the track refused that silence.
    private suspend fun drainPlayback(
        track: AudioTrack,
        bufferSize: Int,
        headBaseFrames: Long,
        writtenFrames: Long,
    ): Boolean {
        if (writtenFrames == 0L) return true
        // The padding is source audio, so at a speed above 1.0 the same buffer would last less real
        // time. Scaling it by the speed keeps the real-time padding before the ending the same.
        val silenceBytes = frameAlignedBytes(ceil(bufferSize * speechSpeed).toInt())
        val silenceFrames = writeChunk(track, ByteArray(silenceBytes))
        if (silenceFrames < 0) return false
        val targetFrames = headBaseFrames + writtenFrames + silenceFrames
        var previousPosition = track.headPositionFrames()
        var lastProgressTime = SystemClock.elapsedRealtime()
        while (true) {
            currentCoroutineContext().ensureActive()
            val position = track.headPositionFrames()
            if (position >= targetFrames) return true
            if (position != previousPosition) {
                previousPosition = position
                lastProgressTime = SystemClock.elapsedRealtime()
            } else if (SystemClock.elapsedRealtime() - lastProgressTime >=
                DRAIN_PROGRESS_TIMEOUT_MILLISECONDS
            ) {
                Log.w(TAG, "Drain gave up at frame $position of $targetFrames")
                return true
            }
            delay(10)
        }
    }

    // Android reports the head as a signed int holding an unsigned 32-bit frame count.
    private fun AudioTrack.headPositionFrames(): Long = playbackHeadPosition.toLong() and 0xFFFFFFFFL

    // Pausing and flushing together is what discards the audio the track has already been given: a
    // flush on a playing streaming track leaves the mixer holding what it buffered, and the answer
    // would go on for as long as that buffer holds. The chunk that follows is played by the same
    // track once it is started again, which is why the pause is ended here rather than when the
    // next chunk arrives.
    private fun dropBufferedAudio(track: AudioTrack) {
        track.pause()
        track.flush()
        track.play()
    }

    private sealed interface PlaybackMessage {
        class Audio(val samples: ByteArray) : PlaybackMessage

        object Flush : PlaybackMessage

        class Drain(val completed: CompletableDeferred<Unit>) : PlaybackMessage
    }
}

