package com.stavros.graham

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.PlaybackParams
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "ColloquyAudio"

private const val COLLOQUY_CAPTURE_SAMPLE_RATE = 16_000
private const val COLLOQUY_PLAYBACK_SAMPLE_RATE = 24_000
private const val BYTES_PER_SAMPLE = 2

// The VAD expects exactly this many samples per window at 16 kHz, and a window is 32 ms, inside
// the 20 to 100 ms chunk range the browser contract asks for.
private const val CAPTURE_CHUNK_SAMPLES = 512
private const val RECORDER_BUFFER_MILLISECONDS = 1_000

// The playback buffer is the only buffer between the socket and the speaker, so it rides out short
// gaps in the stream. A flush discards it, so it adds nothing to a barge-in.
private const val PLAYER_BUFFER_MILLISECONDS = 120

private const val WRITE_SLICE_MILLISECONDS = 10
private const val WRITE_SLICE_BYTES =
    COLLOQUY_PLAYBACK_SAMPLE_RATE * BYTES_PER_SAMPLE * WRITE_SLICE_MILLISECONDS / 1000
private const val PROGRESS_INTERVAL_MILLISECONDS = 200L
private const val POLL_INTERVAL_MILLISECONDS = 10L

// A streaming track may stop reporting a tail after it ran dry, and a nonblocking write can be
// refused forever when the output no longer drains. Either sustained stall is a playback failure
// rather than a successful finish, because unheard speech must not trigger a reply action.
private const val OUTPUT_STALL_TIMEOUT_MILLISECONDS = 1_000L
private const val PLAYBACK_STALLED_MESSAGE = "The audio output stopped responding"
private const val PLAYBACK_WRITE_FAILED_MESSAGE = "The audio track refused the reply"

// Local speech only lowers the reply, so a VAD false alarm on background noise does not silence it.
private const val SPEECH_DUCK_VOLUME = 0.25f

private const val VAD_ASSET_DIR = "silero-vad"
private const val VAD_MODEL_FILE = "silero_vad.onnx"

// The local speech detector ducks playback for a possible barge-in; the Colloquy server decides
// turns and recognition from the streamed audio.
private const val VAD_WINDOW_SIZE = 512
// The library defaults (0.5 probability, 0.25 s) fired on background noise and on reply audio the
// echo canceller let through over Bluetooth headsets and cars. Each false start ducks the reply and
// sends speech.started, which opens the server's cancel decision and often cut the reply off. The
// stricter values trade about a quarter second of extra duck latency on a real barge-in, and no
// duck at all for very short or quiet interruptions, for fewer false starts; all microphone audio
// is still streamed to the server either way. The values
// are a first guess from SYM-798 and are expected to be tuned on the device.
private const val VAD_THRESHOLD = 0.75f
private const val VAD_MIN_SILENCE_DURATION = 1.0f
private const val VAD_MIN_SPEECH_DURATION = 0.5f
private const val VAD_MAX_SPEECH_DURATION = 30.0f

private const val RECORDER_START_FAILED_MESSAGE = "AudioRecord failed to start recording"
private const val RECORDER_READ_FAILED_MESSAGE = "The microphone stopped working"

private fun frameAlignedBytes(bytes: Int): Int =
    (bytes + BYTES_PER_SAMPLE - 1) / BYTES_PER_SAMPLE * BYTES_PER_SAMPLE

/** One speech boundary reported by the local detector. */
internal enum class ColloquySpeechTransition {
    STARTED,
    ENDED,
}

/** Local speech detection, with a synthetic implementation used by the offline tests. */
internal interface ColloquySpeechDetector {
    /** Feeds one 16 kHz window and returns a boundary when the detector changed state. */
    fun process(samples: FloatArray): ColloquySpeechTransition?

    fun reset()

    fun release()
}

/**
 * The capture state machine: sends every 16 kHz chunk, including silence, and turns local speech
 * detection into duck-before-started and ended messages.
 *
 * The callbacks may acquire the session lock, so they run outside the engine lock; the state lock
 * only protects the detector and the speaking flag.
 */
