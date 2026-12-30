package com.stavros.graham

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val COLLOQUY_TOKEN_MINIMUM_LENGTH = 32
private const val COLLOQUY_TOKEN_MAXIMUM_LENGTH = 1024
private const val COLLOQUY_PRINTABLE_ASCII_FIRST = 0x21
private const val COLLOQUY_PRINTABLE_ASCII_LAST = 0x7E
private const val COLLOQUY_TRY_AGAIN_LATER_CODE = 1013
private const val COLLOQUY_STARTUP_TIMEOUT_MILLIS = 10_000L
private const val COLLOQUY_STARTUP_TIMEOUT_MESSAGE = "Colloquy did not become ready in time"

private val startupDeadlineExecutor: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ColloquyStartupDeadline").apply { isDaemon = true }
    }

/** Why a [ColloquySession] ended, with a message meant to be shown to the user. */
sealed interface ColloquyCloseReason {
    val message: String

    data object Stopped : ColloquyCloseReason {
        override val message: String = "Conversation was stopped"
    }

    /** Another session already holds the server's single session slot (close code 1013). */
    data object Busy : ColloquyCloseReason {
        override val message: String = "Another Colloquy session is already active"
    }

    data class AuthenticationFailed(val statusCode: Int) : ColloquyCloseReason {
        override val message: String = "Colloquy authentication failed (HTTP $statusCode)"
    }

    data class Disconnected(override val message: String) : ColloquyCloseReason
}

/**
 * What a [ColloquySession] reports to its owner.
 *
 * Callbacks run synchronously and are serialized, but outside the session's state lock so a
 * listener cannot block sends or audio. [onClosed] is called synchronously before [ColloquySession.stop]
 * returns and before a close or failure handler returns; once it has run, no further callback is
 * delivered. Listeners should still return quickly and post UI work to the main thread.
 */
interface ColloquySessionListener {
    /** The server accepted the session and, when tools were provided, they have been declared. */
    fun onReady()

    fun onTranscript(stable: String, provisional: String)

    fun onTurnSubmitted(turn: Int, text: String, source: ColloquyTurnSource)

    fun onReplyDelta(turn: Int, text: String)

    fun onToolCalls(turn: Int, calls: List<ColloquyToolCall>)

    fun onReplyEnd(turn: Int)

    fun onReplySpoken(turn: Int)

    fun onSegmentStart(turn: Int, segment: Int, text: String)

    fun onSegmentEnd(segment: Int)

    /** One chunk of 24 kHz mono 16-bit little-endian PCM for a segment that was not cancelled. */
    fun onAudio(segment: Int, pcm: ByteArray)

    fun onPlaybackResume()

    /** The player discards every segment up to and including [throughSegment]. */
    fun onPlaybackCancel(throughSegment: Int)

    /**
     * An error the server reported. The session stays open (a recognizer error leaves typing
     * working); the owner decides what to release.
     */
    fun onError(component: ColloquyErrorComponent, message: String)

    fun onClosed(reason: ColloquyCloseReason)
}

/**
 * A validated Colloquy WebSocket endpoint and bearer token.
 *
 * The token stays out of the URL, logs and [toString]. The caller gets a new session by calling
 * [ColloquySession] with the server address and token; this class exists so the request building
 * and its checks can be tested offline.
 */
internal class ColloquyConnectionRequest(
    val url: String,
    private val token: String,
) {
    fun authorizationHeader(): String = "Bearer $token"

    override fun toString(): String = "ColloquyConnectionRequest(url=$url)"
}

internal interface ColloquyTransport {
    fun open(
        request: ColloquyConnectionRequest,
        listener: ColloquyTransportListener,
    ): ColloquyTransportConnection
}

internal interface ColloquyTransportConnection {
    /** Starts the connection's reader after the session has registered it. */
    fun start() {}

    fun sendText(text: String): Boolean

    fun sendBinary(bytes: ByteArray): Boolean

    /** Requests a normal closure with code 1000. */
    fun close()

    fun cancel()

    /**
     * Acknowledges a close frame received from the server. The default sends a normal closure for
     * transports that only have one close path.
     */
    fun acknowledgeClose(code: Int, reason: String) {
        close()
    }
}

