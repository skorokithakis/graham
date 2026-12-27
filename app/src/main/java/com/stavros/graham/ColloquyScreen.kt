package com.stavros.graham

import android.Manifest
import android.os.Build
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

private const val TAG = "ColloquyScreen"

/**
 * @param autoStartRequested true when the activity was launched or re-delivered with
 * ACTION_VOICE_COMMAND and the conversation has not been started for it yet.
 * @param onAutoStartConsumed called by this screen as soon as the request has been handled,
 * whether or not a conversation was started, so the trigger fires exactly once.
 * @param onStartSymphony called by the Start Symphony button in Idle and by the accepted
 * start_symphony tool; the activity routes to the Symphony destination and asks that screen to
 * start its voice mode.
 */
@Composable
fun ColloquyScreen(
    colloquyViewModel: ColloquyViewModel = viewModel(),
    autoStartRequested: Boolean = false,
    onAutoStartConsumed: () -> Unit = {},
    onStartSymphony: () -> Unit = {},
) {
    val state by colloquyViewModel.state.collectAsState()
    val messages by colloquyViewModel.messages.collectAsState()
    val liveTranscript by colloquyViewModel.liveTranscript.collectAsState()
    val pendingCall by colloquyViewModel.pendingCall.collectAsState()
    val rmsLevel by colloquyViewModel.rmsLevel.collectAsState()
    val microphoneActive by colloquyViewModel.microphoneActive.collectAsState()
    val startSymphonyRequested by colloquyViewModel.startSymphonyRequested.collectAsState()
    val context = LocalContext.current
    var typedInput by remember { mutableStateOf("") }
    var autoStartPending by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val wasAutoStart = autoStartPending
        autoStartPending = false
        // RECORD_AUDIO is the only permission a conversation needs. The location, phone and
        // contacts permissions are for the bot's tools, and BLUETOOTH_CONNECT only decides where the
        // sound goes, so any of those being denied still starts the conversation.
        if (results[Manifest.permission.RECORD_AUDIO] == true) {
            colloquyViewModel.start()
        } else if (wasAutoStart) {
            Log.w(TAG, "RECORD_AUDIO permission denied; not starting headset voice conversation")
            colloquyViewModel.reportPermissionDenied()
        } else {
            Log.w(TAG, "RECORD_AUDIO permission denied; starting typed-only conversation")
            colloquyViewModel.startWithoutMicrophone()
        }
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

    LaunchedEffect(autoStartRequested) {
        if (!autoStartRequested) return@LaunchedEffect
        onAutoStartConsumed()
        if (state == ColloquyState.Idle) {
            autoStartPending = true
            permissionLauncher.launch(conversationPermissions)
        }
    }

    LaunchedEffect(startSymphonyRequested) {
        if (startSymphonyRequested) {
            colloquyViewModel.consumeStartSymphonyRequest()
            onStartSymphony()
        }
    }

    LaunchedEffect(state) {
        if (state == ColloquyState.Idle) {
            typedInput = ""
        }
    }

    val mediaSessionActive = state != ColloquyState.Idle
    DisposableEffect(mediaSessionActive) {
        val mediaSession = if (mediaSessionActive) {
            ConversationMediaSession(
                context = context,
                canInterrupt = { colloquyViewModel.canInterruptReply() },
                onStopConversation = { colloquyViewModel.stopConversation() },
                onInterruptSpeaking = { colloquyViewModel.interruptSpeaking() },
            )
        } else {
            null
        }
        onDispose { mediaSession?.release() }
    }

    LaunchedEffect(messages.size, liveTranscript.isNotEmpty()) {
        if (messages.isNotEmpty() || liveTranscript.isNotEmpty()) {
            listState.animateScrollToItem(0)
        }
    }

    val statusText = when (state) {
        ColloquyState.Idle -> "Idle"
        ColloquyState.Connecting -> "Connecting..."
        ColloquyState.Active -> if (microphoneActive) "Listening..." else "Microphone off"
        ColloquyState.Ending -> "Ending..."
    }

    // The Scaffold in MainActivity already applies innerPadding (top bar + nav bar) to
    // the wrapping Surface, so no additional system-bar inset handling is needed here.
    Column(modifier = Modifier.fillMaxSize().imePadding()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Bottom),
            reverseLayout = true,
        ) {
            if (liveTranscript.isNotEmpty()) {
                item(key = "live-transcript") {
                    LiveTranscriptBubble(text = liveTranscript)
                }
            }
            items(messages.asReversed(), key = { message -> message.id }) { message ->
                MessageBubble(message = message)
            }
        }

        HorizontalDivider()
        StatusBar(
            statusText = statusText,
            rmsLevel = rmsLevel,
            showWaveform = state == ColloquyState.Active && microphoneActive,
        )

        if (state != ColloquyState.Idle) {
            HorizontalDivider()
            TypedInputRow(
                value = typedInput,
                onValueChange = { typedInput = it },
                enabled = state == ColloquyState.Active,
                onSend = {
                    val text = typedInput.trim()
                    if (text.isNotEmpty() && colloquyViewModel.sendText(text)) {
                        typedInput = ""
                    }
                },
            )
        }

        HorizontalDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state == ColloquyState.Idle) {
                Button(
                    onClick = {
                        autoStartPending = false
                        permissionLauncher.launch(conversationPermissions)
                    },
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
            } else {
                Button(
                    onClick = { colloquyViewModel.stopConversation() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp),
                ) {
                    Text("Stop", style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }

    // A call the bot asked for that the user has not allowed before waits for a tap here, in Idle,
    // because the reply has been spoken and the conversation has ended by the time the tool asks.
    val call = pendingCall
    if (call != null) {
        AlertDialog(
            onDismissRequest = { colloquyViewModel.cancelPendingCall() },
            title = { Text("Call ${call.name}?") },
            text = { Text("${call.label}: ${call.number}") },
            confirmButton = {
                Row {
                    TextButton(onClick = { colloquyViewModel.confirmPendingCall(false) }) {
                        Text("Call")
                    }
                    // The whitelist holds one display name per line, so a name with a line break in
                    // it would be stored as two broken entries that never match. The call can still
                    // be made this once.
                    if (!call.name.contains('\n') && !call.name.contains('\r')) {
                        TextButton(onClick = { colloquyViewModel.confirmPendingCall(true) }) {
                            Text("Always allow")
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { colloquyViewModel.cancelPendingCall() }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun TypedInputRow(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    onSend: () -> Unit,
) {
    val sendEnabled = enabled && value.isNotBlank()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            modifier = Modifier.weight(1f),
            label = { Text("Message") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { if (sendEnabled) onSend() }),
        )
        Button(
            onClick = onSend,
            enabled = sendEnabled,
            modifier = Modifier.heightIn(min = 56.dp),
        ) {
            Text("Send")
        }
    }
}

@Composable
private fun MessageBubble(message: ColloquyMessage) {
    MessageRow(
        text = message.text,
        isUser = message.isUser,
        isItalic = message.isItalic,
    )
}

@Composable
private fun LiveTranscriptBubble(text: String) {
    MessageRow(text = text, isUser = true)
}

@Composable
private fun MessageRow(text: String, isUser: Boolean, isItalic: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Bottom,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 300.dp)
                .background(
                    color = if (isUser) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                    shape = RoundedCornerShape(16.dp),
                )
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            if (!isUser && !isItalic) {
                MarkdownText(
                    content = text,
                    textColor = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            } else {
                Text(
                    text = text,
                    color = if (isUser) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    },
                    fontStyle = if (isItalic) FontStyle.Italic else null,
                )
            }
        }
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
