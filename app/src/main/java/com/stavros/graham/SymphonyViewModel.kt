package com.stavros.graham

import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.UUID

private const val TAG = "SymphonyViewModel"

// How long to wait before asking the daemon again. The loop sits here whenever the queue has
// nothing to read, which is where the session spends most of its time.
private const val POLL_INTERVAL_MILLIS = 3000L

// A clip has this long to make its first sound. The title's deadline runs from the request that
// creates it, while the reply's runs from the moment its playback is due, after the title, because
// its request is started with the title's. The daemon answers the speech call before the audio
// exists, so the creation and the start share the one deadline, and a daemon that stalls at either
// step is cancelled rather than held.
private const val CLIP_START_TIMEOUT_MILLIS = 20_000L

// The notification names the wait, because that is what the phone shows when the screen is off and
// the loop is waiting for the agent.
private const val WAITING_NOTIFICATION_TEXT = "Waiting for replies"

private const val NOT_CONFIGURED_MESSAGE =
    "Set the Symphony base URL and API token in Settings to use voice mode."

// A listening turn here has one of two answers: a reply to the agent, or one of the commands. The
// commands are phrases rather than single words, because a short spoken "stop" over a Bluetooth
// headset in call mode came back as "Let's start." or as nothing at all. The model is told to
// expect them because they are not part of what an answer to a ticket looks like. Chat mode has no
// commands and would only have its transcripts skewed by the same bias. The commands also go in
// the text rather than in terms, because they are made of ordinary words and Soniox advises
// against those in terms.
private val SONIOX_CONTEXT = SonioxContext(
    general = listOf(
        "domain" to "voice answers to a coding assistant's questions about software tickets",
    ),
    text = "The speaker answers a question about a software ticket, or says one of the commands: " +
        "skip this ticket, mark this ticket as done, stop all tickets.",
)

/** What the Symphony screen renders: the loop's state and the turn it is on. */
data class SymphonyUiState(
    val state: SymphonyState = SymphonyState.Idle,
    val ticketId: String? = null,
    val ticketTitle: String? = null,
    /** The agent comment being read, as Markdown, stripped of its callout markers. */
    val replyBody: String? = null,
    /**
     * The id of the comment [replyBody] came from. Two replies can carry the same text, so this is
     * what tells the screen that the reply is a different one and its scroll must start over.
     */
    val replyCommentId: String? = null,
    val transcript: String? = null,
    /**
     * The last answer posted in this run, which the Waiting screen says went to which ticket. It
     * describes the run, so Start clears it, and Waiting keeps it because that is the state the
     * loop sits in after a post.
     */
    val lastSentAnswer: SentAnswer? = null,
    val errorMessage: String? = null,
    val rmsLevel: Float = 0f,
)

/** An answer the loop has posted: the ticket it went to and when, for the Waiting line. */
data class SentAnswer(val ticketId: String, val postedAtElapsedMillis: Long)

/** What a press of Skip or Mark done asked of the turn it landed on. */
private enum class TurnOutcome { Skip, Done }

/** One ticket with an unread agent reply to read, the comment that is read, and its body. */
private data class PendingReply(
    val ticketId: String,
    val ticketTitle: String,
    val commentId: String,
    val replyBody: String,
)

/**
 * The Symphony voice loop: find a ticket whose agent reply is unread, read it aloud, record an
 * answer, post it, and wait for the next.
 *
 * The loop keeps its own state rather than sharing [ConversationViewModel]: chat mode is one
 * request and one reply, while this is a queue with an open-ended wait. The audio is the shared
 * [VoiceAudioSession], which owns the order of the focus, call mode, recorder and tones.
 *
 * Everything runs on the main thread except the HTTP calls and the clip player's network reads,
 * which their classes move off it.
 */
class SymphonyViewModel(application: Application) : AndroidViewModel(application) {
    private val context = getApplication<Application>()

