package com.stavros.graham

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "TonePlayer"
private const val SAMPLE_RATE = 44100

// Time allowed for the playback head to reach the end of the buffer beyond the tone's own duration.
private const val PLAYBACK_DEADLINE_MARGIN_MS = 1000L

// Full scale is much louder than the spoken replies, so a tone at full amplitude drowns them out
// and is startling on a headset. The turn tones and the error tone therefore play at a quarter of
// full scale and fade in and out over the length below, because a sine that starts and ends at
// full amplitude has a click at each edge. Both numbers are guesses that have not been checked on
// a headset yet, so they are named here to make a later adjustment after a listening test easy.
private const val TONE_AMPLITUDE = 0.25
private const val TONE_FADE_MS = 15

// The waiting tone the user chose from a sample: a 440 Hz sine whose amplitude swells between
// about 1.9% and 9.6% of full scale with a period of 600 ms. At 44100 Hz that period is exactly
// 26460 samples and exactly 264 cycles of 440 Hz, so both the sine and its swell return to their
// starting values at the end of the buffer and the period repeats without a seam. The sample
// peaked at 12% of full scale; the user found that slightly too loud on his phone and asked for
// 80% of it.
private const val WAITING_TONE_FREQUENCY_HZ = 440.0
private const val WAITING_TONE_PERIOD_MILLISECONDS = 600
private const val WAITING_TONE_AMPLITUDE = 0.096
private const val WAITING_TONE_ENVELOPE_BASE = 0.6
private const val WAITING_TONE_ENVELOPE_SWING = 0.4

// The loop can be cut at any point of its swell, and stopping a sine at a non-zero amplitude is a
// step in the waveform that is heard as a click. The gain is therefore stepped down to zero over
// this long before the track is stopped. It is also how long stopping the tone delays the reply.
private const val WAITING_TONE_RELEASE_MILLISECONDS = 40L
private const val WAITING_TONE_RELEASE_STEPS = 20

private val MEDIA_ATTRIBUTES = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
    .build()

private val CALL_MODE_ATTRIBUTES = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
    .build()

// Fades both edges of the tone linearly over TONE_FADE_MS. The fade is applied after the waveform
// is generated so that every tone gets the same edges whether it is a steady sine or a sweep.
private fun applyFadeInAndOut(samples: ShortArray) {
    val fadeSampleCount = SAMPLE_RATE * TONE_FADE_MS / 1000
    for (index in 0 until fadeSampleCount) {
        val gain = index.toDouble() / fadeSampleCount
        samples[index] = (samples[index] * gain).toInt().toShort()
        val mirroredIndex = samples.size - 1 - index
        samples[mirroredIndex] = (samples[mirroredIndex] * gain).toInt().toShort()
    }
}

private fun generateSine(frequencyHz: Double, durationMs: Int, amplitude: Double): ShortArray {
    val sampleCount = SAMPLE_RATE * durationMs / 1000
    val samples = ShortArray(sampleCount)
    for (index in 0 until sampleCount) {
        val angle = 2.0 * PI * frequencyHz * index / SAMPLE_RATE
        samples[index] = (sin(angle) * amplitude * Short.MAX_VALUE).toInt().toShort()
    }
    applyFadeInAndOut(samples)
    return samples
}

// Generates a sine wave that sweeps linearly from startFrequencyHz to endFrequencyHz.
private fun generateSweep(startFrequencyHz: Double, endFrequencyHz: Double, durationMs: Int, amplitude: Double): ShortArray {
    val sampleCount = SAMPLE_RATE * durationMs / 1000
    val samples = ShortArray(sampleCount)
    var phase = 0.0
    for (index in 0 until sampleCount) {
        val fraction = index.toDouble() / sampleCount
        val instantFrequency = startFrequencyHz + (endFrequencyHz - startFrequencyHz) * fraction
        phase += 2.0 * PI * instantFrequency / SAMPLE_RATE
        samples[index] = (sin(phase) * amplitude * Short.MAX_VALUE).toInt().toShort()
    }
    applyFadeInAndOut(samples)
    return samples
}

