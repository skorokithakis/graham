package com.stavros.graham

import android.Manifest
import android.os.Build
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor

private const val TAG = "SymphonyScreen"

/**
 * The screen of Symphony voice mode: the ticket being read and its thread, the state of the loop,
 * the last transcript and the error that ended the session.
 */
@Composable
fun SymphonyScreen(symphonyViewModel: SymphonyViewModel = viewModel()) {
    val ui by symphonyViewModel.ui.collectAsState()
    val threadState = rememberLazyListState()

    // The thread opens on the reply being read, which is not always its last item: an `error`
    // comment, or a comment the user posted after the reply, follows it. The scroll stops at the
    // end of the content, so an item shorter than the screen is shown whole.
    LaunchedEffect(ui.thread, ui.readEntryIndex) {
        if (ui.thread.isNotEmpty()) threadState.scrollToItem(ui.readEntryIndex)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        // BLUETOOTH_CONNECT is optional, as in chat mode: without it the call-mode setup is
        // skipped and the recorder stays on the phone's own microphone.
        if (results[Manifest.permission.RECORD_AUDIO] == true) {
            symphonyViewModel.start()
        } else {
            Log.w(TAG, "RECORD_AUDIO permission denied; not starting voice mode")
        }
    }

    val startVoiceMode = {
        val permissions = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }.toTypedArray()
        permissionLauncher.launch(permissions)
    }

    // Leaving the screen ends the voice mode, the way leaving a chat conversation ends it: the
    // microphone, the audio focus and the foreground service must not outlive the screen.
    DisposableEffect(Unit) {
        onDispose { symphonyViewModel.stop() }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Symphony", style = MaterialTheme.typography.headlineMedium)
            Text(stateLabel(ui.state), style = MaterialTheme.typography.titleMedium)
            val ticketId = ui.ticketId
            if (ticketId != null) {
                Text(ticketId, style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = ui.ticketTitle.orEmpty(),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (ui.transcript != null) {
                Text(
                    text = "Last transcript: ${ui.transcript}",
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (ui.errorMessage != null) {
                // The header is not weighted, so a long title, transcript or error would push the
                // Stop button off the screen: each of the three is capped at a few lines instead.
                Text(
                    text = ui.errorMessage.orEmpty(),
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (ui.state == SymphonyState.Listening) {
                WaveformIndicator(rmsLevel = ui.rmsLevel)
            }
        }

        LazyColumn(
            state = threadState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(vertical = 8.dp),
        ) {
            items(ui.thread) { entry -> ThreadEntry(entry) }
        }

        HorizontalDivider()

        Button(
            onClick = {
                if (ui.state == SymphonyState.Idle) startVoiceMode() else symphonyViewModel.stop()
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .height(56.dp),
        ) {
            Text(
                text = if (ui.state == SymphonyState.Idle) "Start" else "Stop",
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
}

private fun stateLabel(state: SymphonyState): String = when (state) {
    SymphonyState.Idle -> "Idle"
    SymphonyState.Reading -> "Reading..."
    SymphonyState.Listening -> "Listening..."
    SymphonyState.Sending -> "Sending..."
    SymphonyState.Waiting -> "Waiting..."
}

@Composable
private fun ThreadEntry(entry: SymphonyThreadEntry) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = entry.label,
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelMedium,
        )
        // The same renderer as the chat bubbles, over the screen's own background rather than a
        // bubble's container colour.
        Markdown(
            content = entry.body,
            colors = markdownColor(text = MaterialTheme.colorScheme.onSurface),
        )
    }
}
