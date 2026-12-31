package me.vwave.onefinder

import android.Manifest
import android.bluetooth.BluetoothAdapter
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
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val controller get() = trackerController

    private val chooser = registerForActivityResult(StartIntentSenderForResult()) { result ->
        if (result.resultCode != RESULT_OK) controller.showMessage(R.string.error_chooser)
    }

    private val bluetoothPermission = registerForActivityResult(RequestPermission()) { granted ->
        if (!granted) controller.showMessage(R.string.error_no_permission) else continueWithBluetooth()
    }

    private val bluetoothSwitch = registerForActivityResult(StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) continueWithBluetooth() else controller.showMessage(R.string.error_bluetooth_off)
    }

    private val notificationPermission = registerForActivityResult(RequestPermission()) { controller.refreshAccess() }

    private val locationPermission = registerForActivityResult(RequestMultiplePermissions()) { granted ->
        controller.refreshAccess()
        if (granted.values.none { it }) {
            controller.showMessage(R.string.location_denied)
        } else {
            controller.setRememberPlace(true)
            allowPlacesInBackground()
        }
    }

    /** Without it the setting still works while the app is open, and the screen says so. */
    private val backgroundLocationPermission = registerForActivityResult(RequestPermission()) {
        controller.refreshAccess()
        // Tries again to save the current place, which the trip to system settings can interrupt.
        controller.setRememberPlace(true)
    }

    private var pairAfterPermission = false
    private var typedKey = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            pairAfterPermission = savedInstanceState.getBoolean(STATE_PAIR_AFTER_PERMISSION, false)
            typedKey = savedInstanceState.getString(STATE_TYPED_KEY, "")
        }
        enableEdgeToEdge()
        setContent {
            OneFinderTheme {
                TrackerScreen(
                    controller = controller,
                    onPair = { key -> withBluetooth(pair = true, typedKey = key) },
                    onFixConnection = { withBluetooth(pair = false) },
                    onOpenSettings = ::openAppSettings,
                    onOpenNotificationSettings = ::openNotificationSettings,
                    onFindPhone = { on ->
                        controller.setFindPhone(on)
                        if (on) allowNotifications()
                    },
                    onLeftBehind = { on ->
                        controller.setLeftBehind(on)
                        if (on) allowNotifications()
                    },
                    onRememberPlace = ::setRememberPlace,
                    onOpenLocationSettings = { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) },
                    onShowPlace = ::showPlace,
                )
            }
        }
        if (savedInstanceState == null) handle(intent)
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
    }

    /** Not onStart, which Android skips when the app was only covered for a moment, such as by a notification. */
    override fun onResume() {
        super.onResume()
        controller.alerts.stopRingingPhone()
        controller.refreshAccess()
        controller.retryNow()
    }

    /** Android stops showing a permission prompt after two refusals, so settings is the way back. */
    private fun openAppSettings() = startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
    )

    private fun openNotificationSettings() = startActivity(
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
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
        when {
            // The system's picker would search forever without saying why it finds nothing.
            !controller.bluetoothOn -> bluetoothSwitch.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            pairAfterPermission -> chooseTracker()
            else -> controller.start()
        }
    }

    /** The alert is on either way. While notifications are off, the screen says that it cannot reach the person. */
    private fun allowNotifications() = notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)

    /** Android ignores a request for both at once: precise location first, then "all the time". */
    private fun setRememberPlace(on: Boolean) {
        controller.showMessage(null)
        if (!on) controller.setRememberPlace(false)
        else locationPermission.launch(
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
        )
    }

    /** Returns at once when it is already allowed, and otherwise opens the page in system settings. */
    private fun allowPlacesInBackground() =
        backgroundLocationPermission.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)

    private fun showPlace(place: Place) {
        controller.showMessage(null)
        val uri = place.geoUri(Uri.encode(getString(R.string.tracker_name)))
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri.toUri()))
        } catch (_: ActivityNotFoundException) {
            val coordinates = ClipData.newPlainText(getString(R.string.tracker_name), place.coordinates)
            getSystemService(ClipboardManager::class.java).setPrimaryClip(coordinates)
            controller.showMessage(R.string.no_maps_app)
        }
    }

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
    }
}