internal interface ColloquyTransportListener {
    fun onMessage(text: String)

    fun onBinary(bytes: ByteArray)

    fun onClosing(code: Int, reason: String)

    fun onClosed(code: Int, reason: String)

    /** The handshake failed; [statusCode] is the HTTP response code when there was one. */
    fun onFailure(statusCode: Int?)
}

/**
 * Turns a configured server address into the secure `/session` WebSocket URL. Only `https` or
 * `wss` addresses are accepted, and credentials, query strings and paths are refused: the token
 * travels in the `Authorization` header and the server serves the session at the origin's
 * `/session` path.
 */
internal fun colloquySessionUrl(serverAddress: String): String {
    val trimmed = serverAddress.trim()
    require(trimmed.isNotEmpty()) { "Colloquy server address is not set" }
    val lowerCase = trimmed.lowercase()
    val httpsForm = when {
        lowerCase.startsWith("https://") -> "https://" + trimmed.substring("https://".length)
        lowerCase.startsWith("wss://") -> "https://" + trimmed.substring("wss://".length)
        else -> throw IllegalArgumentException("Colloquy server address must use wss or https")
    }
    val base = httpsForm.toHttpUrlOrNull()
        ?: throw IllegalArgumentException("Invalid Colloquy server address")
    require(base.username.isEmpty() && base.password.isEmpty()) {
        "Colloquy server address must not include credentials"
    }
    require(base.query == null && base.fragment == null) {
        "Colloquy server address must not include a query or fragment"
    }
    require(base.encodedPath == "/") {
        "Colloquy server address must not include a path"
    }
    return base.newBuilder()
        .encodedPath("/session")
        .build()
        .toString()
        .replaceFirst("https://", "wss://")
}

internal fun checkColloquyToken(token: String): String {
    val trimmed = token.trim()
    require(trimmed.isNotEmpty()) { "Colloquy token is not set" }
    require(
        trimmed.length in COLLOQUY_TOKEN_MINIMUM_LENGTH..COLLOQUY_TOKEN_MAXIMUM_LENGTH &&
            trimmed.all { character ->
                character.code in COLLOQUY_PRINTABLE_ASCII_FIRST..COLLOQUY_PRINTABLE_ASCII_LAST
            },
    ) { "Invalid Colloquy token" }
    return trimmed
}

internal fun colloquyConnectionRequest(serverAddress: String, token: String): ColloquyConnectionRequest {
    val url = colloquySessionUrl(serverAddress)
    val checkedToken = checkColloquyToken(token)
    return ColloquyConnectionRequest(url, checkedToken)
}

private class ColloquyTurnState {
    var submitted: Boolean = false
    var ended: Boolean = false
    var spoken: Boolean = false
}

/**
 * One native Colloquy session over a secure WebSocket at `/session`.
 *
 * The session opens on construction, waits for the server's `session.ready`, then sends the one
 * `tools.declare` message before reporting ready, so no audio or typed input can precede the
 * declaration. A session is not retried or resumed: any close, authentication failure or busy
 * response ends it once and tells [listener] why. The bearer token is kept in the handshake header
 * only and never appears in a URL, log or error message.
 *
 * @param serverAddress an `https` or `wss` server origin, without a path.
 * @param token the private shared token; it must be 32 to 1024 visible ASCII characters.
 * @param tools the function tools to declare once, or an empty list to declare none.
 * @throws IllegalArgumentException when the address, token or tools cannot be used, before any
 * connection is attempted.
 */
