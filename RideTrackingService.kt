package com.cyclingloop.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Madar 8.6.83-beta (versionCode 164):
 * Foreground Service (foregroundServiceType="location") that keeps active ride
 * GPS tracking, elapsed time, and distance alive when the user switches apps
 * or turns off the screen.
 *
 * Lifecycle rules:
 * - Started ONLY when an active ride starts.
 * - Stopped immediately when the user finishes/stops the ride (or taps "إيقاف الرحلة" in the ongoing notification).
 * - Never runs without an active ride to avoid draining the battery.
 */
class RideTrackingService : Service(), LocationListener {

    companion object {
        const val CHANNEL_ID = "madar_active_ride_channel"
        const val NOTIFICATION_ID = 8683

        const val ACTION_START = "com.cyclingloop.app.action.RIDE_START"
        const val ACTION_UPDATE = "com.cyclingloop.app.action.RIDE_UPDATE"
        const val ACTION_STOP = "com.cyclingloop.app.action.RIDE_STOP"

        const val BROADCAST_LOCATION = "com.cyclingloop.app.broadcast.RIDE_LOCATION"
        const val BROADCAST_STOP_REQUEST = "com.cyclingloop.app.broadcast.RIDE_STOP_REQUEST"

        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_SUBTITLE = "extra_subtitle"
        const val EXTRA_DISTANCE_KM = "extra_distance_km"
        const val EXTRA_DURATION_TEXT = "extra_duration_text"
        const val EXTRA_LAT = "extra_lat"
        const val EXTRA_LNG = "extra_lng"
        const val EXTRA_ACCURACY = "extra_accuracy"
        const val EXTRA_TOTAL_DIST_M = "extra_total_dist_m"
        const val EXTRA_ELAPSED_SEC = "extra_elapsed_sec"
        const val EXTRA_TIMESTAMP_MS = "extra_timestamp_ms"

        @Volatile var isRunning: Boolean = false
        @Volatile var startedAtMs: Long = 0L
        @Volatile var lastLat: Double = Double.NaN
        @Volatile var lastLng: Double = Double.NaN
        @Volatile var lastAccuracyM: Float = -1f
        @Volatile var totalDistanceM: Double = 0.0
        @Volatile var lastTimestampMs: Long = 0L
        @Volatile var lastTitle: String = "مدار — رحلة جارية"
        @Volatile var lastSubtitle: String = "جارٍ تتبّع الموقع في الخلفية"

        fun snapshotJson(): String {
            val elapsedSec = if (isRunning && startedAtMs > 0L) {
                ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L)
            } else {
                0L
            }
            val latStr = if (!lastLat.isNaN()) lastLat.toString() else "null"
            val lngStr = if (!lastLng.isNaN()) lastLng.toString() else "null"
            return "{" +
                "\"running\":$isRunning," +
                "\"startedAtMs\":$startedAtMs," +
                "\"elapsedSec\":$elapsedSec," +
                "\"lat\":$latStr," +
                "\"lng\":$lngStr," +
                "\"accuracyM\":$lastAccuracyM," +
                "\"totalDistanceM\":${"%.1f".format(totalDistanceM)}," +
                "\"timestampMs\":$lastTimestampMs" +
                "}"
        }
    }

    private var locationManager: LocationManager? = null
    private var prevLocation: Location? = null
    private var lastGpsNanos: Long = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // User tapped "إيقاف الرحلة" in the persistent notification or app finished ride.
                sendBroadcast(Intent(BROADCAST_STOP_REQUEST).setPackage(packageName))
                stopTrackingAndSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                val distKm = intent.getStringExtra(EXTRA_DISTANCE_KM)
                val durTxt = intent.getStringExtra(EXTRA_DURATION_TEXT)
                val subtitle = when {
                    !distKm.isNullOrBlank() && !durTxt.isNullOrBlank() -> "المسافة: $distKm كم • المدة: $durTxt"
                    !intent.getStringExtra(EXTRA_SUBTITLE).isNullOrBlank() -> intent.getStringExtra(EXTRA_SUBTITLE)!!
                    else -> lastSubtitle
                }
                lastSubtitle = subtitle
                if (isRunning) {
                    updateNotification(lastTitle, lastSubtitle)
                }
                return START_STICKY
            }
            ACTION_START, null -> {
                val title = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "مدار — رحلة جارية"
                val subtitle = intent?.getStringExtra(EXTRA_SUBTITLE)?.takeIf { it.isNotBlank() } ?: "التتبّع والتوجيه يعملان في الخلفية"
                lastTitle = title
                lastSubtitle = subtitle
                if (!isRunning) {
                    startedAtMs = System.currentTimeMillis()
                    totalDistanceM = 0.0
                    prevLocation = null
                    lastGpsNanos = 0L
                    lastLat = Double.NaN
                    lastLng = Double.NaN
                    lastAccuracyM = -1f
                }
                isRunning = true
                val notif = buildNotification(lastTitle, lastSubtitle)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notif)
                }
                acquireWakeLock()
                startLocationUpdates()
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Madar::ActiveRideWakeLock")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld == false) {
                // Bounded timeout (6 hours max) so it can never leak forever.
                wakeLock?.acquire(6L * 60L * 60L * 1000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun startLocationUpdates() {
        val lm = locationManager ?: return
        if (!hasLocationPermission()) return
        try {
            lm.removeUpdates(this)
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 3f, this)
            }
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 10f, this)
            }
        } catch (_: SecurityException) {
            // Permission revoked while running — keep service safe without crashing.
        } catch (_: Exception) {}
    }

    override fun onLocationChanged(location: Location) {
        if (!isRunning) return
        val acc = location.accuracy
        if (acc > 100f) return // Ignore coarse inaccurate spikes
        // v8.6.92-beta: measure between fixes of one kind only. Network fixes are used for distance
        // only when GPS has been silent for 15s, otherwise GPS/network zig-zag doubles the total.
        val isGps = location.provider == LocationManager.GPS_PROVIDER
        val now = location.elapsedRealtimeNanos
        if (isGps) lastGpsNanos = now
        val gpsAlive = lastGpsNanos > 0L && now - lastGpsNanos < 15_000_000_000L
        if (acc <= 35f && (isGps || !gpsAlive)) {
            val prev = prevLocation
            if (prev == null || prev.provider != location.provider) {
                prevLocation = location
            } else {
                val d = prev.distanceTo(location).toDouble()
                val dt = (now - prev.elapsedRealtimeNanos) / 1_000_000_000.0
                if (d >= 4.0 && dt > 0) {
                    // faster than 65 km/h is a jump, not cycling
                    if (d / dt <= 18.0) totalDistanceM += d
                    prevLocation = location
                }
            }
        }
        lastLat = location.latitude
        lastLng = location.longitude
        lastAccuracyM = acc
        lastTimestampMs = location.time

        val elapsedSec = if (startedAtMs > 0L) ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L) else 0L
        val intent = Intent(BROADCAST_LOCATION).apply {
            setPackage(packageName)
            putExtra(EXTRA_LAT, lastLat)
            putExtra(EXTRA_LNG, lastLng)
            putExtra(EXTRA_ACCURACY, acc)
            putExtra(EXTRA_TOTAL_DIST_M, totalDistanceM)
            putExtra(EXTRA_ELAPSED_SEC, elapsedSec)
            putExtra(EXTRA_TIMESTAMP_MS, lastTimestampMs)
        }
        sendBroadcast(intent)
    }

    @Deprecated("Required for older Android APIs")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun stopTrackingAndSelf() {
        isRunning = false
        try {
            locationManager?.removeUpdates(this)
        } catch (_: Exception) {}
        releaseWakeLock()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        try { locationManager?.removeUpdates(this) } catch (_: Exception) {}
        releaseWakeLock()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val ch = NotificationChannel(
                CHANNEL_ID,
                "الرحلة الجارية (الخلفية)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار دائم يوضّح أن رحلة مدار جارية ويستمر تتبّع الموقع في الخلفية."
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(title: String, subtitle: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val openPending = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val stopIntent = Intent(this, RideTrackingService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(this, 1, stopIntent, piFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "إيقاف الرحلة", stopPending)
            .build()
    }

    private fun updateNotification(title: String, subtitle: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(title, subtitle))
    }
}
