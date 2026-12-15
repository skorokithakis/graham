package com.stavros.graham

import android.app.Application
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private const val LIVE_NOTIFICATION_TEXT = "Live conversation active"

// The model is the voice of the assistant rather than the assistant itself: anything that needs the
// user's data or a phone action goes through Stavrobot, whose existing tools and ending checks stay
// on that side. The model's own job is the conversation, relaying answers and ending on goodbye.
private const val SYSTEM_INSTRUCTION =
    "You are the voice of the user's assistant on their phone. Answer simple conversation " +
        "directly yourself. For anything about the user, their data, their memory, reminders, " +
        "messages, or any phone action such as timers, alarms, calls, navigation, music or " +
        "switching to Symphony mode, call " +
        "ask_stavrobot. Pass the user's request to ask_stavrobot in full, without shortening it, " +
        "and read Stavrobot's answer back naturally. Call hang_up when the user says goodbye."

private val ASK_STAVROBOT_DECLARATION = GeminiFunctionDeclaration(
    name = "ask_stavrobot",
    description = "Ask the user's assistant Stavrobot about the user, their data, memory, " +
        "reminders or messages, or to perform any phone action such as setting a timer or alarm, " +
        "calling or messaging someone, navigating, playing music or switching to Symphony mode. " +
        "Pass the user's request in " +
        "full. The result is Stavrobot's answer to read back to the user.",
    parameters = JSONObject()
        .put("type", "object")
        .put(
            "properties",
            JSONObject().put(
                "message",
                JSONObject()
                    .put("type", "string")
                    .put("description", "The user's full request, word for word."),
            ),
        )
        .put("required", JSONArray().put("message")),
)

private val HANG_UP_DECLARATION = GeminiFunctionDeclaration(
    name = "hang_up",
    description = "End the conversation. Call it when the user says goodbye.",
    parameters = JSONObject()
        .put("type", "object")
        .put("properties", JSONObject()),
)

private val LIVE_FUNCTIONS = listOf(ASK_STAVROBOT_DECLARATION, HANG_UP_DECLARATION)