private fun generateSilence(durationMs: Int): ShortArray = ShortArray(SAMPLE_RATE * durationMs / 1000)

// The swell is part of the loop, so the buffer gets no fade in or out at its edges: a fade would
// dip the amplitude at every seam instead of letting the period repeat.
private fun generateWaitingTone(): ShortArray {
    val sampleCount = SAMPLE_RATE * WAITING_TONE_PERIOD_MILLISECONDS / 1000
    val samples = ShortArray(sampleCount)
    for (index in 0 until sampleCount) {
        val sine = sin(2.0 * PI * WAITING_TONE_FREQUENCY_HZ * index / SAMPLE_RATE)
        val swell = WAITING_TONE_ENVELOPE_BASE - WAITING_TONE_ENVELOPE_SWING * cos(2.0 * PI * index / sampleCount)
        samples[index] = (sine * swell * WAITING_TONE_AMPLITUDE * Short.MAX_VALUE).toInt().toShort()
    }
    return samples
}

private fun playAndRelease(samples: ShortArray, attributes: AudioAttributes) {
    // The playback head can stop advancing when the audio route changes under the track. The
    // wait below holds the shared tone lock and the transcript waits on it, so it must give up
    // eventually or one stuck track would block the conversation and every later tone. The
    // margin is generous compared with the polling interval and was not measured on a device.
    val playbackDeadline = SystemClock.elapsedRealtime() + samples.size * 1000L / SAMPLE_RATE + PLAYBACK_DEADLINE_MARGIN_MS
    val track = AudioTrack.Builder()
        .setAudioAttributes(attributes)
        .setAudioFormat(
            AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
        )
        .setBufferSizeInBytes(samples.size * 2)
        .setTransferMode(AudioTrack.MODE_STATIC)
        .build()
    try {
        track.write(samples, 0, samples.size)
        track.play()
        // MODE_STATIC plays the entire buffer once; we wait for the playhead to reach
        // the end so the caller blocks until the tone is fully audible before returning.
        while (track.playbackHeadPosition < samples.size) {
            if (SystemClock.elapsedRealtime() >= playbackDeadline) {
                Log.w(TAG, "Playback head stopped at ${track.playbackHeadPosition} of ${samples.size} samples; stopping the tone early")
                break
            }
            Thread.sleep(10)
        }
        track.stop()
    } finally {
        track.release()
    }
}

// Plays the period buffer as a seamless loop until the calling coroutine is cancelled. The caller
// holds the tone mutex across this function, so the mutex is released only after the track has
// been released.
private suspend fun playLoopingAndRelease(samples: ShortArray) {
    val track = AudioTrack.Builder()
        .setAudioAttributes(MEDIA_ATTRIBUTES)
        .setAudioFormat(
            AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
        )
        .setBufferSizeInBytes(samples.size * 2)
        .setTransferMode(AudioTrack.MODE_STATIC)
        .build()
    try {
        val written = track.write(samples, 0, samples.size)
        check(written == samples.size) {
            "AudioTrack.write returned $written for a buffer of ${samples.size} samples"
        }
        // The loop points may only be set while the track is stopped or paused, which it is until
        // play() is called. The whole buffer is the loop, so the period repeats without a gap.
        val loopPointsResult = track.setLoopPoints(0, samples.size, -1)
        check(loopPointsResult == AudioTrack.SUCCESS) {
            "AudioTrack.setLoopPoints returned $loopPointsResult"
        }
        track.play()
        Log.d(TAG, "Waiting tone started at ${SystemClock.elapsedRealtime()}ms")
        try {
            // The track repeats the buffer itself; this only waits for the cancellation that ends
            // the request. It is also the suspension that delivers that cancellation to the fade.
            awaitCancellation()
        } finally {
            // The tone can be stopped at any point of its swell, and a step in the waveform is
            // heard as a click, so the gain is stepped down to zero first. Thread.sleep rather
            // than a coroutine delay: this runs in a cancelled coroutine, where a suspension point
            // would throw at once and skip the wait.
            for (step in 1..WAITING_TONE_RELEASE_STEPS) {
                track.setVolume(1.0f - step.toFloat() / WAITING_TONE_RELEASE_STEPS)
                Thread.sleep(WAITING_TONE_RELEASE_MILLISECONDS / WAITING_TONE_RELEASE_STEPS)
            }
            track.stop()
            Log.d(TAG, "Waiting tone stopped at ${SystemClock.elapsedRealtime()}ms")
        }
    } finally {
        // Releasing always runs, also when write, setLoopPoints or play failed before the tone
        // started. Stopping a track that never played would throw and skip the release.
        track.release()
    }
}

