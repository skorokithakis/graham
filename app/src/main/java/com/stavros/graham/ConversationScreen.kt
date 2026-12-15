package com.stavros.graham

import android.Manifest
import android.media.MediaPlayer
import android.os.Build
import com.stavros.graham.stripMarkdown
import android.media.AudioAttributes
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException

private const val TAG = "ConversationScreen"

// The alpha Material gives the content of a disabled button, used here because the waiting button
// is drawn rather than disabled.
private const val DISABLED_CONTENT_ALPHA = 0.38f

// The Pause icon is not in material-icons-core, only in the ~4 MB extended artifact.
// Two filled rectangles on a 24×24 viewport match the standard Material pause glyph exactly.
private val PauseIcon: ImageVector = ImageVector.Builder(
    name = "Pause",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black)) {
        moveTo(6f, 19f)
        horizontalLineToRelative(4f)
        verticalLineTo(5f)
        horizontalLineTo(6f)
        verticalLineToRelative(14f)
        close()
    }
    path(fill = SolidColor(Color.Black)) {
        moveTo(14f, 19f)
        horizontalLineToRelative(4f)
        verticalLineTo(5f)
        horizontalLineTo(14f)
        verticalLineToRelative(14f)
        close()
    }
}.build()

/**
 * @param autoStartRequested true when the activity was launched or re-delivered with
 * ACTION_VOICE_COMMAND and the conversation has not been started for it yet.
 * @param onAutoStartConsumed called by this screen as soon as the request has been handled,
 * whether or not a conversation was started, so the trigger fires exactly once.
 * @param onStartSymphony called by the Start Symphony button in Idle; the activity routes to the
 * Symphony destination and asks that screen to start its voice mode.
 */
