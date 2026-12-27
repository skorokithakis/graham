package com.stavros.graham

import android.util.Log
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.Response
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "SonioxStream"

// Soniox marks the end of a manual finalization with a final token whose text is this.
private const val FINALIZATION_MARKER = "<fin>"

private const val FINALIZE_MESSAGE = """{"type":"finalize"}"""

// The benchmark that chose Soniox measured about 65 ms from the finalize request to the final
// text. Ten seconds is far above that and still short enough that a hung stream does not leave
// the user waiting for long.
private const val FINALIZATION_TIMEOUT_MILLISECONDS = 10_000L

// A message OkHttp refused is either refused because the stream is already ending, or because
// more than 16 MiB of audio is waiting unsent, which is about nine minutes of a stalled network.
private const val REJECTED_MESSAGE = "Soniox stopped accepting audio"

private const val TIMEOUT_MESSAGE =
    "Soniox sent no final transcript within ten seconds of the end of speech"

// Thrown to a caller of [SonioxStream.finalizeUtterance] that was waiting when the stream
// failed. The stream has already reported that failure to its owner, so the exception only
// ends the wait.
class SonioxStreamFailed(message: String) : Exception(message)

/**
 * What the model is told to expect of the audio before it starts listening, sent once with the
 * start request of a session.
 *
 * Only the two sections that describe a conversation are used: [general] holds a few short facts
 * about the setting, and [text] a longer description of what the speaker says. `terms` is left
 * out, because it is for names and unusual words, and Soniox advises against common words there,
 * which is what a spoken command is.
 */
data class SonioxContext(
    val general: List<Pair<String, String>>,
    val text: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put(
            "general",
            JSONArray().apply {
                general.forEach { (key, value) ->
                    put(JSONObject().put("key", key).put("value", value))
                }
            },
        )
        .put("text", text)
}

// Built with JSONObject rather than held as one fixed string, because the context is optional and
// only some voice modes have one. The model and the audio format are the ones the stream sends.
private fun startMessage(sonioxContext: SonioxContext?): String = JSONObject()
    .put("model", "stt-rt-v6")
    .put("audio_format", "pcm_s16le")
    .put("sample_rate", 16000)
    .put("num_channels", 1)
    .put("language_hints", JSONArray().put("en"))
    .apply { sonioxContext?.let { put("context", it.toJson()) } }
    .toString()

/**
 * One Soniox real-time transcription session over a WebSocket. Every audio window has already
 * been streamed by the time speech ends, so asking for the transcript is a single round trip.
 *
 * @param apiKey sent in the handshake. The start request also accepts a key, but Soniox marks
 * that field as deprecated.
 * @param region the Soniox region, already checked by the owner. Any value is accepted here,
 * because the keys of one user may live in different regions.
 * @param sonioxContext what the model is told to expect of the audio, or null when the voice mode
 * has nothing to add. It is sent with the start request and holds for the whole session.
 * @param onFailure called once, on an OkHttp thread, when the stream has failed, with the stream
 * that failed, so that the owner can ignore the failure of a stream it has already retired. A
 * failed stream is not recovered: opening a new one is the owner's decision.
 */
