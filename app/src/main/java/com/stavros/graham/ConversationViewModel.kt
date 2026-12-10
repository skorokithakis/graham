package com.stavros.graham

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class ConversationViewModel(application: Application) : AndroidViewModel(application) {
    private val _state = MutableStateFlow(ConversationState.Idle)
    val state: StateFlow<ConversationState> = _state.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private var nextMessageId = 0
    private var pendingStop = false
    // The ending that is in progress, if any. Stop cancels it, and a cancelled job is inactive
    // from the moment cancel() is called, so the guard below releases at once even while the old
    // error tone still plays. That keeps a failure in a new conversation from being dropped behind
    // the old ending, and the cancelled coroutine has nothing to clean up when it unwinds.
    private var endingWithErrorJob: Job? = null

    // True while an end with an error is in progress. Later failures arriving meanwhile are
    // dropped, since the conversation is already ending; the chat failure is a separate path and
    // keeps its own message and tone.
    private val isEndingWithError: Boolean
        get() = endingWithErrorJob?.isActive == true

    // The chat request of the turn in progress. A turn can end while the request is still running
    // (Stop, a listening error, a speech error), and the reply of that abandoned request would
    // otherwise arrive in the next turn, where the Sending check would let it be spoken, so the
    // job is cancelled as soon as the turn is over.
    private var chatRequestJob: Job? = null
    private val settings = Settings(application)
    private var chatClient = buildChatClient()
    private var tonesEnabled = settings.tonesEnabled

    /**
     * Stops the audio the screen owns before the error tone, and returns whether a Bluetooth
     * headset is in call mode at that moment.
     *
     * The recorder and the reply playback belong to the screen, and both have to stop before the
     * tone: without the recorder stopped the VAD can ask for a stop tone during it, and a reply
     * would play over it. Only the screen can stop them, so it registers that step here and the
     * one function that ends a conversation with an error works from any caller. The call mode
     * flag has to be read before the state change withdraws call mode, which is why the same
     * step reports it.
     */
    var stopAudioForError: (() -> Boolean)? = null

    private fun buildChatClient(): ChatClient =
        ChatClient(serverUrl = settings.serverUrl, bodyTemplate = settings.bodyTemplate)

    // Rebuilds the ChatClient after settings change so the new URL and template take effect.
    fun reloadSettings() {
        chatClient.shutdown()
        chatClient = buildChatClient()
        tonesEnabled = settings.tonesEnabled
    }

    fun startListening() {
        if (_state.value != ConversationState.Idle) return
        _state.value = ConversationState.Listening
    }

    fun onSpeechResult(text: String, audioFilePath: String?) {
        if (_state.value != ConversationState.Listening) return
        val trimmedText = text.trim()
        _messages.value = _messages.value + ChatMessage(
            id = nextMessageId++,
            text = trimmedText,
            isUser = true,
            audioFilePath = audioFilePath,
        )
        _state.value = ConversationState.Sending
        chatRequestJob = viewModelScope.launch {
            // The waiting tone is a child of the request, so Stop and an end with an error cancel
            // it too. It is also cancelled and joined before the reply is handed on and before a
            // chat failure is reported: the join waits for the loop's ramp-down and for its track
            // to be released, so the reply, the error tone or the next start tone cannot sound
            // over it or start while it still holds the tone mutex.
            val waitingToneJob = if (tonesEnabled) launch { TonePlayer.playWaitingTone() } else null
            try {
                val response = chatClient.sendMessage(trimmedText)
                waitingToneJob?.cancelAndJoin()
                onBotResponse(response)
            } catch (exception: Exception) {
                // ChatClient.sendMessage wraps a blocking call in withContext(Dispatchers.IO),
                // which checks cancellation only when the call returns normally. A call that fails
                // after this turn was abandoned therefore arrives here as an ordinary exception;
                // without this check the abandoned request would add a bubble and could move a
                // later turn out of Sending. A cancellation here also cancels the tone child.
                currentCoroutineContext().ensureActive()
                waitingToneJob?.cancelAndJoin()
                if (exception is CancellationException) throw exception
                addErrorMessage("Error: ${exception.message ?: "Network error"}")
                // The tone has to be over before Listening requests Bluetooth call mode, since a
                // headset can drop a sound that is playing while it switches. The state is checked
                // again because the user may have stopped the conversation meanwhile.
                playErrorTone(callModeActive = false)
                if (_state.value == ConversationState.Sending) {
                    _state.value = ConversationState.Listening
                }
            }
        }
    }

    fun onBotResponse(text: String) {
        if (_state.value != ConversationState.Sending) return
        val trimmedText = text.trim()
        if (trimmedText.lines().any { it.trim() == "/stop" }) {
            val remainingText = trimmedText.lines()
                .filter { it.trim() != "/stop" }
                .joinToString("\n")
                .trim()
            if (remainingText.isNotBlank()) {
                _messages.value = _messages.value + ChatMessage(id = nextMessageId++, text = remainingText, isUser = false)
                pendingStop = true
                _state.value = ConversationState.Speaking
            } else {
                performHangup()
            }
            return
        }
        _messages.value = _messages.value + ChatMessage(id = nextMessageId++, text = trimmedText, isUser = false)
        _state.value = ConversationState.Speaking
    }

    /**
     * Marks the reply [messageId] as one whose audio is still being received, which its bubble
     * shows as a disabled play button with a progress ring around it. Called on the main thread
     * when the reply's recording starts, so a reply that is never spoken is never marked.
     */
    fun onReplyRecordingStarted(messageId: Int) {
        updateMessage(messageId) { it.copy(isAudioPending = true) }
    }

    /**
     * Ends the wait of the reply [messageId] and attaches [audioFilePath] if any audio arrived, so
     * that its bubble can replay it; with no file the button disappears. Called on the main thread
     * when the reply's recording ends.
     *
     * The reply is found by its id rather than as the last bot message, because the file is
     * written once the stream has ended, long after the turn moved on and later messages exist.
     */
    fun onReplyAudioReady(messageId: Int, audioFilePath: String?) {
        updateMessage(messageId) { it.copy(audioFilePath = audioFilePath, isAudioPending = false) }
    }

    // Updates one message in place. A message that is gone, because the conversation was cleared
    // meanwhile, is not brought back.
    private fun updateMessage(messageId: Int, transform: (ChatMessage) -> ChatMessage) {
        val current = _messages.value
        val index = current.indexOfFirst { it.id == messageId }
        if (index == -1) return
        _messages.value = current.toMutableList().also { list ->
            list[index] = transform(list[index])
        }
    }

    /**
     * Stops the reply that is being spoken.
     *
     * The state is left to [onSpeakingDone], which the screen calls once the playback has ended,
     * so that the recorder, Bluetooth call mode and the start tone all follow the one path that
     * every finished reply takes. A hangup the reply asked for is cancelled: the user interrupted
     * the reply to talk, and carrying the hangup out would end the conversation they wanted.
     */
    fun interruptSpeaking() {
        if (_state.value != ConversationState.Speaking) return
        pendingStop = false
    }

    fun onSpeakingDone() {
        if (_state.value != ConversationState.Speaking) return
        // The error tone is playing and the turn is ending, so a reply whose playback the tone
        // cut short must not take the conversation back to Listening underneath it.
        if (isEndingWithError) return
        if (pendingStop) {
            pendingStop = false
            performHangup()
        } else {
            _state.value = ConversationState.Listening
        }
    }

    // The turn tones are played from the caller's coroutine instead of being launched from here,
    // because each one has to be over before the caller's next step: the start tone follows the
    // recorder starting, and the stop tone has to end before the blank-transcript start tone and
    // before the recognizer leaves Listening for Sending.
    // callModeActive says whether the headset is in Bluetooth call mode, which decides where the
    // tone is played.
    suspend fun playStartTone(callModeActive: Boolean) {
        if (tonesEnabled) TonePlayer.playStartTone(callModeActive)
    }

    suspend fun playStopTone(callModeActive: Boolean) {
        if (tonesEnabled) TonePlayer.playStopTone(callModeActive)
    }

    suspend fun playErrorTone(callModeActive: Boolean) {
        if (tonesEnabled) TonePlayer.playErrorTone(callModeActive)
    }

    private fun performHangup() {
        _messages.value = _messages.value + ChatMessage(
            id = nextMessageId++,
            text = "Conversation was stopped",
            isUser = false,
            isItalic = true,
        )
        if (tonesEnabled) viewModelScope.launch { TonePlayer.playHangupTone() }
        enterIdle()
    }

    // Every end of a turn goes through here, so the request of that turn is cancelled in one place
    // and a late reply or failure cannot be mistaken for the answer of the turn that follows. The
    // caller can be the request's own coroutine, when the reply asks for a hangup; cancelling a job
    // does not throw, so that path still reaches the state change below.
    private fun enterIdle() {
        chatRequestJob?.cancel()
        _state.value = ConversationState.Idle
    }

    fun clearMessages() {
        _messages.value = emptyList()
    }

    fun stopConversation() {
        // A Stop while the error tone still plays has to end that ending too. Cancelling it makes
        // isEndingWithError false at once, so a failure in the next conversation is not dropped
        // while the old tone finishes, and its playErrorTone throws on return, so it cannot enter
        // Idle after a later Start. Entering Idle here leaves the conversation clean either way.
        endingWithErrorJob?.cancel()
        enterIdle()
        // A hangup that a reply asked for and that was never spoken is not carried into the next
        // conversation, where its first reply would end it.
        pendingStop = false
    }

    /**
     * Ends the conversation from any state with [message] as a bot message and the error tone.
     *
     * The state is left as it is until the tone has finished. That is what lets the screen stop
     * the recorder or the reply first, and what keeps a Bluetooth headset in call mode while the
     * tone plays; the state change then withdraws call mode and releases the audio focus. Meant
     * to be called on the main thread, like every other state change.
     */
    fun endWithError(message: String) {
        if (_state.value == ConversationState.Idle) return
        if (isEndingWithError) return
        // The chat request is dropped before the tone, so that a reply cannot arrive and take the
        // turn on to Speaking while the tone is playing.
        chatRequestJob?.cancel()
        endingWithErrorJob = viewModelScope.launch {
            val callModeActive = stopAudioForError?.invoke() ?: false
            addErrorMessage(message)
            playErrorTone(callModeActive)
            // A hangup the reply asked for is moot when the reply is being abandoned.
            pendingStop = false
            enterIdle()
        }
    }

    private fun addErrorMessage(message: String) {
        _messages.value = _messages.value + ChatMessage(
            id = nextMessageId++,
            text = message,
            isUser = false,
        )
    }

    override fun onCleared() {
        super.onCleared()
        chatClient.shutdown()
    }
}
