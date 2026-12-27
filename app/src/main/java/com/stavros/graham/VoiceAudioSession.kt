package com.stavros.graham

import android.app.ForegroundServiceStartNotAllowedException
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.annotation.RequiresApi

// The output devices whose removal means the sound can only continue on the phone's own speaker.
// Removals are reported for inputs as well, and only the output side matters here.
private val HEADSET_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER,
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET,
)

// The wired outputs the Colloquy speakerphone selection leaves alone: their headset already
// carries the communication route, and choosing the speaker would take the answer off it.
private val WIRED_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_DEVICE,
)

/**
 * The audio stack of a voice session: audio focus, Bluetooth call mode, the microphone and the
 * foreground service that keeps the microphone available while the app is in the background.
 *
 * The steps live in one class because their order is what makes them work on a real headset, and
 * that order was found by trying it on one; the comments on [enterListening] and on the headset
 * removal below record it. A screen is left with the transitions it wants (listening, waiting,
 * idle) and never touches [AudioManager] itself.
 *
 * A session lives as long as the screen that owns it: [attach] and [initialize] once, then
 * [enterListening], [leaveListening] and [releaseAudio] as the screen's state changes, and
 * [destroy] when the screen goes away. Its operations run on the main thread, from the effects
 * that react to those state changes, and the callbacks arrive there too.
 *
 * @param shouldEndOnHeadsetRemoval read on the main thread when the headset is removed, to say
 * whether anything is running that the removal should end. For Colloquy and Symphony that is
 * anything but Idle.
 * @param onSpeechResult called on the main thread with the text of a transcribed speech segment.
 * @param onSpeechSegmentEnded called on the main thread when the VAD closes a speech segment, at
 * the same moment transcription begins. [callModeActive] says whether the headset is in Bluetooth
 * call mode, which decides where the tone that marks the end of the turn is played.
 * @param onBlankTranscript called on the main thread after [onSpeechSegmentEnded] has returned,
 * when every queued segment transcribed to blank text and listening continues.
 * @param onError called on the main thread when listening has to stop, with the reason.
 * @param onRmsChanged called on the main thread with the loudness of the last audio window.
 * @param onAudioFocusLost called on the main thread when another app takes the audio away.
 * @param onHeadsetDisconnected called on the main thread when the headset that carried the sound is
 * removed, after the call mode request has been withdrawn.
 * @param notificationText what the foreground service's notification says, so that each voice mode
 * can name itself. Colloquy takes the default.
 * @param allowLocation true when the voice mode has a tool that reads the phone's position, which
 * Colloquy does. The foreground service then claims the location type, so the position stays
 * readable after the screen goes off; Symphony mode leaves it off and its start never asks for it.
 * @param sonioxContext what the transcription model is told to expect of the audio, or null when
 * the voice mode has nothing to add. It is fixed for the session, because the recognizer lives as
 * long as it does.
 */
