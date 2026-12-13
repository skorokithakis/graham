package com.stavros.graham

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat

private const val TAG = "ConversationService"
private const val CHANNEL_ID = "conversation_channel"
private const val NOTIFICATION_ID = 1

// What the notification says when the caller names no text of its own: chat mode's wording, which
// predates the second voice mode.
const val DEFAULT_NOTIFICATION_TEXT = "Conversation active"

// Foreground service that keeps the app alive and retains microphone access
// when the user switches to another app during a conversation.
class ConversationService : Service() {

    companion object {
        // Each voice mode names itself in the notification, so that a phone that is left waiting
        // does not claim a conversation is running.
        const val EXTRA_NOTIFICATION_TEXT = "notificationText"

        // Only chat mode has tools that read the position, so only its sessions ask the service
        // for the location foreground type.
        const val EXTRA_ALLOW_LOCATION = "allowLocation"
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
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

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Graham")
            .setContentText(notificationText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        // Android 14 throws when a service starts with a foreground type whose permission was not
        // granted, so the location type is only claimed when the app may actually read a position.
        val hasLocationPermission =
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        val allowLocation = intent?.getBooleanExtra(EXTRA_ALLOW_LOCATION, false) ?: false
        val serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
            if (allowLocation && hasLocationPermission) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        try {
            startForeground(NOTIFICATION_ID, notification, serviceType)
        } catch (_: SecurityException) {
            // Android 14 also refuses the location type when the app has no while-in-use access to
            // location at that moment, for example on a start from the background. A conversation
            // with no microphone is worse than one whose get_location tool fails, so the service
            // starts with the microphone alone and the tool reports its own error.
            Log.w(TAG, "Location foreground type refused; starting with the microphone only")
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Log.d(TAG, "Stopping foreground service")
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Active conversation",
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }
}
