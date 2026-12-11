package com.stavros.graham

import android.Manifest
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay

private const val TAG = "SymphonyScreen"

// The wait is hands-free and can last for minutes, so the line saying when the last answer went out
// has to age while it is on screen; half a minute is enough for a label that counts minutes.
private const val RELATIVE_TIME_REFRESH_MILLIS = 30_000L

private const val HINT_TEXT =
    "Say 'skip this ticket' to move on, 'mark this ticket as done' when it is finished, " +
        "or 'stop all tickets' to end."

/**
 * The screen of Symphony voice mode: the ticket being read and the reply being read, the state of
 * the loop, the last transcript and the error that ended the session.
 *
 * @param autoStartRequested true when the Conversation screen's Start Symphony button asked for
 * the voice mode to start on this screen and it has not been started for it yet.
 * @param onAutoStartConsumed called by this screen as soon as the request has been handled,
 * whether or not the mode was started, so the trigger fires exactly once.
 */
@Composable
fun SymphonyScreen(
    symphonyViewModel: SymphonyViewModel = viewModel(),
    autoStartRequested: Boolean = false,
    onAutoStartConsumed: () -> Unit = {},
) {
    val ui by symphonyViewModel.ui.collectAsState()
    val replyScrollState = rememberScrollState()

    // The mode is a hands-free loop, so the screen stays on for as long as it is running, Waiting
    // included, because that is where it spends most of its time. The view's flag is cleared when
    // this screen goes away, so a mode that has ended or a screen the user left cannot hold the
    // display on.
    val view = LocalView.current
    val keepScreenOn = ui.state != SymphonyState.Idle
    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    // Every reply starts at its beginning: a reply left half read, or scrolled down to its end, is
    // not where the next one should open. The scroll is keyed on the comment, not on the text of
    // the reply, because two turns can produce the same body and the second still starts at the top.
    LaunchedEffect(ui.replyCommentId) {
        replyScrollState.scrollTo(0)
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

    // The Start Symphony button on the Conversation screen routes here and asks this screen to
    // start the mode, because leaving this screen stops it, so the mode has to be started while the
    // screen is showing. The request goes through the same permission request as the Start button.
    // It is consumed before the state check, because a mode that is already running must not be
    // restarted later (e.g. after rotation) from a trigger that was already handled.
    LaunchedEffect(autoStartRequested) {
        if (!autoStartRequested) return@LaunchedEffect
        onAutoStartConsumed()
        if (ui.state == SymphonyState.Idle) {
            startVoiceMode()
        }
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
            if (ui.state != SymphonyState.Idle) {
                Text(
                    text = HINT_TEXT,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            val lastSentAnswer = ui.lastSentAnswer
            if (ui.state == SymphonyState.Waiting && lastSentAnswer != null) {
                LastSentLine(lastSentAnswer)
            }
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
            if (ui.transcript != null && ui.state != SymphonyState.Confirming) {
                Text(
                    text = "Last transcript: ${ui.transcript}",
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            // The answer on its way out is the thing to look at while the hold runs, so it takes
            // the place of the "last transcript" line and is shown larger.
            val confirmStart = ui.confirmStartElapsedMillis
            if (ui.state == SymphonyState.Confirming && confirmStart != null) {
                Text(
                    text = ui.transcript.orEmpty(),
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                )
                AnswerHoldBar(startElapsedMillis = confirmStart)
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

        // The reply is the only thing the area shows while a turn is under way, and it keeps its
        // full height when there is none, so the buttons stay where they are while the loop is
        // Waiting. Waiting is where the list of tickets in Needs Input goes instead: a tap starts a
        // turn on that ticket without waiting for the next poll.
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(replyScrollState)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            if (ui.state == SymphonyState.Waiting) {
                for (ticket in ui.tickets) {
                    // Keyed on the ticket, so a poll that rearranges the list while a touch is in
                    // flight cannot leave the touch on a row that has become another ticket.
                    key(ticket.id) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { symphonyViewModel.pickTicket(ticket.id) }
                                .padding(vertical = 10.dp),
                        ) {
                            Text(ticket.id, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = ticket.title,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            } else {
                val replyBody = ui.replyBody
                if (replyBody != null) {
                    MarkdownText(
                        content = replyBody,
                        textColor = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        HorizontalDivider()

        // The two ticket buttons carry the ticket they show, so a press that lands after the loop
        // has moved on to another ticket cannot act on the one that took its place.
        val turnTicketId = ui.ticketId
        if (
            turnTicketId != null &&
            (ui.state == SymphonyState.Reading ||
                ui.state == SymphonyState.Listening ||
                ui.state == SymphonyState.Confirming)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Answer now is the headset's Next, so it only exists while the reply is being
                // read: once the clips have ended there is nothing left to answer early.
                if (ui.state == SymphonyState.Reading) {
                    OutlinedButton(
                        onClick = { symphonyViewModel.answerNow() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Answer now")
                    }
                }
                // Cancel takes the place Answer now has while the reply is read, and it carries the
                // hold it was shown for, as the ticket buttons carry their ticket, so a press that
                // lands after that hold has ended cannot cancel a later one.
                val confirmStart = ui.confirmStartElapsedMillis
                if (ui.state == SymphonyState.Confirming && confirmStart != null) {
                    OutlinedButton(
                        onClick = { symphonyViewModel.cancelConfirming(confirmStart) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Cancel")
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedButton(
                        onClick = { symphonyViewModel.skipTicket(turnTicketId) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Skip ticket")
                    }
                    OutlinedButton(
                        onClick = { symphonyViewModel.markDone(turnTicketId) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Mark done")
                    }
                }
            }
        }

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
    SymphonyState.Confirming -> "Confirming..."
    SymphonyState.Sending -> "Sending..."
    SymphonyState.Waiting -> "Waiting..."
}

/**
 * The bar that drains while a recognised answer is held, so the time left to cancel is visible at a
 * glance.
 *
 * The fraction is recomputed from the moment the hold began on every frame rather than animated
 * with a tween: a tween follows the system animator duration scale, so with animations off or
 * slowed the bar would disagree with the fixed deadline the view model holds for. Driving it from
 * the start time also means a recomposition, or a rotation that brings the screen back mid-hold,
 * shows the bar where it should be instead of starting it over.
 */
@Composable
private fun AnswerHoldBar(startElapsedMillis: Long) {
    var progress by remember(startElapsedMillis) { mutableFloatStateOf(1f) }
    LaunchedEffect(startElapsedMillis) {
        while (true) {
            val remainingMillis =
                ANSWER_HOLD_MILLIS - (SystemClock.elapsedRealtime() - startElapsedMillis)
            progress = (remainingMillis.toFloat() / ANSWER_HOLD_MILLIS.toFloat())
                .coerceIn(0f, 1f)
            if (progress <= 0f) break
            withFrameMillis { }
        }
    }
    LinearProgressIndicator(
        progress = { progress },
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * The waiting line: which ticket the last answer of the run went to, and how long ago. It ticks
 * while it stays on screen, because a wait of several minutes would otherwise keep saying "just
 * now".
 */
@Composable
private fun LastSentLine(sentAnswer: SentAnswer) {
    var nowMillis by remember(sentAnswer) {
        mutableLongStateOf(SystemClock.elapsedRealtime())
    }
    LaunchedEffect(sentAnswer) {
        while (true) {
            nowMillis = SystemClock.elapsedRealtime()
            delay(RELATIVE_TIME_REFRESH_MILLIS)
        }
    }
    Text(
        text = "Sent to ${sentAnswer.ticketId} · " +
            agoLabel(nowMillis - sentAnswer.postedAtElapsedMillis),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

// Minutes are the finest step the line shows, so anything under one is "just now".
private fun agoLabel(elapsedMillis: Long): String {
    val minutes = elapsedMillis / 60_000L
    return if (minutes < 1) "just now" else "$minutes min ago"
}
