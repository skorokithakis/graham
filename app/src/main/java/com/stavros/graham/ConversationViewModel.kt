package com.stavros.graham

import android.app.Application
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

class ConversationViewModel(application: Application) : ConversationViewModelBase(application) {
    private val _state = MutableStateFlow(ConversationState.Idle)
    val state: StateFlow<ConversationState> = _state.asStateFlow()

    // The chat request of the turn in progress. A turn can end while the request is still running
    // (Stop, a listening error, a speech error), and the reply of that abandoned request would
    // otherwise arrive in the next turn, where the Sending check would let it be spoken, so the
    // job is cancelled as soon as the turn is over.
    private var chatRequestJob: Job? = null

    override val isIdle: Boolean
        get() = _state.value == ConversationState.Idle

    override fun cancelRequestForError() {
        chatRequestJob?.cancel()
    }

    fun startListening() {
        if (_state.value != ConversationState.Idle) return
        // A conversation started here takes the phone back from an ending that is still running, so
        // the ending cannot open another app, or report a failure into this conversation, once its
        // first question is being asked. An ending never starts a conversation, so it cannot
        // cancel itself through this.
        resetForNewConversation()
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
                val result = sendChatMessage(trimmedText) { text ->
                    // The loop runs on the IO dispatcher while the conversation's state lives on
                    // the main thread, and the bubbles have to keep their order with the reply
                    // that follows them.
                    withContext(Dispatchers.Main) {
                        addMessage(text.trim(), isUser = false)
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
            addMessage(reply, isUser = false)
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

    // Every end of a turn goes through here, so the request of that turn is cancelled in one place
    // and a late reply or failure cannot be mistaken for the answer of the turn that follows.
    // Cancelling a request that has already returned, or one that is ending with an error, does
    // nothing, so every path can call this.
    override fun enterIdle() {
        chatRequestJob?.cancel()
        _state.value = ConversationState.Idle
    }
}
