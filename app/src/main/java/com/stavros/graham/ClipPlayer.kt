package com.stavros.graham

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// The clip is produced while it is played, so the connection can be quiet between Soniox's chunks;
// this is the longest silence a read may see before the clip is taken for dead. It is a read
// timeout rather than a call timeout, because a clip of speech takes as long to arrive as it takes
// to speak, and the progress check below is what bounds the playback.
private const val REQUEST_TIMEOUT_SECONDS = 30L

// The HEAD that checks a clip is one small exchange with no body to wait for, so it can afford the
// whole-call budget that the streaming client cannot have.
private const val CHECK_TIMEOUT_SECONDS = 30L

// A clip that is playing but whose position does not move is a stream that has stalled, whether the
// daemon stopped producing or the player never rendered. It is the start deadline's length again,
// measured in progress instead of in time.
private const val PLAYBACK_STALL_TIMEOUT_MILLIS = 20_000L
private const val PLAYBACK_PROGRESS_INTERVAL_MILLIS = 1_000L

// The clips are low-bitrate speech, so this little audio is enough to start one. Waiting for the
// larger default would only add silence before the first word, and a rebuffer after it is
// acceptable for speech.
private const val BUFFER_FOR_PLAYBACK_MILLIS = 500

// The daemon answers 404 for a clip whose synthesis failed and whose entry it removed; anything
// else that is not a success is an ordinary HTTP failure.
private const val CLIP_GONE_STATUS = 404

private val CLIP_ATTRIBUTES = AudioAttributes.Builder()
    .setUsage(C.USAGE_MEDIA)
    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
    .build()

// The default policy retries a failed read after a delay, and for a stream of unknown length and
// duration a retry starts the load over at byte 0 (ProgressiveMediaPeriod.configureRetry), so a
// clip whose stream broke would be heard from its first word again instead of failing, and an
// intermittent failure could keep re-reading it. A clip is never retried: the daemon's clip id
// stops resolving when its synthesis fails, so a new clip has to be asked for by the caller.
@OptIn(UnstableApi::class)
private object NoRetryLoadErrorPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(
        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo,
    ): Long = C.TIME_UNSET

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = 0
}

/**
 * The call that the data source is reading, so that a stopped clip can cancel it.
 *
 * OkHttp gives up a body read only when its call is cancelled: interrupting the thread that is
 * blocked in the read does nothing, and [OkHttpDataSource] closes the response without cancelling
 * the call. Without this, a clip that Next or the start deadline stopped would keep its request
 * open until the read timeout, and the daemon would keep producing it.
 */
private class CancellingCallFactory(private val client: OkHttpClient) : Call.Factory {
    @Volatile
    private var call: Call? = null

    override fun newCall(request: Request): Call =
        client.newCall(request).also { call = it }

    fun cancel() {
        call?.cancel()
    }
}

/**
 * Plays the speech clips of the Symphony API.
 *
 * The daemon sends a clip as `audio/mpeg` with no `Content-Length` and no `Range` support, while
 * Soniox is still producing it, so the body ends when the connection closes. ExoPlayer plays that
 * as a progressive stream of unknown length: the MP3 extractor reports the clip as unseekable and
 * without a duration rather than seeking or reading to the end to compute one, so there is nothing
 * to download first and no fallback for a stream the player refuses.
 *
 * ExoPlayer must be created, driven and released on the thread that owns its looper, so the player
 * lives on the main thread. The clip is read on the data source's own threads, inside OkHttp.
 *
 * [OkHttpDataSource] sends the clip request over OkHttp so that the bearer token travels in the
 * Authorization header alone, never in a URL, and redirects are not followed, so a 3xx from the
 * daemon cannot carry the token to another host. Nothing here logs a request, a header or a
 * response.
 *
 * @param baseUrl the daemon's base URL, as entered in Settings, with or without a trailing slash.
 * The clips live under `/api/v1` and the speech call answers their absolute path, so the two join
 * without the player knowing the API prefix.
 * @param apiToken the value of `webui.api_token` on the daemon.
 */
