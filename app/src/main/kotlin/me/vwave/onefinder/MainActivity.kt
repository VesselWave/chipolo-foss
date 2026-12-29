package me.vwave.onefinder

import android.Manifest
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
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
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult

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
        controller.refreshAlertAccess()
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
                    onFixPermission = { withBluetooth(pair = false) },
                    onOpenSettings = ::openAppSettings,
                    onFindPhone = { on -> withNotifications(on) { controller.setFindPhone(on) } },
                    onLeftBehind = { on -> withNotifications(on) { controller.setLeftBehind(on) } },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PAIR_AFTER_PERMISSION, pairAfterPermission)
        outState.putString(STATE_TYPED_KEY, typedKey)
    }

    override fun onStart() {
        super.onStart()
        controller.alerts.stopRingingPhone()
        controller.refreshAlertAccess()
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

    private companion object {
        const val CHIPOLO_SERVICE = 0xFE65
        const val STATE_PAIR_AFTER_PERMISSION = "pair_after_permission"
        const val STATE_TYPED_KEY = "typed_key"
    }
}
