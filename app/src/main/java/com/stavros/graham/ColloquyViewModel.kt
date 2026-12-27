package com.stavros.graham

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "ColloquyViewModel"

/** The lifecycle of the one native Colloquy conversation shown on the Conversation screen. */
enum class ColloquyState { Idle, Connecting, Active, Ending }

/**
 * The single native Colloquy conversation: its session, audio, combined tools and typed input.
 *
 * The session's callbacks arrive with the session locked, so they are posted to the main thread in
 * order and checked against the token of the session that is currently live. Stopping or losing the
 * session clears that token and every resource before any accepted ending action runs.
 */
class ColloquyViewModel(application: Application) : AndroidViewModel(application) {
    private val context = getApplication<Application>()
    private val settings = Settings(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val conversation = ColloquyConversation()

    val messages: StateFlow<List<ColloquyMessage>> = conversation.messages
    val liveTranscript: StateFlow<String> = conversation.liveTranscript

    private val _state = MutableStateFlow(ColloquyState.Idle)
    val state: StateFlow<ColloquyState> = _state.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private val _microphoneActive = MutableStateFlow(false)
    val microphoneActive: StateFlow<Boolean> = _microphoneActive.asStateFlow()

    private val _pendingCall = MutableStateFlow<PendingCall?>(null)
    val pendingCall: StateFlow<PendingCall?> = _pendingCall.asStateFlow()

    private val _startSymphonyRequested = MutableStateFlow(false)
    val startSymphonyRequested: StateFlow<Boolean> = _startSymphonyRequested.asStateFlow()

    @Volatile private var runGeneration = 0
    private var activeSessionToken: Any? = null
    private var endingActionToken: Any? = null
    private var activeSession: ColloquySession? = null
    private var activeTools: ColloquyTools? = null
    private var toolOwnership: ColloquyToolOwnership? = null
    private var sessionScope: CoroutineScope? = null
    private var audioSession: VoiceAudioSession? = null
    private var recorder: ColloquyAudioRecorder? = null
    private var recorderCallbacks: AtomicBoolean? = null
    private var player: ColloquyAudioPlayer? = null
    private var startJob: Job? = null
    private var errorJob: Job? = null
    private var lastSpeedTurn = 0
    private var microphoneEnabled = true
    private val awaitingReplyTurns = mutableSetOf<Int>()
    private var localSpeechActive = false
    private var waitingToneJob: Job? = null

    fun start() {
        start(useMicrophone = true)
    }

    /** Starts a manual typed-only conversation after microphone permission was denied. */
    fun startWithoutMicrophone() {
        if (_state.value != ColloquyState.Idle) return
        conversation.addMessage("Error: Microphone permission is not granted", isUser = false)
        start(useMicrophone = false)
    }

    private fun start(useMicrophone: Boolean) {
        if (_state.value != ColloquyState.Idle) return
        microphoneEnabled = useMicrophone
        startJob?.cancel()
        startJob = null
        errorJob?.cancel()
        errorJob = null
        sessionScope?.cancel()
        sessionScope = null
        toolOwnership?.revoke()
        toolOwnership = null
        activeSessionToken = null
        endingActionToken = null
        _pendingCall.value = null
        _startSymphonyRequested.value = false
        _rmsLevel.value = 0f
        _microphoneActive.value = false
        clearAwaitingReplies()
        conversation.resetForSession()

        val generation = ++runGeneration
        _state.value = ColloquyState.Connecting
        val serverAddress = settings.colloquyServerAddress
        val tokenValue = settings.colloquyToken
        try {
            colloquySessionUrl(serverAddress)
            checkColloquyToken(tokenValue)
        } catch (exception: IllegalArgumentException) {
            endWithError(exception.message ?: "Invalid Colloquy settings")
            return
        }

        val sessionToken = Any()
        val ownership = ColloquyToolOwnership()
        toolOwnership = ownership
        val scope = CoroutineScope(
            Dispatchers.IO + SupervisorJob(viewModelScope.coroutineContext[Job]),
        )
        sessionScope = scope
        val tools = try {
            ColloquyTools.forConversation(
                context = context,
                settings = settings,
                scope = scope,
                sendToolResults = { results ->
                    if (generation == runGeneration &&
                        activeSessionToken === sessionToken &&
                        ownership.isActive
                    ) {
                        activeSession?.sendToolResults(results) ?: false
                    } else {
                        false
                    }
                },
                releaseSession = {
                    withContext(Dispatchers.Main.immediate) {
                        releaseForEnding(generation, sessionToken, ownership)
                    }
                },
                ownership = ownership,
                onEndingFailure = { message ->
                    mainHandler.post {
                        if (isActionCallbackValid(generation, sessionToken, ownership)) {
                            reportEndingFailure(message)
                        }
                    }
                },
                onPendingCall = { pending ->
                    mainHandler.post {
                        if (isActionCallbackValid(generation, sessionToken, ownership)) {
                            _pendingCall.value = pending
                        }
                    }
                },
                onSymphonyRequested = {
                    mainHandler.post {
                        if (isActionCallbackValid(generation, sessionToken, ownership)) {
                            _startSymphonyRequested.value = true
                        }
                    }
                },
            )
        } catch (exception: Exception) {
            scope.cancel()
            sessionScope = null
            endWithError(exception.message ?: "Could not build Colloquy tools")
            return
        }
        activeTools = tools

        val audio = VoiceAudioSession(
            context = context,
            shouldEndOnHeadsetRemoval = {
                generation == runGeneration && _state.value != ColloquyState.Idle
            },
            onSpeechResult = { _ -> },
            onSpeechSegmentEnded = { },
            onBlankTranscript = { },
            onError = { message ->
                mainHandler.post {
                    if (generation == runGeneration && _state.value != ColloquyState.Idle) {
                        endWithError(message)
                    }
                }
            },
            onRmsChanged = { },
            onAudioFocusLost = {
                mainHandler.post {
                    if (generation == runGeneration && _state.value != ColloquyState.Idle) {
                        endWithError("Another app took the audio")
                    }
                }
            },
            onHeadsetDisconnected = {
                mainHandler.post {
                    if (generation == runGeneration && _state.value != ColloquyState.Idle) {
                        endWithError("The headset was disconnected")
                    }
                }
            },
            allowLocation = true,
        )
        audioSession = audio
        audio.attach()

        startJob = viewModelScope.launch {
            if (!audio.enterColloquy(useMicrophone = useMicrophone)) return@launch
            if (generation != runGeneration || _state.value != ColloquyState.Connecting) return@launch
            activeSessionToken = sessionToken
            val session = try {
                ColloquySession(
                    serverAddress = serverAddress,
                    token = tokenValue,
                    tools = tools.declarations,
                    listener = SessionListener(generation, sessionToken, ownership),
                )
            } catch (exception: Exception) {
                if (generation == runGeneration) {
                    endWithError(exception.message ?: "Could not start Colloquy")
                }
                return@launch
            }
            if (generation != runGeneration || activeSessionToken !== sessionToken) {
                session.stop()
                return@launch
            }
            activeSession = session
        }
    }

    /** Sends typed input, which is always ordinary text, including `/stop`. */
    fun sendText(text: String): Boolean {
        if (_state.value != ColloquyState.Active || text.isEmpty()) return false
        val session = activeSession ?: return false
        return session.sendText(text)
    }

    fun stopConversation() {
        if (_state.value == ColloquyState.Idle && endingActionToken == null) return
        errorJob?.cancel()
        errorJob = null
        startJob?.cancel()
        startJob = null
        runGeneration++
        activeSessionToken = null
        endingActionToken = null
        val session = activeSession
        activeSession = null
        val tools = activeTools
        activeTools = null
        toolOwnership?.revoke()
        toolOwnership = null
        val scope = sessionScope
        sessionScope = null
        releaseRecorder()
        releasePlayer()
        session?.stop()
        tools?.stop()
        scope?.cancel()
        releaseAudioSession()
        clearAwaitingReplies()
        clearLiveTranscript()
        _state.value = ColloquyState.Idle
    }

    fun canInterruptReply(): Boolean = player?.hasActiveReply == true

    /** Headset Next silences the reply that is playing. */
    fun interruptSpeaking() {
        player?.silenceCurrentReply()
        updateWaitingTone()
    }

    fun confirmPendingCall(alwaysAllow: Boolean) {
        val call = _pendingCall.value ?: return
        _pendingCall.value = null
        if (alwaysAllow) {
            settings.callContactWhitelistNames = settings.callContactWhitelistNames + call.name
        }
        val failure = callContactNumber(context, call.number)
        if (failure != null) reportEndingFailure(failure)
    }

    fun cancelPendingCall() {
        _pendingCall.value = null
    }

    fun clearMessages() {
        conversation.clearMessages()
    }

    fun consumeStartSymphonyRequest(): Boolean {
        if (!_startSymphonyRequested.value) return false
        _startSymphonyRequested.value = false
        return true
    }

    fun reportPermissionDenied() {
        if (_state.value != ColloquyState.Idle) return
        conversation.addMessage("Error: Microphone permission is not granted", isUser = false)
    }

    private fun handleReady(generation: Int, sessionToken: Any) {
        if (generation != runGeneration || activeSessionToken !== sessionToken) return
        val session = activeSession ?: return
        if (_state.value != ColloquyState.Connecting) return
        _state.value = ColloquyState.Active
        val audio = audioSession ?: return
        val callbacksEnabled = AtomicBoolean(true)
        recorderCallbacks = callbacksEnabled
        val newPlayer = ColloquyAudioPlayer(
            speechSpeed = settings.speechSpeed,
            onProgress = { segment, playedMilliseconds, finished ->
                session.sendPlaybackProgress(segment, playedMilliseconds, finished)
            },
            onError = { message ->
                mainHandler.post {
                    if (generation == runGeneration && activeSessionToken === sessionToken) {
                        endWithError(message)
                    }
                }
            },
        )
        player = newPlayer
        lastSpeedTurn = 0
        if (!microphoneEnabled) {
            _microphoneActive.value = false
            return
        }
        val newRecorder = ColloquyAudioRecorder(
            context = context,
            onAudioFrame = { pcm ->
                if (callbacksEnabled.get() &&
                    generation == runGeneration &&
                    activeSessionToken === sessionToken
                ) {
                    session.sendAudio(pcm)
                } else {
                    false
                }
            },
            onPausePlayback = {
                if (callbacksEnabled.get()) newPlayer.pauseForSpeech()
            },
            onSpeechStarted = {
                if (callbacksEnabled.get() &&
                    generation == runGeneration &&
                    activeSessionToken === sessionToken
                ) {
                    session.sendSpeechStarted()
                    mainHandler.post {
                        if (callbacksEnabled.get() &&
                            generation == runGeneration &&
                            activeSessionToken === sessionToken
                        ) {
                            localSpeechActive = true
                            updateWaitingTone()
                        }
                    }
                }
            },
            onSpeechEnded = {
                if (callbacksEnabled.get() &&
                    generation == runGeneration &&
                    activeSessionToken === sessionToken
                ) {
                    session.sendSpeechEnded()
                    mainHandler.post {
                        if (callbacksEnabled.get() &&
                            generation == runGeneration &&
                            activeSessionToken === sessionToken &&
                            _state.value == ColloquyState.Active
                        ) {
                            localSpeechActive = false
                            playStopTone(audio)
                            updateWaitingTone()
                        }
                    }
                }
            },
            onError = { message ->
                mainHandler.post {
                    if (callbacksEnabled.get() &&
                        generation == runGeneration &&
                        activeSessionToken === sessionToken
                    ) {
                        endWithError(message)
                    }
                }
            },
            onRmsChanged = { level ->
                mainHandler.post {
                    if (callbacksEnabled.get() &&
                        generation == runGeneration &&
                        activeSessionToken === sessionToken
                    ) {
                        _rmsLevel.value = level
                    }
                }
            },
        )
        recorder = newRecorder
        newRecorder.preferredInputDevice = audio.preferredInputDevice
        viewModelScope.launch {
            try {
                newRecorder.initialize()
            } catch (exception: CancellationException) {
                newRecorder.destroy()
                throw exception
            } catch (exception: Exception) {
                newRecorder.destroy()
                if (generation == runGeneration && activeSessionToken === sessionToken) {
                    endWithError(exception.message ?: "Speech detection failed")
                }
                return@launch
            }
            if (generation != runGeneration ||
                activeSessionToken !== sessionToken ||
                _state.value != ColloquyState.Active
            ) {
                // A teardown that ran while the detector was loading already destroyed the recorder;
                // this releases a detector that finished loading after that.
                newRecorder.destroy()
                return@launch
            }
            newRecorder.preferredInputDevice = audio.preferredInputDevice
            if (newRecorder.start()) {
                if (generation == runGeneration && activeSessionToken === sessionToken) {
                    _microphoneActive.value = true
                    playStartToneIfEnabled(audio)
                }
            }
        }
    }

    private fun handleServerError(component: ColloquyErrorComponent, message: String) {
        Log.w(TAG, "Colloquy ${component.name} error")
        val shown = message.ifBlank { "Colloquy reported an error" }
        conversation.addMessage("Error: $shown", isUser = false)
        if (component == ColloquyErrorComponent.RECOGNIZER) {
            _microphoneActive.value = false
            _rmsLevel.value = 0f
            localSpeechActive = false
            clearLiveTranscript()
            releaseRecorder()
            updateWaitingTone()
        }
    }

    private fun handleClosed(reason: ColloquyCloseReason) {
        when (reason) {
            ColloquyCloseReason.Stopped -> {
                if (_state.value != ColloquyState.Idle) {
                    stopConversation()
                    conversation.addMessage(reason.message, isUser = false, isItalic = true)
                }
            }
            else -> endWithError(reason.message)
        }
    }

    private fun endWithError(message: String) {
        if (_state.value == ColloquyState.Idle || _state.value == ColloquyState.Ending) return
        val generation = ++runGeneration
        startJob?.cancel()
        startJob = null
        errorJob?.cancel()
        errorJob = null
        activeSessionToken = null
        endingActionToken = null
        val audio = audioSession
        val callModeActive = audio?.stopAudioForError() ?: false
        val session = activeSession
        activeSession = null
        val tools = activeTools
        activeTools = null
        toolOwnership?.revoke()
        toolOwnership = null
        val scope = sessionScope
        sessionScope = null
        releaseRecorder()
        releasePlayer()
        session?.stop()
        tools?.stop()
        scope?.cancel()
        clearAwaitingReplies()
        clearLiveTranscript()
        _state.value = ColloquyState.Ending
        val shown = "Error: ${message.ifBlank { "The conversation failed" }}"
        conversation.addMessage(shown, isUser = false)
        val job = viewModelScope.launch {
            try {
                if (settings.tonesEnabled) TonePlayer.playErrorTone(callModeActive)
            } finally {
                withContext(NonCancellable) {
                    if (generation == runGeneration) {
                        releaseAudioSession(audio)
                        if (_state.value == ColloquyState.Ending) {
                            _state.value = ColloquyState.Idle
                        }
                    }
                }
            }
        }
        errorJob = job
    }

    private fun releaseForEnding(
        generation: Int,
        sessionToken: Any,
        ownership: ColloquyToolOwnership,
    ): Boolean {
        if (generation != runGeneration || activeSessionToken !== sessionToken) return false
        if (!ownership.beginRelease()) return false
        activeSessionToken = null
        val session = activeSession
        activeSession = null
        activeTools = null
        val audio = audioSession
        audioSession = null
        releaseRecorder()
        releasePlayer()
        session?.stop()
        val released = ownership.isReleased
        if (released) endingActionToken = sessionToken
        audio?.destroy()
        clearAwaitingReplies()
        clearLiveTranscript()
        _state.value = ColloquyState.Idle
        if (released) {
            conversation.addMessage("Conversation was stopped", isUser = false, isItalic = true)
            if (settings.tonesEnabled) viewModelScope.launch { TonePlayer.playHangupTone() }
        }
        return released
    }

    private fun playStartToneIfEnabled(audio: VoiceAudioSession) {
        if (!settings.tonesEnabled) return
        val callModeActive = audio.isCallModeConfirmed
        viewModelScope.launch { TonePlayer.playStartTone(callModeActive) }
    }

    private fun playStopTone(audio: VoiceAudioSession) {
        if (!settings.tonesEnabled) return
        val callModeActive = audio.isCallModeConfirmed
        viewModelScope.launch { TonePlayer.playStopTone(callModeActive) }
    }

    private fun reportEndingFailure(message: String) {
        val shown = "Error: ${message.ifBlank { "The ending action failed" }}"
        conversation.addMessage(shown, isUser = false)
        if (settings.tonesEnabled) {
            viewModelScope.launch { TonePlayer.playErrorTone(callModeActive = false) }
        }
    }

    private fun clearLiveTranscript() {
        conversation.onTranscript("", "")
        _microphoneActive.value = false
        _rmsLevel.value = 0f
    }

    private fun updateWaitingTone() {
        val shouldPlay = settings.tonesEnabled &&
            _state.value == ColloquyState.Active &&
            activeSessionToken != null &&
            awaitingReplyTurns.isNotEmpty() &&
            !localSpeechActive &&
            player?.hasActiveReply != true
        if (!shouldPlay) {
            waitingToneJob?.cancel()
            waitingToneJob = null
        } else if (waitingToneJob?.isActive != true) {
            waitingToneJob = viewModelScope.launch { TonePlayer.playWaitingTone() }
        }
    }

    private fun resolveAwaitingTurn(turn: Int) {
        if (awaitingReplyTurns.remove(turn)) updateWaitingTone()
    }

    private fun clearAwaitingReplies() {
        awaitingReplyTurns.clear()
        localSpeechActive = false
        waitingToneJob?.cancel()
        waitingToneJob = null
    }

    private fun isActionCallbackValid(
        generation: Int,
        sessionToken: Any,
        ownership: ColloquyToolOwnership,
    ): Boolean =
        generation == runGeneration &&
            ownership.isReleased &&
            (activeSessionToken === sessionToken || endingActionToken === sessionToken)

    private fun releaseRecorder() {
        recorderCallbacks?.set(false)
        recorderCallbacks = null
        val current = recorder
        recorder = null
        current?.destroy()
    }

    private fun releasePlayer() {
        val current = player
        player = null
        current?.release()
    }

    private fun releaseAudioSession(expected: VoiceAudioSession? = null) {
        val audio = audioSession ?: return
        if (expected != null && audio !== expected) return
        audioSession = null
        audio.destroy()
    }

    override fun onCleared() {
        super.onCleared()
        errorJob?.cancel()
        errorJob = null
        startJob?.cancel()
        startJob = null
        runGeneration++
        activeSessionToken = null
        endingActionToken = null
        val session = activeSession
        activeSession = null
        val tools = activeTools
        activeTools = null
        toolOwnership?.revoke()
        toolOwnership = null
        val scope = sessionScope
        sessionScope = null
        releaseRecorder()
        releasePlayer()
        session?.stop()
        tools?.stop()
        scope?.cancel()
        releaseAudioSession()
        clearAwaitingReplies()
    }

    private inner class SessionListener(
        private val generation: Int,
        private val sessionToken: Any,
        private val ownership: ColloquyToolOwnership,
    ) : ColloquySessionListener {
        private fun dispatch(action: () -> Unit) {
            mainHandler.post {
                if (generation == runGeneration && activeSessionToken === sessionToken) {
                    action()
                }
            }
        }

        override fun onReady() = dispatch { handleReady(generation, sessionToken) }

        override fun onTranscript(stable: String, provisional: String) = dispatch {
            if (_state.value == ColloquyState.Active) {
                conversation.onTranscript(stable, provisional)
            }
        }

        override fun onTurnSubmitted(turn: Int, text: String, source: ColloquyTurnSource) = dispatch {
            if (_state.value == ColloquyState.Active) {
                conversation.onTurnSubmitted(text, source)
                awaitingReplyTurns.add(turn)
                updateWaitingTone()
            }
        }

        override fun onReplyDelta(turn: Int, text: String) = dispatch {
            if (_state.value == ColloquyState.Active) {
                resolveAwaitingTurn(turn)
                conversation.onReplyDelta(turn, text)
            }
        }

        override fun onToolCalls(turn: Int, calls: List<ColloquyToolCall>) = dispatch {
            if (!ownership.isActive) return@dispatch
            if (_state.value == ColloquyState.Active) {
                resolveAwaitingTurn(turn)
                if (ownership.isActive) activeTools?.onToolCalls(turn, calls)
            }
        }

        override fun onReplyEnd(turn: Int) = dispatch {
            if (_state.value == ColloquyState.Active) {
                resolveAwaitingTurn(turn)
            }
        }

        override fun onReplySpoken(turn: Int) = dispatch {
            if (!ownership.isActive) return@dispatch
            if (_state.value == ColloquyState.Active) {
                resolveAwaitingTurn(turn)
                if (ownership.isActive) activeTools?.onReplySpoken(turn)
            }
        }

        override fun onSegmentStart(turn: Int, segment: Int, text: String) = dispatch {
            val currentPlayer = player ?: return@dispatch
            awaitingReplyTurns.remove(turn)
            if (turn != lastSpeedTurn) {
                lastSpeedTurn = turn
                currentPlayer.setSpeechSpeed(settings.speechSpeed)
            }
            currentPlayer.onSegmentStart(turn, segment)
            updateWaitingTone()
        }

        override fun onSegmentEnd(segment: Int) = dispatch {
            player?.onSegmentEnd(segment)
        }

        override fun onAudio(segment: Int, pcm: ByteArray) = dispatch {
            player?.onAudio(segment, pcm)
        }

        override fun onPlaybackResume() = dispatch {
            player?.onPlaybackResume()
        }

        override fun onPlaybackCancel(throughSegment: Int) = dispatch {
            player?.onPlaybackCancel(throughSegment)
            updateWaitingTone()
        }

        override fun onError(component: ColloquyErrorComponent, message: String) = dispatch {
            handleServerError(component, message)
        }

        override fun onClosed(reason: ColloquyCloseReason) {
            ownership.onTransportClosed(reason)
            dispatch { handleClosed(reason) }
        }
    }
}
