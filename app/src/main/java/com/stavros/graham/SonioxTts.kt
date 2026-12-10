package com.stavros.graham

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "SonioxTts"

private const val MODEL = "tts-rt-v2"
private const val LANGUAGE = "en"
private const val AUDIO_FORMAT = "pcm_s16le"
private const val SAMPLE_RATE = 24000

// One connection carries one stream, so its identifier never has to differ between turns.
private const val STREAM_ID = "reply"
private const val KEEP_ALIVE_MESSAGE = """{"keep_alive":true}"""

// Soniox refuses a text message longer than this many characters.
private const val MAXIMUM_TEXT_MESSAGE_CHARACTERS = 5000

// Soniox closes a connection that has sent nothing for 40 seconds. The chat server can take far
// longer than that to answer, so the connection is kept alive well inside that limit while it waits.
private const val KEEP_ALIVE_INTERVAL_MILLISECONDS = 25_000L

// First audio arrives about 0.2 seconds after the text is sent on a working stream. Ten seconds
// without any is far above a slow moment on the network and still short enough that a stalled
// stream does not leave the user waiting for long.
private const val AUDIO_TIMEOUT_MILLISECONDS = 10_000L
private const val AUDIO_TIMEOUT_MESSAGE = "Soniox sent no speech within ten seconds"

// How long the playback head may stay where it is before the wait for it is given up.
private const val PLAYBACK_PROGRESS_TIMEOUT_MILLISECONDS = 1_000L

// The wait Android's report of the last speech frame is extended by. Android knows the audio
// pipeline up to the point where it hands samples to the route, but not the buffering the
// Bluetooth stack and the headset add after it. A headset that buffers more than Android reports
// plus this margin loses the end of the last word, which is accepted.
private const val BLUETOOTH_DRAIN_MARGIN_MILLISECONDS = 200L

// The fixed Bluetooth drain wait this replaced. It is now the cap on the measured wait, and the
// wait used when the route cannot say when it presents audio.
private const val MAXIMUM_BLUETOOTH_DRAIN_MILLISECONDS = 1_000L

private const val NANOSECONDS_PER_MILLISECOND = 1_000_000L
private const val NANOSECONDS_PER_SECOND = 1_000_000_000L

// A message OkHttp refused was refused because the socket is already closing.
private const val REJECTED_MESSAGE = "Soniox stopped accepting the request"

// Thrown by [SonioxTts.speak] when the reply could not be spoken. The message is meant to be
// shown to the user.
class SonioxTtsException(message: String) : Exception(message)

/**
 * Speaks replies with Soniox real-time speech synthesis and plays the audio as it arrives.
 *
 * The owner opens the connection with [openConnection] while the chat server is still thinking,
 * so that the time to connect is not added to the first audio of the reply, speaks the reply with
 * [speak], and ends the connection with [closeConnection] once the turn is over. There is one
 * connection per turn and no retry: a failure ends the turn through the exception [speak]
 * throws.
 *
 * Every reply is received by a recording of its own, which is the only reader of its connection
 * and keeps every chunk it reads, while the playback plays the chunks the recording forwards to
 * it. That is what lets an interrupted reply keep downloading after [stopPlayback] has stopped
 * the sound: the recording outlives the [speak] that started it, hence a scope of this class for
 * the recordings. The file of a reply is always written by its recording and reaches the owner
 * through [onReplyAudioReady], never as the return value of [speak], so the audio received is
 * kept whatever ended the stream, the end of the turn included.
 *
 * Every connection of a turn is opened and closed on the main thread, which is the thread the
 * owner's effects run on, and the same goes for [stopPlayback], [abortRecordings] and the list
 * of recordings.
 * Only the recordings and the playback of [speak] run elsewhere, and each keeps the connection it
 * was given instead of looking one up, so a connection cannot be opened behind the back of a
 * [closeConnection] that just ran. The connection of a reply passes to its recording as soon as
 * the reply is created, and the recording is what closes it.
 *
 * @param onReplyRecordingStarted called on the main thread with the id of a reply as its
 * recording starts, before any audio of it can have arrived
 * @param onReplyAudioReady called on the main thread with the id of a reply and the file holding
 * its audio, once its stream has ended and the audio received has been written. The file is null
 * when the stream carried no audio at all, which is how the owner learns that a reply it was
 * waiting on has nothing to replay.
 */
