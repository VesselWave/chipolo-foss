package me.vwave.onefinder

import android.Manifest
import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.location.LocationRequest
import android.os.CancellationSignal
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds

/** Where this phone was at [time]. [accuracy] is the likely error in meters. */
data class Place(val latitude: Double, val longitude: Double, val accuracy: Float, val time: Long) {
    /**
     * Whether the phone was still about here when it had the tracker. Android may reuse a position
     * up to 30 seconds old, and a walk of a minute already makes the accuracy a false promise.
     */
    fun matches(seen: Long) = abs(time - seen) <= MATCH.inWholeMilliseconds

    /** Puts a named pin on the map. The plain coordinates are for apps that ignore the query. */
    fun geoUri(encodedLabel: String) = "geo:$coordinates?q=$coordinates($encodedLabel)"

    val coordinates: String get() = "%.6f,%.6f".format(Locale.ROOT, latitude, longitude)

    private companion object {
        val MATCH = 30.seconds
    }
}

/** What stands in the way of saving places, most serious first. */
enum class PlaceAccess { DENIED, LOCATION_OFF, ONLY_WHILE_OPEN, APPROXIMATE, ALLOWED }

/** Reads this phone's position once per request, through Android itself and not Play Services. */
class Places(private val context: Context) {
    private val locations = context.getSystemService(LocationManager::class.java)

    val access: PlaceAccess
        get() = when {
            !has(Manifest.permission.ACCESS_COARSE_LOCATION) -> PlaceAccess.DENIED
            !locations.isLocationEnabled -> PlaceAccess.LOCATION_OFF
            !has(Manifest.permission.ACCESS_BACKGROUND_LOCATION) -> PlaceAccess.ONLY_WHILE_OPEN
            !has(Manifest.permission.ACCESS_FINE_LOCATION) -> PlaceAccess.APPROXIMATE
            else -> PlaceAccess.ALLOWED
        }

    /**
     * Has [RememberPlaceService] save the current place. Returns false when Android would not let it
     * run: without "all the time" access or with location off, starting it crashes the app.
     */
    fun startSaving(): Boolean {
        if (access != PlaceAccess.ALLOWED && access != PlaceAccess.APPROXIMATE) return false
        return try {
            context.startForegroundService(Intent(context, RememberPlaceService::class.java))
            true
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.w(TAG, "Android refused to save the place in the background", e)
            false
        }
    }

    /** Null when the phone cannot tell where it is, or may not say. */
    @SuppressLint("MissingPermission") // [access] checks the permission first.
    suspend fun current(): Place? {
        if (access == PlaceAccess.DENIED || !locations.isProviderEnabled(LocationManager.FUSED_PROVIDER)) return null
        val request = LocationRequest.Builder(0)
            .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
            .setDurationMillis(TIMEOUT.inWholeMilliseconds)
            .build()
        val location = suspendCancellableCoroutine<Location?> { waiting ->
            val cancel = CancellationSignal()
            waiting.invokeOnCancellation { cancel.cancel() }
            locations.getCurrentLocation(
                LocationManager.FUSED_PROVIDER, request, cancel, context.mainExecutor, waiting::resume,
            )
        } ?: return null
        return Place(
            location.latitude, location.longitude, location.accuracy,
            // Not location.time, which can come from the satellites instead of this phone's clock.
            time = System.currentTimeMillis() - location.elapsedRealtimeAgeMillis,
        )
    }

    private fun has(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val TAG = "OneFinder"
        val TIMEOUT = 30.seconds
    }
}

/**
 * Runs for the few seconds one position takes. Android answers other background apps only once ten
 * minutes have passed since the phone's last position, long after the tracker was left behind. The
 * paired tracker is what lets it start while the app is closed.
 */
class RememberPlaceService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            Alerts.SAVING_PLACE_ID, trackerController.alerts.savingPlace(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
        )
        trackerController.savePlace { stopSelf(startId) }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder? = null
}
