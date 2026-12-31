package me.vwave.onefinder

import android.Manifest
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.ParcelUuid
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val controller get() = trackerController
    private var afterNotificationsAllowed: (() -> Unit)? = null

    private val chooser = registerForActivityResult(StartIntentSenderForResult()) { result ->
        if (result.resultCode != RESULT_OK) controller.showMessage(R.string.error_chooser)
    }

    private val bluetoothPermission = registerForActivityResult(RequestPermission()) { granted ->
        if (!granted) controller.showMessage(R.string.status_no_permission) else continueWithBluetooth()
    }

    private val notificationPermission = registerForActivityResult(RequestPermission()) { granted ->
        // The permission can be on while a channel is off, so check what counts.
        if (granted && controller.alerts.allowed) afterNotificationsAllowed?.invoke()
        else controller.showMessage(R.string.notifications_denied)
        afterNotificationsAllowed = null
        controller.refreshAccess()
    }

    /** A refusal leaves the setting as it was. */
    private val locationPermission = registerForActivityResult(RequestMultiplePermissions()) { granted ->
        val wasDenied = controller.state.value.placeAccess == PlaceAccess.DENIED
        controller.refreshAccess()
        val allowed = granted.values.any { it }
        // Android does not record choosing approximate location as a refusal of the precise one.
        val answered = wasDenied && allowed
        settingsNeeded = !answered && isSilenced(Manifest.permission.ACCESS_FINE_LOCATION)
        if (!allowed) return@registerForActivityResult
        controller.setRememberPlace(true)
        if (!settingsNeeded) {
            launchLocation(Manifest.permission.ACCESS_BACKGROUND_LOCATION) { backgroundLocationPermission.launch(it) }
        }
    }

    /** Without it the setting still works while the app is open, and the screen says so. */
    private val backgroundLocationPermission = registerForActivityResult(RequestPermission()) {
        controller.refreshAccess()
        // Tries again to save the current place, which the trip to system settings can interrupt.
        controller.setRememberPlace(true)
        settingsNeeded = isSilenced(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }

    /** Whether Android had stopped showing the latest location prompt, or had never shown it. */
    private var promptUnlikely = false

    /** Shows how to allow location in system settings, because Android did not ask. */
    private var settingsNeeded by mutableStateOf(false)

    /** Coordinates to show because no app could open them. */
    private var withoutMap by mutableStateOf<String?>(null)
    private var pairAfterPermission = false
    private var typedKey = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            pairAfterPermission = savedInstanceState.getBoolean(STATE_PAIR_AFTER_PERMISSION, false)
            typedKey = savedInstanceState.getString(STATE_TYPED_KEY, "")
            withoutMap = savedInstanceState.getString(STATE_WITHOUT_MAP)
            settingsNeeded = savedInstanceState.getBoolean(STATE_SETTINGS_NEEDED, false)
        }
        enableEdgeToEdge()
        setContent {
            OneFinderTheme {
                TrackerScreen(
                    controller = controller,
                    onPair = { key -> withBluetooth(pair = true, typedKey = key) },
                    onFixPermission = { withBluetooth(pair = false) },
                    onOpenSettings = ::openAppSettings,
                    onFindPhone = { on -> withNotifications(on) { controller.setFindPhone(on) } },
                    onLeftBehind = { on -> withNotifications(on) { controller.setLeftBehind(on) } },
                    onRememberPlace = ::setRememberPlace,
                    onOpenLocationSettings = { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) },
                    onShowPlace = ::showPlace,
                )
                if (settingsNeeded) {
                    AllowInSettings(
                        onOpen = {
                            settingsNeeded = false
                            // On even if nothing changes there: the screen then says what is missing.
                            controller.setRememberPlace(true)
                            openAppSettings()
                        },
                        onClose = { settingsNeeded = false },
                    )
                }
                withoutMap?.let { coordinates ->
                    NoMapsApp(coordinates, onCopy = { copy(coordinates) }, onClose = { withoutMap = null })
                }
            }
        }
        // Opening the app from the recent apps repeats the alert's intent, long after the tap on it.
        val repeated = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !repeated) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        if (intent.action != ACTION_SHOW_PLACE) return
        lifecycleScope.launch { controller.store.settings.first().place?.let(::showPlace) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PAIR_AFTER_PERMISSION, pairAfterPermission)
        outState.putString(STATE_TYPED_KEY, typedKey)
        outState.putString(STATE_WITHOUT_MAP, withoutMap)
        outState.putBoolean(STATE_SETTINGS_NEEDED, settingsNeeded)
    }

    override fun onStart() {
        super.onStart()
        controller.alerts.stopRingingPhone()
        controller.refreshAccess()
        controller.retryNow()
    }

    /** Android stops showing a permission prompt after two refusals, so settings is the way back. */
    private fun openAppSettings() = startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
    )

    private fun withBluetooth(pair: Boolean, typedKey: String = this.typedKey) {
        controller.showMessage(null)
        if (pair && typedKey.isNotBlank() && me.vwave.onefinder.protocol.PairingKey.parse(typedKey) == null) {
            controller.showMessage(R.string.error_key_format)
            return
        }
        pairAfterPermission = pair
        this.typedKey = typedKey
        if (controller.hasBluetoothPermission()) continueWithBluetooth()
        else bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
    }

    private fun continueWithBluetooth() {
        if (pairAfterPermission) chooseTracker() else controller.start()
    }

    private fun withNotifications(turningOn: Boolean, action: () -> Unit) {
        controller.showMessage(null)
        if (!turningOn || controller.alerts.allowed) return action()
        afterNotificationsAllowed = action
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** Android ignores a request for both at once: precise location first, then "all the time". */
    private fun setRememberPlace(on: Boolean) {
        controller.showMessage(null)
        if (!on) controller.setRememberPlace(false)
        else launchLocation(Manifest.permission.ACCESS_FINE_LOCATION) {
            locationPermission.launch(arrayOf(it, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }

    private fun launchLocation(permission: String, launch: (String) -> Unit) {
        promptUnlikely = !shouldShowRequestPermissionRationale(permission)
        launch(permission)
    }

    /**
     * True when Android refused [permission] without asking, as it does after two refusals. The
     * first refusal turns the rationale on, so it is off before and after only without an answer.
     * Closing the very first prompt looks the same, so this may offer settings but not open them.
     */
    private fun isSilenced(permission: String) = promptUnlikely &&
        checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED &&
        !shouldShowRequestPermissionRationale(permission)

    private fun showPlace(place: Place) {
        controller.showMessage(null)
        val uri = place.geoUri(Uri.encode(getString(R.string.tracker_name)))
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri.toUri()))
        } catch (_: ActivityNotFoundException) {
            withoutMap = place.coordinates
        }
    }

    private fun copy(coordinates: String) = getSystemService(ClipboardManager::class.java)
        .setPrimaryClip(ClipData.newPlainText(getString(R.string.tracker_name), coordinates))

    /** The system scans and shows the picker, so the app only learns about the tracker you choose. */
    private fun chooseTracker() {
        val chipolo = ScanFilter.Builder().setServiceUuid(ParcelUuid(GattLink.shortUuid(CHIPOLO_SERVICE))).build()
        val request = AssociationRequest.Builder()
            .addDeviceFilter(BluetoothLeDeviceFilter.Builder().setScanFilter(chipolo).build())
            .build()
        val callback = object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) =
                chooser.launch(IntentSenderRequest.Builder(intentSender).build())

            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                val advert = associationInfo.associatedDevice?.bleDevice
                if (advert != null) controller.pair(associationInfo, advert, typedKey)
                else controller.showMessage(R.string.error_chooser)
            }

            override fun onFailure(error: CharSequence?) = controller.showMessage(R.string.error_chooser)
        }
        getSystemService(CompanionDeviceManager::class.java).associate(request, mainExecutor, callback)
    }

    companion object {
        const val ACTION_SHOW_PLACE = "me.vwave.onefinder.SHOW_PLACE"
        private const val CHIPOLO_SERVICE = 0xFE65
        private const val STATE_PAIR_AFTER_PERMISSION = "pair_after_permission"
        private const val STATE_TYPED_KEY = "typed_key"
        private const val STATE_WITHOUT_MAP = "without_map"
        private const val STATE_SETTINGS_NEEDED = "settings_needed"
    }
}