    private val _ui = MutableStateFlow(SymphonyUiState())
    val ui: StateFlow<SymphonyUiState> = _ui.asStateFlow()

    private var client: SymphonyClient? = null
    private var clipPlayer: ClipPlayer? = null
    private var session: VoiceAudioSession? = null
    private var mediaSession: ConversationMediaSession? = null

    private var loopJob: Job? = null

    // The failure being ended: the message shows, the error tone plays, and the run is released.
    // Stop and the screen going away cancel it, so an ending cannot outlive the screen and stop the
    // foreground service that a later voice mode is using.
    private var endJob: Job? = null

    // The clips of the turn being read, so that Next can stop them without stopping the mode.
    private var readingJob: Job? = null

    // The listening turn in progress: enterListening and the wait for its transcript, run as a job
    // of its own so that Skip can end it before anything else gets to deliver a result or start a
    // recorder that the user has already skipped.
    private var listeningJob: Job? = null

    // The transcript of the listening turn in progress, completed by the recognizer's result
    // callback and awaited by [listeningJob]. It belongs to that turn alone, so a result that
    // arrives after the turn was cancelled resumes nothing.
    private var transcriptSignal: CompletableDeferred<String>? = null

    // What Skip or Mark done asked of the turn that was open when the press landed, so that the
    // turn itself, not the button, carries it out: Skip sends the turn back to Find instead of
    // listening, and Done also has the turn post the ticket's done action. One value for both,
    // because a turn takes only the first of the two presses. A reading turn resets it.
    private var turnOutcome: TurnOutcome? = null

    // Tells a callback of an ended run from the live one: a late failure or a headset removal that
    // belonged to a stopped run must not end the mode that took its place.
    private var runGeneration = 0

    // True once a poll has found no reply. A reply that arrives afterwards was awaited, so a focus
    // that another app holds is the phone being busy rather than a reason to end the mode.
    private var hasWaitedForReply = false

    // True while the session is already in the state of the waiting turn, so that the poll of an
    // empty queue does not stop a recorder and withdraw a call mode that are already gone.
    private var isWaitingForAudio = false

    private var tonesEnabled = true

    fun start() {
        if (_ui.value.state != SymphonyState.Idle) return
        val settings = Settings(context)
        val baseUrl = settings.symphonyBaseUrl.trim()
        val apiToken = settings.symphonyApiToken.trim()
        if (baseUrl.isEmpty() || apiToken.isEmpty()) {
            _ui.update { it.copy(errorMessage = NOT_CONFIGURED_MESSAGE) }
            return
        }
        tonesEnabled = settings.tonesEnabled
        runGeneration++
        val generation = runGeneration
        hasWaitedForReply = false
        isWaitingForAudio = false

        val newClient = SymphonyClient(baseUrl, apiToken)
        val newPlayer = ClipPlayer(context, baseUrl, apiToken)
        val newSession = VoiceAudioSession(
            context = context,
            shouldEndOnHeadsetRemoval = { _ui.value.state != SymphonyState.Idle },
            notificationText = WAITING_NOTIFICATION_TEXT,
            sonioxContext = SONIOX_CONTEXT,
            onSpeechResult = { text, _ -> deliverTranscript(generation, text) },
            onSpeechSegmentEnded = { callModeActive ->
                if (tonesEnabled) TonePlayer.playStopTone(callModeActive)
            },
            onBlankTranscript = { callModeActive ->
                if (tonesEnabled) TonePlayer.playStartTone(callModeActive)
            },
            onError = { message -> endWithError(generation, "Error: $message") },
            onRmsChanged = { level -> _ui.update { it.copy(rmsLevel = level) } },
            onAudioFocusLost = { endWithError(generation, "Error: Another app took the audio") },
            onHeadsetDisconnected = {
                endWithError(generation, "Error: The headset was disconnected")
            },
        )
        client = newClient
        clipPlayer = newPlayer
        session = newSession
        _ui.value = SymphonyUiState(state = SymphonyState.Waiting)

        // The device callback lives as long as this run and is unregistered by destroy(), so a
        // headset that goes away while reading or listening ends the mode.
        newSession.attach()
        // Start runs with the screen in front, so the service may be started here. It then stays up
        // through Waiting, which is what lets the microphone be opened from the background later;
        // the session does not start it a second time.
        newSession.startForegroundService()
        loopJob = viewModelScope.launch {
            try {
                newSession.initialize()
                runLoop(newSession, newClient, newPlayer)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                // A call that was cancelled or that failed after the run moved on reports a
                // failure too; only the live run ends here.
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Voice mode ended by an error", exception)
                endWithError(generation, "Error: ${exception.message ?: "Unknown error"}")
            }
        }
    }

