package com.stavros.graham

import android.util.Base64
import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "GeminiLiveClient"

private const val ENDPOINT =
    "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

// The setup message names the model by its resource path, while the setting accepts the bare name
// as well.
private const val MODEL_PREFIX = "models/"

// The Live API takes 16 kHz mono 16-bit PCM from the client and answers with 24 kHz mono 16-bit
// PCM; the input's rate is declared in the mime type of every chunk.
private const val INPUT_AUDIO_MIME_TYPE = "audio/pcm;rate=16000"

// How the API refuses a handshake whose credentials it did not accept. A key that the header
// carries is refused this way rather than as a close frame, because there is no session yet.
private val AUTHENTICATION_REFUSED_CODES = setOf(401, 403)

private const val NO_KEY_MESSAGE = "Gemini API key is not set"

private const val NO_MODEL_MESSAGE = "Gemini model is not set"

// The range of printable ASCII characters, without the space. The key travels as an HTTP header,
// where a control character or anything outside ASCII makes the request invalid, and OkHttp
// refuses such a header with an exception rather than a failed connection.
private const val PRINTABLE_ASCII_FIRST = 0x21
private const val PRINTABLE_ASCII_LAST = 0x7E

private const val INVALID_KEY_MESSAGE = "Invalid Gemini API key"

// A message OkHttp refused was refused because the socket is already closing, or because more than
// 16 MiB of audio is waiting unsent, which is about nine minutes of a stalled network.
private const val REJECTED_MESSAGE = "Gemini stopped accepting the request"

// How long the server has to confirm the setup. A session whose confirmation never arrives would
// otherwise hold the microphone audio forever and neither answer nor fail, which is how a
// misread confirmation once looked on the phone: a moving waveform and silence.
private const val SETUP_TIMEOUT_SECONDS = 10L

private const val SETUP_TIMEOUT_MESSAGE = "Gemini did not confirm the session setup"

// The close code of a session that ended the way the client asked it to.
private const val NORMAL_CLOSURE_CODE = 1000

/**
 * One function the model may call during a live session, in the shape the Live API declares
 * functions: a name, a description and the JSON schema of its parameters.
 *
 * The behavior is always BLOCKING, because a call the model made has to be answered before the
 * conversation can go on: a non-blocking call would let the model keep talking over an answer it
 * has not seen, and Live mode's tools exist to do something the model's reply depends on.
 */
class GeminiFunctionDeclaration(
    val name: String,
    val description: String,
    val parameters: JSONObject,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("description", description)
        .put("parameters", parameters)
        .put("behavior", "BLOCKING")
}

/**
 * What a [GeminiLiveClient] reports to its owner. Every callback runs on an OkHttp thread, except
 * the failure of a key that cannot be used, which runs in the constructor on the calling thread,
 * so a callback that touches the UI has to get itself to the main thread.
 */
interface GeminiLiveListener {
    /** One chunk of the model's speech, as 24 kHz mono 16-bit little-endian PCM. */
    fun onModelAudio(audio: ByteArray)

    /** What the model heard of the user, in the piece it transcribed it as. */
    fun onInputTranscript(text: String)

    /** What the model said, in the piece it transcribed it as. */
    fun onOutputTranscript(text: String)

    fun onToolCall(id: String, name: String, arguments: JSONObject)

    /** The calls of these ids are no longer wanted: their results are to be thrown away. */
    fun onToolCallCancellation(ids: List<String>)

    /** The model's answer was cut off, by the user speaking over it or by a cancellation. */
    fun onInterrupted()

    fun onTurnComplete()

    /** The server will close the session within the time it names; the owner has to start again. */
    fun onGoAway()

    /**
     * The session has failed, with a message meant to be shown to the user. It is called once, and
     * the session is over: there is no retry and no reconnect.
     */
    fun onFailure(message: String)
}

/**
 * One Gemini Live API session over a WebSocket, from the setup message to the close.
 *
 * The first message is the setup, and the API allows no other message until the server has
 * confirmed it. The owner streams the microphone as soon as it opens the session, so audio and
 * tool responses that arrive before then are held and sent in order once the setup has completed.
 *
 * The session is authenticated with the key in an `x-goog-api-key` header, so that the key does
 * not sit in a URL a proxy or a log can keep. Should the API refuse the header, the first
 * connection is retried once with the key as a query parameter, which is the other way the Live
 * API documents. The key is never logged.
 *
 * The API closes a connection that has sent nothing for 120 seconds. A live session streams
 * microphone audio for as long as the user has it open, so this client sends no keep-alive.
 *
 * @param apiKey the Gemini API key, sent as a header. A blank or unusable one ends through
 * [GeminiLiveListener.onFailure] before any connection is opened.
 * @param model the Live model to open the session on, with or without a leading `models/`. A blank
 * one ends through [GeminiLiveListener.onFailure] before any connection is opened.
 * @param voice the prebuilt voice the model speaks with.
 * @param systemInstruction what the model is told about the conversation, sent with the setup.
 * @param functionDeclarations the functions the model may call, or an empty list for a session
 * with no tools. The declarations go in a single tool, which is left out when the list is empty.
 */
