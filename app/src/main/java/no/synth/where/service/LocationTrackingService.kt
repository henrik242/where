package no.synth.where.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import no.synth.where.MainActivity
import no.synth.where.R
import no.synth.where.WhereApplication
import no.synth.where.data.NavigationSession
import no.synth.where.data.geo.LatLng
import no.synth.where.data.navigation.NavigationNotificationContent
import no.synth.where.data.navigation.TrackNavigator
import no.synth.where.data.navigation.toNotificationContent
import no.synth.where.location.playServicesAvailable
import no.synth.where.util.Logger
import no.synth.where.util.RemainingTime
import no.synth.where.util.currentTimeMillis
import no.synth.where.util.remainingTimeOf

/**
 * Foreground service that owns the location stream (fused, or platform GPS without
 * Google Play Services) and the platform notification while recording, navigating,
 * or live-share is active. While
 * navigating it also runs the [TrackNavigator] and publishes progress through
 * [no.synth.where.data.TrackRepository.navigationProgress], so navigation keeps
 * working when the app is backgrounded. Client lifecycle (creation, transitions
 * between RECORDING/LIVE/NONE) is delegated to
 * [no.synth.where.data.OnlineTrackingCoordinator].
 */
class LocationTrackingService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Null without Google Play Services; platform GPS is used instead.
    private var fusedLocationClient: FusedLocationProviderClient? = null
    private val locationManager by lazy { getSystemService(LocationManager::class.java) }

    private val app get() = applicationContext as WhereApplication
    private val trackRepository get() = app.trackRepository
    private val userPreferences get() = app.userPreferences
    private val coordinator get() = app.onlineTrackingCoordinator

    private var notificationTickJob: Job? = null

    private data class NotificationState(
        val recording: Boolean,
        val navigating: Boolean,
        val shareActive: Boolean,
        val shareUntilMillis: Long,
    ) {
        val anyActive: Boolean get() = recording || navigating || shareActive
    }

    // Rebuilt when the session's track or direction changes. Only touched from
    // onLocation (main looper), so no synchronization is needed.
    private var navigator: TrackNavigator? = null
    private var navigatorSessionKey: Pair<String, Boolean>? = null

    private fun navigatorFor(session: NavigationSession): TrackNavigator {
        val key = session.track.id to session.reversed
        val existing = navigator
        if (existing != null && key == navigatorSessionKey) return existing
        val built = TrackNavigator(session.track, session.reversed)
        navigator = built
        navigatorSessionKey = key
        return built
    }

    private fun onLocation(location: Location) {
        if (location.isMock) return
        if (!location.hasAccuracy() || location.accuracy > MAX_ACCEPTABLE_ACCURACY_M) return

        val latLng = LatLng(location.latitude, location.longitude)
        if (!trackRepository.acceptFix(latLng)) return

        val altitude = if (location.hasAltitude()) location.altitude else null
        val accuracy = location.accuracy

        trackRepository.addTrackPoint(
            latLng = latLng,
            altitude = altitude,
            accuracy = accuracy
        )
        trackRepository.navigation.value?.let { session ->
            trackRepository.updateNavigationProgress(navigatorFor(session).progressAt(latLng))
        }
        coordinator.sendPoint(latLng, altitude, accuracy)
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let(::onLocation)
        }
    }

    private val platformListener = LocationListener(::onLocation)

    override fun onCreate() {
        super.onCreate()
        if (playServicesAvailable(this)) {
            fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        }
        createNotificationChannel()
        observeNotificationState()
        observeNavigationProgress()
    }

    private fun observeNotificationState() {
        serviceScope.launch {
            combine(
                trackRepository.isRecording,
                trackRepository.navigation,
                userPreferences.liveShareUntilMillis,
            ) { recording, navigation, until ->
                NotificationState(
                    recording = recording,
                    navigating = navigation != null,
                    shareActive = until > currentTimeMillis(),
                    shareUntilMillis = until,
                )
            }.distinctUntilChanged().collect { state ->
                if (!state.anyActive) {
                    stopNotificationTicker()
                    stopSelf()
                    return@collect
                }
                startForeground(NOTIFICATION_ID, createNotification(state))
                if (state.shareActive) startNotificationTicker() else stopNotificationTicker()
            }
        }
    }

    // Navigation stats change with every fix, so the notification refreshes per progress
    // emission (at most the fused update rate, ~1 Hz) instead of the 30s share ticker.
    private fun observeNavigationProgress() {
        serviceScope.launch {
            trackRepository.navigationProgress.collect { progress ->
                if (progress == null) return@collect
                val state = currentNotificationState()
                if (!state.navigating) return@collect
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID, createNotification(state))
            }
        }
    }

    private fun startNotificationTicker() {
        if (notificationTickJob?.isActive == true) return
        notificationTickJob = serviceScope.launch {
            while (true) {
                delay(NOTIFICATION_TICK_INTERVAL)
                val s = currentNotificationState()
                if (!s.shareActive) break
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID, createNotification(s))
            }
        }
    }

    private fun stopNotificationTicker() {
        notificationTickJob?.cancel()
        notificationTickJob = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SHARING -> userPreferences.stopLiveShare()
            ACTION_STOP_RECORDING -> trackRepository.stopRecording()
            ACTION_STOP_NAVIGATION -> trackRepository.stopNavigation()
        }
        startForeground(NOTIFICATION_ID, createNotification(currentNotificationState()))
        startLocationUpdates()
        return START_STICKY
    }

    private fun currentNotificationState(): NotificationState {
        val until = userPreferences.liveShareUntilMillis.value
        return NotificationState(
            recording = trackRepository.isRecording.value,
            navigating = trackRepository.navigation.value != null,
            shareActive = until > currentTimeMillis(),
            shareUntilMillis = until,
        )
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (!hasLocationPermission()) return

        val fused = fusedLocationClient
        if (fused == null) {
            // GPS only: network fixes rarely pass MAX_ACCEPTABLE_ACCURACY_M.
            if (LocationManager.GPS_PROVIDER !in locationManager.allProviders) {
                Logger.w("No GPS provider and no Play Services; location unavailable")
                return
            }
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                LOCATION_UPDATE_INTERVAL,
                MIN_UPDATE_DISTANCE_METERS,
                platformListener,
                Looper.getMainLooper()
            )
            return
        }

        val locationRequest = LocationRequest.Builder(
            Priority.PRIORITY_HIGH_ACCURACY,
            LOCATION_UPDATE_INTERVAL
        ).apply {
            setMinUpdateIntervalMillis(FASTEST_UPDATE_INTERVAL)
            setMaxUpdateDelayMillis(LOCATION_UPDATE_INTERVAL * 2)
            setWaitForAccurateLocation(false)
            setMinUpdateDistanceMeters(MIN_UPDATE_DISTANCE_METERS)
            setMaxUpdateAgeMillis(0)
            setGranularity(Granularity.GRANULARITY_FINE)
        }.build()

        fused.requestLocationUpdates(
            locationRequest,
            locationCallback,
            Looper.getMainLooper()
        )
    }

    private fun hasLocationPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
        }
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(channel)
    }

    private fun createNotification(state: NotificationState): Notification {
        val notificationIntent = Intent(this, MainActivity::class.java).setPackage(packageName)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_IMMUTABLE
        )

        val title: String
        val text: String
        when {
            state.recording && state.shareActive -> {
                title = getString(R.string.notification_recording_title)
                val remaining = formatRemainingShort(state.shareUntilMillis - currentTimeMillis())
                text = if (remaining != null)
                    getString(R.string.notification_recording_and_sharing_text, remaining)
                else getString(R.string.notification_recording_and_sharing_text_no_time)
            }
            state.recording -> {
                title = getString(R.string.notification_recording_title)
                text = getString(R.string.notification_recording_text)
            }
            state.navigating -> {
                title = getString(R.string.notification_navigating_title)
                val navText = navigationText()
                val remaining = if (state.shareActive)
                    formatRemainingShort(state.shareUntilMillis - currentTimeMillis()) else null
                text = if (remaining != null)
                    getString(R.string.notification_navigating_and_sharing_text, navText, remaining)
                else navText
            }
            else -> {
                title = getString(R.string.notification_sharing_title)
                val remaining = formatRemainingShort(state.shareUntilMillis - currentTimeMillis())
                text = if (remaining != null)
                    getString(R.string.notification_sharing_text, remaining)
                else getString(R.string.notification_sharing_text_no_time)
            }
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        if (state.shareActive) {
            builder.addAction(
                0,
                getString(R.string.notification_action_stop_sharing),
                pendingIntentForAction(ACTION_STOP_SHARING, requestCode = 1)
            )
        }
        if (state.recording) {
            builder.addAction(
                0,
                getString(R.string.notification_action_stop_recording),
                pendingIntentForAction(ACTION_STOP_RECORDING, requestCode = 2)
            )
        }
        if (state.navigating) {
            builder.addAction(
                0,
                getString(R.string.notification_action_stop_navigation),
                pendingIntentForAction(ACTION_STOP_NAVIGATION, requestCode = 3)
            )
        }
        return builder.build()
    }

    private fun navigationText(): String =
        when (val c = trackRepository.navigationProgress.value.toNotificationContent()) {
            NavigationNotificationContent.Locating ->
                getString(R.string.notification_navigating_locating_text)
            NavigationNotificationContent.Arrived ->
                getString(R.string.notification_navigating_arrived_text)
            is NavigationNotificationContent.OffRoute ->
                getString(R.string.notification_navigating_offroute_text, c.distanceToRoute)
            is NavigationNotificationContent.EnRoute ->
                if (c.remainingAscent != null)
                    getString(
                        R.string.notification_navigating_text_with_ascent,
                        c.remainingDistance,
                        c.remainingAscent
                    )
                else getString(R.string.notification_navigating_text, c.remainingDistance)
        }

    private fun pendingIntentForAction(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, LocationTrackingService::class.java)
            .setPackage(packageName)
            .setAction(action)
        return PendingIntent.getService(this, requestCode, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun formatRemainingShort(millis: Long): String? =
        when (val r = remainingTimeOf(millis)) {
            RemainingTime.Zero -> null
            is RemainingTime.HoursOnly -> getString(R.string.duration_hours_only, r.hours)
            is RemainingTime.HoursAndMinutes ->
                getString(R.string.duration_hours_minutes, r.hours, r.minutes)
            is RemainingTime.MinutesOnly -> getString(R.string.duration_minutes, r.minutes)
            is RemainingTime.SecondsOnly -> getString(R.string.duration_seconds, r.seconds)
        }

    override fun onDestroy() {
        super.onDestroy()
        fusedLocationClient?.removeLocationUpdates(locationCallback)
        locationManager.removeUpdates(platformListener)
        serviceScope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "LocationTrackingChannel"
        private const val NOTIFICATION_ID = 1
        private const val LOCATION_UPDATE_INTERVAL = 2000L
        private const val FASTEST_UPDATE_INTERVAL = 1000L
        private const val MIN_UPDATE_DISTANCE_METERS = 1f
        private const val MAX_ACCEPTABLE_ACCURACY_M = 50f
        private const val NOTIFICATION_TICK_INTERVAL = 30_000L
        private const val ACTION_STOP_SHARING = "no.synth.where.action.STOP_SHARING"
        private const val ACTION_STOP_RECORDING = "no.synth.where.action.STOP_RECORDING"
        private const val ACTION_STOP_NAVIGATION = "no.synth.where.action.STOP_NAVIGATION"

        fun start(context: Context) {
            val intent = Intent(context, LocationTrackingService::class.java)
            context.startForegroundService(intent)
        }
    }
}