internal class ColloquyCaptureEngine(
    private val detector: ColloquySpeechDetector,
    private val onAudioFrame: (ByteArray) -> Boolean,
    private val onDuckPlayback: () -> Unit,
    private val onSpeechStarted: () -> Unit,
    private val onSpeechEnded: () -> Unit,
) {
    private val lock = Any()
    private var isSpeaking = false
    private var isStopped = false

    /**
     * Processes one recorder read. Returns false when the audio frame could not be accepted, which
     * ends the capture loop.
     */
    fun process(samples: ShortArray, count: Int): Boolean {
        require(count in 0..samples.size) { "Invalid sample count" }
        if (count <= 0) return true
        val transition = synchronized(lock) {
            if (isStopped) return false
            val floatSamples = FloatArray(count) { index ->
                samples[index] / Short.MAX_VALUE.toFloat()
            }
            val result = detector.process(floatSamples)
            when (result) {
                ColloquySpeechTransition.STARTED -> isSpeaking = true
                ColloquySpeechTransition.ENDED -> isSpeaking = false
                null -> {}
            }
            result
        }
        if (transition == ColloquySpeechTransition.STARTED) {
            // Duck before announcing speech, so the reply is already quieter when the server hears
            // about it.
            onDuckPlayback()
            onSpeechStarted()
        }
        val accepted = onAudioFrame(shortPcmToLittleEndianBytes(samples, count))
        if (transition == ColloquySpeechTransition.ENDED) onSpeechEnded()
        return accepted
    }

    /** Stops capture, reporting the end of an in-progress speech duck if there is one. */
    fun finish() {
        val shouldReportEnded = synchronized(lock) {
            if (isStopped) return
            isStopped = true
            detector.reset()
            val speaking = isSpeaking
            isSpeaking = false
            speaking
        }
        if (shouldReportEnded) onSpeechEnded()
    }
}

private fun shortPcmToLittleEndianBytes(samples: ShortArray, count: Int): ByteArray {
    val bytes = ByteArray(count * BYTES_PER_SAMPLE)
    for (index in 0 until count) {
        val value = samples[index].toInt()
        bytes[index * BYTES_PER_SAMPLE] = (value and 0xFF).toByte()
        bytes[index * BYTES_PER_SAMPLE + 1] = ((value shr 8) and 0xFF).toByte()
    }
    return bytes
}

internal sealed interface ColloquyRecordingLoopResult {
    data object Stopped : ColloquyRecordingLoopResult

    data object FrameRejected : ColloquyRecordingLoopResult

    data class ReadFailed(val sampleCount: Int) : ColloquyRecordingLoopResult
}

// A negative AudioRecord.read result is an error (for example ERROR_DEAD_OBJECT), not a short
// read, and retrying it would spin. Teardown also makes read fail or return a negative value, so
// a failure observed after stop() was called is ignored.
internal fun runColloquyRecordingLoop(
    isRecording: () -> Boolean,
    read: (ShortArray) -> Int,
    onSamples: (ShortArray, Int) -> Boolean,
): ColloquyRecordingLoopResult {
    val samples = ShortArray(CAPTURE_CHUNK_SAMPLES)
    while (isRecording()) {
        val count = read(samples)
        if (count == 0) continue
        if (count < 0) {
            if (!isRecording()) return ColloquyRecordingLoopResult.Stopped
            return ColloquyRecordingLoopResult.ReadFailed(count)
        }
        if (!onSamples(samples, count)) return ColloquyRecordingLoopResult.FrameRejected
    }
    return ColloquyRecordingLoopResult.Stopped
}

internal interface ColloquyAudioSink {
    val bufferSizeBytes: Int

    val startupError: String? get() = null

    /**
     * Writes up to [length] bytes without blocking. Returns the number of bytes written, 0 when
     * the output has no space right now, or a negative value on failure.
     */
    fun write(bytes: ByteArray, offset: Int, length: Int): Int

    fun playbackHeadFrames(): Long

    fun setVolume(volume: Float)

    fun discardBuffered(remainPaused: Boolean)

    fun setSpeechSpeed(speed: Float): Boolean

    fun release()
}

internal sealed interface ColloquyPlaybackEvent {
    data class Progress(
        val segment: Int,
        val playedMilliseconds: Long,
        val finished: Boolean,
    ) : ColloquyPlaybackEvent

    data class Error(val message: String) : ColloquyPlaybackEvent
}

internal data class ColloquyPumpOutcome(
    val events: List<ColloquyPlaybackEvent>,
    val wrote: Boolean,
)

internal data class ColloquySilenceOutcome(
    val silenced: Boolean,
    val events: List<ColloquyPlaybackEvent>,
)

private class ColloquyByteQueue {
    private val chunks = ArrayDeque<ByteArray>()
    private var headOffset = 0

    fun add(bytes: ByteArray) {
        if (bytes.isNotEmpty()) chunks.addLast(bytes)
    }

    fun isEmpty(): Boolean = chunks.isEmpty()

    fun clear() {
        chunks.clear()
        headOffset = 0
    }

    fun take(maximumBytes: Int): ByteArray? {
        if (maximumBytes <= 0) return null
        val first = chunks.firstOrNull() ?: return null
        val available = first.size - headOffset
        val count = minOf(maximumBytes, available)
        val slice = first.copyOfRange(headOffset, headOffset + count)
        headOffset += count
        if (headOffset >= first.size) {
            chunks.removeFirst()
            headOffset = 0
        }
        return slice
    }
}