class GeminiLiveClient(
    apiKey: String,
    model: String,
    private val voice: String,
    private val systemInstruction: String,
    private val functionDeclarations: List<GeminiFunctionDeclaration>,
    private val listener: GeminiLiveListener,
) : WebSocketListener() {
    private val apiKey = apiKey.trim()

    // A blank name stays blank so the check below can refuse it; prefixing it would turn it into a
    // path that looks set.
    private val model = model.trim().let { name ->
        if (name.isEmpty()) name else MODEL_PREFIX + name.removePrefix(MODEL_PREFIX)
    }

    // The socket of the connection in progress. OkHttp calls the listener on its own threads while
    // the owner sends from the recording thread, and may call it before the constructor has
    // finished, so the callbacks never assume this has been assigned.
    @Volatile
    private var webSocket: WebSocket? = null

    // Set when the session has failed or was closed, so that a later failure of the same socket is
    // not reported a second time, and so that nothing is sent after the session has ended.
    private val isEnded = AtomicBoolean(false)

    // Whether the server has confirmed the setup, and the messages sent before it did, in the order
    // they were sent.
    private val pendingLock = Any()
    private val pendingMessages = ArrayDeque<String>()
    private var isReady = false

    // Whether the connection refused for its key header has already been retried with the key in
    // the URL, so that a refused retry is reported rather than tried again forever.
    private var retriedWithKeyInQuery = false

    init {
        when {
            apiKey.isBlank() -> fail(NO_KEY_MESSAGE)
            model.isBlank() -> fail(NO_MODEL_MESSAGE)
            apiKey.any { character -> character.code !in PRINTABLE_ASCII_FIRST..PRINTABLE_ASCII_LAST } ->
                fail(INVALID_KEY_MESSAGE)
            else -> {
                connect(withKeyInQuery = false)
                timeoutExecutor.schedule(
                    {
                        val isSetupComplete = synchronized(pendingLock) { isReady }
                        if (!isSetupComplete) fail(SETUP_TIMEOUT_MESSAGE)
                    },
                    SETUP_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS,
                )
            }
        }
    }

    /**
     * Sends one chunk of 16 kHz mono 16-bit little-endian PCM from the microphone, the format the
     * setup declares. The live session takes the audio whether or not the user is speaking, since
     * the model detects the end of speech itself.
     */
    fun sendAudio(pcm: ByteArray) {
        if (isEnded.get()) return
        val message = JSONObject()
            .put(
                "realtimeInput",
                JSONObject().put(
                    "audio",
                    JSONObject()
                        .put("data", Base64.encodeToString(pcm, Base64.NO_WRAP))
                        .put("mimeType", INPUT_AUDIO_MIME_TYPE),
                ),
            )
            .toString()
        if (!send(message)) fail(REJECTED_MESSAGE)
    }

    /**
     * Answers a call the model made, with the result of running the function. Every call has to be
     * answered, with a failure if need be, or the turn the model is waiting on never completes.
     */
    fun sendToolResponse(id: String, name: String, result: String) {
        if (isEnded.get()) return
        val message = JSONObject()
            .put(
                "toolResponse",
                JSONObject().put(
                    "functionResponses",
                    JSONArray().put(
                        JSONObject()
                            .put("id", id)
                            .put("name", name)
                            .put("response", JSONObject().put("result", result)),
                    ),
                ),
            )
            .toString()
        if (!send(message)) fail(REJECTED_MESSAGE)
    }

    // Ends the session with a normal closure, so the server knows this side is done with it rather
    // than waiting on a client that vanished. OkHttp sends the close frame and lets the socket go
    // without blocking the caller, which is the main thread when the user stops the session.
    fun close() {
        if (!isEnded.compareAndSet(false, true)) return
        synchronized(pendingLock) { pendingMessages.clear() }
        webSocket?.close(NORMAL_CLOSURE_CODE, null)
    }

    private fun connect(withKeyInQuery: Boolean) {
        val request = Request.Builder()
            .url(if (withKeyInQuery) endpointWithKeyInQuery() else ENDPOINT)
            .apply { if (!withKeyInQuery) header("x-goog-api-key", apiKey) }
            .build()
        val socket = httpClient.newWebSocket(request, this)
        webSocket = socket

        // OkHttp holds a message sent before the handshake has finished and sends it once the
        // socket is open, so the setup message does not wait for the connection.
        if (!socket.send(setupMessage())) fail(REJECTED_MESSAGE)
    }

    // HttpUrl refuses the wss scheme, but it percent-encodes a query parameter correctly and the
    // key is pasted by hand, so the URL is built as https and the scheme put back afterwards.
    private fun endpointWithKeyInQuery(): String = ENDPOINT.replaceFirst("wss://", "https://")
        .toHttpUrl()
        .newBuilder()
        .addQueryParameter("key", apiKey)
        .build()
        .toString()
        .replaceFirst("https://", "wss://")

    private fun setupMessage(): String {
        val setup = JSONObject()
            .put("model", model)
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put(
                                "prebuiltVoiceConfig",
                                JSONObject().put("voiceName", voice),
                            ),
                        ),
                    ),
            )
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction))),
            )
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))

        // The API has no use for a tool that declares no function, so a session with no tools
        // sends no tools rather than an empty list.
        if (functionDeclarations.isNotEmpty()) {
            setup.put(
                "tools",
                JSONArray().put(
                    JSONObject().put(
                        "functionDeclarations",
                        JSONArray().apply { functionDeclarations.forEach { put(it.toJson()) } },
                    ),
                ),
            )
        }

        return JSONObject().put("setup", setup).toString()
    }

    private fun send(message: String): Boolean = synchronized(pendingLock) {
        if (!isReady) {
            pendingMessages.addLast(message)
            true
        } else {
            webSocket?.send(message) ?: false
        }
    }

    // The setup is complete, so everything sent while it was being made goes out now.
    private fun markReady() {
        var rejected = false
        synchronized(pendingLock) {
            isReady = true
            val socket = webSocket
            while (!rejected && pendingMessages.isNotEmpty()) {
                val message = pendingMessages.removeFirst()
                rejected = socket == null || !socket.send(message)
            }
        }
        if (rejected) fail(REJECTED_MESSAGE)
    }

    private fun fail(message: String) {
        if (!isEnded.compareAndSet(false, true)) return
        Log.w(TAG, "Gemini live session failed: $message")
        synchronized(pendingLock) { pendingMessages.clear() }
        webSocket?.cancel()
        listener.onFailure(message)
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        // A message may carry an audio part and a transcript of the same words, so every part of
        // every message is reported rather than the message being read as one thing or another.
        val message = JSONObject(text)

        if (message.has("setupComplete")) markReady()

        message.optJSONObject("serverContent")?.let { content ->
            content.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (index in 0 until parts.length()) {
                    val data = parts.optJSONObject(index)
                        ?.optJSONObject("inlineData")
                        ?.optString("data")
                    if (!data.isNullOrEmpty()) {
                        listener.onModelAudio(Base64.decode(data, Base64.DEFAULT))
                    }
                }
            }

            transcript(content, "inputTranscription")?.let(listener::onInputTranscript)
            transcript(content, "outputTranscription")?.let(listener::onOutputTranscript)

            if (content.optBoolean("interrupted")) listener.onInterrupted()
            if (content.optBoolean("turnComplete")) listener.onTurnComplete()
        }

        message.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (index in 0 until calls.length()) {
                val call = calls.optJSONObject(index) ?: continue
                listener.onToolCall(
                    call.optString("id"),
                    call.optString("name"),
                    call.optJSONObject("args") ?: JSONObject(),
                )
            }
        }

        message.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            val cancelled = buildList {
                for (index in 0 until ids.length()) add(ids.optString(index))
            }
            if (cancelled.isNotEmpty()) listener.onToolCallCancellation(cancelled)
        }

        if (message.has("goAway")) listener.onGoAway()
    }

    // The Live API sends every server message, setupComplete included, as a binary frame holding
    // UTF-8 JSON, not as a text frame. Without this override OkHttp drops them silently: the setup
    // never completes, the audio stays queued, and the session neither answers nor fails.
    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        onMessage(webSocket, bytes.utf8())
    }

    // A transcript of no words carries nothing to report; the API sends empty ones as well.
    private fun transcript(content: JSONObject, name: String): String? =
        content.optJSONObject(name)?.optString("text")?.takeIf { it.isNotEmpty() }

    // Called when the server closes the stream without being ended from this side, which it does
    // after an error, on the inactivity timeout, or when the session has run its course.
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        fail(
            "Gemini closed the connection (code $code" +
                (if (reason.isEmpty()) "" else ": $reason") + ")",
        )
    }

    override fun onFailure(webSocket: WebSocket, exception: Throwable, response: Response?) {
        // A refused handshake carries the response that refused it, and a refused key is the one
        // failure worth trying the other documented way once.
        if (
            response != null &&
            !retriedWithKeyInQuery &&
            response.code in AUTHENTICATION_REFUSED_CODES
        ) {
            retriedWithKeyInQuery = true
            Log.w(
                TAG,
                "Gemini refused the API key header (HTTP ${response.code}), retrying with the key " +
                    "in the URL",
            )
            connect(withKeyInQuery = true)
            return
        }

        fail(
            if (response != null) {
                "Gemini refused the connection (HTTP ${response.code})"
            } else {
                exception.message ?: "Gemini connection failed"
            },
        )
    }

    companion object {
        // One client with OkHttp's defaults for every session. The read timeout only covers the
        // handshake, where it bounds the wait for the server's response to the upgrade: OkHttp
        // takes the socket's read timeout off once the upgrade has succeeded, so a session that is
        // silent while the user is not speaking is never cut off.
        private val httpClient = OkHttpClient()

        // One daemon thread for the setup deadlines of every session. A deadline that fires after
        // its session ended does nothing, because fail() ignores an ended session.
        private val timeoutExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "GeminiLiveSetupTimeout").apply { isDaemon = true }
        }
    }
}
