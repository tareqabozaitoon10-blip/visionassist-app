package com.example.navigation

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.math.roundToInt

data class LatLng(val lat: Double, val lng: Double)

data class DestinationCandidate(val name: String, val point: LatLng)

data class RouteStep(val instruction: String, val point: LatLng)

/** What the user can retry after a recoverable failure ("Say retry or stop"). */
enum class RetryKind { SEARCH, NAVIGATION }

const val ARRIVAL_METERS = 8.0
const val NEAR_REMINDER_METERS = 25.0

/** FR-08: steps = round(meters / 0.75). */
fun metersToSteps(meters: Double): Int {
    return (meters / 0.75).roundToInt().coerceAtLeast(1)
}

fun distanceMeters(a: LatLng, b: LatLng): Double {
    val result = FloatArray(1)
    Location.distanceBetween(a.lat, a.lng, b.lat, b.lng, result)
    return result[0].toDouble()
}

/**
 * NavigationEngine: manages step-by-step walking progression and distance-to-steps cues (FR-08, FR-09).
 */
class NavigationEngine(
    private val steps: List<RouteStep>,
    private val speak: (String) -> Unit
) {
    private var index = 0
    private var announced = false
    private var nearReminded = false
    var lastSpokenInstruction: String? = null
        private set
    var finished = false
        private set

    private fun emit(msg: String) {
        lastSpokenInstruction = msg
        speak(msg)
    }

    fun onLocation(current: LatLng) {
        if (finished) return

        val step = steps[index]
        val distance = distanceMeters(current, step.point)

        if (distance > ARRIVAL_METERS) {
            if (!announced) {
                emit("In ${metersToSteps(distance)} steps, ${step.instruction}")
                announced = true
                if (distance <= NEAR_REMINDER_METERS) nearReminded = true
            } else if (!nearReminded && distance <= NEAR_REMINDER_METERS) {
                // One extra reminder when the user gets close to the maneuver.
                emit("In ${metersToSteps(distance)} steps, ${step.instruction}")
                nearReminded = true
            }
            return
        }

        if (index == steps.lastIndex) {
            emit("You have arrived to your destination")
            finished = true
            return
        }

        index += 1
        val next = steps[index]
        val nextDistance = distanceMeters(current, next.point)
        emit(
            "${step.instruction.replaceFirstChar { it.uppercase() }} now. " +
                    "Then in ${metersToSteps(nextDistance)} steps, ${next.instruction}"
        )
        announced = true
        nearReminded = nextDistance <= NEAR_REMINDER_METERS
    }
}

/**
 * NavigationController: clean public API for the Navigation Module (VisionAssist with AI).
 * Methods exposed for Voice / System integration:
 *  - searchDestination(query)           -> UC-02 / FR-04
 *  - startNavigation(destination)       -> UC-03 / UC-04 / UC-05 / UC-06
 *  - rejectDestination()                -> UC-03 (Alt 4a)
 *  - repeatLastInstruction()            -> FR-02
 *  - retryNavigation()                  -> UC-04 / UC-05 ("Say retry")
 *  - stopNavigation()                   -> UC-09 / FR-14
 */