private class ColloquyPlaybackSegment(
    val turn: Int,
    val segment: Int,
    val silenced: Boolean,
) {
    val pendingAudio = ColloquyByteQueue()
    var pendingSlice: ByteArray? = null
    var pendingSliceOffset = 0
    var totalFrames: Long = 0
    var writtenFrames: Long = 0
    var audioStartOffsetFrames: Long? = null
    var ended: Boolean = false
    var paddingPrepared: Boolean = false
    var paddingTargetBytes: Int = 0
    var paddingBytesWritten: Int = 0
    var paddingComplete: Boolean = false
    var finishedReported: Boolean = false
    var progressStarted: Boolean = false
    var reportedMilliseconds: Long = -1
    var lastProgressAtMillis: Long = 0

    fun hasWrittenToOutput(): Boolean =
        audioStartOffsetFrames != null || writtenFrames > 0 || paddingBytesWritten > 0

    fun clearAudio() {
        pendingAudio.clear()
        pendingSlice = null
        pendingSliceOffset = 0
    }
}

/**
 * The segmented playback state machine: one 24 kHz stream, progress from the real playback head,
 * a duck count for the speech.started/playback.resume pairs, and a cancellation watermark.
 *
 * Output writes are done here in short slices, and every method is synchronized. Callers must
 * dispatch the returned events after the call returns: the session's callbacks run under its lock,
 * and this class must never hold its own lock while calling back into the session.
 */