class VoiceAudioSession(
    private val context: Context,
    private val shouldEndOnHeadsetRemoval: () -> Boolean,
    private val onSpeechResult: (text: String) -> Unit,
    private val onSpeechSegmentEnded: suspend (callModeActive: Boolean) -> Unit,
    private val onBlankTranscript: suspend (callModeActive: Boolean) -> Unit,
    private val onError: (message: String) -> Unit,
    private val onRmsChanged: (level: Float) -> Unit,
    private val onAudioFocusLost: () -> Unit,
    private val onHeadsetDisconnected: () -> Unit,
    private val notificationText: String = DEFAULT_NOTIFICATION_TEXT,
    private val allowLocation: Boolean = false,
    sonioxContext: SonioxContext? = null,
) {
    companion object {
        // The message a refused service start is reported with. Android names the platform
        // exception in its own error, which says nothing to the user about why nothing was heard.
        const val BACKGROUND_SERVICE_REFUSED_MESSAGE =
            "Android does not allow the microphone to start while the app is in the background"

        // A headset voice command can reach the app while the phone is asleep or locked. Android 14
        // refuses the microphone foreground type when no activity is really visible, so the start
        // is refused before the service is started and the user is told why nothing was heard.
        const val LOCKED_PHONE_REFUSED_MESSAGE = "Unlock the phone to talk to Graham"
    }

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val powerManager = context.getSystemService(PowerManager::class.java)
    private val keyguardManager = context.getSystemService(KeyguardManager::class.java)
    private val settings = Settings(context)

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> onAudioFocusLost()
        }
    }

    // The Android 8 audio focus request is held as Any so that its class is only named in the
    // guarded Android 8 methods below, because the class does not exist on Android 7.
    private var audioFocusRequest: Any? = null

    private val scoManager = BluetoothScoManager(context)

    private val speechRecognizer = SpeechRecognizer(
        context = context,
        onResult = onSpeechResult,
        onSpeechSegmentEnded = { onSpeechSegmentEnded(scoManager.isCallModeConfirmed) },
        onBlankTranscript = { onBlankTranscript(scoManager.isCallModeConfirmed) },
        onError = onError,
        onRmsChanged = onRmsChanged,
        sonioxContext = sonioxContext,
    )

    // Bumped by every teardown, so that a start that is suspended in the wait for the headset can
    // tell that the session moved on and must not go on to the recorder and the start tone. What
    // normally ends such a start is the cancellation of the caller's coroutine, because the state
    // change that drives it cancels it; this covers a caller that is not cancelled and the wait
    // that finishes without suspending.
    private var generation = 0

    // True from the moment this session started the foreground service until releaseAudio() stops
    // it, so that only one start per session reaches the service.
    private var isServiceStarted = false

    // True when enterColloquy() selected the built-in speaker as the communication device, so
    // that releaseAudio() clears only a selection this session made.
    private var isSpeakerphoneSelected = false

    // Registered by attach(), so that the lifetime is the screen's and a composition that is
    // discarded before it is committed never registers. The registration reports the devices
    // already present through onAudioDevicesAdded, which is not acted on, so only a removal
    // during a session matters here.
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val headsetRemoved = removedDevices.any { device ->
                device.isSink && device.type in HEADSET_OUTPUT_TYPES
            }
            if (!headsetRemoved) return
            // The owner says whether anything is running that the removal should end. For Colloquy
            // that is anything but Idle; before the first turn and after the last there is nothing
            // to end and nothing to withdraw.
            if (!shouldEndOnHeadsetRemoval()) return
            // The device that carried call mode is gone, so a communication sound would end up in
            // the phone earpiece. Withdrawing the request first clears isCallModeConfirmed, which
            // makes the error tone play as media; stop() is idempotent.
            scoManager.stop(audioManager)
            onHeadsetDisconnected()
        }
    }

    /**
     * Registers the headset removal callback, which lives as long as the screen that owns the
     * session. Pairs with [destroy].
     */
    fun attach() {
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, Handler(Looper.getMainLooper()))
    }

    // Loads the VAD model. Called once before the first turn, because it copies and reads the
    // model from the disk, which takes long enough to be heard if it happened on the first turn.
    suspend fun initialize() {
        speechRecognizer.initialize()
    }

    /**
     * Starts the foreground service that keeps the microphone available while the app is in the
     * background, without taking the audio or the microphone yet. A screen calls it when a session
     * begins, so that the first Listening can start the microphone from the background, which
     * Android does not allow an app without that service to do. Repeated calls reach the same
     * service, and [enterListening] starts it too.
     *
     * Returns null when the service is started, or the message to report as the refusal. Android
     * refuses the start from Android 12 on for a call made while the app is in the background; a
     * locked or asleep phone is refused here before that, because Android 14 would otherwise kill
     * the process when the service asks to go to the foreground with the microphone type. The
     * caller turns a refusal into the voice mode's own error, because without the service the
     * microphone cannot be opened from the background.
     */
    fun startForegroundService(): String? {
        // Only the first call may start it: a voice mode that starts the service in the foreground
        // and then listens from the background would be refused a second start by Android 12.
        if (isServiceStarted) return null
        val lockedRefusal = lockedOrAsleepRefusal()
        if (lockedRefusal != null) return lockedRefusal
        val intent = Intent(context, ConversationService::class.java)
            .putExtra(ConversationService.EXTRA_NOTIFICATION_TEXT, notificationText)
            .putExtra(ConversationService.EXTRA_ALLOW_LOCATION, allowLocation)
        // The exception class exists only from Android 12, so it is only named in a call made there.
        val started = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> startServiceOnAndroid12(intent)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                context.startForegroundService(intent)
                true
            }
            else -> {
                // Android 7 has no startForegroundService(); startService() starts it in the
                // foreground through ConversationService's own startForeground() call.
                context.startService(intent)
                true
            }
        }
        return if (started) {
            isServiceStarted = true
            null
        } else {
            BACKGROUND_SERVICE_REFUSED_MESSAGE
        }
    }

    // The pre-check only approximates Android's while-in-use rule: the activity was even TOP when
    // the start was refused, but the display was asleep. A phone that is locked or asleep cannot
    // be talked to anyway, so its refusal keeps the service from ever starting. Once the service
    // has started, Symphony and Colloquy deliberately listen later with the screen off, so the
    // check is bypassed then.
    private fun lockedOrAsleepRefusal(): String? =
        if (!isServiceStarted && (!powerManager.isInteractive || keyguardManager.isKeyguardLocked)) {
            LOCKED_PHONE_REFUSED_MESSAGE
        } else {
            null
        }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun startServiceOnAndroid12(intent: Intent): Boolean =
        try {
            context.startForegroundService(intent)
            true
        } catch (_: ForegroundServiceStartNotAllowedException) {
            false
        }

    /**
     * Takes the transient audio focus, so that the session can play into it. Returns false when
     * another app holds it, for example during a phone call, and nothing was taken.
     */
    fun requestAudioFocus(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            requestAudioFocusOnAndroid8()
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun requestAudioFocusOnAndroid8(): Boolean {
        val request = audioFocusRequest as? AudioFocusRequest
            ?: buildAudioFocusRequest().also { audioFocusRequest = it }
        return audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun buildAudioFocusRequest(): AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            // The listener runs on the main looper, because no handler is given. A transient loss
            // that allows ducking is a notification or a navigation prompt and must not end the
            // session; the other two losses mean the audio is gone.
            .setOnAudioFocusChangeListener(audioFocusChangeListener)
            .build()

    /**
     * Starts listening, in the order a Bluetooth headset needs: audio focus, foreground service,
     * call mode, recorder, and the start tone last.
     *
     * Returns false when listening did not start. The failures are reported through [onError], and
     * a refused audio focus or a refused service start is one of them.
     */
    suspend fun enterListening(): Boolean {
        val startGeneration = generation
        // A locked phone has to say so rather than report the audio as busy, so the check runs
        // before the focus is asked for.
        val lockedRefusal = lockedOrAsleepRefusal()
        if (lockedRefusal != null) {
            onError(lockedRefusal)
            return false
        }
        // Without the audio focus the user would not hear the reply, so the turn ends here, before
        // the service, call mode and the recorder start.
        if (!requestAudioFocus()) {
            onError("The audio is in use by another app")
            return false
        }
        // A locked phone or a start from the background is refused, and the recorder cannot open
        // the microphone without the service, so the turn ends here as it does for the audio.
        val refusal = startForegroundService()
        if (refusal != null) {
            onError(refusal)
            return false
        }
        // The order matters for a Bluetooth headset: it switches to call mode when the SCO manager
        // starts and drops sounds played while it is switching, so the start tone comes last, after
        // the mode change and the recorder.
        scoManager.start(audioManager)
        // The wait for the headset is the one suspension point of this start, so it is also the one
        // place where a teardown can land in between. A session that has moved on since the start
        // began withdraws the call mode the wait just asked for and goes no further, so neither the
        // recorder nor the start tone can follow a teardown.
        if (generation != startGeneration) {
            scoManager.stop(audioManager)
            return false
        }
        speechRecognizer.preferredInputDevice = scoManager.preferredInputDevice
        if (!speechRecognizer.startListening()) return false
        if (settings.tonesEnabled) TonePlayer.playStartTone(scoManager.isCallModeConfirmed)
        return true
    }

    /**
     * Starts a Colloquy session: audio focus and Bluetooth call mode, plus the microphone
     * foreground service when [useMicrophone] is true, in the order the other modes need, without
     * the Soniox speech recognizer, which Colloquy does not use. A typed-only session leaves out
     * the foreground service and has no recorder; call mode still routes the reply like any other
     * Colloquy session. The session keeps the focus and call mode for the whole conversation,
     * including its tool calls.
     *
     * Returns false when the start did not happen. The failures are reported through [onError], as
     * in [enterListening].
     */
    suspend fun enterColloquy(useMicrophone: Boolean = true): Boolean {
        val startGeneration = generation
        val lockedRefusal = lockedOrAsleepRefusal()
        if (lockedRefusal != null) {
            onError(lockedRefusal)
            return false
        }
        if (!requestAudioFocus()) {
            onError("The audio is in use by another app")
            return false
        }
        if (useMicrophone) {
            val refusal = startForegroundService()
            if (refusal != null) {
                onError(refusal)
                return false
            }
        }
        // A teardown that landed during the focus or service request must not be followed by a
        // call mode request, which would then have nobody left to withdraw it.
        if (generation != startGeneration) return false
        scoManager.start(audioManager)
        if (generation != startGeneration) {
            scoManager.stop(audioManager)
            return false
        }
        // Colloquy plays its reply as call audio so the echo canceller subtracts it from the open
        // microphone, and call audio goes to the earpiece unless a communication device is chosen.
        // With no Bluetooth call mode to carry the sound, and no wired headset to prefer, the
        // answer belongs on the loudspeaker. Symphony replies are media and need no selection.
        if (!scoManager.isCallModeRequested) selectSpeakerphoneIfNoWiredHeadset()
        return true
    }

    /** The input device of the Bluetooth call mode the session selected, if any. */
    val preferredInputDevice: AudioDeviceInfo?
        get() = scoManager.preferredInputDevice

    /**
     * True while the headset is in Bluetooth call mode. Tones choose the communication path only
     * while call mode is up, because media usage stays on the headset's media channel.
     */
    val isCallModeConfirmed: Boolean
        get() = scoManager.isCallModeConfirmed

    /**
     * Stops the microphone and withdraws Bluetooth call mode, but keeps the audio focus: the reply
     * is about to be played, and the next turn listens again without a fresh request.
     */
    fun leaveListening() {
        generation++
        speechRecognizer.stopListening()
        scoManager.stop(audioManager)
    }

    /**
     * Gives the audio focus back, keeping the foreground service: the microphone may be started
     * again from the background, which Android does not allow an app without that service to do.
     */
    fun enterWaiting() {
        leaveListening()
        abandonAudioFocus()
    }

    /**
     * Stops the audio the session owns before the error tone of a turn that is ending, and reports
     * whether the headset is in Bluetooth call mode at that moment, which decides where the tone is
     * played.
     *
     * The tone has to come after the recorder or the reply has stopped and, while the session is
     * still listening, before the end of the turn withdraws Bluetooth call mode, so the flag is
     * read here, while call mode is still up. The caller stops the reply itself first, since that
     * playback is not the session's.
     */
    fun stopAudioForError(): Boolean {
        generation++
        speechRecognizer.stopListening()
        return scoManager.isCallModeConfirmed
    }

    /**
     * Gives the audio focus back and stops the foreground service, which ends the session's hold on
     * the audio until the next one. The caller calls [leaveListening] first and stops the reply's
     * sound in between, because that sound was played into the audio this gives back.
     */
    fun releaseAudio() {
        generation++
        clearSpeakerphoneSelection()
        abandonAudioFocus()
        // Only the session that started the service may stop it: Colloquy and Symphony share the
        // one foreground service, and a session that never started it must not stop another mode's.
        if (isServiceStarted) {
            context.stopService(Intent(context, ConversationService::class.java))
            isServiceStarted = false
        }
    }

    // Leaving the screen: unregisters the headset callback and ends the hold on the audio, then
    // releases the objects that are not reused.
    fun destroy() {
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        leaveListening()
        releaseAudio()
        scoManager.destroy()
        speechRecognizer.destroy()
    }

    private fun selectSpeakerphoneIfNoWiredHeadset() {
        val hasWiredHeadset = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { it.type in WIRED_OUTPUT_TYPES }
        if (hasWiredHeadset) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val speaker = audioManager.availableCommunicationDevices
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (speaker == null) return
            if (audioManager.setCommunicationDevice(speaker)) {
                isSpeakerphoneSelected = true
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = true
            isSpeakerphoneSelected = true
        }
    }

    private fun clearSpeakerphoneSelection() {
        if (!isSpeakerphoneSelected) return
        isSpeakerphoneSelected = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            abandonAudioFocusOnAndroid8()
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(audioFocusChangeListener)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun abandonAudioFocusOnAndroid8() {
        val request = audioFocusRequest as? AudioFocusRequest ?: return
        audioManager.abandonAudioFocusRequest(request)
    }
}
