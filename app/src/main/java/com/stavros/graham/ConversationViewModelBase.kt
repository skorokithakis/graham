package com.stavros.graham

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * A call the bot's reply asked for that the user has not allowed before: the contact's display name,
 * the label of the number's type and the number itself. The number is here because it has to be
 * shown and dialled; the bot only ever sent the name.
 */
data class PendingCall(val name: String, val label: String, val number: String)

/**
 * The parts of a spoken conversation shared by chat mode and Live mode: the message list, the
 * chat client and its phone tools, the ending actions and their call confirmation, and the error
 * path. Each mode adds its own state machine and audio on top.
 */
abstract class ConversationViewModelBase(application: Application) : AndroidViewModel(application) {
    protected val settings = Settings(application)

    protected val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    // A call the bot asked for that the user has not allowed before. It waits in Idle, because the
    // reply has been spoken and the conversation ended by the time the tool asks; it is cleared
    // when a conversation starts, so a dialog the user walked away from cannot dial during a later
    // one.
    private val _pendingCall = MutableStateFlow<PendingCall?>(null)
    val pendingCall: StateFlow<PendingCall?> = _pendingCall.asStateFlow()

    protected var nextMessageId = 0
    // The ending a reply asked for, run once the reply has been spoken. Interrupting the reply
    // drops it: the user interrupted to talk, so the conversation must go on.
    protected var pendingEnding: EndingToolCall? = null
    // The ending that is in progress, if any. Stop cancels it, and a cancelled job is inactive
    // from the moment cancel() is called, so the guard below releases at once even while the old
    // error tone still plays. That keeps a failure in a new conversation from being dropped behind
    // the old ending, and the cancelled coroutine has nothing to clean up when it unwinds.
    private var endingWithErrorJob: Job? = null

    // The ending a reply asked for, while it is being carried out. Some endings take as long as a
    // network call (play_song), so a conversation started meanwhile cancels it: an ending that
    // outlived its conversation could open another app or add an error bubble to a conversation
    // whose first question the user is already asking.
    protected var endingJob: Job? = null

    // A reply that asked for Symphony mode. The switch is not made here but by the chat screen's
    // Idle effect, after the chat has released its audio, because both modes share one foreground
    // service: starting Symphony any earlier would race the chat's stopService against Symphony's
    // startForegroundService. A new conversation and a Stop clear it, so a request that outlived
    // the reply it came with cannot open Symphony later.
    private var startSymphonyAfterEnding = false

    // True while an end with an error is in progress. Later failures arriving meanwhile are
    // dropped, since the conversation is already ending; the chat failure is a separate path and
    // keeps its own message and tone.
    protected val isEndingWithError: Boolean
        get() = endingWithErrorJob?.isActive == true

    private var chatClient = buildChatClient()
    // The tools the bot can call on the phone. The hangup is a callback rather than something the
    // screen could carry out, because it ends the turn through this view model's own state. Live
    // mode builds Gemini's direct declarations and calls from the same instances, so a direct tool
    // has the same schema, check and action as the one Stavrobot calls.
    protected val chatTools = ChatTools.forConversation(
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

    /** True when the mode has no conversation in progress, so starting a new one is allowed. */
    protected abstract val isIdle: Boolean

    /** Moves the mode to Idle. The cancellation of the work of the ending turn belongs here. */
    protected abstract fun enterIdle()

    /**
     * Cancels the request of the turn that is ending with an error, before the error tone starts,
     * so that a late answer or tool call cannot act while the conversation is already ending.
     */
    protected open fun cancelRequestForError() {}

    private fun buildChatClient(): ChatClient =
        ChatClient(baseUrl = settings.stavrobotBaseUrl, apiToken = settings.apiToken)

    // Rebuilds the ChatClient after settings change so the new address and token take effect.
    fun reloadSettings() {
        chatClient.shutdown()
        chatClient = buildChatClient()
    }

    protected suspend fun sendChatMessage(
        text: String,
        onIntermediateText: suspend (String) -> Unit,
    ): ChatResult = chatClient.sendMessage(text, chatTools, onIntermediateText)

    /**
     * Clears the state a conversation carries between turns: an ending still running from the
     * previous turn, a call waiting for its confirmation, and a request to switch to Symphony.
     */
    protected fun resetForNewConversation() {
        endingJob?.cancel()
        _pendingCall.value = null
        startSymphonyAfterEnding = false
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

    protected fun addMessage(text: String, isUser: Boolean, isItalic: Boolean = false): Int {
        val id = nextMessageId++
        _messages.value = _messages.value + ChatMessage(
            id = id,
            text = text,
            isUser = isUser,
            isItalic = isItalic,
        )
        return id
    }

    // Updates one message in place. A message that is gone, because the conversation was cleared
    // meanwhile, is not brought back.
    protected fun updateMessage(messageId: Int, transform: (ChatMessage) -> ChatMessage) {
        val current = _messages.value
        val index = current.indexOfFirst { it.id == messageId }
        if (index == -1) return
        _messages.value = current.toMutableList().also { list ->
            list[index] = transform(list[index])
        }
    }

    // An ending tool runs after the conversation has spoken its last words, so it is launched from
    // the main thread rather than awaited: the hangup adds its own message, plays its tone and
    // returns to Idle, and nothing after it needs to wait.
    protected fun performEnding(ending: EndingToolCall) {
        endingJob = viewModelScope.launch {
            // A Stop between the decision and this launch ends the turn, and the ending belongs to
            // the turn it was asked for, so it must not run after that.
            if (isIdle) return@launch
            ending.perform()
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

    protected fun performHangup() {
        addMessage("Conversation was stopped", isUser = false, isItalic = true)
        if (settings.tonesEnabled) viewModelScope.launch { TonePlayer.playHangupTone() }
        enterIdle()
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
        if (isIdle) return
        if (isEndingWithError) return
        // The request is dropped before the tone, so that a reply cannot arrive and take the turn
        // on while the tone is playing.
        cancelRequestForError()
        endingWithErrorJob = viewModelScope.launch {
            val callModeActive = stopAudioForError?.invoke() ?: false
            addErrorMessage(message)
            playErrorTone(callModeActive)
            // An ending the reply asked for is moot when the reply is being abandoned.
            pendingEnding = null
            enterIdle()
        }
    }

    protected fun addErrorMessage(message: String) {
        addMessage(message, isUser = false)
    }

    override fun onCleared() {
        super.onCleared()
        chatClient.shutdown()
    }
}