    /** Ends the voice mode as the Stop button does: a hangup tone, then Idle. */
    fun stop() {
        if (_ui.value.state == SymphonyState.Idle) return
        val wasEnding = endJob?.isActive == true
        Log.d(TAG, "Stopping voice mode")
        // An ending in progress is cut short here, with the run it belongs to: its release must not
        // reach the foreground service after a later run, or chat mode, has started it again.
        endJob?.cancel()
        endJob = null
        loopJob?.cancel()
        loopJob = null
        releaseEverything()
        if (!wasEnding && tonesEnabled) viewModelScope.launch { TonePlayer.playHangupTone() }
    }

    /**
     * Answers now from the screen, as the headset's Next button does: the clips stop early, the
     * reply counts as heard and is marked seen, and the loop carries on to Listening.
     *
     * The button is only shown while Reading, and a press after the clips have ended finds nothing
     * to stop, so the turn carries on unchanged rather than ending twice.
     */
    fun answerNow() {
        if (_ui.value.state != SymphonyState.Reading) return
        readingJob?.cancel()
    }

    /**
     * Skips the current ticket from the screen, with the outcome of a spoken "skip this ticket":
     * nothing is posted and the loop goes back to Find.
     *
     * [ticketId] is the ticket the button showed, and a press for a ticket the loop has since moved
     * on from does nothing. In Reading the clips are stopped and the reply is still marked seen,
     * because Find would otherwise offer the same unread reply again at once. In Listening the turn
     * is claimed before anything else can deliver a result or start a recorder for it, and the
     * cancelled turn ends the way the spoken phrase does, with no post.
     */
    fun skipTicket(ticketId: String) {
        claimTurn(ticketId, TurnOutcome.Skip)
    }

    /**
     * Marks the current ticket done from the screen, with the outcome of a spoken "mark this ticket
     * as done": the ticket's state is moved on by an action and no comment is written, and the loop
     * goes back to Find once the daemon has answered.
     *
     * [ticketId] is the ticket the button showed, and a press for a ticket the loop has since moved
     * on from does nothing. In Reading the clips are stopped and the reply is still marked seen, as
     * a skip does. In Listening the turn is claimed, as a skip claims it. The request is then made
     * by the turn, not here: [turnOutcome] is what the reading step checks after the clips have
     * stopped and after its listening is cancelled, so the loop owns the request and the next turn
     * cannot begin before it has been answered.
     */
    fun markDone(ticketId: String) {
        claimTurn(ticketId, TurnOutcome.Done)
    }