class NavigationController(
    context: Context,
    private val onSpeak: (message: String, isUrgent: Boolean) -> Unit,
    private val onStateChanged: ((isNavigating: Boolean, status: String) -> Unit)? = null,
    private val onRetryChanged: ((RetryKind?) -> Unit)? = null,
    private val onLocationUpdate: ((LatLng) -> Unit)? = null
) {
    private val context: Context = context.applicationContext
    private val client: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(this.context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mapsBackend = GoogleMapsBackendClient(this.context)

    private var activeEngine: NavigationEngine? = null
    private var activeJob: Job? = null
    private var gpsWatchdogJob: Job? = null
    private var lastGpsFixTimeMs: Long = 0L
    private var lastAnnouncement: String = "No active navigation instruction."
    private var lastDestination: DestinationCandidate? = null

    var isNavigating: Boolean = false
        private set
    var pendingDestination: DestinationCandidate? = null
        private set
    var pendingRetry: RetryKind? = null
        private set

    private val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
        .setMinUpdateDistanceMeters(1f)
        .build()

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            lastGpsFixTimeMs = System.currentTimeMillis()
            val point = LatLng(loc.latitude, loc.longitude)
            onLocationUpdate?.invoke(point)

            activeEngine?.let { engine ->
                engine.onLocation(point)
                if (engine.finished) {
                    finishSession("Arrived at destination")
                }
            }
        }
    }

    private fun announce(message: String, isUrgent: Boolean = false) {
        lastAnnouncement = message
        onSpeak(message, isUrgent)
    }

    private fun setRetry(kind: RetryKind?) {
        pendingRetry = kind
        onRetryChanged?.invoke(kind)
    }

    private fun hasInternet(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * FR-02: Repeats the last spoken navigation instruction or prompt.
     */
    fun repeatLastInstruction() {
        val textToRepeat = activeEngine?.lastSpokenInstruction ?: lastAnnouncement
        announce(textToRepeat, isUrgent = false)
    }

    /**
     * UC-03 (Alt 4a): Clears the unconfirmed destination and prompts for a new one.
     */
    fun rejectDestination() {
        pendingDestination = null
        setRetry(null)
        onStateChanged?.invoke(false, "Where would you like to go?")
        announce("Where would you like to go?", isUrgent = false)
    }

    /**
     * Standalone search entry point retained for callers outside VoiceController.
     * Resolves the place and speaks the confirmation prompt itself.
     */
    suspend fun searchDestination(query: String): DestinationCandidate? =
        resolveDestinationInternal(query, announceResult = true)

    /**
     * Silent geocoding boundary used by VoiceController. VoiceController owns the
     * destination confirmation conversation, so this method must not speak a second
     * confirmation prompt. Errors are returned as null for the voice retry policy.
     */
    suspend fun resolveDestination(query: String): DestinationCandidate? =
        resolveDestinationInternal(query, announceResult = false)

    private suspend fun resolveDestinationInternal(
        query: String,
        announceResult: Boolean
    ): DestinationCandidate? {
        setRetry(null)
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            if (announceResult) announce("Please say a destination name.")
            return null
        }

        onStateChanged?.invoke(false, "Searching destination...")

        if (!hasInternet()) {
            onStateChanged?.invoke(false, "No internet connection")
            setRetry(RetryKind.SEARCH)
            if (announceResult) {
                announce("No internet connection. Say retry or stop.", isUrgent = true)
            }
            return null
        }

        var responseJson: String? = null
        for (attempt in 1..3) {
            val result = mapsBackend.geocode(cleanQuery)
            if (result.isSuccess) {
                responseJson = result.getOrNull()
                break
            }
            if (announceResult && attempt < 3) {
                announce("Network error. Retrying, attempt ${attempt + 1} of 3.")
            }
            if (attempt < 3) delay(1000)
        }

        if (responseJson == null) {
            onStateChanged?.invoke(false, "Destination search failed")
            setRetry(RetryKind.SEARCH)
            if (announceResult) {
                announce("Unable to search destination. Say retry or stop.", isUrgent = true)
            }
            return null
        }

        return try {
            val root = JSONObject(responseJson)
            val location = root.optJSONObject("location")
            if (location == null || !location.has("lat") || !location.has("lng")) {
                onStateChanged?.invoke(false, "Destination not found")
                if (announceResult) {
                    announce("Destination could not be found. Please specify another place name.")
                }
                null
            } else {
                val lat = location.getDouble("lat")
                val lng = location.getDouble("lng")
                val fullName = root.optString("name", cleanQuery)
                val firstPart = fullName.substringBefore(",").trim().ifEmpty { cleanQuery }
                val shortName = firstPart.split(Regex("\\s+")).take(4).joinToString(" ")
                val candidate = DestinationCandidate(shortName, LatLng(lat, lng))
                pendingDestination = candidate

                if (announceResult) {
                    onStateChanged?.invoke(false, "Confirm destination: $shortName")
                    announce("Destination: $shortName. Is this correct? Say Yes or No.")
                }
                candidate
            }
        } catch (_: Exception) {
            onStateChanged?.invoke(false, "Error reading destination")
            if (announceResult) announce("Error reading destination data. Please try again.")
            null
        }
    }

    /**
     * UC-03 -> UC-04 -> UC-05 -> UC-06: Confirms destination, gets GPS, builds walking route, and guides user.
     */
    @SuppressLint("MissingPermission")
    fun startNavigation(destination: DestinationCandidate) {
        stopNavigation(silent = true)
        pendingDestination = null
        lastDestination = destination
        setRetry(null)

        activeJob = scope.launch {
            onStateChanged?.invoke(false, "Acquiring GPS location...")
            val origin = obtainCurrentLocation()
            if (origin == null) {
                onStateChanged?.invoke(false, "GPS unavailable")
                return@launch
            }

            onStateChanged?.invoke(false, "Generating walking route...")
            val steps = fetchWalkingRoute(origin, destination.point)
            if (steps == null) {
                onStateChanged?.invoke(false, "Route generation failed")
                return@launch
            }

            setRetry(null)
            val engine = NavigationEngine(steps) { msg -> announce(msg, isUrgent = false) }
            activeEngine = engine
            isNavigating = true
            lastGpsFixTimeMs = System.currentTimeMillis()
            onStateChanged?.invoke(true, "Navigating to ${destination.name}")

            engine.onLocation(origin)
            if (engine.finished) {
                finishSession("Arrived at destination")
                return@launch
            }

            client.requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper())
            startGpsSignalWatchdog()
        }
    }

    /**
     * UC-04 / UC-05: user said "retry" after a GPS or route failure.
     */
    fun retryNavigation() {
        val destination = lastDestination
        if (destination == null) {
            announce("Nothing to retry.")
            return
        }
        startNavigation(destination)
    }

    /**
     * FR-06: Gets the device's current coordinates once and reports them through onLocationUpdate.
     * While navigating, the same callback keeps firing on every GPS update.
     */
    fun showCurrentLocation() {
        scope.launch {
            val hasPermission = ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPermission) {
                announce("Location permission is required. Please allow location access.", isUrgent = true)
                return@launch
            }

            val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            if (!manager.isLocationEnabled) {
                announce("GPS is turned off. Please turn on location services.", isUrgent = true)
                return@launch
            }

            val location = withTimeoutOrNull(10_000L) { getLocationOnce() }
            if (location == null) {
                announce("GPS signal unavailable. Please try again.")
            } else {
                onLocationUpdate?.invoke(LatLng(location.latitude, location.longitude))
            }
        }
    }

    /**
     * UC-09 (FR-14): Stops active navigation and releases GPS tracking immediately.
     * Alt 3a: if there is nothing to stop, says "No active navigation session".
     */
    fun stopNavigation(silent: Boolean = false) {
        val hadSession = isNavigating ||
                pendingDestination != null ||
                pendingRetry != null ||
                activeJob?.isActive == true

        activeJob?.cancel()
        activeJob = null
        gpsWatchdogJob?.cancel()
        gpsWatchdogJob = null
        client.removeLocationUpdates(locationCallback)
        activeEngine = null
        pendingDestination = null
        isNavigating = false
        setRetry(null)

        if (!silent) {
            onStateChanged?.invoke(false, "Navigation stopped")
            announce(
                if (hadSession) "Navigation stopped" else "No active navigation session",
                isUrgent = false
            )
        }
    }

    fun release() {
        stopNavigation(silent = true)
        scope.cancel()
    }

    private suspend fun obtainCurrentLocation(): LatLng? {
        val hasPermission = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            announce("Location permission is required. Please allow location access.", isUrgent = true)
            return null
        }

        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (!manager.isLocationEnabled) {
            announce("GPS is turned off. Please turn on location services.", isUrgent = true)
            return null
        }

        for (attempt in 1..3) {
            val location = withTimeoutOrNull(10_000L) { getLocationOnce() }
            if (location != null) return LatLng(location.latitude, location.longitude)
            if (attempt < 3) {
                announce("GPS signal unavailable. Retrying, attempt ${attempt + 1} of 3.")
            }
        }

        announce("GPS is still unavailable. Say retry or stop.", isUrgent = true)
        setRetry(RetryKind.NAVIGATION)
        return null
    }

    private suspend fun fetchWalkingRoute(origin: LatLng, destination: LatLng): List<RouteStep>? {
        if (!hasInternet()) {
            announce("No internet connection. Say retry or stop.", isUrgent = true)
            setRetry(RetryKind.NAVIGATION)
            return null
        }

        var responseJson: String? = null
        for (attempt in 1..3) {
            val result = mapsBackend.computeWalkingRoute(origin, destination)
            if (result.isSuccess) {
                responseJson = result.getOrNull()
                break
            }
            if (attempt < 3) {
                announce("Route network error. Retrying, attempt ${attempt + 1} of 3.")
                delay(1000)
            }
        }

        if (responseJson == null) {
            announce("Unable to generate route. Say retry or stop.", isUrgent = true)
            setRetry(RetryKind.NAVIGATION)
            return null
        }

        return try {
            val root = JSONObject(responseJson)
            val rawSteps = root.optJSONArray("steps")
            if (rawSteps == null || rawSteps.length() == 0) {
                announce("No walking route is available. Please specify another destination.")
                return null
            }

            val parsedSteps = mutableListOf<RouteStep>()

            // The first route instruction starts at the user's current location.
            val firstStep = rawSteps.getJSONObject(0)
            val firstInstruction = firstStep.optString("instruction", "Start walking straight")
                .ifBlank { "Start walking straight" }
            parsedSteps.add(RouteStep(firstInstruction, origin))

            // Each following Google step begins at its startLocation. These points are the
            // maneuver targets used by NavigationEngine to announce the next instruction.
            for (i in 1 until rawSteps.length()) {
                val stepObject = rawSteps.getJSONObject(i)
                val startLocation = stepObject.optJSONObject("startLocation")
                    ?: stepObject.optJSONObject("endLocation")
                    ?: continue
                if (!startLocation.has("lat") || !startLocation.has("lng")) continue

                val instruction = stepObject.optString("instruction", "Continue walking")
                    .ifBlank { "Continue walking" }
                val point = LatLng(
                    startLocation.getDouble("lat"),
                    startLocation.getDouble("lng")
                )
                parsedSteps.add(RouteStep(instruction, point))
            }

            // A final target lets NavigationEngine finish the session at the selected destination.
            parsedSteps.add(RouteStep("arrive at your destination", destination))
            parsedSteps
        } catch (_: Exception) {
            announce("Error reading route details. Please try again.")
            null
        }
    }

    private fun startGpsSignalWatchdog() {
        gpsWatchdogJob?.cancel()
        gpsWatchdogJob = scope.launch {
            var recoveryAttempts = 0
            while (isNavigating && activeEngine != null) {
                delay(5_000L)
                val elapsed = System.currentTimeMillis() - lastGpsFixTimeMs
                if (elapsed > 10_000L) {
                    recoveryAttempts += 1
                    if (recoveryAttempts <= 3) {
                        announce(
                            "GPS signal lost. Attempting recovery, attempt $recoveryAttempts of 3.",
                            isUrgent = true
                        )
                        val recovered = withTimeoutOrNull(8_000L) { getLocationOnce() }
                        if (recovered != null) {
                            lastGpsFixTimeMs = System.currentTimeMillis()
                            recoveryAttempts = 0
                            val recoveredPoint = LatLng(recovered.latitude, recovered.longitude)
                            onLocationUpdate?.invoke(recoveredPoint)
                            activeEngine?.onLocation(recoveredPoint)
                        }
                    } else {
                        announce("GPS signal lost. Obstacle alerts remain active.", isUrgent = true)
                        recoveryAttempts = 0
                        delay(15_000L)
                    }
                } else {
                    recoveryAttempts = 0
                }
            }
        }
    }

    private fun finishSession(status: String) {
        gpsWatchdogJob?.cancel()
        gpsWatchdogJob = null
        client.removeLocationUpdates(locationCallback)
        activeEngine = null
        isNavigating = false
        lastDestination = null
        setRetry(null)
        onStateChanged?.invoke(false, status)
    }

    @SuppressLint("MissingPermission")
    private suspend fun getLocationOnce(): Location? {
        return suspendCancellableCoroutine { continuation ->
            val cancelToken = CancellationTokenSource()
            continuation.invokeOnCancellation { cancelToken.cancel() }
            client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancelToken.token)
                .addOnSuccessListener { continuation.resume(it) }
                .addOnFailureListener { continuation.resume(null) }
        }
    }


}