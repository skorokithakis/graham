package com.stavros.graham

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

private const val TAG = "ConversationService"
private const val CHANNEL_ID = "conversation_channel"
private const val NOTIFICATION_ID = 1

// What the notification says when the caller names no text of its own: Colloquy's wording.
const val DEFAULT_NOTIFICATION_TEXT = "Conversation active"

// Foreground service that keeps the app alive and retains microphone access
// when the user switches to another app during a conversation.
class ConversationService : Service() {

    companion object {
        // Each voice mode names itself in the notification, so that a phone that is left waiting
        // does not claim a conversation is running.
        const val EXTRA_NOTIFICATION_TEXT = "notificationText"

        // Only Colloquy has tools that read the position, so only its sessions ask the service
        // for the location foreground type.
        const val EXTRA_ALLOW_LOCATION = "allowLocation"
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            createNotificationChannel()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "Starting foreground service")
        val notificationText = intent?.getStringExtra(EXTRA_NOTIFICATION_TEXT)
            ?: DEFAULT_NOTIFICATION_TEXT

        val tapIntent = Intent(this, MainActivity::class.java).apply {
            this.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, tapIntent, PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = buildNotification(notificationText, pendingIntent)

        // The foreground type parameter exists from Android 10 on; before that the service calls
        // the two-argument startForeground, which needs no type.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startWithForegroundType(notification, intent)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(
        notificationText: String,
        pendingIntent: PendingIntent,
    ): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Graham")
            .setContentText(notificationText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun startWithForegroundType(notification: Notification, intent: Intent?) {
        // Android 14 throws when a service starts with a foreground type whose permission was not
        // granted, so the location type is only claimed when the app may actually read a position.
        val hasLocationPermission =
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        val allowLocation = intent?.getBooleanExtra(EXTRA_ALLOW_LOCATION, false) ?: false
        val locationType = if (allowLocation && hasLocationPermission) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else {
            // 0 is FOREGROUND_SERVICE_TYPE_NONE, the valid no-type value on Android 10; the named
            // constant is deprecated from Android 14.
            0
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // Android 10 has no microphone foreground type, so only the location type is valid.
            startForeground(NOTIFICATION_ID, notification, locationType)
            return
        }
        startWithMicrophoneForegroundType(notification, locationType)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun startWithMicrophoneForegroundType(
        notification: Notification,
        locationType: Int,
    ) {
        val serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or locationType
        try {
            startForeground(NOTIFICATION_ID, notification, serviceType)
        } catch (exception: SecurityException) {
            // Android 14 also refuses the location type when the app has no while-in-use access to
            // location at that moment, for example on a start from the background. A conversation
            // with no microphone is worse than one whose get_location tool fails, so the service
            // starts with the microphone alone and the tool reports its own error.
            if (serviceType == ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) {
                startAsShortService(notification, exception)
                return
            }
            Log.w(TAG, "Location foreground type refused; starting with the microphone only")
            try {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } catch (microphoneException: SecurityException) {
                startAsShortService(notification, microphoneException)
            }
        }
    }

    // Android 14 can also refuse the microphone only start, for example when the screen was locked
    // or asleep and no activity was visible. A service that never calls startForeground is killed
    // by the platform, so this still goes to the foreground, with the short service type, which
    // needs no while-in-use access, and stops the service at once. Below Android 14 the microphone
    // type does not throw, so a refusal there is a real error and is left to propagate.
    private fun startAsShortService(notification: Notification, exception: SecurityException) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) throw exception
        Log.w(TAG, "Microphone foreground type refused; starting as a short service and stopping")
        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
        )
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Log.d(TAG, "Stopping foreground service")
        super.onDestroy()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Active conversation",
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }
}