class SonioxStream(
    apiKey: String,
    region: String,
    sonioxContext: SonioxContext? = null,
    private val onFailure: (SonioxStream, String) -> Unit,
) : WebSocketListener() {
    // The listener callbacks use the socket OkHttp hands them instead of this field, because
    // OkHttp may call them on another thread before the constructor has assigned it.
    private val webSocket: WebSocket

    // OkHttp calls the listener on its own threads while the owner calls the other functions
    // from the recording thread, so the final tokens travel through a channel instead of a
    // shared buffer that both sides would have to lock.
    private val finalTokens = Channel<String>(Channel.UNLIMITED)

    // Set when the stream has failed or was closed, so that a later failure of the same socket
    // is not reported a second time.
    private val isEnded = AtomicBoolean(false)

    init {
        val request = Request.Builder()
            .url("wss://${sonioxHost(region, "stt-rt")}/transcribe-websocket")
            .header("Authorization", "Bearer $apiKey")
            .build()
        webSocket = httpClient.newWebSocket(request, this)

        // OkHttp holds messages sent before the handshake has finished and sends them once the
        // socket is open, so the start request does not wait for the connection.
        if (!webSocket.send(startMessage(sonioxContext))) fail(webSocket, REJECTED_MESSAGE)
    }

    // Sends one audio window as 16-bit little-endian PCM, the format declared in the start
    // request. Audio goes out whether or not speech is detected: the stream has to stay
    // continuous for the transcript to be ready as soon as speech ends.
    fun sendAudio(samples: ShortArray, sampleCount: Int) {
        val audioBytes = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        audioBytes.asShortBuffer().put(samples, 0, sampleCount)
        if (!webSocket.send(audioBytes.array().toByteString())) fail(webSocket, REJECTED_MESSAGE)
    }

    /**
     * Asks Soniox to finalize everything it has heard since the previous finalization and
     * returns its final text, which is blank when nothing was recognized.
     *
     * @throws SonioxStreamFailed when the stream failed, which ends the stream and has already
     * been reported through [onFailure].
     */
    suspend fun finalizeUtterance(): String {
        if (!webSocket.send(FINALIZE_MESSAGE)) fail(webSocket, REJECTED_MESSAGE)

        return try {
            withTimeout(FINALIZATION_TIMEOUT_MILLISECONDS) {
                val text = StringBuilder()
                while (true) {
                    val token = finalTokens.receive()
                    if (token == FINALIZATION_MARKER) break
                    text.append(token)
                }
                text.toString()
            }
        } catch (exception: TimeoutCancellationException) {
            // A stream that stopped answering is failed like any other broken stream. Its
            // remaining audio cannot be trusted to reach a later utterance, and the report
            // to the owner is what ends the listening session.
            fail(webSocket, TIMEOUT_MESSAGE)
            throw SonioxStreamFailed(TIMEOUT_MESSAGE)
        }
    }

    // Ends the session without asking for the transcript of anything still unfinalized. The
    // socket is dropped without the graceful close frames: a graceful close asks Soniox for a
    // final response nobody reads, and waits for the server to close its side.
    fun close() {
        if (!isEnded.compareAndSet(false, true)) return
        webSocket.cancel()
    }

    // Ends the stream and reports why. The first failure of a stream is the one reported, since
    // every later one belongs to a stream that has already ended.
    private fun fail(webSocket: WebSocket, message: String) {
        if (!isEnded.compareAndSet(false, true)) return
        Log.w(TAG, "Soniox stream failed: $message")

        // Closing with the failure hands it to a finalizeUtterance() that is waiting for text,
        // because receive() throws the cause a channel was closed with.
        finalTokens.close(SonioxStreamFailed(message))
        webSocket.cancel()
        onFailure(this, message)
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        val response = JSONObject(text)
        if (response.has("error_code")) {
            val code = response.getInt("error_code")
            val message = response.getString("error_message")
            fail(webSocket, "Soniox error $code: $message")
            return
        }

        // Tokens that are not final are a preview that later final tokens replace, so only the
        // final ones are kept. The tokens of one utterance may be spread over many messages.
        val tokens = response.getJSONArray("tokens")
        for (index in 0 until tokens.length()) {
            val token = tokens.getJSONObject(index)
            if (!token.getBoolean("is_final")) continue
            finalTokens.trySend(token.getString("text"))
        }
    }

    // Called when the server closes the stream without being ended from this side, which
    // Soniox does after an error or when it drops the connection.
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        fail(webSocket, "Soniox closed the connection (code $code${if (reason.isEmpty()) "" else ": $reason"})")
    }

    override fun onFailure(webSocket: WebSocket, exception: Throwable, response: Response?) {
        fail(webSocket, exception.message ?: "Soniox connection failed")
    }

    companion object {
        // One client for every stream. Connection-failure retries are off because a failed stream
        // is reported to the owner and is not reconnected automatically. The read timeout only
        // covers the handshake, where it bounds the wait for the server's response to the upgrade:
        // OkHttp takes the socket's read timeout off once the upgrade has succeeded, so a stream
        // that is silent while the user is not speaking is never cut off.
        private val httpClient = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .build()
    }
}