internal class ColloquyPlaybackEngine(
    private val sink: ColloquyAudioSink,
    speechSpeed: Float,
) {
    private var speechSpeed = speechSpeed
    private var speechDuckCount = 0
    private var cancelledThroughSegment = 0
    private val silencedTurns = mutableSetOf<Int>()
    private var lastSegmentTurn = 0
    private var released = false
    private var outputFailed = sink.startupError != null
    private var streamHeadBaseFrames = sink.playbackHeadFrames()
    private var writtenSinceFlushFrames = 0L
    private val segments = LinkedHashMap<Int, ColloquyPlaybackSegment>()

    private var stallSegment = 0
    private var stallHeadFrames = 0L
    private var stallSinceMillis = 0L
    private var writeBlockedSegment = 0

    val startupError: String? get() = sink.startupError

    @Synchronized
    fun segmentStart(turn: Int, segment: Int): List<ColloquyPlaybackEvent> {
        if (released || outputFailed) return emptyList()
        if (segment <= cancelledThroughSegment) return emptyList()
        if (segments.containsKey(segment)) return emptyList()
        lastSegmentTurn = maxOf(lastSegmentTurn, turn)
        val silenced = turn in silencedTurns
        segments[segment] = ColloquyPlaybackSegment(turn, segment, silenced)
        return emptyList()
    }

    @Synchronized
    fun addAudio(segment: Int, pcm: ByteArray): List<ColloquyPlaybackEvent> {
        if (released || outputFailed) return emptyList()
        if (segment <= cancelledThroughSegment) return emptyList()
        if (pcm.isEmpty()) return emptyList()
        require(pcm.size % BYTES_PER_SAMPLE == 0) { "Colloquy audio must be 16-bit PCM" }
        val state = segments[segment] ?: return emptyList()
        if (state.finishedReported || state.silenced) return emptyList()
        state.pendingAudio.add(pcm)
        state.totalFrames += pcm.size / BYTES_PER_SAMPLE
        return emptyList()
    }

    @Synchronized
    fun segmentEnd(segment: Int): List<ColloquyPlaybackEvent> {
        if (released || outputFailed) return emptyList()
        if (segment <= cancelledThroughSegment) return emptyList()
        val state = segments[segment] ?: return emptyList()
        if (state.finishedReported) return emptyList()
        state.ended = true
        if (state.silenced || state.totalFrames == 0L) {
            return finishSegment(state)
        }
        return emptyList()
    }

    @Synchronized
    fun cancel(throughSegment: Int): List<ColloquyPlaybackEvent> {
        if (released) return emptyList()
        cancelledThroughSegment = maxOf(cancelledThroughSegment, throughSegment)
        var needsFlush = false
        var removedSegment = false
        val iterator = segments.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key <= cancelledThroughSegment) {
                val state = entry.value
                if (state.hasWrittenToOutput()) needsFlush = true
                state.clearAudio()
                iterator.remove()
                removedSegment = true
            }
        }
        if (needsFlush) {
            flushOutput()
        } else if (removedSegment) {
            resetOutputStallTracking()
        }
        return emptyList()
    }

    @Synchronized
    fun resume(): List<ColloquyPlaybackEvent> {
        if (released || outputFailed) return emptyList()
        if (speechDuckCount > 0) speechDuckCount--
        if (speechDuckCount == 0) sink.setVolume(1.0f)
        return emptyList()
    }

    @Synchronized
    fun duckForSpeech(): Boolean {
        if (released) return false
        speechDuckCount++
        // Noise false alarms used to silence replies for seconds. The server owns the
        // words/timeout decision (playback.cancel and playback.resume), so the client only ducks.
        sink.setVolume(SPEECH_DUCK_VOLUME)
        return true
    }

    @Synchronized
    fun silenceCurrentReply(): ColloquySilenceOutcome {
        if (released || outputFailed) return ColloquySilenceOutcome(false, emptyList())
        val activeTurn = ownedSegment()?.turn
        val targetTurn = activeTurn ?: lastSegmentTurn
        if (targetTurn <= 0) return ColloquySilenceOutcome(false, emptyList())
        val wasAlreadySilenced = targetTurn in silencedTurns
        silencedTurns.add(targetTurn)
        val events = mutableListOf<ColloquyPlaybackEvent>()
        var hadActiveSegment = false
        var needsFlush = false
        val iterator = segments.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val state = entry.value
            if (state.turn != targetTurn) continue
            if (state.hasWrittenToOutput()) needsFlush = true
            if (!state.finishedReported) {
                hadActiveSegment = true
                val playedMilliseconds = currentPlayedMilliseconds(state)
                state.finishedReported = true
                events.add(
                    ColloquyPlaybackEvent.Progress(
                        segment = state.segment,
                        playedMilliseconds = playedMilliseconds,
                        finished = true,
                    ),
                )
            }
            state.clearAudio()
            iterator.remove()
        }
        if (needsFlush) {
            flushOutput()
        } else if (hadActiveSegment) {
            resetOutputStallTracking()
        }
        return ColloquySilenceOutcome(hadActiveSegment || !wasAlreadySilenced, events)
    }

    @Synchronized
    fun setSpeechSpeed(speed: Float): List<ColloquyPlaybackEvent> {
        if (released) return emptyList()
        require(speed > 0f && speed.isFinite()) { "Speech speed must be positive" }
        if (!sink.setSpeechSpeed(speed)) {
            return listOf(ColloquyPlaybackEvent.Error("The audio output refused the speech speed"))
        }
        speechSpeed = speed
        return emptyList()
    }

    @Synchronized
    fun pump(): ColloquyPumpOutcome {
        if (released || outputFailed) return ColloquyPumpOutcome(emptyList(), false)
        val state = ownedSegment() ?: run {
            writeBlockedSegment = 0
            return ColloquyPumpOutcome(emptyList(), false)
        }

        var slice = state.pendingSlice
        if (slice == null) {
            if (!state.pendingAudio.isEmpty()) {
                slice = state.pendingAudio.take(WRITE_SLICE_BYTES)
                state.pendingSlice = slice
                state.pendingSliceOffset = 0
            }
        }
        if (slice != null) {
            val offsetBeforeWrite = nextStreamOffsetFrames()
            val length = minOf(WRITE_SLICE_BYTES, slice.size - state.pendingSliceOffset)
            val written = sink.write(slice, state.pendingSliceOffset, length)
            if (written < 0 || written % BYTES_PER_SAMPLE != 0) return failOutput()
            if (written == 0) {
                writeBlockedSegment = state.segment
                return ColloquyPumpOutcome(emptyList(), false)
            }
            writeBlockedSegment = 0
            if (state.audioStartOffsetFrames == null) {
                state.audioStartOffsetFrames = offsetBeforeWrite
            }
            state.pendingSliceOffset += written
            if (state.pendingSliceOffset >= slice.size) {
                state.pendingSlice = null
                state.pendingSliceOffset = 0
            }
            val writtenFrames = (written / BYTES_PER_SAMPLE).toLong()
            state.writtenFrames += writtenFrames
            writtenSinceFlushFrames += writtenFrames
            return ColloquyPumpOutcome(emptyList(), true)
        }

        if (state.ended &&
            state.writtenFrames == state.totalFrames &&
            state.totalFrames > 0 &&
            !state.paddingComplete
        ) {
            return writePaddingSlice(state)
        }
        writeBlockedSegment = 0
        return ColloquyPumpOutcome(emptyList(), false)
    }

    @Synchronized
    fun poll(nowMillis: Long): List<ColloquyPlaybackEvent> {
        if (released || outputFailed || segments.isEmpty()) return emptyList()
        val events = mutableListOf<ColloquyPlaybackEvent>()
        val headFrames = sink.playbackHeadFrames()
        val iterator = segments.entries.iterator()
        while (iterator.hasNext()) {
            val state = iterator.next().value
            if (state.finishedReported || state.silenced) continue
            val offset = state.audioStartOffsetFrames
            val playedFrames = if (offset == null) {
                0L
            } else {
                (headFrames - offset).coerceIn(0L, state.totalFrames)
            }
            val playedMilliseconds = playedFramesToMilliseconds(playedFrames)
            val targetFrames = if (offset == null) null else offset + state.totalFrames
            if (state.ended &&
                state.writtenFrames == state.totalFrames &&
                targetFrames != null &&
                headFrames >= targetFrames
            ) {
                state.finishedReported = true
                iterator.remove()
                stallSegment = 0
                events.add(
                    ColloquyPlaybackEvent.Progress(
                        segment = state.segment,
                        playedMilliseconds = playedMilliseconds,
                        finished = true,
                    ),
                )
                continue
            }
            val headStallAfterEnd = state.ended &&
                state.writtenFrames == state.totalFrames &&
                state.totalFrames > 0
            val writeStalled = writeBlockedSegment == state.segment
            val canStall = headStallAfterEnd || writeStalled
            if (canStall) {
                if (stallSegment != state.segment) {
                    stallSegment = state.segment
                    stallHeadFrames = headFrames
                    stallSinceMillis = nowMillis
                } else if (stallHeadFrames != headFrames) {
                    stallHeadFrames = headFrames
                    stallSinceMillis = nowMillis
                } else if (nowMillis - stallSinceMillis >= OUTPUT_STALL_TIMEOUT_MILLISECONDS) {
                    return failPlayback(PLAYBACK_STALLED_MESSAGE)
                }
            } else if (stallSegment == state.segment) {
                stallSegment = 0
            }
            if (offset != null && headFrames >= offset) {
                val firstReport = !state.progressStarted
                val intervalElapsed =
                    nowMillis - state.lastProgressAtMillis >= PROGRESS_INTERVAL_MILLISECONDS
                if (firstReport ||
                    (intervalElapsed && playedMilliseconds != state.reportedMilliseconds)
                ) {
                    state.progressStarted = true
                    state.reportedMilliseconds = playedMilliseconds
                    state.lastProgressAtMillis = nowMillis
                    events.add(
                        ColloquyPlaybackEvent.Progress(
                            segment = state.segment,
                            playedMilliseconds = playedMilliseconds,
                            finished = false,
                        ),
                    )
                }
            }
        }
        return events
    }

    @Synchronized
    fun hasActiveReply(): Boolean =
        !released &&
            segments.values.any { segment -> !segment.finishedReported && !segment.silenced }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        speechDuckCount = 0
        segments.clear()
        resetOutputStallTracking()
        sink.release()
    }

    private fun ownedSegment(): ColloquyPlaybackSegment? =
        segments.values.firstOrNull { segment ->
            !segment.finishedReported && !segment.silenced
        }

    private fun nextStreamOffsetFrames(): Long =
        streamHeadBaseFrames + writtenSinceFlushFrames

    private fun writePaddingSlice(state: ColloquyPlaybackSegment): ColloquyPumpOutcome {
        if (!state.paddingPrepared) {
            val targetBytes = frameAlignedBytes(
                ceil(sink.bufferSizeBytes * speechSpeed).toInt(),
            )
            state.paddingTargetBytes = maxOf(BYTES_PER_SAMPLE, targetBytes)
            state.paddingPrepared = true
        }
        val remainingBytes = state.paddingTargetBytes - state.paddingBytesWritten
        if (remainingBytes <= 0) {
            state.paddingComplete = true
            writeBlockedSegment = 0
            return ColloquyPumpOutcome(emptyList(), false)
        }
        val count = minOf(WRITE_SLICE_BYTES, remainingBytes)
        val written = sink.write(ByteArray(count), 0, count)
        if (written < 0 || written % BYTES_PER_SAMPLE != 0) return failOutput()
        if (written == 0) {
            writeBlockedSegment = state.segment
            return ColloquyPumpOutcome(emptyList(), false)
        }
        writeBlockedSegment = 0
        state.paddingBytesWritten += written
        writtenSinceFlushFrames += (written / BYTES_PER_SAMPLE).toLong()
        if (state.paddingBytesWritten >= state.paddingTargetBytes) state.paddingComplete = true
        return ColloquyPumpOutcome(emptyList(), true)
    }

    private fun finishSegment(state: ColloquyPlaybackSegment): List<ColloquyPlaybackEvent> {
        state.finishedReported = true
        segments.remove(state.segment)
        if (stallSegment == state.segment) stallSegment = 0
        if (writeBlockedSegment == state.segment) writeBlockedSegment = 0
        state.clearAudio()
        return listOf(
            ColloquyPlaybackEvent.Progress(
                segment = state.segment,
                playedMilliseconds = currentPlayedMilliseconds(state),
                finished = true,
            ),
        )
    }

    private fun flushOutput() {
        sink.discardBuffered(remainPaused = false)
        streamHeadBaseFrames = sink.playbackHeadFrames()
        writtenSinceFlushFrames = 0L
        resetOutputStallTracking()
    }

    private fun resetOutputStallTracking() {
        stallSegment = 0
        writeBlockedSegment = 0
    }

    private fun failOutput(): ColloquyPumpOutcome =
        ColloquyPumpOutcome(failPlayback(PLAYBACK_WRITE_FAILED_MESSAGE), false)

    // A playback failure clears queued audio without reporting any segment finished: the server
    // must not be told that unheard speech played, which could release a reply.spoken action.
    private fun failPlayback(message: String): List<ColloquyPlaybackEvent> {
        outputFailed = true
        segments.clear()
        resetOutputStallTracking()
        sink.discardBuffered(remainPaused = true)
        return listOf(ColloquyPlaybackEvent.Error(message))
    }

    private fun currentPlayedMilliseconds(state: ColloquyPlaybackSegment): Long {
        val offset = state.audioStartOffsetFrames ?: return 0
        val playedFrames = (sink.playbackHeadFrames() - offset)
            .coerceIn(0L, state.totalFrames)
        return playedFramesToMilliseconds(playedFrames)
    }

    private fun playedFramesToMilliseconds(frames: Long): Long =
        Math.round(frames * 1000.0 / COLLOQUY_PLAYBACK_SAMPLE_RATE)
}

