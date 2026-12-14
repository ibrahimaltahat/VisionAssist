package com.visionassist.ai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import com.visionassist.ai.MainActivity
import com.visionassist.ai.R

/**
 * Pure JVM helper computing Android API 29-34+ foreground service type bitmasks strictly from
 * currently granted runtime permissions so Android 14 never throws SecurityException during
 * degraded modes (e.g., Audio GPS-Only when Camera is denied, or Local Vision-Only when GPS is denied).
 */
object ForegroundServiceTypeResolver {
    const val TYPE_NONE: Int = 0
    const val TYPE_LOCATION: Int = 8          // ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
    const val TYPE_CAMERA: Int = 64           // ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
    const val TYPE_MICROPHONE: Int = 128      // ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE

    fun resolveMask(
        sdkInt: Int,
        micGranted: Boolean,
        cameraGranted: Boolean,
        locationGranted: Boolean
    ): Int {
        var mask = TYPE_NONE
        if (locationGranted) {
            mask = mask or TYPE_LOCATION
        }
        if (sdkInt >= 30) {
            if (cameraGranted) {
                mask = mask or TYPE_CAMERA
            }
            if (micGranted) {
                mask = mask or TYPE_MICROPHONE
            }
        }
        return mask
    }
}

/**
 * Dedicated Android Foreground LifecycleService (TECH_SPEC Item 3, API 29-37) keeping active
 * walking navigation, GPS tracking, Vosk command listening, and CameraX obstacle detection alive
 * across screen lock / backgrounding and releasing all sensors cleanly on stop.
 */
class VisionAssistForegroundService : LifecycleService() {

    inner class LocalBinder : Binder() {
        fun getService(): VisionAssistForegroundService = this@VisionAssistForegroundService
    }

    private val binder = LocalBinder()

    @Volatile
    private var isInForeground: Boolean = false

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                demoteAndStop()
                return START_NOT_STICKY
            }

            ACTION_START_OR_UPDATE -> {
                val statusText = intent.getStringExtra(EXTRA_STATUS_TEXT)
                    ?: DEFAULT_NOTIFICATION_TEXT
                val micGranted = intent.getBooleanExtra(EXTRA_MIC_GRANTED, false)
                val cameraGranted = intent.getBooleanExtra(EXTRA_CAMERA_GRANTED, false)
                val locationGranted = intent.getBooleanExtra(EXTRA_LOCATION_GRANTED, false)
                promoteToForeground(
                    statusText = statusText,
                    micGranted = micGranted,
                    cameraGranted = cameraGranted,
                    locationGranted = locationGranted
                )
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    /**
     * Promotes or updates this service in the foreground using ONLY the Android FGS type flags
     * whose corresponding runtime permissions are currently granted.
     */
    fun promoteToForeground(
        statusText: String,
        micGranted: Boolean,
        cameraGranted: Boolean,
        locationGranted: Boolean
    ): Boolean {
        ensureNotificationChannel()
        val fgsType = computeAndroidFgsType(
            micGranted = micGranted,
            cameraGranted = cameraGranted,
            locationGranted = locationGranted
        )
        if (fgsType == ForegroundServiceTypeResolver.TYPE_NONE) {
            // Never invoke startForeground with empty type mask on Android 14+.
            return false
        }

        val notification = buildNotification(statusText)
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                fgsType
            )
            isInForeground = true
            true
        } catch (_: SecurityException) {
            isInForeground = false
            false
        } catch (_: Exception) {
            isInForeground = false
            false
        }
    }

    fun updateNotification(statusText: String) {
        if (!isInForeground) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        try {
            manager.notify(NOTIFICATION_ID, buildNotification(statusText))
        } catch (_: Exception) {
            // Safe ignore if notifications are suppressed by user.
        }
    }

    fun demoteAndStop() {
        if (isInForeground) {
            try {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
                // Safe teardown.
            }
            isInForeground = false
        }
        stopSelf()
    }

    override fun onDestroy() {
        isInForeground = false
        super.onDestroy()
    }

    private fun computeAndroidFgsType(
        micGranted: Boolean,
        cameraGranted: Boolean,
        locationGranted: Boolean
    ): Int {
        var mask = 0
        if (locationGranted) {
            mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (cameraGranted) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            if (micGranted) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }
        return mask
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps hands-free walking guidance and obstacle detection active."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(CHANNEL_NAME)
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPendingIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID: String = "visionassist_active_session"
        const val CHANNEL_NAME: String = "VisionAssist Active Session"
        const val NOTIFICATION_ID: Int = 1001
        private const val DEFAULT_NOTIFICATION_TEXT: String =
            "Hands-free guidance and obstacle alerts active."

        const val ACTION_START_OR_UPDATE: String = "com.visionassist.ai.action.START_OR_UPDATE_FGS"
        const val ACTION_STOP: String = "com.visionassist.ai.action.STOP_FGS"
        const val EXTRA_STATUS_TEXT: String = "extra_status_text"
        const val EXTRA_MIC_GRANTED: String = "extra_mic_granted"
        const val EXTRA_CAMERA_GRANTED: String = "extra_camera_granted"
        const val EXTRA_LOCATION_GRANTED: String = "extra_location_granted"

        fun createStartIntent(
            context: Context,
            statusText: String,
            micGranted: Boolean,
            cameraGranted: Boolean,
            locationGranted: Boolean
        ): Intent = Intent(context, VisionAssistForegroundService::class.java).apply {
            action = ACTION_START_OR_UPDATE
            putExtra(EXTRA_STATUS_TEXT, statusText)
            putExtra(EXTRA_MIC_GRANTED, micGranted)
            putExtra(EXTRA_CAMERA_GRANTED, cameraGranted)
            putExtra(EXTRA_LOCATION_GRANTED, locationGranted)
        }

        fun createStopIntent(context: Context): Intent =
            Intent(context, VisionAssistForegroundService::class.java).apply {
                action = ACTION_STOP
            }
    }
}
