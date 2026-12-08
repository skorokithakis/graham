package com.stavros.graham

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

private const val TAG = "SpeechRecognizer"
private const val VAD_ASSET_DIR = "silero-vad"
private const val VAD_MODEL_FILE = "silero_vad.onnx"
// The directory older releases kept the voice activity model in, next to the speech model that
// is no longer used.
private const val LEGACY_PARAKEET_DIR = "parakeet-tdt-ctc-110m"
private const val SAMPLE_RATE = 16000

// Silero VAD expects exactly 512 samples per window at 16kHz.
private const val VAD_WINDOW_SIZE = 512

// How much audio the recorder must be able to hold while the recording loop is not reading.
private const val RECORD_BUFFER_SECONDS = 2
private const val BYTES_PER_SAMPLE = 2

// What a Soniox region may look like: one hostname label, within the 63 characters a label may
// have. Anything else could change the host the stream is sent to, or make the URL invalid.
private val SONIOX_REGION_PATTERN = Regex("^[a-z0-9-]{1,63}$")

// The range of printable ASCII characters, without the space. The key is sent as an HTTP header,
// where a control character or anything outside ASCII makes the request invalid.
private const val PRINTABLE_ASCII_FIRST = 0x21
private const val PRINTABLE_ASCII_LAST = 0x7E

/**
 * @param onResult called on the main thread with the text of a transcribed speech segment.
 * @param onSpeechSegmentEnded called on the main thread when the VAD closes a speech segment and
 * a segment is queued, at the same moment transcription begins. It is suspending and the
 * transcription results are delivered only after it has returned.
 * @param onBlankTranscript called on the main thread after [onSpeechSegmentEnded] has returned,
 * when every queued segment transcribed to blank text and listening continues.
 * @param onError called on the main thread when listening has to stop.
 * @param onRmsChanged called on the main thread with the loudness of the last audio window.
 */