class SonioxTts(
    context: Context,
    private val onReplyRecordingStarted: (messageId: Int) -> Unit,
    private val onReplyAudioReady: (messageId: Int, audioFilePath: String?) -> Unit,
) {
    private val settings = Settings(context)
    private val ttsLogDirectory = File(context.cacheDir, "audio_logs/tts")
    private val mainHandler = Handler(Looper.getMainLooper())

    // The recordings outlive the speak() that started them when their reply is interrupted, so they
    // run on this scope instead of the caller's coroutine. It is a supervisor scope, because one
    // recording that ends badly must not cancel another.
    private val recordingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // The reply being spoken, or null when none is. Only its playback belongs to the turn; the
    // recording goes on without it once the reply is interrupted.
    private var replyInProgress: ReplyRecording? = null

    // Every reply whose audio is still arriving, the one being spoken included, so that
    // abortRecordings() can end them all and keep what arrived. Only used on the main thread.
    private val recordings = mutableListOf<ReplyRecording>()

    // The connection of the turn in progress, or null when there is none because none was
    // requested or [connectionFailure] says why it could not be opened. Both are only used on
    // the main thread.
    private var connection: Connection? = null
    private var connectionFailure: String? = null

    /**
     * Opens the connection for the turn in progress, replacing any connection that was still
     * open. A connection that cannot be opened is not reported here: it is thrown by the next
     * [speak], because a missing connection only matters once there is a reply to speak.
     */
    fun openConnection() {
        connect()
    }

    // Ends the connection of the turn in progress, if one is open. Nothing is billed for a
    // connection that is only open, but it counts against Soniox's connection limit for as long
    // as it stays open, so it is not left open between turns. Only a connection no reply has
    // taken yet is ever here: a reply's connection belongs to its recording.
    fun closeConnection() {
        connection?.close()
        connection = null
        connectionFailure = null
    }

    /**
     * Speaks one reply and plays it, returning only after the audio has been played or the reply
     * has been interrupted. Has to be called on the main thread, like everything else that handles
     * the connection. The reply's file is not returned: it is attached through
     * [onReplyAudioReady] whenever the recording finishes, which can be long after this returns.
     *
     * @param text the reply with its Markdown removed
     * @param messageId the message the reply is shown as, carried to [onReplyAudioReady] so that
     * the file is attached to that message rather than to whatever is newest
     * @throws SonioxTtsException when the reply could not be spoken; the audio received until then
     * is still written and attached
     */
    suspend fun speak(text: String, messageId: Int) {
        // A reply can consist of nothing but Markdown, which leaves nothing to speak once it is
        // removed, and a stream has to be started with text.
        if (text.isBlank()) return

        // The screen opens the connection when the transcript is sent, so that connecting is over
        // by the time the reply arrives. The reply can arrive within the same frame as the
        // transcript was sent, though, in which case the screen never saw the Sending state and
        // the connection is opened here instead.
        val connection = connection ?: connect()
            ?: throw SonioxTtsException(connectionFailure ?: "The Soniox TTS connection is not open")

        // The settings are read for every reply, so that changes made while the app runs take
        // effect from the next one. They are read before the reply is marked as recording, so
        // that nothing between that mark and the start of the recording can fail and leave it set.
        val voice = settings.sonioxVoice
        val speed = settings.ttsSpeed

        val recording = ReplyRecording(messageId, connection)
        // The connection belongs to the recording from here on, so that the closeConnection() and
        // connect() of this turn and the next can only ever close a connection nobody is using.
        // The turn's own field would otherwise let a Stop, whose effect is cancelled before the
        // Idle branch runs, cut a reply that is still arriving.
        this.connection = null
        replyInProgress = recording
        // Registered on the main thread before the recording can end, and before the playback
        // starts, so that an interrupt or a stop that arrives at once finds it.
        recordings += recording
        // Reported before the recording starts, so that the end of a very short stream is never
        // announced before the start of it.
        onReplyRecordingStarted(messageId)
        recording.start(text, voice, speed)
        try {
            withContext(Dispatchers.IO) {
                // The playback runs as a coroutine of its own so that [stopPlayback] can cancel
                // it where it waits for the next chunk, which is the one wait a flag alone would
                // not end. The recording is untouched by that and keeps receiving the stream.
                val playback = launch(start = CoroutineStart.LAZY) { playAudio(recording) }
                recording.playback = playback
                playback.start()
                playback.join()
            }
        } finally {
            // Only this reply's own entry is cleared, since the turn may already have moved on to
            // another reply.
            if (replyInProgress === recording) replyInProgress = null
        }
    }

    /**
     * Ends the sound of the reply being spoken, and only its sound.
     *
     * Its recording keeps receiving the rest of the stream, so the whole reply is still attached
     * to it when the stream ends. Nothing happens when no reply is being spoken, such as when an
     * interrupt arrives after the playback already ended.
     */
    fun stopPlayback() {
        // The reply in progress is reached through its own reference, because its recording can
        // already have finished and left the list while its audio is still playing.
        replyInProgress?.cancelPlayback()
    }

    /**
     * Ends every reply still being received, the one being spoken included.
     *
     * Each recording writes the audio that arrived, attaches it to its reply and closes its
     * connection, so nothing received is lost. Only the screen going away does this: Stop and an
     * ending with an error leave the recordings running, because the reply they cut short still
     * has to be attached in full.
     */
    fun abortRecordings() {
        for (recording in recordings.toList()) recording.abort()
    }

    // Opens a new connection, or records why that was not possible. Returns null in the latter
    // case.
    private fun connect(): Connection? {
        connection?.close()
        connectionFailure = null

        val credentials = settings.readSonioxCredentials { connectionFailure = it }
        if (credentials == null) {
            Log.w(TAG, "The Soniox TTS connection was not opened: $connectionFailure")
            return null
        }
        return Connection(credentials).also { connection = it }
    }

    private fun writeTtsLog(messageId: Int, chunks: List<ShortArray>): String {
        val samples = ShortArray(chunks.sumOf { it.size })
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(samples, offset)
            offset += chunk.size
        }

        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmssSSS"))
        // The message id keeps two replies of the same run apart even when their files are named in
        // the same millisecond; the timestamp separates the runs, which start their ids again.
        val file = File(ttsLogDirectory, "tts_${messageId}_$timestamp.wav")
        WavWriter.write(file, samples, SAMPLE_RATE)
        Log.d(TAG, "TTS audio written to ${file.absolutePath}")
        return file.absolutePath
    }

    // Plays the chunks the recording forwards, as they arrive. Returns when the stream has ended
    // or the playback has been cancelled by an interrupt or a stop, and throws when the stream
    // failed, which the recording reports through the channel.
    private suspend fun playAudio(recording: ReplyRecording) {
        // An interrupt or a stop that arrived before this job was assigned has no job to cancel
        // yet, so its flag is checked here.
        if (recording.isPlaybackCancelled) return
        // One buffer of the track, in bytes. Its size is how much silence is written after the
        // last chunk of speech, see below.
        val bufferSize = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val track = buildAudioTrack(bufferSize)
        var playedSampleCount = 0
        try {
            // The track is started before the first chunk arrives. Starting a track takes tens of
            // milliseconds on some devices, which would otherwise be added to the time until the
            // first audio is heard.
            track.play()

            while (true) {
                val chunk = recording.nextPlaybackChunk() ?: break
                playedSampleCount += chunk.size

                var offset = 0
                while (offset < chunk.size) {
                    currentCoroutineContext().ensureActive()
                    // A write that copied nothing returns zero and a failed one a negative code.
                    // Ending on either is better than asking again for ever.
                    val written = track.write(chunk, offset, chunk.size - offset)
                    check(written > 0) { "The audio track refused the speech (code $written)" }
                    offset += written
                }
            }

            // In the streaming mode the track only starts playing once it holds a buffer's worth
            // of audio, and it starts again after it ran dry only once it holds that much again.
            // The last of the speech is written after that and would otherwise sit in the track
            // unplayed: the whole of a reply shorter than a buffer, or a short tail after a
            // moment in which the network did not keep up. The silence that follows pushes it
            // out.
            val silence = ShortArray(bufferSize / 2)
            track.write(silence, 0, silence.size)

            // The audio track takes the audio faster than it plays it. Waiting until the playback
            // head has reached the end keeps the track alive until the last sample has been heard.
            // The wait is given up when the head has not moved for a second, because the track
            // does not always report the end: in the streaming mode a short rest of audio that
            // follows a moment where the track ran dry may never be played, and the head then
            // stops short of the last sample for good.
            var previousPosition = track.playbackHeadPosition
            var lastProgressTime = SystemClock.elapsedRealtime()
            while (previousPosition < playedSampleCount) {
                currentCoroutineContext().ensureActive()
                delay(10)

                val position = track.playbackHeadPosition
                if (position != previousPosition) {
                    previousPosition = position
                    lastProgressTime = SystemClock.elapsedRealtime()
                } else if (SystemClock.elapsedRealtime() - lastProgressTime >= PLAYBACK_PROGRESS_TIMEOUT_MILLISECONDS) {
                    break
                }
            }
            // The loop leaves at the end of the speech or at the stall timeout, and the second
            // case leaves the observed position short of the last speech frame.
            val headPassedLastSpeechFrame = previousPosition >= playedSampleCount

            // Bluetooth stacks (A2DP and LE Audio) buffer audio beyond what the audio track has
            // consumed, and stopping the track before those buffers drain cuts off about the
            // last second. The wait is only added when the track is routed to a Bluetooth device,
            // because speaker and wired output play the last sample as soon as the track has it.
            val bluetoothOutputTypes = setOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
            )
            val routedDevice = track.routedDevice
            if (routedDevice != null && routedDevice.type in bluetoothOutputTypes) {
                // If the head wait gave up at its stall timeout, the head is short of the last
                // speech frame. getTimestamp can then still report the position and time from
                // before it stopped, and extrapolating from a timestamp that old gives no wait at
                // all, which would release the track with speech still pending. That case keeps
                // the fixed second of the fallback.
                val drainWaitMilliseconds = bluetoothDrainWaitMilliseconds(
                    track = track,
                    speechFrameCount = playedSampleCount,
                    headPassedLastSpeechFrame = headPassedLastSpeechFrame,
                )
                // The deadline is on the monotonic clock and each step waits the time that is
                // really left, so the scheduler overshoot of one delay does not add up over the
                // many steps of a long wait. The steps still check for cancellation, like the head
                // wait above.
                val drainDeadlineNanoseconds =
                    System.nanoTime() + drainWaitMilliseconds * NANOSECONDS_PER_MILLISECOND
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val remainingNanoseconds = drainDeadlineNanoseconds - System.nanoTime()
                    if (remainingNanoseconds <= 0) break
                    val stepMilliseconds = minOf(
                        (remainingNanoseconds + NANOSECONDS_PER_MILLISECOND - 1) / NANOSECONDS_PER_MILLISECOND,
                        10L,
                    )
                    delay(stepMilliseconds)
                }
            }
        } finally {
            try {
                track.stop()
            } catch (_: IllegalStateException) {
                // The track was already stopped.
            } finally {
                // Releasing is what ends the sound at once. Without it, audio already handed to
                // the track keeps playing when the playback was cut short by a stop or by an
                // interrupt.
                track.release()
            }
        }
        Log.d(TAG, "Playback complete")
    }

    // How long to wait after the head wait so the Bluetooth pipeline presents the last speech
    // frame. The timestamp reports one position and the monotonic time at which it is presented
    // (or committed to be presented), and moving from that position to the end of the speech at
    // the sample rate gives the time the last frame is presented, to which the margin is added.
    // The fixed second this replaced is used when the route cannot report a timestamp and when the
    // head wait gave up stalled: a stalled head can leave the timestamp at an old position and
    // time, and extrapolating from that would wait no time at all. The query is made once at the
    // end, as the documentation asks: polling it while writing would be expensive, and the
    // short-term differences between reports are not meaningful.
    private fun bluetoothDrainWaitMilliseconds(
        track: AudioTrack,
        speechFrameCount: Int,
        headPassedLastSpeechFrame: Boolean,
    ): Long {
        if (!headPassedLastSpeechFrame) {
            Log.d(TAG, "Bluetooth drain wait: ${MAXIMUM_BLUETOOTH_DRAIN_MILLISECONDS}ms (head stalled)")
            return MAXIMUM_BLUETOOTH_DRAIN_MILLISECONDS
        }
        val timestamp = AudioTimestamp()
        if (!track.getTimestamp(timestamp)) {
            Log.d(TAG, "Bluetooth drain wait: ${MAXIMUM_BLUETOOTH_DRAIN_MILLISECONDS}ms (no timestamp)")
            return MAXIMUM_BLUETOOTH_DRAIN_MILLISECONDS
        }
        // AudioTimestamp.nanoTime is on the monotonic clock, which is System.nanoTime(), not the
        // elapsedRealtime clock the playback head wait above is measured against.
        val lastSpeechFramePresentationNanoseconds =
            timestamp.nanoTime +
                (speechFrameCount - timestamp.framePosition) * NANOSECONDS_PER_SECOND / SAMPLE_RATE
        val waitNanoseconds =
            lastSpeechFramePresentationNanoseconds +
                BLUETOOTH_DRAIN_MARGIN_MILLISECONDS * NANOSECONDS_PER_MILLISECOND -
                System.nanoTime()
        val waitMilliseconds = (waitNanoseconds / NANOSECONDS_PER_MILLISECOND)
            .coerceIn(0L, MAXIMUM_BLUETOOTH_DRAIN_MILLISECONDS)
        Log.d(TAG, "Bluetooth drain wait: ${waitMilliseconds}ms (timestamp)")
        return waitMilliseconds
    }

    private fun buildAudioTrack(bufferSize: Int): AudioTrack {
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    /**
     * Receives the one stream of one reply, from its first chunk to its last, and writes all of it
     * to a file.
     *
     * The recording and the playback are separate coroutines: the recording is the only reader of
     * the connection, so a chunk is part of the file as soon as it arrives, whether the playback
     * has played it, is a long way behind, or has been cancelled by an interrupt. The playback
     * reads the chunks the recording forwards to it.
     */
    private inner class ReplyRecording(
        private val messageId: Int,
        val connection: Connection,
    ) {
        // Everything received, which is what the file holds. Only the recording coroutine touches
        // it.
        private val chunks = mutableListOf<ShortArray>()

        // The chunks the playback has not read yet. The recording is the only sender, and closing
        // it is how the playback learns that the stream has ended.
        private val playbackChunks = Channel<ShortArray>(Channel.UNLIMITED)

        // The playback coroutine, so that a stop or an abort can end its wait for audio at once.
        // Assigned on the playback's thread and read on the main thread.
        @Volatile var playback: Job? = null

        // Set when the playback has to end: by an interrupt, or by the turn ending. It is checked
        // before the playback starts, because an interrupt can arrive between the reply being
        // registered and its playback job being assigned, and then there is no job to cancel.
        // Written on the main thread, read by the playback.
        @Volatile var isPlaybackCancelled = false

        // Set when the turn ends the recording from its side, which is not a failure of the
        // stream. Written on the main thread, read by the recording.
        @Volatile private var isAborted = false

        fun start(text: String, voice: String, speed: Float) {
            recordingScope.launch { record(text, voice, speed) }
        }

        fun cancelPlayback() {
            isPlaybackCancelled = true
            playback?.cancel()
        }

        fun abort() {
            isAborted = true
            // The sound stops now, rather than when the recording notices the closed connection.
            cancelPlayback()
            connection.abort()
        }

        // Where the playback waits for audio. The failure of a stream is thrown at it from here,
        // which is how it still reaches speak(), as the exception of the channel it was closed
        // with.
        suspend fun nextPlaybackChunk(): ShortArray? {
            val result = playbackChunks.receiveCatching()
            result.exceptionOrNull()?.let { throw it }
            return result.getOrNull()
        }

        private suspend fun record(text: String, voice: String, speed: Float) {
            var failure: SonioxTtsException? = null
            try {
                // The stream is started here, because the recording is the only reader of the
                // connection from its first message on.
                connection.startStream(text, voice, speed)
                while (true) {
                    val chunk = connection.receiveAudioChunk() ?: break
                    chunks += chunk
                    playbackChunks.trySend(chunk)
                }
            } catch (exception: SonioxTtsException) {
                // A stall, a Soniox error or a dropped connection. The playback is told through
                // its channel, so that speak() reports it exactly as it always has.
                failure = exception
            } finally {
                // A stream that ended on its own is not an error, and neither is one the turn ended
                // itself, so the playback is not given a failure for those two.
                if (failure == null || isAborted) playbackChunks.close() else playbackChunks.close(failure)
                // The stream is over, so the connection is not left open: once the reply was
                // interrupted it is no longer the turn's connection, so nothing else would end it,
                // and Soniox limits how many a key may hold at once.
                connection.close()
                finish()
            }
        }

        private fun finish() {
            var audioFilePath: String? = null
            try {
                // A reply whose stream carried no audio at all keeps no file and gets no replay
                // button; anything else is worth replaying, however the stream ended.
                if (chunks.isNotEmpty()) audioFilePath = writeTtsLog(messageId, chunks)
            } catch (exception: Exception) {
                // The file only feeds a replay button, so a write that fails is logged and the
                // reply is left without audio. Letting it out would end the recording scope, and
                // with it the app.
                Log.e(TAG, "Writing the audio of reply $messageId failed", exception)
            } finally {
                val path = audioFilePath
                mainHandler.post {
                    recordings -= this
                    // Reported with a null file when nothing arrived, so that a reply waiting on it
                    // stops waiting and shows no replay button.
                    onReplyAudioReady(messageId, path)
                }
            }
        }
    }

    /**
     * One connection to Soniox, open for the duration of one turn or, once a reply has taken it,
     * for as long as that reply's recording needs it, and carrying the one stream of that turn.
     *
     * A connection keeps its own audio channel and its own record of failure. Everything a late
     * callback reports about a connection that was already closed stays on that connection, so
     * it can never be mistaken for the state of the connection of a later turn.
     */
    private class Connection(credentials: SonioxCredentials) : WebSocketListener() {
        // The scope of the keepalive coroutine. It is created before the socket, because a
        // callback that ends the connection cancels it, and OkHttp may call a callback before the
        // constructor has finished.
        private val scope = CoroutineScope(Dispatchers.Default)

        // The listener callbacks use the socket OkHttp hands them instead of this field, because
        // OkHttp may call them on another thread before the constructor has assigned it.
        private val webSocket: WebSocket

        // OkHttp delivers the audio on its own thread while the recording reads it on another, so
        // the audio travels through a channel instead of a buffer that both sides would have to
        // lock.
        private val audioChunks = Channel<ShortArray>(Channel.UNLIMITED)

        // Set when the connection has failed or was closed, so that whatever ends it first is the
        // only one to act.
        private val isEnded = AtomicBoolean(false)

        // Why the connection ended before the reply was spoken, or null while it has not.
        @Volatile private var failureMessage: String? = null

        // When the last audio message arrived, measured from the start of the stream until the
        // first one does. Written by OkHttp's thread and read by the recording.
        @Volatile private var lastAudioArrivalTime = 0L

        init {
            // The key travels in the handshake. The start message of a stream also has a field
            // for it, but Soniox marks that field as deprecated.
            val request = Request.Builder()
                .url("wss://${sonioxHost(credentials.region, "tts-rt")}/tts-websocket")
                .header("Authorization", "Bearer ${credentials.apiKey}")
                .build()
            webSocket = httpClient.newWebSocket(request, this)

            // The delay comes first, so that the loop never runs before the constructor has
            // assigned the socket it sends on.
            scope.launch {
                while (true) {
                    delay(KEEP_ALIVE_INTERVAL_MILLISECONDS)
                    webSocket.send(KEEP_ALIVE_MESSAGE)
                }
            }
        }

        // Sends the whole reply as the stream of this connection. Everything is sent at once:
        // Soniox starts speaking from the first piece and streams the audio back faster than it
        // plays, so nothing is gained by holding the rest of the text back.
        //
        // @throws SonioxTtsException when the connection has already failed
        fun startStream(text: String, voice: String, speed: Float) {
            val failure = failureMessage
            if (failure != null) throw SonioxTtsException(failure)

            // The watch for a stalled stream starts here, with the sending of the text, so that
            // a stream that never answers is noticed.
            lastAudioArrivalTime = SystemClock.elapsedRealtime()

            // The speed is rounded to two decimals, because the value of the setting is a float
            // that is not exact, such as 1.3000002 for the speed 1.3 that the user chose.
            val configuration = JSONObject()
                .put("model", MODEL)
                .put("language", LANGUAGE)
                .put("voice", voice)
                .put("audio_format", AUDIO_FORMAT)
                .put("sample_rate", SAMPLE_RATE)
                .put("speed", Math.round(speed * 100).toDouble() / 100.0)
                .put("stream_id", STREAM_ID)
            if (!webSocket.send(configuration.toString())) fail(webSocket, REJECTED_MESSAGE)

            val pieces = splitText(text)
            for ((index, piece) in pieces.withIndex()) {
                val message = JSONObject()
                    .put("text", piece)
                    .put("text_end", index == pieces.lastIndex)
                    .put("stream_id", STREAM_ID)
                if (!webSocket.send(message.toString())) fail(webSocket, REJECTED_MESSAGE)
            }
        }

        /**
         * Returns the next audio chunk of the stream, or null once the stream has ended, and is
         * only called by the recording of the reply, between the start and the end of its stream.
         * No stream is watched while the connection only waits for the chat server.
         *
         * The stall watch is on the arrival of audio and not on the reading of it: audio that is
         * queued is handed over at once however long ago it arrived, so a reader that keeps up
         * would not otherwise notice that the stream had stopped answering.
         *
         * @throws SonioxTtsException when the connection failed, or no audio has arrived for
         * [AUDIO_TIMEOUT_MILLISECONDS]
         */
        @OptIn(DelicateCoroutinesApi::class)
        suspend fun receiveAudioChunk(): ShortArray? {
            val remainingMilliseconds = AUDIO_TIMEOUT_MILLISECONDS - (SystemClock.elapsedRealtime() - lastAudioArrivalTime)
            val result = when {
                // Once the stream has ended, the audio that is still queued is played without the
                // stall check: there is nothing left to arrive. A closed channel hands over what
                // it still holds at once and then reports that it is closed.
                audioChunks.isClosedForReceive -> audioChunks.receiveCatching()

                remainingMilliseconds <= 0 -> null

                else -> withTimeoutOrNull(remainingMilliseconds) { audioChunks.receiveCatching() }
            }
            if (result == null) {
                fail(webSocket, AUDIO_TIMEOUT_MESSAGE)
                throw SonioxTtsException(AUDIO_TIMEOUT_MESSAGE)
            }
            // A channel closed by a failure throws the failure at whoever receives from it.
            result.exceptionOrNull()?.let { throw it }
            return result.getOrNull()
        }

        // Drops the connection at once, for when the screen goes away: while a reply is being
        // spoken, or while the recording of a reply that was interrupted is still running. The
        // waiter, the recording, is woken by it, since receiving from a closed channel throws the
        // exception it was closed with.
        fun abort() {
            if (!isEnded.compareAndSet(false, true)) return
            audioChunks.close(SonioxTtsException("The speech was stopped"))
            scope.cancel()
            webSocket.cancel()
        }

        // Ends the connection from this side once the turn is over, or once the recording that
        // outlived its turn has received the rest of the stream. The close is graceful, meaning
        // that what is still queued for the socket, such as the cancellation of a stream, is
        // written before the connection is dropped.
        fun close() {
            if (!isEnded.compareAndSet(false, true)) return
            // A playback still waiting for audio ends on this, since receiving from a closed
            // channel throws the exception it was closed with.
            audioChunks.close(SonioxTtsException("The Soniox Tts connection was closed"))
            scope.cancel()
            webSocket.close(1000, null)
        }

        // Ends the connection and makes [message] the reason it failed.
        private fun fail(webSocket: WebSocket, message: String) {
            if (!isEnded.compareAndSet(false, true)) return
            failureMessage = message
            Log.w(TAG, "Soniox TTS connection failed: $message")

            // Closing with the failure hands it to the playback waiting for audio, because
            // receiving from a closed channel throws the exception it was closed with.
            audioChunks.close(SonioxTtsException(message))
            scope.cancel()
            // The socket is dropped without the graceful close frames. The server is asked for
            // nothing more, and a graceful close would wait for its answer to a connection that
            // has already failed.
            webSocket.cancel()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val response = JSONObject(text)
            when {
                // Soniox ends a stream whose audio reached its limit of two minutes with this error,
                // after the audio it generated until then. The audio that arrived is kept and the
                // reply counts as spoken: the user chose to accept the truncation of such long
                // replies for now, instead of splitting them over several streams.
                response.has("error_code") && response.optString("error_type") == "max_audio_duration_reached" -> {
                    Log.w(TAG, "Soniox stopped the stream at its limit of two minutes of speech; the rest of the reply is not spoken")
                }

                response.has("error_code") -> {
                    val code = response.getInt("error_code")
                    val message = response.getString("error_message")
                    fail(webSocket, "Soniox error $code: $message")
                }

                // The stream ends with a message that has no audio of its own, so the channel is
                // closed for it and the playback runs out of chunks.
                response.optBoolean("terminated") -> audioChunks.close()

                response.has("audio") -> {
                    val audio = Base64.decode(response.getString("audio"), Base64.DEFAULT)
                    // The format declared in the configuration message is 16-bit samples, so every
                    // pair of bytes of the audio is one sample.
                    val samples = ShortArray(audio.size / 2)
                    ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
                    audioChunks.trySend(samples)
                    lastAudioArrivalTime = SystemClock.elapsedRealtime()
                }
            }
        }

        // Called when the server closes the connection without being ended from this side, which
        // Soniox does after an error and when it drops an idle connection.
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            fail(webSocket, "Soniox closed the connection (code $code${if (reason.isEmpty()) "" else ": $reason"})")
        }

        override fun onFailure(webSocket: WebSocket, exception: Throwable, response: Response?) {
            fail(webSocket, exception.message ?: "Soniox TTS connection failed")
        }

        companion object {
            // One client with OkHttp's defaults for every connection. The read timeout only covers
            // the handshake: OkHttp clears the socket's read timeout once the upgrade has
            // succeeded, so an open connection is never cut off while the chat server is still
            // thinking.
            private val httpClient = OkHttpClient()
        }
    }
}

// Splits the text into pieces Soniox accepts, breaking a long text at whitespace so that no word
// is divided between two messages. A piece without any whitespace is cut at the limit.
private fun splitText(text: String): List<String> {
    val pieces = mutableListOf<String>()
    var pieceStart = 0
    while (text.length - pieceStart > MAXIMUM_TEXT_MESSAGE_CHARACTERS) {
        val limit = pieceStart + MAXIMUM_TEXT_MESSAGE_CHARACTERS
        val lastWhitespace = (limit - 1 downTo pieceStart).firstOrNull { text[it].isWhitespace() }
        val pieceEnd = lastWhitespace?.plus(1) ?: limit
        pieces += text.substring(pieceStart, pieceEnd)
        pieceStart = pieceEnd
    }
    // Nothing is left when the text ended exactly at the end of the last piece that was cut.
    if (pieceStart < text.length) pieces += text.substring(pieceStart)
    return pieces
}
