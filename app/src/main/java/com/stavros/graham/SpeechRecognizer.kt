package com.stavros.graham

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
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
private const val ASSET_DIR = "parakeet-tdt-ctc-110m"
private const val MODEL_FILE = "model.onnx"
private const val TOKENS_FILE = "tokens.txt"
private const val VAD_MODEL_FILE = "silero_vad.onnx"
private const val SAMPLE_RATE = 16000

// Silero VAD expects exactly 512 samples per window at 16kHz.
private const val VAD_WINDOW_SIZE = 512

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
    private var recognizer: OfflineRecognizer? = null
    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null

    // SupervisorJob so that a failed recording coroutine doesn't cancel the scope itself,
    // allowing a subsequent startListening() call to launch a new coroutine.
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile private var isListening = false

    // Copies model files from assets to filesDir on first launch so that sherpa-onnx
    // (which reads files by path, not via AssetManager) can find them.
    private fun ensureModelsOnDisk(): File = ModelAssets.ensureOnDisk(
        context = context,
        assetDir = ASSET_DIR,
        tag = TAG,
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

        val nemoConfig = OfflineNemoEncDecCtcModelConfig()
        nemoConfig.model = File(modelDir, MODEL_FILE).absolutePath

        val modelConfig = OfflineModelConfig()
        modelConfig.nemo = nemoConfig
        modelConfig.tokens = File(modelDir, TOKENS_FILE).absolutePath
        modelConfig.numThreads = 2
        modelConfig.provider = "cpu"
        modelConfig.debug = false

        val recognizerConfig = OfflineRecognizerConfig()
        recognizerConfig.featConfig.sampleRate = SAMPLE_RATE
        recognizerConfig.modelConfig = modelConfig

        recognizer = OfflineRecognizer(assetManager = null, config = recognizerConfig)
        Log.d(TAG, "OfflineRecognizer initialized")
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
        val currentRecognizer = recognizer ?: run {
            onError("SpeechRecognizer not initialized")
            return false
        }

        val minBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        // Use at least 8 VAD windows worth of buffer to avoid overruns.
        val bufferSize = maxOf(minBufferSize, VAD_WINDOW_SIZE * 8 * 2)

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

        audioRecord = record
        isListening = true
        record.startRecording()
        Log.d(TAG, "Recorder started at ${SystemClock.elapsedRealtime()}ms; routedDevice=${record.routedDevice?.let { "${it.productName} type=${it.type}" } ?: "null"}")

        recordingJob = scope.launch {
            runRecordingLoop(record, currentVad, currentRecognizer)
        }
        return true
    }

    private suspend fun runRecordingLoop(
        record: AudioRecord,
        currentVad: Vad,
        currentRecognizer: OfflineRecognizer,
    ) {
        val shortBuffer = ShortArray(VAD_WINDOW_SIZE)
        var wasSpeechDetected = false

        try {
            while (isListening) {
                val samplesRead = record.read(shortBuffer, 0, VAD_WINDOW_SIZE)
                if (samplesRead <= 0) continue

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
                        handleSpeechEnd(currentVad, currentRecognizer)
                    }
                    currentVad.reset()
                }

                wasSpeechDetected = isSpeechNow
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            Log.e(TAG, "Recording loop error", exception)
            withContext(Dispatchers.Main) { onError(exception.message ?: "Unknown recording error") }
        } finally {
            Log.d(TAG, "Recording loop exited")
        }
    }

    // Drains the segments the VAD queued for one utterance. The stop tone and the transcription
    // run at the same time, because waiting for the tone before transcribing would add its whole
    // length to every turn. The results are still held back until the tone has ended: delivering
    // one switches the conversation to Sending, and the screen then takes the headset out of
    // Bluetooth call mode, which would cut the tone off.
    private suspend fun handleSpeechEnd(currentVad: Vad, currentRecognizer: OfflineRecognizer) {
        coroutineScope {
            val stopTone = async { withContext(Dispatchers.Main) { onSpeechSegmentEnded() } }

            var hasTranscript = false
            while (!currentVad.empty()) {
                val segment = currentVad.front()
                currentVad.pop()
                val transcript = transcribeSegment(segment.samples, currentRecognizer)
                if (transcript == null) continue
                hasTranscript = true
                stopTone.await()
                withContext(Dispatchers.Main) { onResult(transcript.text, transcript.audioFilePath) }
            }

            // Nothing usable came out, so the recognizer keeps listening. The user has heard a stop
            // tone that turned out to be wrong, and the start tone corrects that once the stop tone
            // has ended, so the two never overlap.
            if (!hasTranscript) {
                stopTone.await()
                withContext(Dispatchers.Main) { onBlankTranscript() }
            }
        }
    }

    private class Transcript(val text: String, val audioFilePath: String)

    // Returns null when the segment transcribes to blank text.
    private suspend fun transcribeSegment(samples: FloatArray, currentRecognizer: OfflineRecognizer): Transcript? {
        val startedAt = SystemClock.elapsedRealtime()
        Log.d(TAG, "Transcribing segment of ${samples.size} samples at ${startedAt}ms")
        val audioFilePath = writeSttLog(samples)
        val stream = currentRecognizer.createStream()
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            currentRecognizer.decode(stream)
            val text = currentRecognizer.getResult(stream).text.trim()
            Log.d(TAG, "Transcription result: '$text'")
            val finishedAt = SystemClock.elapsedRealtime()
            Log.d(TAG, "Transcription done at ${finishedAt}ms (took ${finishedAt - startedAt}ms)")
            if (text.isNotBlank()) return Transcript(text, audioFilePath)
            return null
        } finally {
            stream.release()
        }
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
    }

    fun destroy() {
        Log.d(TAG, "Destroying SpeechRecognizer")
        isListening = false
        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null
        vad?.release()
        vad = null
        recognizer?.release()
        recognizer = null
        scope.cancel()
    }
}
