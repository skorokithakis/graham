package com.stavros.graham

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A call the bot's reply asked for that the user has not allowed before: the contact's display name,
 * the label of the number's type and the number itself. The number is here because it has to be
 * shown and dialled; the bot only ever sent the name.
 */
data class PendingCall(val name: String, val label: String, val number: String)

class ConversationViewModel(application: Application) : AndroidViewModel(application) {
    private val _state = MutableStateFlow(ConversationState.Idle)
    val state: StateFlow<ConversationState> = _state.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    // A call the bot asked for that the user has not allowed before. It waits in Idle, because the
    // reply has been spoken and the conversation ended by the time the tool asks; it is cleared
    // when a conversation starts, so a dialog the user walked away from cannot dial during a later
    // one.
    private val _pendingCall = MutableStateFlow<PendingCall?>(null)
    val pendingCall: StateFlow<PendingCall?> = _pendingCall.asStateFlow()

    private var nextMessageId = 0
    // The ending a reply asked for, run once the reply has been spoken. Interrupting the reply
    // drops it: the user interrupted to talk, so the conversation must go on.
    private var pendingEnding: EndingToolCall? = null
    // The ending that is in progress, if any. Stop cancels it, and a cancelled job is inactive
    // from the moment cancel() is called, so the guard below releases at once even while the old
    // error tone still plays. That keeps a failure in a new conversation from being dropped behind
    // the old ending, and the cancelled coroutine has nothing to clean up when it unwinds.
    private var endingWithErrorJob: Job? = null

    // The ending a reply asked for, while it is being carried out. Some endings take as long as a
    // network call (play_song), so a conversation started meanwhile cancels it: an ending that
    // outlived its conversation could open another app or add an error bubble to a conversation
    // whose first question the user is already asking.
    private var endingJob: Job? = null

    // A reply that asked for Symphony mode. The switch is not made here but by the chat screen's
    // Idle effect, after the chat has released its audio, because both modes share one foreground
    // service: starting Symphony any earlier would race the chat's stopService against Symphony's
    // startForegroundService. A new conversation and a Stop clear it, so a request that outlived
    // the reply it came with cannot open Symphony later.
    private var startSymphonyAfterEnding = false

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
    // The tools the bot can call on the phone. The hangup is a callback rather than something the
    // screen could carry out, because it ends the turn through this view model's own state.
    private val chatTools = ChatTools.forConversation(
        context = getApplication<Application>(),
        settings = settings,
        endConversation = { performHangup() },
        onEndingFailure = { message -> reportEndingFailure(message) },
        onPendingCall = { pending -> _pendingCall.value = pending },
        onSymphonyRequested = { startSymphonyAfterEnding = true },
    )

    // An ending tool runs after the conversation has ended, so its failure cannot go through
    // endWithError, which does nothing in Idle; it reports itself the same way. The dialog's call
    // fails at the same point, after the reply has been spoken, so it reports the same way.
    private fun reportEndingFailure(message: String) {
        addErrorMessage("Error: $message")
        viewModelScope.launch { playErrorTone(callModeActive = false) }
    }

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
        ChatClient(baseUrl = settings.stavrobotBaseUrl, apiToken = settings.apiToken)

    // Rebuilds the ChatClient after settings change so the new address and token take effect.
    fun reloadSettings() {
        chatClient.shutdown()
        chatClient = buildChatClient()
    }