    /**
     * Claims the turn the screen is on for [outcome], so that the turn carries it out and the loop
     * starts its next turn only once it has been carried out.
     *
     * A press carries the ticket its button showed, so one that lands after the loop has moved on
     * to another ticket does nothing; a turn also takes only the first of Skip and Mark done, which
     * is why a claim on a turn that already has an outcome does nothing. The outcome is set before
     * the clips or the listening turn are cancelled, so the turn that observes its own cancellation
     * always finds it. A reading turn whose clips have already ended, or a listening turn that is
     * already gone, has nothing left to claim and is left alone.
     *
     * The listening cancellation is synchronous, so a result that is delivered after this, or one
     * whose completion is already queued, resumes nothing, and a result that has not been delivered
     * yet finds no signal. It takes the turn while it is still in the wait for the headset as well
     * as while it waits for a transcript, and the cancelled turn stops where it is, so the call
     * mode and the recorder it may have started are released here rather than by its own
     * unwinding.
     */
    private fun claimTurn(ticketId: String, outcome: TurnOutcome) {
        if (_ui.value.ticketId != ticketId) return
        if (turnOutcome != null) return
        when (_ui.value.state) {
            SymphonyState.Reading -> {
                val playback = readingJob ?: return
                if (!playback.isActive) return
                turnOutcome = outcome
                playback.cancel()
            }
            SymphonyState.Listening -> {
                val turn = listeningJob ?: return
                if (!turn.isActive) return
                val session = session ?: return
                turnOutcome = outcome
                transcriptSignal = null
                turn.cancel()
                session.leaveListening()
            }
            SymphonyState.Idle,
            SymphonyState.Sending,
            SymphonyState.Waiting,
            -> Unit
        }
    }

    /**
     * Ends the run [generation] with [message] and the error tone.
     *
     * The state is left as it is until the tone has finished, which is what keeps a Bluetooth
     * headset in call mode for it; the recorder and the clip stop first, through the same step chat
     * mode uses.
     */
    private fun endWithError(generation: Int, message: String) {
        if (generation != runGeneration) return
        if (_ui.value.state == SymphonyState.Idle) return
        if (endJob?.isActive == true) return
        loopJob?.cancel()
        loopJob = null
        val endingSession = session
        endJob = viewModelScope.launch {
            try {
                val callModeActive = endingSession?.stopAudioForError() ?: false
                _ui.update { it.copy(errorMessage = message) }
                Log.w(TAG, message)
                if (tonesEnabled) TonePlayer.playErrorTone(callModeActive)
            } finally {
                // Stop can replace this ending and release the run at once, and a new run can take
                // the fields over; only the run this ending belongs to is released here.
                if (session === endingSession) releaseEverything()
            }
        }
    }

    // Releases the audio and the network objects a run owns. The state, the ticket and the message
    // stay for the screen, so a finished session still says which ticket it ended on.
    private fun releaseEverything() {
        mediaSession?.release()
        mediaSession = null
        session?.destroy()
        session = null
        clipPlayer?.shutdown()
        clipPlayer = null
        client?.shutdown()
        client = null
        transcriptSignal?.cancel()
        transcriptSignal = null
        readingJob = null
        listeningJob = null
        _ui.update { it.copy(state = SymphonyState.Idle, rmsLevel = 0f) }
    }

    private suspend fun runLoop(
        session: VoiceAudioSession,
        client: SymphonyClient,
        player: ClipPlayer,
    ) {
        while (true) {
            // A turn can end the mode from inside the loop (Stop), and a cancelled loop must not
            // begin another turn.
            currentCoroutineContext().ensureActive()
            val reply = findOrWait(session, client)
            if (reply == null) {
                delay(POLL_INTERVAL_MILLIS)
                continue
            }
            if (!read(session, client, player, reply)) {
                // The reply could not be started because the audio is busy; the next poll tries
                // again with whatever the queue holds by then.
                delay(POLL_INTERVAL_MILLIS)
            }
        }
    }