object TonePlayer {
    // Each tone owns its own AudioTrack, so two tones playing at once would be summed by the
    // audio mixer and be heard as a chord. Tones are requested from different coroutines (the
    // screen, the recording loop and the view model), so the only way to keep them apart is to
    // serialise them here.
    private val toneMutex = Mutex()

    // Higher of the two turn tones. Marks the start of the user's turn: the microphone is live.
    suspend fun playStartTone(callModeActive: Boolean) {
        play(generateSine(frequencyHz = 880.0, durationMs = 200, amplitude = TONE_AMPLITUDE), "Start tone", callModeActive)
    }

    // Lower of the two turn tones. Marks the end of the user's turn: the VAD closed a speech
    // segment and transcription is starting.
    suspend fun playStopTone(callModeActive: Boolean) {
        play(generateSine(frequencyHz = 660.0, durationMs = 200, amplitude = TONE_AMPLITUDE), "Stop tone", callModeActive)
    }

    // Descending tone that marks the conversation being hung up, distinct from the turn tones.
    // It always plays as media: it sounds when Listening has ended and the headset is back in
    // media mode, and routing it as communication then would send it to the earpiece.
    suspend fun playHangupTone() {
        play(
            generateSweep(startFrequencyHz = 880.0, endFrequencyHz = 440.0, durationMs = 500, amplitude = TONE_AMPLITUDE),
            "Hangup tone",
            false,
        )
    }

    // Marks a turn that ended in an error. Two beeps of the same low pitch cannot be mistaken for
    // the turn tones, which are higher and always single. It takes callModeActive because a
    // failure can arrive while the headset is still in call mode.
    suspend fun playErrorTone(callModeActive: Boolean) {
        val beep = generateSine(frequencyHz = 330.0, durationMs = 140, amplitude = TONE_AMPLITUDE)
        val samples = beep + generateSilence(durationMs = 90) + beep
        play(samples, "Error tone", callModeActive)
    }

    // The soft pulse that says the app is waiting for a reply or a ticket request. It starts with
    // the request and runs until the caller cancels it, so its end is unmistakable. It always
    // plays as media, though it starts a moment before the mode withdraws Bluetooth call mode.
    suspend fun playWaitingTone() {
        withContext(Dispatchers.IO) {
            val samples = generateWaitingTone()
            toneMutex.withLock {
                // An uncontended withLock does not check for cancellation, so without this a Stop
                // that lands while the buffer is generated would still start the tone and then
                // fade it straight out.
                currentCoroutineContext().ensureActive()
                playLoopingAndRelease(samples)
            }
        }
    }

    // While a Bluetooth headset is in call mode, only the communication usage follows the call
    // channel; media usage stays on the media channel, which the headset has left. Without call
    // mode the communication usage would go to the phone earpiece instead of the speaker, so the
    // caller says which of the two applies for each tone.
    private suspend fun play(samples: ShortArray, toneName: String, callModeActive: Boolean) {
        val attributes = if (callModeActive) CALL_MODE_ATTRIBUTES else MEDIA_ATTRIBUTES
        withContext(Dispatchers.IO) {
            // The lock is taken and released inside the same dispatcher block as the playback, so
            // the track is always released before the lock is. If the lock were held by the caller
            // instead, a cancelled caller could free it while its track was still audible and the
            // next tone would overlap it.
            toneMutex.withLock {
                playAndRelease(samples, attributes)
            }
        }
        Log.d(TAG, "$toneName done at ${SystemClock.elapsedRealtime()}ms (callMode=$callModeActive)")
    }
}