class SpeechRecognizer(
    private val context: Context,
    private val onResult: (String, String?) -> Unit,
    private val onSpeechSegmentEnded: suspend () -> Unit,
    private val onBlankTranscript: suspend () -> Unit,
    private val onError: (String) -> Unit,
    private val onRmsChanged: (Float) -> Unit,
) {
    var preferredInputDevice: AudioDeviceInfo? = null

    private var vad: Vad? = null
    private var sonioxStream: SonioxStream? = null
    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null

    private val settings = Settings(context)

    // SupervisorJob so that a failed recording coroutine doesn't cancel the scope itself,
    // allowing a subsequent startListening() call to launch a new coroutine.
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile private var isListening = false

    // Copies model files from assets to filesDir on first launch so that sherpa-onnx
    // (which reads files by path, not via AssetManager) can find them.
    private fun ensureModelsOnDisk(): File = ModelAssets.ensureOnDisk(
        context = context,
        assetDir = VAD_ASSET_DIR,
        tag = TAG,
        legacyDirName = LEGACY_PARAKEET_DIR,
    )

    suspend fun initialize(): Unit = withContext(Dispatchers.IO) {
        Log.d(TAG, "Initializing SpeechRecognizer")
        val modelDir = ensureModelsOnDisk()

        val sileroConfig = SileroVadModelConfig()
        sileroConfig.model = File(modelDir, VAD_MODEL_FILE).absolutePath
        sileroConfig.threshold = 0.5f
        sileroConfig.minSilenceDuration = 0.5f
        sileroConfig.minSpeechDuration = 0.25f
        sileroConfig.windowSize = VAD_WINDOW_SIZE
        sileroConfig.maxSpeechDuration = 30.0f

        val vadConfig = VadModelConfig()
        vadConfig.sileroVadModelConfig = sileroConfig
        vadConfig.sampleRate = SAMPLE_RATE
        vadConfig.numThreads = 1
        vadConfig.provider = "cpu"
        vadConfig.debug = false

        vad = Vad(assetManager = null, config = vadConfig)
        Log.d(TAG, "VAD initialized")
    }

    /**
     * Returns true only when this call started the recorder. Failures are reported through
     * [onError] and return false, so the caller can play a tone for a live microphone without
     * beeping when recording never began.
     */
    fun startListening(): Boolean {
        if (isListening) {
            Log.w(TAG, "startListening() called while already listening; ignoring")
            return false
        }

        val currentVad = vad ?: run {
            onError("SpeechRecognizer not initialized")
            return false
        }

        // Read on every start, so that settings entered while the app runs take effect.
        val apiKey = settings.sonioxApiKey.trim()
        if (apiKey.isEmpty()) {
            onError("Soniox API key is not set")
            return false
        }
        // The key is never written to a log or an error message, so it is only described here.
        if (apiKey.any { character -> character.code !in PRINTABLE_ASCII_FIRST..PRINTABLE_ASCII_LAST }) {
            onError("Invalid Soniox API key")
            return false
        }
        val region = settings.sonioxRegion.trim().lowercase()
        if (region.isNotEmpty() && !SONIOX_REGION_PATTERN.matches(region)) {
            onError("Invalid Soniox region")
            return false
        }

        val minBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        // The recorder keeps filling this buffer while the loop is not reading from it, and
        // audio that arrives while it is full is lost. The loop stops reading while it waits for
        // Soniox's final transcript and for the stop tone to finish, so the buffer has to hold
        // that whole wait. Two seconds is far more than the transcript needs and more than the
        // stop tone lasts, and it is 64,000 bytes at this sample rate.
        val bufferSize = maxOf(
            minBufferSize,
            SAMPLE_RATE * BYTES_PER_SAMPLE * RECORD_BUFFER_SECONDS,
        )

        // VOICE_COMMUNICATION enables AGC/AEC/NS which helps BT mic quality but degrades
        // STT accuracy on the built-in mic. Use it only when routing to a BT device.
        val audioSource = if (preferredInputDevice != null) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.MIC
        }

        val record = AudioRecord(
            audioSource,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize,
        )

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            onError("AudioRecord failed to initialize")
            return false
        }

        preferredInputDevice?.let { device ->
            val accepted = record.setPreferredDevice(device)
            Log.d(TAG, "setPreferredDevice(${device.productName}, type=${device.type}, id=${device.id}) -> $accepted")
        }

        val stream = SonioxStream(
            apiKey = apiKey,
            region = region,
            onFailure = ::onSonioxStreamFailure,
        )

        audioRecord = record
        sonioxStream = stream
        isListening = true
        record.startRecording()
        Log.d(TAG, "Recorder started at ${SystemClock.elapsedRealtime()}ms; routedDevice=${record.routedDevice?.let { "${it.productName} type=${it.type}" } ?: "null"}")

        recordingJob = scope.launch {
            runRecordingLoop(record, currentVad, stream)
        }
        return true
    }

    private suspend fun runRecordingLoop(
        record: AudioRecord,
        currentVad: Vad,
        stream: SonioxStream,
    ) {
        val shortBuffer = ShortArray(VAD_WINDOW_SIZE)
        var wasSpeechDetected = false

        try {
            while (isListening) {
                val samplesRead = record.read(shortBuffer, 0, VAD_WINDOW_SIZE)
                if (samplesRead <= 0) continue

                stream.sendAudio(shortBuffer, samplesRead)

                val floatSamples = FloatArray(samplesRead) { index ->
                    shortBuffer[index] / Short.MAX_VALUE.toFloat()
                }

                val rms = computeRms(floatSamples)
                withContext(Dispatchers.Main) { onRmsChanged(rms) }

                currentVad.acceptWaveform(floatSamples)

                val isSpeechNow = currentVad.isSpeechDetected()

                if (wasSpeechDetected && !isSpeechNow) {
                    val speechEndedAt = SystemClock.elapsedRealtime()
                    // Speech segment just ended. The VAD can flip to silence without having kept a
                    // segment (the sound was shorter than its minimum speech duration), and that is
                    // not the end of anything the user said, so nothing is signalled then.
                    if (!currentVad.empty()) {
                        Log.d(TAG, "VAD speech end at ${speechEndedAt}ms")
                        handleSpeechEnd(currentVad, stream)
                    }
                    currentVad.reset()
                }

                wasSpeechDetected = isSpeechNow
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: SonioxStreamFailed) {
            // The stream reported this failure to the owner when it happened, which is what ends
            // listening. Reporting it again here would be the same error reaching the owner twice.
            Log.w(TAG, "Recording loop ended by a failed Soniox stream", exception)
        } catch (exception: Exception) {
            Log.e(TAG, "Recording loop error", exception)
            withContext(Dispatchers.Main) { onError(exception.message ?: "Unknown recording error") }
        } finally {
            Log.d(TAG, "Recording loop exited")
        }
    }

    // Called by the stream on an OkHttp thread. onError has to run on the main thread, so the
    // check runs there as well, next to the code that replaces or closes the current stream.
    private fun onSonioxStreamFailure(stream: SonioxStream, message: String) {
        scope.launch {
            withContext(Dispatchers.Main) {
                // A stream that is no longer the current one belongs to a listening session that
                // has already ended, and its failure says nothing about the current one.
                if (sonioxStream === stream) onError(message)
            }
        }
    }

    // Drains the segments the VAD queued for one utterance. The stop tone and the transcription
    // run at the same time, because waiting for the tone before transcribing would add its whole
    // length to every turn. The results are still held back until the tone has ended: delivering
    // one switches the conversation to Sending, and the screen then takes the headset out of
    // Bluetooth call mode, which would cut the tone off.
    private suspend fun handleSpeechEnd(currentVad: Vad, stream: SonioxStream) {
        coroutineScope {
            val stopTone = async { withContext(Dispatchers.Main) { onSpeechSegmentEnded() } }

            val audioFilePaths = drainUtterance(currentVad)
            val text = stream.finalizeUtterance()
            Log.d(TAG, "Transcription result: '$text'")
            stopTone.await()

            // Nothing usable came out, so the recognizer keeps listening. The user has heard a stop
            // tone that turned out to be wrong, and the start tone corrects that once the stop tone
            // has ended, so the two never overlap.
            if (text.isBlank()) {
                withContext(Dispatchers.Main) { onBlankTranscript() }
            } else {
                // One utterance normally has one segment. If it has more, only the first one is
                // attached, because the transcript is one message.
                val audioFilePath = audioFilePaths.first()
                withContext(Dispatchers.Main) { onResult(text, audioFilePath) }
            }
        }
    }

    // Empties the VAD and writes one WAV file for each segment, before Soniox is asked for the
    // transcript. Logging here keeps the recording of what was said whatever the network does,
    // so a failed transcription can still be listened to. Returns the paths of the files.
    private suspend fun drainUtterance(currentVad: Vad): List<String> {
        val audioFilePaths = mutableListOf<String>()
        while (!currentVad.empty()) {
            val segment = currentVad.front()
            currentVad.pop()
            audioFilePaths += writeSttLog(segment.samples)
        }
        return audioFilePaths
    }

    private suspend fun writeSttLog(samples: FloatArray): String = withContext(Dispatchers.IO) {
        val shorts = ShortArray(samples.size) { index ->
            (samples[index].coerceIn(-1.0f, 1.0f) * Short.MAX_VALUE).toInt().toShort()
        }
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmssSSS"))
        val file = File(context.cacheDir, "audio_logs/stt/stt_$timestamp.wav")
        WavWriter.write(file, shorts, SAMPLE_RATE)
        Log.d(TAG, "STT audio written to ${file.absolutePath}")
        file.absolutePath
    }

    private fun computeRms(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        val sumOfSquares = samples.fold(0f) { accumulator, sample -> accumulator + sample * sample }
        val linearRms = Math.sqrt((sumOfSquares / samples.size).toDouble()).toFloat()
        if (linearRms <= 0f) return 0f
        // Convert to dB and shift into the 0–10 range that WaveformIndicator expects.
        // 20*log10 of typical speech RMS (~0.05–0.3) gives roughly -26 to -10 dB.
        // Adding 30 maps this to roughly 4–20, then clamping to 0–10.
        val db = (20.0 * Math.log10(linearRms.toDouble())).toFloat() + 30f
        return db.coerceAtLeast(0f)
    }

    fun stopListening() {
        Log.d(TAG, "Stopping listening")
        isListening = false
        recordingJob?.cancel()
        recordingJob = null
        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null
        vad?.reset()
        sonioxStream?.close()
        sonioxStream = null
    }

    fun destroy() {
        Log.d(TAG, "Destroying SpeechRecognizer")
        isListening = false
        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null
        vad?.release()
        vad = null
        sonioxStream?.close()
        sonioxStream = null
        scope.cancel()
    }
}