    /**
     * Looks for a reply to read, and returns null when the queue has none.
     *
     * The state is Waiting while the queue is asked, because waiting for a reply is what the loop
     * does and the media session belongs to the music app then. The audio focus is let go only when
     * there is nothing to read, so a queue with another ticket does not hand the audio to the music
     * app and take it back between two turns.
     */
    private suspend fun findOrWait(
        session: VoiceAudioSession,
        client: SymphonyClient,
    ): PendingReply? {
        // Waiting means no ticket is open: the screen shows the state alone until the next reply,
        // and an Idle that ends the mode keeps whatever the last turn left there.
        _ui.update {
            it.copy(
                state = SymphonyState.Waiting,
                ticketId = null,
                ticketTitle = null,
                replyBody = null,
                replyCommentId = null,
                transcript = null,
            )
        }
        mediaSession?.release()
        mediaSession = null
        val reply = findReply(client)
        if (reply == null) {
            hasWaitedForReply = true
            if (!isWaitingForAudio) {
                session.enterWaiting()
                isWaitingForAudio = true
            }
        } else {
            isWaitingForAudio = false
            Log.i(TAG, "Reading ${reply.ticketId} comment ${reply.commentId}")
        }
        return reply
    }

    private suspend fun findReply(client: SymphonyClient): PendingReply? {
        for (ticket in client.listTickets()) {
            val detail = client.getTicket(ticket.id)
            val comment = detail.comments.lastOrNull(::isReadableReply) ?: continue
            return PendingReply(
                ticketId = detail.id,
                ticketTitle = detail.title,
                commentId = comment.id,
                // The renderer has no alert syntax, so a callout's marker would be printed as text.
                replyBody = stripCalloutMarkers(comment.body),
            )
        }
        return null
    }

    // Comments arrive oldest first, so the newest readable reply is the last one that matches.
    private fun isReadableReply(comment: SymphonyComment): Boolean =
        comment.author == "agent" &&
            comment.unread &&
            comment.body.isNotBlank() &&
            endsTurn(comment.kind)

    // A turn ends with `final` (with or without a model suffix), a `context: ... tokens` label,
    // `cleanup`, `qa` or `restart`. `error` ends a turn too, but an error comment is not read
    // aloud, so its ticket has nothing to read and is skipped.
    private fun endsTurn(kind: String?): Boolean = when {
        kind == null -> false
        kind.startsWith("error") -> false
        kind.startsWith("final") -> true
        kind.startsWith("context") -> true
        else -> kind == "cleanup" || kind == "qa" || kind == "restart"
    }

    // Returns false when the reply could not be started and the loop should keep waiting.
    private suspend fun read(
        session: VoiceAudioSession,
        client: SymphonyClient,
        player: ClipPlayer,
        reply: PendingReply,
    ): Boolean {
        if (!enterReading(session, reply)) return false
        playClips(client, player, reply)
        // The reply counts as heard once its clip has played to its end, or once Next, Skip or Mark
        // done stopped it, and it is marked seen even when the turn leaves for Find: an unread
        // reply would be the first one Find offered again.
        client.markSeen(reply.ticketId, reply.commentId)
        // The outcome a press left on the turn takes it away from Listening, whether the press
        // landed while the clips played or while the turn waited for a transcript. The done request
        // is made here rather than by the button, so the turn that owns the ticket posts it and the
        // loop cannot start the next turn before the done has been answered.
        if (turnOutcome == null) listen(session, client, reply.ticketId)
        if (turnOutcome == TurnOutcome.Done) {
            turnOutcome = null
            markTicketDone(client, reply.ticketId)
        }
        return true
    }

    private fun enterReading(session: VoiceAudioSession, reply: PendingReply): Boolean {
        // The clips are media, so the focus is taken without asking for Bluetooth call mode.
        if (!session.requestAudioFocus()) {
            if (hasWaitedForReply) {
                // A reply arrived while waiting and another app has the audio, a phone call above
                // all. The next poll tries again; that is not a failure of the voice mode.
                Log.i(TAG, "Audio focus is taken; waiting for the next poll")
                return false
            }
            endWithError(runGeneration, "Error: The audio is in use by another app")
            return false
        }
        turnOutcome = null
        _ui.update {
            it.copy(
                state = SymphonyState.Reading,
                ticketId = reply.ticketId,
                ticketTitle = reply.ticketTitle,
                replyBody = reply.replyBody,
                replyCommentId = reply.commentId,
                errorMessage = null,
            )
        }
        mediaSession = ConversationMediaSession(
            context = context,
            canInterrupt = { _ui.value.state == SymphonyState.Reading },
            onStopConversation = { stop() },
            onInterruptSpeaking = { readingJob?.cancel() },
        )
        return true
    }

