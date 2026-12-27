package com.stavros.graham

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BluetoothScoManager"

// How long to wait for the headset to actually enter call mode after the request. The system
// takes its own few seconds to bring a SCO link up; past this the conversation continues on
// whatever route is active rather than staying silent.
private const val CALL_MODE_TIMEOUT_MS = 3000L
private const val CALL_MODE_POLL_INTERVAL_MS = 50L

private val BLUETOOTH_COMM_TYPES = setOf(
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER,
)

class BluetoothScoManager(private val context: Context) {
    // True from the moment call mode has been requested until stop() has withdrawn the request.
    // It deliberately does not mean the headset has finished switching: the switch is
    // asynchronous, and a request that is still being switched must still be withdrawn later.
    private var isRequestOutstanding = false

    // True only when the headset is known to be in call mode: its SCO link is connected, or an
    // LE Audio request was accepted. False after a timeout, when the headset may still be on its
    // media channel and a communication sound would go to the phone earpiece instead.
    var isCallModeConfirmed = false
        private set

    // True once a Bluetooth communication device has been selected and until stop() withdraws it,
    // including when the wait for the SCO link timed out: a headset that is still switching must
    // not be replaced by the speakerphone just because the link was slow.
    val isCallModeRequested: Boolean
        get() = isRequestOutstanding

    // Most recent SCO audio state broadcast by the system, or null until the first one arrives
    // and again after stop() withdrew a request. The broadcast is sticky, so the first one reports
    // the state as it is right now. Read on the main thread by the wait in start(), written on the
    // main thread by the receiver.
    private var scoAudioState: Int? = null

    // The input-side AudioDeviceInfo matching the communication device found by the last
    // findBluetoothDevice() call, for use as AudioRecord.setPreferredDevice(). Callers assign it
    // to the recorder before starting capture. Cleared when no Bluetooth communication device is
    // found, so a headset that disconnected mid-conversation cannot leave the recorder on a stale
    // device.
    var preferredInputDevice: AudioDeviceInfo? = null
        private set

