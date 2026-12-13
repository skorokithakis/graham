package com.stavros.graham

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

// Play and Pause are both listed although either one stops the conversation, because the system
// drops a key whose action is not offered, and what a headset or car sends depends on the state it
// is told about: one may send Play and another Pause.
private const val MEDIA_ACTIONS = PlaybackState.ACTION_PLAY or
    PlaybackState.ACTION_PAUSE or
    PlaybackState.ACTION_PLAY_PAUSE or
    PlaybackState.ACTION_STOP or
    PlaybackState.ACTION_SKIP_TO_PREVIOUS or
    PlaybackState.ACTION_SKIP_TO_NEXT

private val PLAYING_PLAYBACK_STATE = PlaybackState.Builder()
    // Nothing in a conversation is seekable, hence the unknown position. The speed only has to be
    // non-zero for the system to treat the session as playing.
    .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
    .setActions(MEDIA_ACTIONS)
    .build()

/**
 * Gives the media buttons of a Bluetooth headset, a car or a wired headset to a conversation.
 *
 * It is created when a conversation starts and released when it ends, so that in Idle no session of
 * this app is registered at all. While it exists it reports PLAYING, which is what makes the system
 * send media keys here rather than to the music app.
 *
 * @param canInterrupt read at the moment a button is handled, since a voice mode moves on and a
 * session is never kept around to be told about it.
 * @param onStopConversation same as the Stop button; a Previous button is mapped here because the
 * user's car has no Play/Pause button.
 * @param onInterruptSpeaking same as the pause button of the reply being spoken.
 */
class ConversationMediaSession(
    context: Context,
    private val canInterrupt: () -> Boolean,
    private val onStopConversation: () -> Unit,
    private val onInterruptSpeaking: () -> Unit,
) {
    private val callback = object : MediaSession.Callback() {
        // Play/Pause and Headsethook are handled here rather than left to the framework, which
        // holds them for the double tap timeout to see whether a second press turns them into Next.
        // That delay and that second meaning are both unwanted for a Stop.
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            if (mediaButtonIntent.action != Intent.ACTION_MEDIA_BUTTON) {
                return super.onMediaButtonEvent(mediaButtonIntent)
            }
            val keyEvent = IntentCompat.getParcelableExtra(
                mediaButtonIntent,
                Intent.EXTRA_KEY_EVENT,
                KeyEvent::class.java,
            ) ?: return super.onMediaButtonEvent(mediaButtonIntent)
            if (keyEvent.keyCode != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE &&
                keyEvent.keyCode != KeyEvent.KEYCODE_HEADSETHOOK
            ) {
                return super.onMediaButtonEvent(mediaButtonIntent)
            }
            // Both halves of the press are consumed, so that the framework cannot read an up event
            // as the start of a second one. A long press arrives as further down events, and only
            // the first of them acts, like any other button.
            if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                onStopConversation()
            }
            return true
        }

        override fun onPlay() = onStopConversation()

        override fun onPause() = onStopConversation()

        override fun onSkipToPrevious() = onStopConversation()

        override fun onStop() = onStopConversation()

        override fun onSkipToNext() {
            // Next is the pause button of the reply being spoken, so outside Speaking there is no
            // reply to interrupt. A voice mode that reads clips says which state that is.
            if (canInterrupt()) onInterruptSpeaking()
        }
    }

    private val session = MediaSession(context, "Graham").apply {
        // The handler puts the callbacks on the main thread, which the conversation state changes
        // need.
        setCallback(callback, Handler(Looper.getMainLooper()))
        // Reported before the session is activated, so that a button arriving the moment it becomes
        // active already finds the actions it is matched against.
        setPlaybackState(PLAYING_PLAYBACK_STATE)
        setActive(true)
    }

    init {
        count.update { it + 1 }
    }

    fun release() {
        session.release()
        count.update { it - 1 }
    }

    companion object {
        private val count = MutableStateFlow(0)

        /**
         * How many sessions of this app are alive in the process, which is what a tool that has to
         * hand a media key to the music app waits to fall to zero.
         *
         * Android sends a media key to the last session that played, and this one reports PLAYING
         * for as long as it exists, so a key sent as the conversation ends would come back here and
         * stop a conversation that is already over instead of reaching the music app. The screen
         * releases the session a frame after the state becomes Idle, so the state alone does not
         * say when the session is really gone.
         */
        val liveCount: StateFlow<Int> = count.asStateFlow()
    }
}