class ColloquySession internal constructor(
    private val request: ColloquyConnectionRequest,
    private val declarationJson: String?,
    private val listener: ColloquySessionListener,
    transport: ColloquyTransport,
    private val startupTimeoutMillis: Long = COLLOQUY_STARTUP_TIMEOUT_MILLIS,
) {
    constructor(
        serverAddress: String,
        token: String,
        tools: List<ColloquyTool>,
        listener: ColloquySessionListener,
    ) : this(
        request = colloquyConnectionRequest(serverAddress, token),
        declarationJson = colloquyToolsDeclarationJson(tools),
        listener = listener,
        transport = JavaWebSocketColloquyTransport(),
        startupTimeoutMillis = COLLOQUY_STARTUP_TIMEOUT_MILLIS,
    )

    // State changes hold this lock only briefly; listener callbacks never run under it.
    private val lock = Any()

    // Serializes callbacks and makes stop's onClosed synchronous without holding the state lock.
    private val dispatchLock = ReentrantLock()
    private var closedNotified = false

    @Volatile
    private var startupDeadline: ScheduledFuture<*>? = null

    private var connection: ColloquyTransportConnection? = null
    private var isReady = false
    private var isEnded = false
    private var cancelledThroughSegment = 0
    private val turns = mutableMapOf<Int, ColloquyTurnState>()
    private val pendingToolBatches = mutableListOf<Set<String>>()

    private val transportListener = object : ColloquyTransportListener {
        override fun onMessage(text: String) {
            val message = try {
                parseColloquyServerMessage(text)
            } catch (exception: ColloquyProtocolException) {
                failProtocol()
                return
            }
            if (message == null) return
            if (message == ColloquyServerMessage.SessionReady) {
                handleSessionReady()
                return
            }
            val event = synchronized(lock) {
                if (isEnded) return
                dispatchLocked(message)
            }
            if (event != null) deliver(event)
        }

        override fun onBinary(bytes: ByteArray) {
            val frame = try {
                parseColloquyAudioFrame(bytes)
            } catch (exception: ColloquyProtocolException) {
                failProtocol()
                return
            }
            val deliverAudio = synchronized(lock) {
                if (isEnded) return
                frame.segment > cancelledThroughSegment
            }
            if (deliverAudio) {
                deliver { listener.onAudio(frame.segment, frame.pcm) }
            }
        }

        override fun onClosing(code: Int, reason: String) {
            handleRemoteClose(code, reason)
        }

        override fun onClosed(code: Int, reason: String) {
            handleRemoteClose(code, reason)
        }

        override fun onFailure(statusCode: Int?) {
            val reason = when {
                statusCode == 401 -> ColloquyCloseReason.AuthenticationFailed(statusCode)
                statusCode != null ->
                    ColloquyCloseReason.Disconnected("Colloquy refused the connection (HTTP $statusCode)")
                else -> ColloquyCloseReason.Disconnected("Connection to Colloquy failed")
            }
            finish(reason)
        }
    }

    init {
        startupDeadline = startupDeadlineExecutor.schedule(
            { onStartupTimeout() },
            startupTimeoutMillis,
            TimeUnit.MILLISECONDS,
        )
        val opened = transport.open(request, transportListener)
        val shouldStart = synchronized(lock) {
            if (isEnded) {
                false
            } else {
                connection = opened
                true
            }
        }
        if (shouldStart) {
            opened.start()
        } else {
            opened.close()
        }
    }

    /** Sends one chunk of 16 kHz mono 16-bit little-endian microphone PCM. */
    fun sendAudio(pcm: ByteArray): Boolean = sendActive { active ->
        require(
            pcm.isNotEmpty() &&
                pcm.size % 2 == 0 &&
                pcm.size <= COLLOQUY_MAXIMUM_AUDIO_FRAME_BYTES,
        ) { "Invalid microphone frame" }
        active.sendBinary(pcm)
    }

    /**
     * Sends typed input. The text is ordinary input, including `/stop`; Colloquy decides how to
     * treat it.
     */
    fun sendText(text: String): Boolean = sendActive { active ->
        require(text.isNotEmpty()) { "Typed input must not be empty" }
        active.sendText(colloquyInputTextMessage(text))
    }

    /** Reports that local speech detection fired; the player lowers its volume at once. */
    fun sendSpeechStarted(): Boolean = sendActive { active ->
        active.sendText(colloquySpeechStartedMessage())
    }

    /** Reports that local speech detection went quiet. This is not a turn boundary. */
    fun sendSpeechEnded(): Boolean = sendActive { active ->
        active.sendText(colloquySpeechEndedMessage())
    }

    /** Reports playback progress for a segment: when it starts, periodically, and when it ends. */
    fun sendPlaybackProgress(
        segment: Int,
        playedMilliseconds: Long,
        finished: Boolean,
    ): Boolean = sendActive { active ->
        require(segment >= 1) { "Segment must be positive" }
        require(playedMilliseconds >= 0) { "Played milliseconds must not be negative" }
        active.sendText(colloquyPlaybackProgressMessage(segment, playedMilliseconds, finished))
    }

    /**
     * Answers one pending `tool.calls` batch with exactly one result per call. The batch must
     * match one pending batch's ids exactly; a stale, missing, extra or repeated batch sends
     * nothing and returns false. A pending batch stays until its results are accepted or the
     * session stops.
     */
    fun sendToolResults(results: List<ColloquyToolResult>): Boolean {
        var rejected = false
        val accepted = synchronized(lock) {
            when {
                !isActive() || results.isEmpty() -> false
                else -> {
                    val ids = results.map { result -> result.id }
                    require(ids.toSet().size == ids.size) { "Duplicate tool result id" }
                    val batchIndex = pendingToolBatches.indexOfFirst { batch -> batch == ids.toSet() }
                    if (batchIndex < 0) {
                        false
                    } else {
                        pendingToolBatches.removeAt(batchIndex)
                        val active = connection
                        if (active != null &&
                            active.sendText(colloquyToolResultsMessage(results))
                        ) {
                            true
                        } else {
                            rejected = true
                            false
                        }
                    }
                }
            }
        }
        if (rejected) {
            finish(
                ColloquyCloseReason.Disconnected("Connection to Colloquy failed"),
                cancelConnection = true,
            )
        }
        return accepted
    }

    /** Stops the session with a normal closure and discards held state. Idempotent. */
    fun stop() {
        val activeConnection: ColloquyTransportConnection?
        synchronized(lock) {
            if (isEnded) return
            isEnded = true
            pendingToolBatches.clear()
            turns.clear()
            activeConnection = connection
            connection = null
        }
        cancelStartupDeadline()
        activeConnection?.close()
        dispatchLock.withLock {
            if (!closedNotified) {
                closedNotified = true
                listener.onClosed(ColloquyCloseReason.Stopped)
            }
        }
    }

    private fun isActive(): Boolean = !isEnded && isReady

    private fun sendActive(action: (ColloquyTransportConnection) -> Boolean): Boolean {
        var rejected = false
        val accepted = synchronized(lock) {
            if (!isActive()) {
                false
            } else {
                val active = connection
                if (active != null && action(active)) {
                    true
                } else {
                    rejected = true
                    false
                }
            }
        }
        if (rejected) {
            finish(
                ColloquyCloseReason.Disconnected("Connection to Colloquy failed"),
                cancelConnection = true,
            )
        }
        return accepted
    }

    private fun deliver(event: () -> Unit) {
        dispatchLock.withLock {
            val allowed = synchronized(lock) { !isEnded }
            if (allowed) event()
        }
    }

    private fun finish(
        reason: ColloquyCloseReason,
        cancelConnection: Boolean = false,
        acknowledgeCode: Int? = null,
        acknowledgeReason: String = "",
        onlyBeforeReady: Boolean = false,
    ) {
        val activeConnection: ColloquyTransportConnection?
        synchronized(lock) {
            if (isEnded || (onlyBeforeReady && isReady)) return
            isEnded = true
            pendingToolBatches.clear()
            turns.clear()
            activeConnection = connection
            connection = null
        }
        cancelStartupDeadline()
        if (acknowledgeCode != null) {
            activeConnection?.acknowledgeClose(acknowledgeCode, acknowledgeReason)
        } else if (cancelConnection) {
            activeConnection?.cancel()
        }
        dispatchLock.withLock {
            if (!closedNotified) {
                closedNotified = true
                listener.onClosed(reason)
            }
        }
    }

    private fun onStartupTimeout() {
        finish(
            ColloquyCloseReason.Disconnected(COLLOQUY_STARTUP_TIMEOUT_MESSAGE),
            cancelConnection = true,
            onlyBeforeReady = true,
        )
    }

    private fun cancelStartupDeadline() {
        val deadline = startupDeadline
        startupDeadline = null
        deadline?.cancel(false)
    }

    private fun failProtocol() {
        finish(
            ColloquyCloseReason.Disconnected("Colloquy sent an invalid message"),
            cancelConnection = true,
        )
    }

    private fun handleRemoteClose(code: Int, reason: String) {
        val closeReason = if (code == COLLOQUY_TRY_AGAIN_LATER_CODE) {
            ColloquyCloseReason.Busy
        } else {
            ColloquyCloseReason.Disconnected("Colloquy closed the connection (code $code)")
        }
        finish(closeReason, acknowledgeCode = code, acknowledgeReason = reason)
    }

    private fun dispatchLocked(message: ColloquyServerMessage): (() -> Unit)? = when (message) {
        ColloquyServerMessage.SessionReady -> null
        is ColloquyServerMessage.Transcript -> {
            { listener.onTranscript(message.stable, message.provisional) }
        }
        is ColloquyServerMessage.TurnSubmitted -> {
            val state = turns.getOrPut(message.turn) { ColloquyTurnState() }
            if (state.submitted) {
                null
            } else {
                state.submitted = true
                { listener.onTurnSubmitted(message.turn, message.text, message.source) }
            }
        }
        is ColloquyServerMessage.ReplyDelta -> {
            val state = turns.getOrPut(message.turn) { ColloquyTurnState() }
            if (state.ended || state.spoken) {
                null
            } else {
                { listener.onReplyDelta(message.turn, message.text) }
            }
        }
        is ColloquyServerMessage.ToolCalls -> {
            val state = turns.getOrPut(message.turn) { ColloquyTurnState() }
            if (state.ended || state.spoken) {
                null
            } else {
                val batch = message.calls.map { call -> call.id }.toSet()
                val alreadyPending = message.calls.isNotEmpty() &&
                    pendingToolBatches.any { pending -> pending == batch }
                if (!alreadyPending && message.calls.isNotEmpty()) {
                    pendingToolBatches.add(batch)
                }
                if (alreadyPending) {
                    null
                } else {
                    { listener.onToolCalls(message.turn, message.calls) }
                }
            }
        }
        is ColloquyServerMessage.ReplyEnd -> {
            val state = turns.getOrPut(message.turn) { ColloquyTurnState() }
            if (state.ended) {
                null
            } else {
                state.ended = true
                if (state.spoken) null else { { listener.onReplyEnd(message.turn) } }
            }
        }
        is ColloquyServerMessage.ReplySpoken -> {
            val state = turns.getOrPut(message.turn) { ColloquyTurnState() }
            if (state.spoken) {
                null
            } else {
                state.spoken = true
                state.ended = true
                { listener.onReplySpoken(message.turn) }
            }
        }
        is ColloquyServerMessage.SegmentStart -> {
            if (message.segment <= cancelledThroughSegment) {
                null
            } else {
                { listener.onSegmentStart(message.turn, message.segment, message.text) }
            }
        }
        is ColloquyServerMessage.SegmentEnd -> {
            if (message.segment <= cancelledThroughSegment) {
                null
            } else {
                { listener.onSegmentEnd(message.segment) }
            }
        }
        ColloquyServerMessage.PlaybackResume -> {
            { listener.onPlaybackResume() }
        }
        is ColloquyServerMessage.PlaybackCancel -> {
            if (message.throughSegment > cancelledThroughSegment) {
                cancelledThroughSegment = message.throughSegment
            }
            { listener.onPlaybackCancel(message.throughSegment) }
        }
        is ColloquyServerMessage.Error -> {
            { listener.onError(message.component, message.message) }
        }
    }

    private fun handleSessionReady() {
        var rejected = false
        var ready = false
        synchronized(lock) {
            if (isEnded || isReady) return
            val declaration = declarationJson
            if (declaration != null) {
                val active = connection
                if (active == null || !active.sendText(declaration)) {
                    rejected = true
                }
            }
            if (!rejected) {
                isReady = true
                ready = true
            }
        }
        if (rejected) {
            finish(
                ColloquyCloseReason.Disconnected("Connection to Colloquy failed"),
                cancelConnection = true,
            )
            return
        }
        if (ready) {
            cancelStartupDeadline()
            deliver { listener.onReady() }
        }
    }
}
