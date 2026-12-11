package com.stavros.graham

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "ClipPlayer"

// The clip is produced while it is played, so the connection can be quiet between Soniox's chunks;
// this is the longest silence a read may see before the clip is taken for dead. The call timeout
// bounds a whole download, so a daemon that trickles bytes cannot hold it either.
private const val REQUEST_TIMEOUT_SECONDS = 30L

// A clip that is playing but whose position does not move is a stream that has stalled, whether the
// daemon stopped producing or the player never rendered. It is the start deadline's length again,
// measured in progress instead of in time.
private const val PLAYBACK_STALL_TIMEOUT_MILLIS = 20_000L
private const val PLAYBACK_PROGRESS_INTERVAL_MILLIS = 1_000L

private const val DOWNLOAD_BUFFER_BYTES = 16 * 1024
private const val CLIP_DIRECTORY = "symphony_clips"
private const val CLIP_FILE_PREFIX = "clip_"
private const val CLIP_FILE_SUFFIX = ".mp3"

// The daemon answers 404 for a clip whose synthesis failed and whose entry it removed; anything
// else that is not a success is an ordinary HTTP failure.
private const val CLIP_GONE_STATUS = 404

private val CLIP_ATTRIBUTES = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
    .build()

/** How a clip reached the player: as the stream the daemon sends, or as a downloaded file. */
enum class ClipPlayback { Streamed, Downloaded }

// The player refused the source before it started playing, which is what the download is the
// fallback for. A failure after playback has started is not this: the clip itself is broken then,
// and downloading it again would fail the same way.
private class ClipStreamRejected(message: String) : Exception(message)

/**
 * Plays the speech clips of the Symphony API.
 *
 * The daemon sends a clip as `audio/mpeg` with no `Content-Length` and no `Range` support, while
 * Soniox is still producing it, so the body ends when the connection closes. [play] therefore gives
 * the address to [MediaPlayer] first, which streams it as it arrives, and downloads the whole body
 * into the cache and plays the file only when the player refuses the stream.
 *
 * MediaPlayer is not thread-safe and delivers its callbacks to the looper of the thread that created
 * it, so the player is created, driven and released on the main thread. Only the download and the
 * clip check, which are network work, run on OkHttp's threads.
 *
 * The token reaches the daemon in the Authorization header alone, never in a URL, and nothing here
 * logs a request, a header or a response.
 *
 * @param baseUrl the daemon's base URL, as entered in Settings, with or without a trailing slash.
 * The clips live under `/api/v1` and the speech call answers their absolute path, so the two join
 * without the player knowing the API prefix.
 * @param apiToken the value of `webui.api_token` on the daemon.
 */