// The Live API takes 16 kHz mono 16-bit PCM; a ShortArray from the recorder is converted to the
// little-endian bytes the client sends.
private fun ShortArray.toLittleEndianPcm(): ByteArray {
    val bytes = ByteArray(size * 2)
    for (index in indices) {
        val sample = this[index].toInt()
        bytes[index * 2] = (sample and 0xFF).toByte()
        bytes[index * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
    }
    return bytes
}

/**
 * The state of Live mode: the full-duplex Gemini conversation, its audio and its two tools.
 *
 * The session owns the audio stack for the whole conversation, unlike chat mode, which starts and
 * stops it around each turn: Gemini decides when the user has finished speaking, and the model's
 * answer plays while the microphone stays open. The phone tools are not offered to Gemini directly;
 * Stavrobot keeps running them and their ending checks, and Live mode closes and runs the ending
 * through the same path chat mode uses.
 */
class LiveViewModel(application: Application) : ConversationViewModelBase(application) {
    private val context = getApplication<Application>()

    private val _state = MutableStateFlow(LiveState.Idle)
    val state: StateFlow<LiveState> = _state.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private var runGeneration = 0
    private var startJob: Job? = null
    private var session: VoiceAudioSession? = null
    private var mediaSession: ConversationMediaSession? = null
    private var geminiClient: GeminiLiveClient? = null
    private var recorder: LiveAudioRecorder? = null

    // Written on the main thread and read by the WebSocket's reader thread for the model's audio.
    @Volatile private var player: LiveAudioPlayer? = null

    // The Stavrobot requests in flight, by Gemini's tool call id, so a cancellation can end the
    // one it names. Touched on the main thread only.
    private val toolJobs = mutableMapOf<String, Job>()

    // The bubble each transcript is appended to until the turn ends. Touched on the main thread only.
    private var currentInputMessageId: Int? = null
    private var currentOutputMessageId: Int? = null

    override val isIdle: Boolean
        get() = _state.value == LiveState.Idle

    init {
        stopAudioForError = {
            geminiClient?.close()
            recorder?.stop()
            player?.release()
            session?.stopAudioForError() ?: false
        }
    }

    override fun cancelRequestForError() {
        startJob?.cancel()
        startJob = null
        toolJobs.values.forEach { it.cancel() }
        toolJobs.clear()
    }

    /**
     * Starts the Live conversation: the audio session and its media session, then the Gemini
     * client and the full-duplex recorder and player.
     */
    fun start() {
        if (_state.value != LiveState.Idle) return
        resetForNewConversation()
        val generation = ++runGeneration
        _rmsLevel.value = 0f
        currentInputMessageId = null
        currentOutputMessageId = null

        val newSession = VoiceAudioSession(
            context = context,
            shouldEndOnHeadsetRemoval = {
                generation == runGeneration && _state.value == LiveState.Live
            },
            onSpeechResult = { _, _ -> },
            onSpeechSegmentEnded = { },
            onBlankTranscript = { },
            onError = { message ->
                if (generation == runGeneration) endWithError("Error: $message")
            },
            onRmsChanged = { },
            onAudioFocusLost = {
                if (generation == runGeneration) {
                    endWithError("Error: Another app took the audio")
                }
            },
            onHeadsetDisconnected = {
                if (generation == runGeneration) {
                    endWithError("Error: The headset was disconnected")
                }
            },
            notificationText = LIVE_NOTIFICATION_TEXT,
            // ask_stavrobot carries chat mode's location tool, so the service needs the location
            // type for a position that is read while the screen is off.
            allowLocation = true,
        )
        session = newSession
        newSession.attach()
        _state.value = LiveState.Live
        mediaSession = ConversationMediaSession(
            context = context,
            canInterrupt = { false },
            onStopConversation = { stopConversation() },
            onInterruptSpeaking = { },
        )

        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            if (!newSession.enterLive()) return@launch
            if (generation != runGeneration || _state.value != LiveState.Live) return@launch

            val client = GeminiLiveClient(
                apiKey = settings.geminiApiKey,
                voice = settings.geminiVoice,
                systemInstruction = SYSTEM_INSTRUCTION,
                functionDeclarations = LIVE_FUNCTIONS,
                listener = LiveListener(generation),
            )
            if (isEndingWithError || _state.value != LiveState.Live) return@launch
            geminiClient = client

            val newPlayer = LiveAudioPlayer { message ->
                if (generation == runGeneration) endWithError("Error: $message")
            }
            player = newPlayer
            newPlayer.start()

            val newRecorder = LiveAudioRecorder(
                onAudioChunk = { samples -> client.sendAudio(samples.toLittleEndianPcm()) },
                onRmsChanged = { level ->
                    if (generation == runGeneration && _state.value == LiveState.Live) {
                        _rmsLevel.value = level
                    }
                },
                onError = { message ->
                    if (generation == runGeneration) endWithError("Error: $message")
                },
            )
            newRecorder.preferredInputDevice = newSession.preferredInputDevice
            recorder = newRecorder
            if (!newRecorder.start()) return@launch
        }
        startJob = job
        job.start()
    }

    override fun enterIdle() {
        releaseLiveResources()
        _state.value = LiveState.Idle
        _rmsLevel.value = 0f
    }

    private fun releaseLiveResources() {
        runGeneration++
        startJob?.cancel()
        startJob = null
        toolJobs.values.forEach { it.cancel() }
        toolJobs.clear()
        geminiClient?.close()
        geminiClient = null
        recorder?.stop()
        recorder = null
        player?.release()
        player = null
        session?.destroy()
        session = null
        mediaSession?.release()
        mediaSession = null
        currentInputMessageId = null
        currentOutputMessageId = null
        _rmsLevel.value = 0f
    }

    private fun handleToolCall(generation: Int, id: String, name: String, arguments: JSONObject) {
        if (generation != runGeneration || _state.value != LiveState.Live) return
        when (name) {
            "hang_up" -> performHangup()
            "ask_stavrobot" -> {
                val message = (arguments.opt("message") as? String)?.trim().orEmpty()
                val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        runAskStavrobot(generation, id, name, message)
                    } finally {
                        toolJobs.remove(id)
                    }
                }
                toolJobs[id] = job
                job.start()
            }
            else -> geminiClient?.sendToolResponse(id, name, "Unknown function: $name")
        }
    }

    private suspend fun CoroutineScope.runAskStavrobot(
        generation: Int,
        id: String,
        name: String,
        message: String,
    ) {
        if (generation != runGeneration || _state.value != LiveState.Live) return
        if (message.isEmpty()) {
            geminiClient?.sendToolResponse(id, name, "No request was given to Stavrobot.")
            return
        }
        val waitingToneJob = if (settings.tonesEnabled) launch { TonePlayer.playWaitingTone() } else null
        try {
            val result = sendChatMessage(message) { }
            waitingToneJob?.cancelAndJoin()
            currentCoroutineContext().ensureActive()
            if (generation != runGeneration || _state.value != LiveState.Live) return
            val ending = result.ending
            if (ending != null) {
                // The ending's own action closes the conversation first, as it does in chat mode,
                // and the call confirmation, if any, lands in this mode's pending call.
                performEnding(ending)
            } else {
                geminiClient?.sendToolResponse(id, name, result.reply)
            }
        } catch (exception: Exception) {
            currentCoroutineContext().ensureActive()
            waitingToneJob?.cancelAndJoin()
            if (exception is CancellationException) throw exception
            if (generation != runGeneration || _state.value != LiveState.Live) return
            // A failed Stavrobot request is reported to Gemini as the tool's result, as a failed
            // chat tool is in chat mode, so the model can tell the user what went wrong without
            // ending the whole Live conversation.
            geminiClient?.sendToolResponse(
                id,
                name,
                exception.message ?: "The request to Stavrobot failed.",
            )
        }
    }

    private fun appendTranscript(generation: Int, text: String, isUser: Boolean) {
        if (generation != runGeneration || _state.value != LiveState.Live) return
        if (text.isEmpty()) return
        val currentId = if (isUser) currentInputMessageId else currentOutputMessageId
        if (currentId == null) {
            val id = addMessage(text, isUser = isUser)
            if (isUser) currentInputMessageId = id else currentOutputMessageId = id
        } else {
            updateMessage(currentId) { message -> message.copy(text = message.text + text) }
        }
    }

    private inner class LiveListener(private val generation: Int) : GeminiLiveListener {
        private fun isCurrent(): Boolean =
            generation == runGeneration && _state.value == LiveState.Live

        override fun onModelAudio(audio: ByteArray) {
            if (!isCurrent()) return
            player?.write(audio)
        }

        override fun onInputTranscript(text: String) {
            viewModelScope.launch {
                appendTranscript(generation, text, isUser = true)
            }
        }

        override fun onOutputTranscript(text: String) {
            viewModelScope.launch {
                appendTranscript(generation, text, isUser = false)
            }
        }

        override fun onToolCall(id: String, name: String, arguments: JSONObject) {
            viewModelScope.launch {
                if (generation != runGeneration || _state.value != LiveState.Live) return@launch
                handleToolCall(generation, id, name, arguments)
            }
        }

        override fun onToolCallCancellation(ids: List<String>) {
            viewModelScope.launch {
                if (generation != runGeneration) return@launch
                ids.forEach { id -> toolJobs.remove(id)?.cancel() }
            }
        }

        override fun onInterrupted() {
            if (!isCurrent()) return
            player?.flush()
        }

        override fun onTurnComplete() {
            viewModelScope.launch {
                if (generation != runGeneration) return@launch
                currentInputMessageId = null
                currentOutputMessageId = null
            }
        }

        override fun onGoAway() {
            viewModelScope.launch {
                if (generation != runGeneration) return@launch
                endWithError("Error: Gemini is closing the session")
            }
        }

        override fun onFailure(message: String) {
            viewModelScope.launch {
                if (generation != runGeneration) return@launch
                endWithError("Error: $message")
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        endingJob?.cancel()
        releaseLiveResources()
    }
}