    fun startListening() {
        if (_state.value != ConversationState.Idle) return
        // A conversation started here takes the phone back from an ending that is still running, so
        // the ending cannot open another app, or report a failure into this conversation, once its
        // first question is being asked. An ending never starts a conversation, so it cannot
        // cancel itself through this.
        endingJob?.cancel()
        _pendingCall.value = null
        startSymphonyAfterEnding = false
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
            val waitingToneJob = if (settings.tonesEnabled) launch { TonePlayer.playWaitingTone() } else null
            try {
                val result = chatClient.sendMessage(trimmedText, chatTools) { text ->
                    // The loop runs on the IO dispatcher while the conversation's state lives on
                    // the main thread, and the bubbles have to keep their order with the reply
                    // that follows them.
                    withContext(Dispatchers.Main) {
                        _messages.value = _messages.value + ChatMessage(
                            id = nextMessageId++,
                            text = text.trim(),
                            isUser = false,
                        )
                    }
                }
                waitingToneJob?.cancelAndJoin()
                onChatResult(result)
            } catch (exception: Exception) {
                // A cancellation reaches the request itself, but a failure can still race one, and
                // an abandoned turn must not add a bubble or move a later turn out of Sending. A
                // cancellation here also cancels the tone child.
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

    private fun onChatResult(result: ChatResult) {
        if (_state.value != ConversationState.Sending) return
        val reply = result.reply.trim()
        if (reply.isNotEmpty()) {
            _messages.value = _messages.value + ChatMessage(id = nextMessageId++, text = reply, isUser = false)
        }
        val ending = result.ending
        if (ending == null) {
            // With nothing to speak the turn goes back to listening rather than entering Speaking,
            // which would read the last bot message: that would be one of the loop's intermediate
            // bubbles, which are shown but not spoken.
            _state.value = if (reply.isEmpty()) ConversationState.Listening else ConversationState.Speaking
            return
        }
        if (reply.isEmpty()) {
            performEnding(ending)
        } else {
            pendingEnding = ending
            _state.value = ConversationState.Speaking
        }
    }

    // An ending tool runs after the conversation has spoken its last words, so it is launched from
    // the main thread rather than awaited: the hangup adds its own message, plays its tone and
    // returns to Idle, and nothing after it needs to wait.
    private fun performEnding(ending: EndingToolCall) {
        endingJob = viewModelScope.launch {
            // A Stop between the decision and this launch ends the turn, and the ending belongs to
            // the turn it was asked for, so it must not run after that.
            if (_state.value == ConversationState.Idle) return@launch
            ending.perform()
        }
    }

    /**
     * Dials the call the confirmation dialog is showing. Always allow also adds the contact's
     * display name to the whitelist, so that the same contact is called without asking next time.
     *
     * The failure has nobody left to tell the bot, so it is reported the way an ending tool's
     * failure is: an error bubble and the error tone. The pending call is cleared first, so the
     * dialog goes away as the phone app comes up, and so that a second tap cannot dial twice.
     */
    fun confirmPendingCall(alwaysAllow: Boolean) {
        val call = _pendingCall.value ?: return
        _pendingCall.value = null
        if (alwaysAllow) {
            settings.callContactWhitelistNames = settings.callContactWhitelistNames + call.name
        }
        val failure = callContactNumber(getApplication<Application>(), call.number)
        if (failure != null) reportEndingFailure(failure)
    }

    fun cancelPendingCall() {
        _pendingCall.value = null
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
     * every finished reply takes. An ending the reply asked for is cancelled: the user interrupted
     * the reply to talk, and carrying the ending out would end the conversation they wanted.
     */
    fun interruptSpeaking() {
        if (_state.value != ConversationState.Speaking) return
        pendingEnding = null
    }

    fun onSpeakingDone() {
        if (_state.value != ConversationState.Speaking) return
        // The error tone is playing and the turn is ending, so a reply whose playback the tone
        // cut short must not take the conversation back to Listening underneath it.
        if (isEndingWithError) return
        val ending = pendingEnding
        pendingEnding = null
        if (ending != null) {
            performEnding(ending)
        } else {
            _state.value = ConversationState.Listening
        }
    }

    // The turn tones are played from the caller's coroutine instead of being launched from here,
    // because each one has to be over before the caller's next step: the start tone follows the
    // recorder starting, and the stop tone has to end before the blank-transcript start tone and
    // before the recognizer leaves Listening for Sending.
    // callModeActive says whether the headset is in Bluetooth call mode, which decides where the
    // tone is played. The setting is read on every call, not cached, so that a change the bot makes
    // by voice takes effect in the conversation that is running.
    suspend fun playStartTone(callModeActive: Boolean) {
        if (settings.tonesEnabled) TonePlayer.playStartTone(callModeActive)
    }

    suspend fun playStopTone(callModeActive: Boolean) {
        if (settings.tonesEnabled) TonePlayer.playStopTone(callModeActive)
    }

    suspend fun playErrorTone(callModeActive: Boolean) {
        if (settings.tonesEnabled) TonePlayer.playErrorTone(callModeActive)
    }

    private fun performHangup() {
        _messages.value = _messages.value + ChatMessage(
            id = nextMessageId++,
            text = "Conversation was stopped",
            isUser = false,
            isItalic = true,
        )
        if (settings.tonesEnabled) viewModelScope.launch { TonePlayer.playHangupTone() }
        enterIdle()
    }

    // Every end of a turn goes through here, so the request of that turn is cancelled in one place
    // and a late reply or failure cannot be mistaken for the answer of the turn that follows.
    // Cancelling a request that has already returned, or one that is ending with an error, does
    // nothing, so every path can call this.
    private fun enterIdle() {
        chatRequestJob?.cancel()
        _state.value = ConversationState.Idle
    }

    fun clearMessages() {
        _messages.value = emptyList()
    }

    /**
     * Whether the conversation that has just ended asked for Symphony mode, clearing the request so
     * that it is honoured once. The chat screen asks this from its Idle effect, after it has
     * released the chat's audio: Symphony starts a foreground service of its own, so the two starts
     * cannot be left to race.
     */
    fun consumeStartSymphonyRequest(): Boolean {
        val requested = startSymphonyAfterEnding
        startSymphonyAfterEnding = false
        return requested
    }

    fun stopConversation() {
        // A Stop while the error tone still plays has to end that ending too. Cancelling it makes
        // isEndingWithError false at once, so a failure in the next conversation is not dropped
        // while the old tone finishes, and its playErrorTone throws on return, so it cannot enter
        // Idle after a later Start. Entering Idle here leaves the conversation clean either way.
        endingWithErrorJob?.cancel()
        enterIdle()
        // An ending that a reply asked for and that was never spoken is not carried into the next
        // conversation, where its first reply would end it.
        pendingEnding = null
        // Nor is a switch to Symphony, which would take the screen away from the conversation the
        // user has just started again.
        startSymphonyAfterEnding = false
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
            // An ending the reply asked for is moot when the reply is being abandoned.
            pendingEnding = null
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