class ClipPlayer(
    private val context: Context,
    baseUrl: String,
    apiToken: String,
) {
    // Redirects are not followed, so the token cannot be carried to another host by a 3xx from the
    // daemon; the daemon answers every clip itself.
    private val httpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .callTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())

    // The clip GET is authenticated like every other call of the API. MediaPlayer only gets the
    // headers; its requests carry no cookies, which is what the overload forbids.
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
     * [onPrepared] is called once the player is ready and has started, which is where the caller's
     * deadline for the clip's creation and preparation ends. How the playback goes from there is
     * judged by its progress: a position that does not move for
     * [PLAYBACK_STALL_TIMEOUT_MILLIS] fails the clip.
     *
     * A clip that cannot be played at all, and a clip whose stream breaks off, are failures too;
     * there is no retry, because the daemon's clip id stops resolving when its producer fails and a
     * new clip has to be asked for by the caller.
     */
    suspend fun play(clipPath: String, onPrepared: () -> Unit): ClipPlayback {
        val url = clipUrl(clipPath)
        return try {
            playSource(onPrepared) { player ->
                player.setDataSource(context, Uri.parse(url), requestHeaders)
            }
            ClipPlayback.Streamed
        } catch (exception: ClipStreamRejected) {
            // A player that wants a length or a Range cannot take this stream, and the daemon
            // offers neither. The entry keeps every chunk, so the download receives the clip from
            // its first chunk: nothing is lost and nothing is generated twice.
            Log.i(TAG, "Cannot stream the clip (${exception.message}); downloading it")
            val directory = File(context.cacheDir, CLIP_DIRECTORY).apply { mkdirs() }
            // One scope owns the file: the download writes it and the fallback plays it, and the
            // finally deletes it on every path, including a cancellation at the handoff between
            // the download's thread and the player's.
            val file = File.createTempFile(CLIP_FILE_PREFIX, CLIP_FILE_SUFFIX, directory)
            try {
                download(url, file)
                playSource(onPrepared) { player -> player.setDataSource(file.absolutePath) }
            } catch (failedDownload: ClipStreamRejected) {
                throw IOException("The clip could not be played: ${failedDownload.message}")
            } finally {
                file.delete()
            }
            ClipPlayback.Downloaded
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
        httpClient.newCall(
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

    /**
     * Plays one source through a new player, returning when it has played to its end.
     *
     * A source the player refuses before playing is reported as [ClipStreamRejected], a failure
     * during playback as an [IOException], and cancellation stops and releases the player.
     */
    private suspend fun playSource(onPrepared: () -> Unit, configure: (MediaPlayer) -> Unit): Unit =
        withContext(Dispatchers.Main.immediate) {
            val player = MediaPlayer()
            var released = false
            fun release() {
                if (!released) {
                    released = true
                    player.release()
                }
            }
            try {
                player.setAudioAttributes(CLIP_ATTRIBUTES)
                configure(player)
                awaitPrepared(player, onPrepared)
                awaitPlayedToEnd(player)
            } finally {
                release()
            }
        }

    // The player is prepared asynchronously and started as soon as it is, so the wait for the
    // daemon's first chunk is a suspension the caller can cancel rather than a blocking prepare().
    private suspend fun awaitPrepared(player: MediaPlayer, onPrepared: () -> Unit): Unit =
        suspendCancellableCoroutine { continuation ->
            player.setOnPreparedListener { prepared ->
                if (!continuation.isActive) return@setOnPreparedListener
                prepared.start()
                onPrepared()
                if (continuation.isActive) continuation.resume(Unit)
            }
            player.setOnErrorListener { _, what, extra ->
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        ClipStreamRejected("the player answered error $what/$extra"),
                    )
                }
                true
            }
            if (continuation.isActive) {
                player.prepareAsync()
            }
        }

    // Watches the playback rather than only its end: a stream the daemon stopped producing, or a
    // player that started without rendering, never reaches a completion or an error of its own.
    private suspend fun awaitPlayedToEnd(player: MediaPlayer): Unit =
        suspendCancellableCoroutine { continuation ->
            var lastPosition = player.currentPosition
            var lastProgressAt = SystemClock.elapsedRealtime()
            val progressCheck = object : Runnable {
                override fun run() {
                    if (!continuation.isActive) return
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
                    mainHandler.postDelayed(this, PLAYBACK_PROGRESS_INTERVAL_MILLIS)
                }
            }
            fun stopWatching() {
                mainHandler.removeCallbacks(progressCheck)
            }

            player.setOnPreparedListener(null)
            player.setOnCompletionListener {
                stopWatching()
                if (continuation.isActive) continuation.resume(Unit)
            }
            player.setOnErrorListener { _, what, extra ->
                stopWatching()
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        IOException("Clip playback failed: the player answered error $what/$extra"),
                    )
                }
                true
            }
            continuation.invokeOnCancellation { stopWatching() }
            mainHandler.postDelayed(progressCheck, PLAYBACK_PROGRESS_INTERVAL_MILLIS)
        }

    // Downloads the whole clip into the file the caller owns: the caller deletes it, on every path,
    // because the fallback is playback from a file and the ticket's non-goals refuse caching.
    private suspend fun download(url: String, file: File) {
        val request = Request.Builder()
            .url(url.toHttpUrl())
            .header("Authorization", authorization)
            .get()
            .build()
        httpClient.newCall(request).awaitBody { response ->
            val body = response.body ?: throw IOException("The clip answer has no body")
            if (!response.isSuccessful) {
                throw IOException(symphonyErrorMessage(response.code, body.string()))
            }
            body.byteStream().use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                    }
                }
            }
        }
    }

    private fun clipUrl(clipPath: String): String =
        base + if (clipPath.startsWith("/")) clipPath else "/$clipPath"
}