@OptIn(UnstableApi::class)
class ClipPlayer(
    private val context: Context,
    baseUrl: String,
    apiToken: String,
) {
    // Redirects are not followed, so the token cannot be carried to another host by a 3xx from the
    // daemon; the daemon answers every clip itself. Connection retries are off because a clip is
    // never retried.
    private val httpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    // The builder copies the dispatcher and the connection pool, so shutting the client above down
    // covers this one too.
    private val checkClient = httpClient.newBuilder()
        .callTimeout(CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())

    private val authorization = "Bearer $apiToken"
    private val requestHeaders = mapOf("Authorization" to authorization)
    private val base = baseUrl.trimEnd('/')

    fun shutdown() {
        httpClient.dispatcher.executorService.shutdown()
        // Evicting the pool closes the sockets that are still live, and closing a TLS socket writes
        // a close_notify, which StrictMode forbids on the main thread. The callers stop from there,
        // so the eviction gets a thread of its own.
        Thread { httpClient.connectionPool.evictAll() }.start()
    }

    /**
     * Plays the clip at [clipPath], the relative `url` of a speech call, and returns when it has
     * played to its end.
     *
     * [onPrepared] is called once the player has enough of the clip buffered to start and has been
     * told to play it, which is where the caller's deadline for the clip's start ends. How the
     * playback goes from there is judged by its progress: a position that does not move for
     * [PLAYBACK_STALL_TIMEOUT_MILLIS] fails the clip.
     *
     * A clip that cannot be played at all, and a clip whose stream breaks off, are failures too;
     * there is no retry, because the daemon's clip id stops resolving when its producer fails and a
     * new clip has to be asked for by the caller. Cancellation cancels the request and releases the
     * player, which stops the sound.
     */
    suspend fun play(clipPath: String, onPrepared: () -> Unit) {
        withContext(Dispatchers.Main.immediate) {
            val callFactory = CancellingCallFactory(httpClient)
            val player = createPlayer(callFactory)
            try {
                player.setMediaItem(MediaItem.fromUri(clipUrl(clipPath)))
                awaitPlayback(player, onPrepared)
            } finally {
                // Releasing the player interrupts its loader, which does nothing to a thread
                // blocked in a socket read, so the request is cancelled before the release.
                callFactory.cancel()
                player.release()
            }
        }
    }

    /**
     * True while the daemon still holds the clip at [clipPath].
     *
     * A clip's synthesis can fail after part of its audio has been sent, and the daemon then ends
     * the body and removes the entry, so the player hears the stream end as if it had finished. The
     * address of a removed clip answers 404, so a clip that still answers is complete.
     */
    suspend fun isComplete(clipPath: String): Boolean =
        checkClient.newCall(
            Request.Builder()
                .url(clipUrl(clipPath).toHttpUrl())
                .header("Authorization", authorization)
                .head()
                .build(),
        ).awaitBody { response ->
            when {
                response.isSuccessful -> true
                response.code == CLIP_GONE_STATUS -> false
                // A HEAD carries no body, so the status is all there is to report.
                else -> throw IOException(symphonyErrorMessage(response.code, ""))
            }
        }

    private fun createPlayer(callFactory: Call.Factory): ExoPlayer {
        // The MP3 extractor needs no flags: the clip's length is unknown, so it reports the stream
        // as unseekable and without a duration instead of seeking or reading to the end for one.
        val dataSourceFactory = OkHttpDataSource.Factory(callFactory)
            .setDefaultRequestProperties(requestHeaders)
        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(
                ProgressiveMediaSource.Factory(dataSourceFactory)
                    .setLoadErrorHandlingPolicy(NoRetryLoadErrorPolicy),
            )
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMsForStreaming(
                        DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                        DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                        BUFFER_FOR_PLAYBACK_MILLIS,
                        BUFFER_FOR_PLAYBACK_MILLIS,
                    )
                    .build(),
            )
            // The app takes the transient audio focus itself, so the player must not take it too.
            .setAudioAttributes(CLIP_ATTRIBUTES, /* handleAudioFocus= */ false)
            .build()
    }

    /**
     * Plays the clip and returns when it has played to its end, calling [onPrepared] once the
     * player has the buffer to start and has been told to play.
     *
     * One listener stays attached from the preparation to the end, so an error or a completion that
     * the player reports between the start and the end cannot fall between two handlers.
     */
    private suspend fun awaitPlayback(player: ExoPlayer, onPrepared: () -> Unit): Unit =
        suspendCancellableCoroutine { continuation ->
            var started = false
            var lastPosition = 0L
            var lastProgressAt = 0L

            // The playback is watched rather than only its end: a stream the daemon stopped
            // producing, or a player that started without rendering, never reaches a completion or
            // an error of its own. Nothing is watched before the start, whose deadline belongs to
            // the caller.
            val progressCheck = object : Runnable {
                override fun run() {
                    if (!continuation.isActive) return
                    if (started) {
                        val position = player.currentPosition
                        val now = SystemClock.elapsedRealtime()
                        if (position != lastPosition) {
                            lastPosition = position
                            lastProgressAt = now
                        } else if (now - lastProgressAt >= PLAYBACK_STALL_TIMEOUT_MILLIS) {
                            continuation.resumeWithException(
                                IOException("Clip playback stalled at ${position}ms"),
                            )
                            return
                        }
                    }
                    mainHandler.postDelayed(this, PLAYBACK_PROGRESS_INTERVAL_MILLIS)
                }
            }

            fun stopWatching() {
                mainHandler.removeCallbacks(progressCheck)
            }

            val listener = object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (!continuation.isActive) return
                    when (playbackState) {
                        Player.STATE_READY -> {
                            if (started || !player.playWhenReady) return
                            started = true
                            lastPosition = player.currentPosition
                            lastProgressAt = SystemClock.elapsedRealtime()
                            mainHandler.postDelayed(
                                progressCheck,
                                PLAYBACK_PROGRESS_INTERVAL_MILLIS,
                            )
                            onPrepared()
                        }

                        Player.STATE_ENDED -> {
                            stopWatching()
                            resumeAfterEvent(continuation)
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    stopWatching()
                    failAfterEvent(continuation, playbackFailure(error))
                }
            }
            player.addListener(listener)
            continuation.invokeOnCancellation { stopWatching() }
            player.prepare()
            player.play()
        }

    // Resumed on a later turn of the main queue rather than inside the player's own event dispatch,
    // because the code that follows the resume releases the player.
    private fun resumeAfterEvent(continuation: CancellableContinuation<Unit>) {
        mainHandler.post {
            if (continuation.isActive) continuation.resume(Unit)
        }
    }

    private fun failAfterEvent(continuation: CancellableContinuation<Unit>, failure: IOException) {
        mainHandler.post {
            if (continuation.isActive) continuation.resumeWithException(failure)
        }
    }

    // A PlaybackException's own message is often null, so the code name carries the reason.
    private fun playbackFailure(error: PlaybackException): IOException {
        val detail = error.message
        val suffix = if (detail == null) "" else ": $detail"
        return IOException("Clip playback failed: ${error.errorCodeName}$suffix")
    }

    private fun clipUrl(clipPath: String): String =
        base + if (clipPath.startsWith("/")) clipPath else "/$clipPath"
}