    // Plays the title clip and then the reply clip, and checks that the reply's clip is whole.
    // The clips and the check run in a child job so that Next can stop them without stopping the
    // mode: a cancelled child only ends the reading, and a reply that Next stopped counts as heard.
    private suspend fun playClips(
        client: SymphonyClient,
        player: ClipPlayer,
        reply: PendingReply,
    ): Unit = coroutineScope {
        val playback = launch {
            // The reply's request goes out with the title's, not after the title has played, so the
            // daemon synthesises the reply while the title is heard and the two clips follow each
            // other without the gap a request made at the end of the title left. The daemon keeps
            // every chunk of a clip, so the request does not care when its audio is played, and the
            // request is a child of this job, so Next, Skip and Mark done cancel it with the clips.
            val replyClipRequest = async {
                client.createReplyClip(reply.ticketId, reply.commentId)
            }
            playClip(player) { client.createTitleClip(reply.ticketId) }
            val replyClip = playClip(player) { replyClipRequest.await() }
            // The daemon ends the body early and removes a clip whose synthesis failed, so a
            // player that reached the end of the stream does not prove the reply was heard whole;
            // a failed clip answers 404 and the turn ends before the reply is marked seen.
            if (!player.isComplete(replyClip)) {
                throw IOException("The reply's clip ended before it was complete")
            }
        }
        readingJob = playback
        try {
            playback.join()
        } finally {
            readingJob = null
        }
    }

    /**
     * Asks [clip] for the clip's path and plays it, returning when it has played to its end and the
     * relative path of the clip.
     *
     * The deadline covers the daemon making the clip as well as the player being prepared and
     * started, so a request that stalls at either step is cancelled, along with the work it
     * started, and reported as a failure of the turn. It starts when this function is called, not
     * with the request, so a clip whose request was already started, as the reply's is with the
     * title's, is bound from the moment its playback is due. A playback that starts and then stops
     * moving is the player's own stall check, not this deadline.
     */
    private suspend fun playClip(
        player: ClipPlayer,
        clip: suspend () -> String,
    ): String = supervisorScope {
        val prepared = CompletableDeferred<Unit>()
        val playback = async {
            val clipPath = clip()
            player.play(clipPath) { prepared.complete(Unit) }
            clipPath
        }
        // A playback that fails or is stopped before it is prepared wakes the wait below with its
        // own outcome, so that only a clip that stalls waits for the deadline.
        playback.invokeOnCompletion { cause ->
            if (cause != null) prepared.completeExceptionally(cause)
        }
        try {
            withTimeout(CLIP_START_TIMEOUT_MILLIS) { prepared.await() }
        } catch (exception: TimeoutCancellationException) {
            // The clip's own deadline, not the caller's cancellation.
            currentCoroutineContext().ensureActive()
            // The request and the player go with the deadline, so nothing of this clip outlives it.
            playback.cancelAndJoin()
            throw IOException(
                "The clip did not start within ${CLIP_START_TIMEOUT_MILLIS / 1000} seconds",
            )
        }
        playback.await()
    }