private class SileroColloquySpeechDetector(private val vad: Vad) : ColloquySpeechDetector {
    private var wasSpeaking = false

    override fun process(samples: FloatArray): ColloquySpeechTransition? {
        vad.acceptWaveform(samples)
        val isSpeechNow = vad.isSpeechDetected()
        val transition = when {
            !wasSpeaking && isSpeechNow -> ColloquySpeechTransition.STARTED
            wasSpeaking && !isSpeechNow -> ColloquySpeechTransition.ENDED
            else -> null
        }
        wasSpeaking = isSpeechNow
        if (transition == ColloquySpeechTransition.ENDED) vad.reset()
        return transition
    }

    override fun reset() {
        wasSpeaking = false
        vad.reset()
    }

    override fun release() {
        vad.release()
    }
}

/**
 * Continuous 16 kHz capture for a native Colloquy session.
 *
 * The source is VOICE_COMMUNICATION on every device: the platform echo canceller only subtracts
 * the reply from the microphone when both the capture and the playback travel on the
 * communication path. Start it after `session.ready`; every chunk, silence included, is sent
 * through [onAudioFrame], and local speech detection ducks playback before sending
 * `speech.started`.
 *
 * @param onAudioFrame called on the recording thread with each 16 kHz mono 16-bit little-endian
 * PCM chunk. Returning false ends the capture loop.
 * @param onDuckPlayback called before [onSpeechStarted] so the reply volume is already lowered.
 * @param onSpeechEnded called on the recording thread when local detection goes quiet. This is
 * not a turn boundary.
 * @param onError called on the main thread when recording stops on its own.
 * @param onRmsChanged called on the main thread with the loudness of the last chunk, on the 0-10
 * scale [WaveformIndicator] draws.
 */