    // Receives the SCO link state for both the legacy path and the API 31+ path: the framework
    // still broadcasts it when setCommunicationDevice() starts a SCO link.
    private val scoStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val state = intent.getIntExtra(
                AudioManager.EXTRA_SCO_AUDIO_STATE,
                AudioManager.SCO_AUDIO_STATE_ERROR,
            )
            scoAudioState = state
            Log.d(TAG, "SCO audio state changed: $state")
        }
    }

    init {
        context.registerReceiver(
            scoStateReceiver,
            IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
        )
    }

    // Sets the communication device so AudioRecord routes through the BT mic. Idempotent
    // while already active. The device is looked up on every start() because a headset can be
    // connected or disconnected between turns, and a cached device would then be stale.
    //
    // Returns once the headset is in call mode, or once the timeout has passed. Callers play
    // sounds only after it returns, because a sound that starts while the headset is switching
    // modes is dropped. If the caller is cancelled while waiting, the request stays in place with
    // isRequestOutstanding true, so the caller's later stop() still withdraws it.
    suspend fun start(audioManager: AudioManager) {
        if (isRequestOutstanding) {
            Log.d(TAG, "Already active; skipping start")
            return
        }
        if (!hasBluetoothConnectPermission()) {
            Log.d(TAG, "BLUETOOTH_CONNECT not granted; skipping BT mic setup")
            return
        }
        val requestedAt = SystemClock.elapsedRealtime()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Quick pre-check before the full enumeration: if no BT communication device
            // is available at all, skip the logging-heavy findBluetoothDevice() call.
            val hasBluetoothComm = audioManager.availableCommunicationDevices
                .any { it.type in BLUETOOTH_COMM_TYPES }
            if (!hasBluetoothComm) {
                preferredInputDevice = null
                return
            }
            val device = findBluetoothDevice(audioManager) ?: run {
                Log.d(TAG, "No BT communication device found; using default mic")
                return
            }
            Log.d(TAG, "Call mode requested at ${requestedAt}ms: ${device.productName}, type=${device.type}")
            var acceptedDevice = device
            var accepted = audioManager.setCommunicationDevice(acceptedDevice)
            Log.d(TAG, "setCommunicationDevice(${acceptedDevice.productName}, type=${acceptedDevice.type}) -> $accepted (${SystemClock.elapsedRealtime() - requestedAt}ms)")
            if (!accepted) {
                Log.d(TAG, "setCommunicationDevice failed; retrying with a fresh lookup")
                val retryDevice = findBluetoothDevice(audioManager) ?: return
                accepted = audioManager.setCommunicationDevice(retryDevice)
                Log.d(TAG, "setCommunicationDevice retry(${retryDevice.productName}, type=${retryDevice.type}) -> $accepted")
                if (!accepted) return
                acceptedDevice = retryDevice
            }
            isRequestOutstanding = true
            awaitCallMode(acceptedDevice.type, requestedAt)
        } else {
            // Without a connected SCO headset there is nothing to switch to, and waiting for a
            // connection that never comes would delay every turn by the whole timeout.
            val hasScoHeadset = audioManager.getDevices(
                AudioManager.GET_DEVICES_INPUTS or AudioManager.GET_DEVICES_OUTPUTS,
            ).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            if (!hasScoHeadset) {
                Log.d(TAG, "No Bluetooth SCO device connected; using default mic")
                preferredInputDevice = null
                return
            }
            Log.d(TAG, "Call mode requested at ${requestedAt}ms: legacy Bluetooth SCO")
            @Suppress("DEPRECATION")
            audioManager.startBluetoothSco()
            isRequestOutstanding = true
            awaitCallMode(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, requestedAt)
        }
        // The wait can finish without suspending if the link is already up, and the caller may
        // have been cancelled meanwhile (the user pressed Stop). Failing here keeps the caller
        // from starting the recorder for a conversation that is no longer in Listening.
        currentCoroutineContext().ensureActive()
    }

    // Waits until the headset's SCO link is connected. AudioManager.getCommunicationDevice() is
    // of no use for this: in the Android framework source (AudioDeviceBroker, read for Android 12
    // and 14) setCommunicationDevice() applies the requested device to the
    // routing before it returns, so that getter and its change listener already report the
    // device while the headset is still switching. The link is brought up afterwards and the
    // only public signal for it is the SCO audio state broadcast.
    private suspend fun awaitCallMode(deviceType: Int, requestedAt: Long) {
        // LE Audio has no SCO link to connect. The framework source shows its route being applied
        // inside setCommunicationDevice(), so there is nothing left to wait for here.
        if (deviceType != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
            isCallModeConfirmed = true
            Log.d(TAG, "Call mode active after ${SystemClock.elapsedRealtime() - requestedAt}ms (LE Audio, no SCO link)")
            return
        }
        val isConnected = withTimeoutOrNull(CALL_MODE_TIMEOUT_MS) {
            while (scoAudioState != AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                delay(CALL_MODE_POLL_INTERVAL_MS)
            }
        } != null
        val elapsed = SystemClock.elapsedRealtime() - requestedAt
        if (isConnected) {
            isCallModeConfirmed = true
            Log.d(TAG, "Call mode active after ${elapsed}ms")
        } else {
            Log.w(TAG, "Call mode not active after ${elapsed}ms; continuing on the current route (last SCO state=$scoAudioState)")
        }
    }

    fun stop(audioManager: AudioManager) {
        // Cleared even when no request is outstanding: the headset removal handler stops the audio
        // first and then ends the conversation with an error, and the tone it plays has to be media
        // rather than communication usage, which would now go to the phone earpiece.
        isCallModeConfirmed = false
        if (!isRequestOutstanding) {
            Log.d(TAG, "Not active; skipping stop")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
            Log.d(TAG, "Cleared communication device")
        } else if (hasBluetoothConnectPermission()) {
            Log.d(TAG, "Stopping Bluetooth SCO (legacy)")
            @Suppress("DEPRECATION")
            audioManager.stopBluetoothSco()
        } else {
            Log.d(TAG, "BLUETOOTH_CONNECT not granted; skipping legacy SCO stop")
        }
        // The last SCO state belongs to the request just withdrawn. Listening can restart before
        // the system broadcasts the disconnect, and that stale connected state would end the next
        // wait at once. Clearing it makes the next start() wait for a fresh connected broadcast.
        scoAudioState = null
        isRequestOutstanding = false
    }

    // Enumerates available communication devices, picks the first non-builtin one, and keeps the
    // matching input device for AudioRecord.setPreferredDevice(). The lookup runs on every
    // start(), because a headset that went away between turns must not leave its input device
    // behind for the recorder.
    @RequiresApi(Build.VERSION_CODES.S)
    private fun findBluetoothDevice(audioManager: AudioManager): AudioDeviceInfo? {
        val inputDevices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        Log.d(TAG, "Input devices (${inputDevices.size} total):")
        for (device in inputDevices) {
            Log.d(TAG, "  id=${device.id}, type=${device.type}, name=${device.productName}")
        }

        val commDevices = audioManager.availableCommunicationDevices
        Log.d(TAG, "Available communication devices (${commDevices.size} total):")
        for (device in commDevices) {
            Log.d(TAG, "  id=${device.id}, type=${device.type}, name=${device.productName}, isSink=${device.isSink}")
        }

        val chosen = commDevices.firstOrNull { it.type in BLUETOOTH_COMM_TYPES }
        if (chosen == null) {
            preferredInputDevice = null
            return null
        }

        preferredInputDevice = inputDevices.firstOrNull { it.id == chosen.id }
            ?: inputDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
        Log.d(TAG, "Chose communication device: ${chosen.productName} type=${chosen.type}, preferredInput=${preferredInputDevice?.productName}")
        return chosen
    }

    // BLUETOOTH_CONNECT is only a runtime permission from API 31 onward; on older versions
    // the manifest declaration alone is sufficient and the call is always safe.
    private fun hasBluetoothConnectPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun destroy() {
        Log.d(TAG, "Destroying BluetoothScoManager")
        preferredInputDevice = null
        context.unregisterReceiver(scoStateReceiver)
    }
}