    private suspend fun listen(
        session: VoiceAudioSession,
        client: SymphonyClient,
        ticketId: String,
    ) {
        _ui.update { it.copy(state = SymphonyState.Listening) }
        val signal = CompletableDeferred<String>()
        // Installed before the recorder starts: a result that arrives with the start belongs to this
        // turn, and every result completes this turn's signal rather than whatever turn is current.
        transcriptSignal = signal
        coroutineScope {
            // The turn is a job of its own so that Skip or Mark done can cancel it synchronously,
            // whether it is still starting the recorder or already waiting for a transcript. A
            // cancelled turn posts nothing and leaves the rest of the loop to Find.
            val turn = launch {
                if (!session.enterListening()) return@launch
                handleTranscript(session, client, ticketId, signal.await())
            }
            listeningJob = turn
            try {
                turn.join()
            } finally {
                listeningJob = null
                // Identified rather than nulled blindly: this turn's signal must not take away the
                // signal of a turn that a later reading installs.
                if (transcriptSignal === signal) transcriptSignal = null
            }
        }
    }

    // The result is delivered from inside the recognizer's own loop, so it is posted to the main
    // queue rather than completed inline: completing it inline would resume the loop inside the
    // callback, which then stops the recorder that callback is still returning through. The signal
    // is the one of the turn that is listening now, so a late result cannot be taken for the next
    // turn's.
    private fun deliverTranscript(generation: Int, text: String) {
        if (generation != runGeneration) return
        _ui.update { it.copy(rmsLevel = 0f) }
        val signal = transcriptSignal ?: return
        viewModelScope.launch(Dispatchers.Main) {
            signal.complete(text)
        }
    }

    private suspend fun handleTranscript(
        session: VoiceAudioSession,
        client: SymphonyClient,
        ticketId: String,
        transcript: String,
    ) {
        // The recorder's turn is over; call mode goes away and the focus stays for the next reply.
        session.leaveListening()
        val answer = transcript.trim()
        _ui.update { it.copy(transcript = answer, rmsLevel = 0f) }
        // A spoken phrase is judged without its case, punctuation or spacing, so "Skip this
        // ticket!" reaches the same place as "skip this ticket".
        when (answer.lowercase().filter { character -> character.isLetterOrDigit() }) {
            "skipthisticket" -> Unit
            // The request runs inside the turn, which is on the loop's own coroutine, so nothing
            // has to be cancelled and the loop goes to Find once the ticket is done.
            "markthisticketasdone" -> markTicketDone(client, ticketId)
            "stopalltickets" -> stop()
            else -> postAnswer(client, ticketId, answer)
        }
    }

    // The done action moves the ticket's state, so nothing is written as a comment; the reply the
    // turn stopped for has already been marked seen by then.
    private suspend fun markTicketDone(client: SymphonyClient, ticketId: String) {
        sendWithWaitingTone { client.markDone(ticketId) }
    }

    private suspend fun postAnswer(client: SymphonyClient, ticketId: String, answer: String) {
        sendWithWaitingTone {
            client.postComment(
                ticketId = ticketId,
                body = answer,
                // A fresh key per answer: nothing retries a given answer, so the key only has to
                // be unique.
                idempotencyKey = UUID.randomUUID().toString(),
            )
        }
        _ui.update {
            it.copy(
                lastSentAnswer = SentAnswer(
                    ticketId = ticketId,
                    // Elapsed real time rather than the wall clock: the line measures how long the
                    // wait has been, which a clock change must not make jump.
                    postedAtElapsedMillis = SystemClock.elapsedRealtime(),
                ),
            )
        }
    }

    /**
     * Puts the screen in Sending and runs [request] under the waiting tone, which says the request
     * is on its way.
     *
     * The tone is cancelled and joined before anything else can sound, so the next turn's start
     * tone or an error tone does not wait for it and cannot overlap it.
     */
    private suspend fun sendWithWaitingTone(request: suspend () -> Unit) {
        _ui.update { it.copy(state = SymphonyState.Sending) }
        coroutineScope {
            val waitingToneJob = if (tonesEnabled) launch { TonePlayer.playWaitingTone() } else null
            try {
                request()
            } finally {
                waitingToneJob?.cancelAndJoin()
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        endJob?.cancel()
        loopJob?.cancel()
        releaseEverything()
    }
}