@Composable
fun ConversationScreen(
    conversationViewModel: ConversationViewModel = viewModel(),
    liveViewModel: LiveViewModel = viewModel(),
    autoStartRequested: Boolean = false,
    onAutoStartConsumed: () -> Unit = {},
    onStartSymphony: () -> Unit = {},
) {
    val state by conversationViewModel.state.collectAsState()
    val messages by conversationViewModel.messages.collectAsState()
    val pendingCall by conversationViewModel.pendingCall.collectAsState()
    val liveState by liveViewModel.state.collectAsState()
    val liveMessages by liveViewModel.messages.collectAsState()
    val livePendingCall by liveViewModel.pendingCall.collectAsState()
    val liveRmsLevel by liveViewModel.rmsLevel.collectAsState()
    val context = LocalContext.current

    var rmsLevel by remember { mutableFloatStateOf(0f) }
    var speechReady by remember { mutableStateOf(false) }
    var replayPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var playingMessageId by remember { mutableStateOf<Int?>(null) }
    var isPlaybackPaused by remember { mutableStateOf(false) }
    // Which mode's transcript the screen shows. Live becomes the shown mode when it starts and
    // stays until chat or Live starts again, so the error or "Conversation was stopped" bubble of
    // a Live conversation that returned to Idle remains readable.
    var showingLive by remember { mutableStateOf(false) }
    var pendingLiveStart by remember { mutableStateOf(false) }

    val voiceAudioSession = remember {
        VoiceAudioSession(
            context = context,
            shouldEndOnHeadsetRemoval = {
                conversationViewModel.state.value != ConversationState.Idle
            },
            onSpeechResult = { text, audioFilePath ->
                rmsLevel = 0f
                conversationViewModel.onSpeechResult(text, audioFilePath)
            },
            onSpeechSegmentEnded = { callModeActive ->
                conversationViewModel.playStopTone(callModeActive)
            },
            onBlankTranscript = { callModeActive ->
                conversationViewModel.playStartTone(callModeActive)
            },
            onError = { error ->
                Log.w(TAG, "Speech error: $error")
                rmsLevel = 0f
                conversationViewModel.endWithError("Error: $error")
            },
            onRmsChanged = { rms -> rmsLevel = rms },
            onAudioFocusLost = {
                conversationViewModel.endWithError("Error: Another app took the audio")
            },
            onHeadsetDisconnected = {
                conversationViewModel.endWithError("Error: The headset was disconnected")
            },
            // Chat mode's foreground service claims the location type so its location tool works
            // while the screen is off.
            allowLocation = true,
        )
    }

    val sonioxTts = remember {
        SonioxTts(
            context = context,
            onReplyRecordingStarted = conversationViewModel::onReplyRecordingStarted,
            onReplyAudioReady = conversationViewModel::onReplyAudioReady,
        )
    }

    // The view model clears a hangup the reply asked for before the playback is cut, so the reply
    // ends through the same path as a reply that was heard to the end and the turn goes on to
    // Listening instead of ending. Only the sound is cut: an interrupted reply keeps downloading,
    // so its bubble can play the whole of it once the stream has ended.
    val interruptSpeaking = {
        conversationViewModel.interruptSpeaking()
        sonioxTts.stopPlayback()
    }

    val mediaSessionActive = state != ConversationState.Idle
    // One session per conversation: an inactive session that is registered can still be the one
    // Android picks for media keys, which would take the Play button from the music app in Idle.
    DisposableEffect(mediaSessionActive) {
        val mediaSession = if (mediaSessionActive) {
            ConversationMediaSession(
                context = context,
                canInterrupt = { conversationViewModel.state.value == ConversationState.Speaking },
                onStopConversation = { conversationViewModel.stopConversation() },
                onInterruptSpeaking = interruptSpeaking,
            )
        } else {
            null
        }
        onDispose { mediaSession?.release() }
    }

    DisposableEffect(Unit) {
        // The headset callback lives as long as the screen and destroy() unregisters it. The error
        // tone has to come after the recorder or the reply has stopped and, while the screen is
        // still in Listening, before the end of the turn withdraws Bluetooth call mode, so the view
        // model asks the screen for that step.
        voiceAudioSession.attach()
        conversationViewModel.stopAudioForError = {
            // The sound of the reply has to end before the tone. Its recording goes on receiving
            // the rest of the stream, so the reply is still attached in full afterwards.
            sonioxTts.stopPlayback()
            voiceAudioSession.stopAudioForError()
        }
        onDispose {
            conversationViewModel.stopAudioForError = null
            replayPlayer?.stop()
            replayPlayer?.release()
            replayPlayer = null
            sonioxTts.stopPlayback()
            sonioxTts.abortRecordings()
            sonioxTts.closeConnection()
            voiceAudioSession.destroy()
        }
    }

    // Initialize the speech recognizer once on first composition.
    LaunchedEffect(Unit) {
        try {
            voiceAudioSession.initialize()
            speechReady = true
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
            Log.e(TAG, "Speech recognizer initialization failed", exception)
        }
    }

    // React to state transitions: start/stop the recognizer and drive TTS.
    // speechReady is included as a key so this re-runs once initialization completes,
    // and the early return prevents startListening() from being called before the
    // recognizer is ready.
    LaunchedEffect(state, speechReady) {
        if (!speechReady) return@LaunchedEffect
        when (state) {
            ConversationState.Listening -> {
                replayPlayer?.stop()
                replayPlayer?.release()
                replayPlayer = null
                playingMessageId = null
                isPlaybackPaused = false
                // The turn is over by the time the app listens again, also when it comes from
                // Sending because the chat request failed, so the connection of that turn is
                // closed here.
                sonioxTts.closeConnection()
                // The session reports a start that did not happen through its error callback, which
                // ends the turn, so there is nothing left to do here.
                if (!voiceAudioSession.enterListening()) {
                    return@LaunchedEffect
                }
            }
            ConversationState.Speaking -> {
                replayPlayer?.stop()
                replayPlayer?.release()
                replayPlayer = null
                playingMessageId = null
                isPlaybackPaused = false
                voiceAudioSession.leaveListening()
                val reply = messages.lastOrNull { !it.isUser }
                if (reply != null) {
                    try {
                        // The reply's file is attached by its recording, which can be long after
                        // this returns when the reply is interrupted.
                        sonioxTts.speak(stripMarkdown(reply.text), reply.id)
                        conversationViewModel.onSpeakingDone()
                    } catch (exception: Exception) {
                        if (exception is CancellationException) throw exception
                        Log.e(TAG, "TTS speak failed", exception)
                        conversationViewModel.endWithError("Error speaking response: ${exception.message ?: "Unknown error"}")
                    }
                } else {
                    Log.w(TAG, "Speaking state entered but no bot message found")
                    conversationViewModel.onSpeakingDone()
                }
            }
            ConversationState.Sending -> {
                replayPlayer?.stop()
                replayPlayer?.release()
                replayPlayer = null
                playingMessageId = null
                isPlaybackPaused = false
                voiceAudioSession.leaveListening()
                // The connection is opened here, while the chat server is still working on the
                // reply, so that the time it takes to connect is not added to the time until the
                // reply is heard. It sends a keepalive while it waits, because Soniox closes a
                // connection that has sent nothing for 40 seconds.
                sonioxTts.openConnection()
            }
            ConversationState.Idle -> {
                voiceAudioSession.leaveListening()
                // Only the sound ends here. A reply that was interrupted is still arriving, and
                // replay is only offered in Idle, so the Stop that precedes a replay must not cut
                // its recording short.
                sonioxTts.stopPlayback()
                sonioxTts.closeConnection()
                voiceAudioSession.releaseAudio()
                // A reply that asked to switch to Symphony is honoured only here, once the chat's
                // own service, call mode and audio focus are released: both modes share the one
                // foreground service, and Symphony's start would otherwise race this release's
                // stopService.
                if (conversationViewModel.consumeStartSymphonyRequest()) {
                    onStartSymphony()
                }
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        // RECORD_AUDIO is the only permission a conversation needs. The location, phone and
        // contacts permissions are for the bot's tools, and BLUETOOTH_CONNECT only decides where the
        // sound goes, so any of those being denied still starts the conversation.
        if (results[Manifest.permission.RECORD_AUDIO] == true) {
            if (pendingLiveStart) {
                showingLive = true
                liveViewModel.start()
            } else {
                conversationViewModel.startListening()
            }
        } else {
            Log.w(TAG, "RECORD_AUDIO permission denied; not starting conversation")
        }
        pendingLiveStart = false
    }

    val conversationPermissions = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.CALL_PHONE)
        add(Manifest.permission.READ_CONTACTS)
        // BLUETOOTH_CONNECT is a runtime permission only on API 31+.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }.toTypedArray()

    val startConversation = {
        pendingLiveStart = false
        showingLive = false
        permissionLauncher.launch(conversationPermissions)
    }

    val startLive = {
        pendingLiveStart = true
        permissionLauncher.launch(conversationPermissions)
    }

    // A Bluetooth VOICE_COMMAND launch goes through the same permission request as the Start
    // button, so the prompt appears if needed and nothing listens without RECORD_AUDIO. The
    // request is consumed before the state check, because a running conversation must not be
    // restarted later (e.g. after rotation) from a trigger that was already handled.
    LaunchedEffect(autoStartRequested) {
        if (!autoStartRequested) return@LaunchedEffect
        onAutoStartConsumed()
        // The headset's assistant command starts Live mode, the user's choice of default since
        // SYM-507; chat mode is still the Start button.
        if (state == ConversationState.Idle && liveState == LiveState.Idle) {
            startLive()
        }
    }

    LaunchedEffect(liveState) {
        if (liveState == LiveState.Live) {
            showingLive = true
        } else if (liveViewModel.consumeStartSymphonyRequest()) {
            onStartSymphony()
        }
    }

    LaunchedEffect(state) {
        if (state != ConversationState.Idle) {
            showingLive = false
        }
    }

    val listState = rememberLazyListState()
    val displayedMessages = if (showingLive) liveMessages else messages

    // Index 0 of the reversed list is the newest message, and the newest item sits at the
    // bottom edge, so scrolling to it reveals the end of a reply taller than the screen
    // rather than its first line.
    LaunchedEffect(displayedMessages.size, showingLive) {
        if (displayedMessages.isNotEmpty()) {
            listState.animateScrollToItem(0)
        }
    }

    // While the reply is spoken it has no audio file yet, so the bubble of the last bot message
    // is the one whose play button becomes the pause button. Live messages have no reply button.
    val speakingMessageId = if (!showingLive && state == ConversationState.Speaking) {
        messages.lastOrNull { !it.isUser }?.id
    } else {
        null
    }

    // The Scaffold in MainActivity already applies innerPadding (top bar + nav bar) to
    // the wrapping Surface, so no additional system-bar inset handling is needed here.
    Column(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            // Arrangement.spacedBy aligns to the top by default, even with reverseLayout, so a
            // short conversation would sit at the top of the screen. Bottom alignment keeps it
            // next to the status bar, like a chat app.
            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Bottom),
            // Anchored to the bottom so a shrinking viewport keeps the newest message's end
            // visible: the StatusBar grows by the waveform in Listening, which would otherwise
            // hide the tail of the last message. Items are reversed to keep the reading order
            // oldest at the top, newest at the bottom.
            reverseLayout = true,
        ) {
            items(displayedMessages.asReversed(), key = { it.id }) { message ->
                MessageBubble(
                    message = message,
                    conversationState = state,
                    isBeingSpoken = message.id == speakingMessageId,
                    onInterruptSpeaking = interruptSpeaking,
                    replayPlayer = replayPlayer,
                    onReplayPlayerChanged = { replayPlayer = it },
                    playingMessageId = playingMessageId,
                    onPlayingMessageIdChanged = { playingMessageId = it },
                    isPlaybackPaused = isPlaybackPaused,
                    onIsPlaybackPausedChanged = { isPlaybackPaused = it },
                )
            }
        }

        HorizontalDivider()
        val liveActive = liveState == LiveState.Live
        val statusText = if (liveActive) {
            "Live..."
        } else {
            when (state) {
                ConversationState.Idle -> "Idle"
                ConversationState.Listening -> "Listening..."
                ConversationState.Sending -> "Thinking..."
                ConversationState.Speaking -> "Speaking..."
            }
        }
        StatusBar(
            statusText = statusText,
            rmsLevel = if (liveActive) liveRmsLevel else rmsLevel,
            showWaveform = liveActive || (!showingLive && state == ConversationState.Listening),
        )
        HorizontalDivider()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state == ConversationState.Idle && liveState == LiveState.Idle) {
                Button(
                    onClick = startConversation,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 56.dp),
                ) {
                    Text("Start", style = MaterialTheme.typography.titleSmall)
                }
                // Symphony runs on its own screen, because leaving that screen ends it, so this
                // button only asks the activity to route there and start the mode from there.
                Button(
                    onClick = onStartSymphony,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 56.dp),
                ) {
                    Text("Start Symphony", style = MaterialTheme.typography.titleSmall)
                }
                Button(
                    onClick = startLive,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 56.dp),
                ) {
                    Text("Start Live", style = MaterialTheme.typography.titleSmall)
                }
            } else {
                Button(
                    onClick = {
                        if (liveState != LiveState.Idle) {
                            liveViewModel.stopConversation()
                        } else {
                            conversationViewModel.stopConversation()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp),
                ) {
                    Text("Stop", style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }

    // The app's only dialog. A call the bot asked for that the user has not allowed before waits
    // for a tap here, in Idle, because the reply has been spoken and the conversation has ended by
    // the time the tool asks. The number is shown with the label of its type so the call can be
    // checked without it being read aloud.
    val call = if (showingLive) livePendingCall else pendingCall
    if (call != null) {
        val confirmCall = { alwaysAllow: Boolean ->
            if (showingLive) {
                liveViewModel.confirmPendingCall(alwaysAllow)
            } else {
                conversationViewModel.confirmPendingCall(alwaysAllow)
            }
        }
        val cancelCall = {
            if (showingLive) {
                liveViewModel.cancelPendingCall()
            } else {
                conversationViewModel.cancelPendingCall()
            }
        }
        AlertDialog(
            onDismissRequest = { cancelCall() },
            title = { Text("Call ${call.name}?") },
            text = { Text("${call.label}: ${call.number}") },
            confirmButton = {
                // Call and Always allow are both confirmations of the same call, so they share the
                // slot; Cancel sits in the dismiss slot, where a dialog's way out belongs.
                Row {
                    TextButton(
                        onClick = { confirmCall(false) },
                    ) {
                        Text("Call")
                    }
                    // The whitelist holds one display name per line, so a name with a line break in
                    // it would be stored as two broken entries that never match. The call can still
                    // be made this once.
                    if (!call.name.contains('\n') && !call.name.contains('\r')) {
                        TextButton(
                            onClick = { confirmCall(true) },
                        ) {
                            Text("Always allow")
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { cancelCall() }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun MessageBubble(
    message: ChatMessage,
    conversationState: ConversationState,
    isBeingSpoken: Boolean,
    onInterruptSpeaking: () -> Unit,
    replayPlayer: MediaPlayer?,
    onReplayPlayerChanged: (MediaPlayer?) -> Unit,
    playingMessageId: Int?,
    onPlayingMessageIdChanged: (Int?) -> Unit,
    isPlaybackPaused: Boolean,
    onIsPlaybackPausedChanged: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (message.isUser) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Bottom,
    ) {
        if (message.isUser && message.audioFilePath != null) {
            PlayButton(
                messageId = message.id,
                audioFilePath = message.audioFilePath,
                isAudioPending = false,
                isBeingSpoken = false,
                onInterruptSpeaking = onInterruptSpeaking,
                conversationState = conversationState,
                replayPlayer = replayPlayer,
                onReplayPlayerChanged = onReplayPlayerChanged,
                playingMessageId = playingMessageId,
                onPlayingMessageIdChanged = onPlayingMessageIdChanged,
                isPlaybackPaused = isPlaybackPaused,
                onIsPlaybackPausedChanged = onIsPlaybackPausedChanged,
            )
        }
        Box(
            modifier = Modifier
                .widthIn(max = 300.dp)
                .background(
                    color = if (message.isUser) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                    shape = RoundedCornerShape(16.dp),
                )
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            if (!message.isUser && !message.isItalic) {
                MarkdownText(
                    content = message.text,
                    textColor = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            } else {
                Text(
                    text = message.text,
                    color = if (message.isUser) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    },
                    fontStyle = if (message.isItalic) FontStyle.Italic else null,
                )
            }
        }
        if (!message.isUser && (message.audioFilePath != null || message.isAudioPending || isBeingSpoken)) {
            PlayButton(
                messageId = message.id,
                audioFilePath = message.audioFilePath,
                isAudioPending = message.isAudioPending,
                isBeingSpoken = isBeingSpoken,
                onInterruptSpeaking = onInterruptSpeaking,
                conversationState = conversationState,
                replayPlayer = replayPlayer,
                onReplayPlayerChanged = onReplayPlayerChanged,
                playingMessageId = playingMessageId,
                onPlayingMessageIdChanged = onPlayingMessageIdChanged,
                isPlaybackPaused = isPlaybackPaused,
                onIsPlaybackPausedChanged = onIsPlaybackPausedChanged,
            )
        }
    }
}

@Composable
private fun PlayButton(
    messageId: Int,
    audioFilePath: String?,
    isAudioPending: Boolean,
    isBeingSpoken: Boolean,
    onInterruptSpeaking: () -> Unit,
    conversationState: ConversationState,
    replayPlayer: MediaPlayer?,
    onReplayPlayerChanged: (MediaPlayer?) -> Unit,
    playingMessageId: Int?,
    onPlayingMessageIdChanged: (Int?) -> Unit,
    isPlaybackPaused: Boolean,
    onIsPlaybackPausedChanged: (Boolean) -> Unit,
) {
    val isThisMessagePlaying = playingMessageId == messageId
    val showPause = isBeingSpoken || (isThisMessagePlaying && !isPlaybackPaused)

    if (isAudioPending && !isBeingSpoken) {
        // The reply's audio is still arriving. The ring sits where the button will be and is the
        // same 36 dp, so the bubble does not move when the file is attached, and the play icon
        // inside shows what the button is going to be.
        Box(
            modifier = Modifier.size(36.dp),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(36.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.outline,
            )
            Icon(
                imageVector = Icons.Filled.PlayArrow,
                contentDescription = "The audio of the reply is still arriving",
                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA),
            )
        }
        return
    }

    IconButton(
        enabled = isBeingSpoken || conversationState == ConversationState.Idle,
        onClick = {
            when {
                isBeingSpoken -> onInterruptSpeaking()
                isThisMessagePlaying && !isPlaybackPaused -> {
                    replayPlayer?.pause()
                    onIsPlaybackPausedChanged(true)
                }
                isThisMessagePlaying && isPlaybackPaused -> {
                    replayPlayer?.start()
                    onIsPlaybackPausedChanged(false)
                }
                else -> {
                    // A different message (or no message) was playing; stop it and start fresh.
                    replayPlayer?.stop()
                    replayPlayer?.release()
                    onReplayPlayerChanged(null)
                    onPlayingMessageIdChanged(null)
                    onIsPlaybackPausedChanged(false)

                    // The button of the reply being spoken has no audio file until the playback
                    // ends, hence the null check.
                    if (audioFilePath != null && java.io.File(audioFilePath).exists()) {
                        val player = MediaPlayer().apply {
                            setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build(),
                            )
                            setDataSource(audioFilePath)
                            prepare()
                            setOnCompletionListener {
                                it.release()
                                onReplayPlayerChanged(null)
                                onPlayingMessageIdChanged(null)
                                onIsPlaybackPausedChanged(false)
                            }
                            start()
                        }
                        onReplayPlayerChanged(player)
                        onPlayingMessageIdChanged(messageId)
                    }
                }
            }
        },
        modifier = Modifier.size(36.dp),
    ) {
        Icon(
            imageVector = if (showPause) PauseIcon else Icons.Filled.PlayArrow,
            contentDescription = when {
                isBeingSpoken -> "Stop the reply"
                showPause -> "Pause audio"
                else -> "Replay audio"
            },
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StatusBar(statusText: String, rmsLevel: Float, showWaveform: Boolean) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (showWaveform) {
                WaveformIndicator(rmsLevel = rmsLevel)
            }
        }
    }
}