class ColloquyAudioRecorder(
    private val context: Context,
    private val onAudioFrame: (ByteArray) -> Boolean,
    private val onDuckPlayback: () -> Unit,
    private val onSpeechStarted: () -> Unit,
    private val onSpeechEnded: () -> Unit,
    private val onError: (String) -> Unit,
    private val onRmsChanged: (Float) -> Unit = {},
) {
    var preferredInputDevice: AudioDeviceInfo? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var detector: ColloquySpeechDetector? = null
    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null
    private var captureEngine: ColloquyCaptureEngine? = null

    @Volatile private var isRecording = false

    /** Loads the local speech detector. Call before [start], mirroring the other voice modes. */
    suspend fun initialize() {
        withContext(Dispatchers.IO) {
            if (detector != null) return@withContext
            val modelDirectory = ModelAssets.ensureOnDisk(context, VAD_ASSET_DIR, TAG)
            val sileroConfig = SileroVadModelConfig()
            sileroConfig.model = File(modelDirectory, VAD_MODEL_FILE).absolutePath
            sileroConfig.threshold = VAD_THRESHOLD
            sileroConfig.minSilenceDuration = VAD_MIN_SILENCE_DURATION
            sileroConfig.minSpeechDuration = VAD_MIN_SPEECH_DURATION
            sileroConfig.windowSize = VAD_WINDOW_SIZE
            sileroConfig.maxSpeechDuration = VAD_MAX_SPEECH_DURATION

            val vadConfig = VadModelConfig()
            vadConfig.sileroVadModelConfig = sileroConfig
            vadConfig.sampleRate = COLLOQUY_CAPTURE_SAMPLE_RATE
            vadConfig.numThreads = 1
            vadConfig.provider = "cpu"
            vadConfig.debug = false

            detector = SileroColloquySpeechDetector(
                Vad(assetManager = null, config = vadConfig),
            )
        }
    }

    /**
     * Starts continuous capture. Returns true only when this call started the recorder; failures
     * are reported through [onError] and return false.
     */
    fun start(): Boolean {
        if (isRecording) {
            Log.w(TAG, "start() called while the recorder was already recording; ignoring")
            return false
        }
        val currentDetector = detector ?: run {
            onError("Speech detection not initialized")
            return false
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            onError("Microphone permission is not granted")
            return false
        }

        val minimumBufferSize = AudioRecord.getMinBufferSize(
            COLLOQUY_CAPTURE_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(
            minimumBufferSize,
            COLLOQUY_CAPTURE_SAMPLE_RATE * BYTES_PER_SAMPLE *
                RECORDER_BUFFER_MILLISECONDS / 1000,
        )
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            COLLOQUY_CAPTURE_SAMPLE_RATE,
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
            Log.d(
                TAG,
                "setPreferredDevice(${device.productName}, type=${device.type}, id=${device.id}) -> $accepted",
            )
        }

        val engine = ColloquyCaptureEngine(
            detector = currentDetector,
            onAudioFrame = onAudioFrame,
            onDuckPlayback = onDuckPlayback,
            onSpeechStarted = onSpeechStarted,
            onSpeechEnded = onSpeechEnded,
        )
        val started = try {
            record.startRecording()
            record.recordingState == AudioRecord.RECORDSTATE_RECORDING
        } catch (exception: IllegalStateException) {
            Log.w(TAG, "AudioRecord failed to start recording", exception)
            false
        } catch (exception: SecurityException) {
            Log.w(TAG, "AudioRecord failed to start recording", exception)
            false
        }
        if (!started) {
            record.release()
            onError(RECORDER_START_FAILED_MESSAGE)
            return false
        }
        audioRecord = record
        captureEngine = engine
        isRecording = true
        recordingJob = scope.launch { runRecordingLoop(record, engine) }
        return true
    }

    private suspend fun runRecordingLoop(
        record: AudioRecord,
        engine: ColloquyCaptureEngine,
    ) {
        try {
            when (
                val result = runColloquyRecordingLoop(
                    isRecording = { isRecording },
                    read = { samples -> record.read(samples, 0, samples.size) },
                    onSamples = { samples, count ->
                        val accepted = engine.process(samples, count)
                        val level = audioLevel(samples, count)
                        scope.launch(Dispatchers.Main) { onRmsChanged(level) }
                        accepted
                    },
                )
            ) {
                ColloquyRecordingLoopResult.Stopped -> {}
                ColloquyRecordingLoopResult.FrameRejected -> isRecording = false
                is ColloquyRecordingLoopResult.ReadFailed -> {
                    isRecording = false
                    Log.w(TAG, "AudioRecord read failed with ${result.sampleCount}")
                    withContext(Dispatchers.Main) { onError(RECORDER_READ_FAILED_MESSAGE) }
                }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            Log.e(TAG, "Recording loop error", exception)
            if (isRecording) {
                isRecording = false
                withContext(Dispatchers.Main) { onError(RECORDER_READ_FAILED_MESSAGE) }
            }
        }
    }

    /** Stops capture and releases the recorder. Nothing is reported from the ended loop. */
    fun stop() {
        isRecording = false
        recordingJob?.cancel()
        recordingJob = null
        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null
        val engine = captureEngine
        captureEngine = null
        engine?.finish()
    }

    /** Stops capture and releases the detector for good. */
    fun destroy() {
        stop()
        detector?.release()
        detector = null
        scope.cancel()
    }
}

private class AndroidColloquyAudioSink(speechSpeed: Float) : ColloquyAudioSink {
    private var track: AudioTrack? = null

    override var bufferSizeBytes: Int = 0
        private set

    override var startupError: String? = null
        private set

    init {
        val minimumBufferSize = AudioTrack.getMinBufferSize(
            COLLOQUY_PLAYBACK_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minimumBufferSize <= 0) {
            startupError = "The audio output failed to initialize"
        } else {
            // Size the buffer for the fastest configured speed up front, so changing speed through
            // the tool during the session does not need a larger buffer than the platform
            // required when the track was created.
            val fastestSpeed = maxOf(speechSpeed, MAXIMUM_SPEECH_SPEED)
            bufferSizeBytes = maxOf(
                minimumBufferSize,
                frameAlignedBytes(ceil(minimumBufferSize * fastestSpeed).toInt()),
                COLLOQUY_PLAYBACK_SAMPLE_RATE * BYTES_PER_SAMPLE *
                    PLAYER_BUFFER_MILLISECONDS / 1000,
            )
            val built = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(COLLOQUY_PLAYBACK_SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSizeBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (built.state != AudioTrack.STATE_INITIALIZED) {
                built.release()
                startupError = "The audio output failed to initialize"
            } else {
                try {
                    built.setPlaybackParams(PlaybackParams().setSpeed(speechSpeed).setPitch(1.0f))
                    built.play()
                    track = built
                } catch (exception: IllegalArgumentException) {
                    Log.w(TAG, "The audio output refused the speech speed $speechSpeed", exception)
                    built.release()
                    startupError = "The audio output refused the speech speed"
                }
            }
        }
    }

    @Synchronized
    override fun write(bytes: ByteArray, offset: Int, length: Int): Int {
        val current = track ?: return -1
        return current.write(bytes, offset, length, AudioTrack.WRITE_NON_BLOCKING)
    }

    @Synchronized
    override fun playbackHeadFrames(): Long {
        val current = track ?: return 0
        return current.playbackHeadPosition.toLong() and 0xFFFFFFFFL
    }

    @Synchronized
    override fun setVolume(volume: Float) {
        val current = track ?: return
        current.setVolume(volume)
    }

    @Synchronized
    override fun discardBuffered(remainPaused: Boolean) {
        val current = track ?: return
        current.pause()
        current.flush()
        if (!remainPaused) current.play()
    }

    @Synchronized
    override fun setSpeechSpeed(speed: Float): Boolean {
        val current = track ?: return false
        return try {
            current.setPlaybackParams(PlaybackParams().setSpeed(speed).setPitch(1.0f))
            true
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "The audio output refused the speech speed $speed", exception)
            false
        }
    }

    @Synchronized
    override fun release() {
        val current = track ?: return
        track = null
        try {
            current.stop()
        } catch (_: IllegalStateException) {
            // The track was already stopped.
        } finally {
            current.release()
        }
    }
}

/**
 * Segmented 24 kHz playback for a native Colloquy session.
 *
 * The session's audio callbacks may be delivered with the session locked, so each method updates
 * the state machine briefly and returns; the worker owns all output writes and progress polling,
 * and dispatches progress without any of this class's locks held. Ducking for local speech is
 * synchronous, because the volume must be lowered before `speech.started` is sent.
 *
 * Playback uses the voice communication path so the echo canceller of [ColloquyAudioRecorder]
 * subtracts it from the open microphone. Routing and Bluetooth call mode stay with the owner's
 * audio session.
 *
 * @param speechSpeed the PlaybackParams speed, with pitch kept at 1.0.
 * @param onProgress called with each progress report to send as `playback.progress`.
 * @param onError called on the main thread when the audio output failed.
 */
class ColloquyAudioPlayer(
    speechSpeed: Float,
    private val onProgress: (segment: Int, playedMilliseconds: Long, finished: Boolean) -> Unit,
    private val onError: (message: String) -> Unit,
) {
    private val sink = AndroidColloquyAudioSink(speechSpeed)
    private val engine = ColloquyPlaybackEngine(sink, speechSpeed)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        scope.launch {
            val startupError = engine.startupError
            if (startupError != null) {
                withContext(Dispatchers.Main) { onError(startupError) }
            }
            while (isActive) {
                val outcome = engine.pump()
                if (!isActive) break
                dispatchFromWorker(outcome.events)
                val polled = engine.poll(SystemClock.elapsedRealtime())
                if (!isActive) break
                dispatchFromWorker(polled)
                if (!outcome.wrote) delay(POLL_INTERVAL_MILLISECONDS)
            }
        }
    }

    val hasActiveReply: Boolean
        get() = engine.hasActiveReply()

    fun onSegmentStart(turn: Int, segment: Int) {
        dispatch(engine.segmentStart(turn, segment))
    }

    fun onAudio(segment: Int, pcm: ByteArray) {
        dispatch(engine.addAudio(segment, pcm))
    }

    fun onSegmentEnd(segment: Int) {
        dispatch(engine.segmentEnd(segment))
    }

    fun onPlaybackCancel(throughSegment: Int) {
        dispatch(engine.cancel(throughSegment))
    }

    fun onPlaybackResume() {
        dispatch(engine.resume())
    }

    /**
     * Lowers the playback volume at once for local speech detection, before the caller sends
     * `speech.started`, while writing and progress continue. Each call is answered by one
     * [onPlaybackResume].
     */
    fun duckForSpeech(): Boolean = engine.duckForSpeech()

    /**
     * Silences the reply that is playing, as headset Next does: the current audio stops at once,
     * its segments are reported finished, and any later segment of that turn is discarded without
     * playing. Returns true when there was a reply to silence.
     */
    fun silenceCurrentReply(): Boolean {
        val outcome = engine.silenceCurrentReply()
        dispatch(outcome.events)
        return outcome.silenced
    }

    /** Changes the playback speed for subsequent audio, keeping the voice pitch. */
    fun setSpeechSpeed(speed: Float) {
        dispatch(engine.setSpeechSpeed(speed))
    }

    /** Stops the sound and releases the output track. Idempotent. */
    fun release() {
        scope.cancel()
        engine.release()
    }

    private fun dispatch(events: List<ColloquyPlaybackEvent>) {
        events.forEach { event ->
            when (event) {
                is ColloquyPlaybackEvent.Progress ->
                    onProgress(event.segment, event.playedMilliseconds, event.finished)
                is ColloquyPlaybackEvent.Error -> onError(event.message)
            }
        }
    }

    private suspend fun dispatchFromWorker(events: List<ColloquyPlaybackEvent>) {
        events.forEach { event ->
            when (event) {
                is ColloquyPlaybackEvent.Progress ->
                    onProgress(event.segment, event.playedMilliseconds, event.finished)
                is ColloquyPlaybackEvent.Error ->
                    withContext(Dispatchers.Main) { onError(event.message) }
            }
        }
    }
}
