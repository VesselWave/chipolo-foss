package me.vwave.onefinder

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanResult
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.vwave.onefinder.protocol.FixedKeyException
import me.vwave.onefinder.protocol.KeyRejectedException
import me.vwave.onefinder.protocol.PairingKey
import me.vwave.onefinder.protocol.PressTimedOutException
import me.vwave.onefinder.protocol.ProtocolException
import me.vwave.onefinder.protocol.TrackerEvent
import me.vwave.onefinder.protocol.TrackerLockedException
import me.vwave.onefinder.protocol.TrackerSession
import me.vwave.onefinder.protocol.UnsupportedTrackerException
import java.io.IOException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

enum class Connection { SEARCHING, CONNECTED, BLUETOOTH_OFF, NO_PERMISSION, KEY_REJECTED }

enum class PairingStep { CONNECTING, WAITING_FOR_PRESS }

data class TrackerState(
    val connection: Connection = Connection.SEARCHING,
    val pairing: PairingStep? = null,
    val message: Int? = null,
    val sounding: Boolean = false,
    val firmware: String? = null,
    val hardware: String? = null,
    val battery: Int? = null,
)

/** Owns the single connection to the tracker. All state changes happen on the main thread. */
class TrackerController(
    private val context: Context,
    val store: TrackerStore,
    val alerts: Alerts,
    private val scope: CoroutineScope,
) {
    private val companion = context.getSystemService(CompanionDeviceManager::class.java)
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java).adapter
    private val _state = MutableStateFlow(TrackerState())
    val state: StateFlow<TrackerState> = _state.asStateFlow()

    private var connectionJob: Job? = null
    private var pairingJob: Job? = null
    private var session: TrackerSession? = null

    init {
        val bluetoothChanges = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_ON -> start()
                    BluetoothAdapter.STATE_TURNING_OFF -> scope.launch {
                        connectionJob?.cancelAndJoin()
                        update { copy(connection = Connection.BLUETOOTH_OFF) }
                    }
                }
            }
        }
        context.registerReceiver(
            bluetoothChanges, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), Context.RECEIVER_NOT_EXPORTED,
        )
    }

    /** Connects to the paired tracker and stays connected. Safe to call at any time. */
    fun start() {
        if (connectionJob?.isActive == true || pairingJob?.isActive == true) return
        connectionJob = scope.launch {
            val tracker = store.tracker.first() ?: return@launch
            val blocked = when {
                !hasBluetoothPermission() -> Connection.NO_PERMISSION
                adapter?.isEnabled != true -> Connection.BLUETOOTH_OFF
                else -> null
            }
            update { copy(connection = blocked ?: Connection.SEARCHING) }
            if (blocked == null) stayConnected(tracker, adapter!!)
        }
    }

    private suspend fun stayConnected(tracker: PairedTracker, adapter: BluetoothAdapter) {
        val device = adapter.getRemoteLeDevice(tracker.address, tracker.addressType)
        var backoff = MIN_BACKOFF
        while (true) {
            var link: GattLink? = null
            try {
                link = GattLink.open(device, whenAvailable = true)
                val opened = TrackerSession(link, tracker.key)
                opened.authenticate()
                backoff = MIN_BACKOFF
                onConnected(opened)
                opened.events().collect(::onEvent)
            } catch (_: KeyRejectedException) {
                update { copy(connection = Connection.KEY_REJECTED) }
                return
            } catch (e: IOException) {
                Log.i(TAG, "Disconnected: ${e.message}")
            } catch (e: ProtocolException) {
                Log.w(TAG, "Handshake failed", e)
            } finally {
                link?.close()
                onDisconnected()
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF)
        }
    }

    private suspend fun onConnected(opened: TrackerSession) {
        session = opened
        update { copy(connection = Connection.CONNECTED) }
        alerts.cancelLeftBehind()
        store.setLastSeen(System.currentTimeMillis())
    }

    private fun onDisconnected() {
        if (session == null) return
        session = null
        update { copy(connection = Connection.SEARCHING, sounding = false) }
        scope.launch {
            store.setLastSeen(System.currentTimeMillis())
            if (store.settings.first().leftBehind && adapter?.isEnabled == true) alerts.scheduleLeftBehind()
        }
    }

    private suspend fun onEvent(event: TrackerEvent) {
        when (event) {
            TrackerEvent.DoublePressed -> if (store.settings.first().findPhone) alerts.ringPhone()
            is TrackerEvent.Sounding -> update { copy(sounding = event.on) }
            is TrackerEvent.Battery -> update { copy(battery = event.reading) }
            is TrackerEvent.Firmware -> update { copy(firmware = event.version) }
            is TrackerEvent.Hardware -> update { copy(hardware = event.revision) }
        }
    }

    fun setSound(on: Boolean) {
        val current = session ?: return
        scope.launch {
            try {
                if (on) current.startSound() else current.stopSound()
                update { copy(sounding = on) }
            } catch (e: IOException) {
                Log.i(TAG, "Could not change the sound: ${e.message}")
            }
        }
    }

    fun pair(association: AssociationInfo, advert: ScanResult) {
        val device = advert.device
        Log.i(TAG, "Pairing: signal ${advert.rssi} dBm, address type ${device.addressType}, connectable ${advert.isConnectable}")
        pairingJob?.cancel()
        pairingJob = scope.launch {
            connectionJob?.cancelAndJoin()
            update { TrackerState(pairing = PairingStep.CONNECTING) }
            var paired = false
            try {
                val key = PairingKey.generate()
                val link = withTimeoutOrNull(CONNECT_TIMEOUT) { connectNow(device) }
                    ?: throw IOException("Timed out connecting")
                try {
                    val opened = TrackerSession(link, key)
                    try {
                        opened.pair { update { copy(pairing = PairingStep.WAITING_FOR_PRESS) } }
                    } finally {
                        Log.i(TAG, "Tracker protocol ${opened.version}")
                    }
                    store.save(PairedTracker(device.address, device.addressType, association.id, key))
                    paired = true
                } finally {
                    link.close()
                }
                companion.startObservingDevicePresence(
                    ObservingDevicePresenceRequest.Builder().setAssociationId(association.id).build(),
                )
            } catch (e: IOException) {
                pairingFailed(R.string.error_connection, e)
            } catch (e: ProtocolException) {
                pairingFailed(
                    when (e) {
                        is TrackerLockedException -> R.string.error_locked
                        is FixedKeyException -> R.string.error_fixed_key
                        is PressTimedOutException -> R.string.error_press
                        is UnsupportedTrackerException -> R.string.error_unsupported
                        else -> R.string.error_connection
                    },
                    e,
                )
            } finally {
                update { copy(pairing = null) }
                if (!paired) companion.disassociate(association.id)
            }
        }.also { job -> job.invokeOnCompletion { scope.launch { start() } } }
    }

    /**
     * Android merges connection attempts to one address from different apps, and they all end when
     * the first one times out after 30 seconds. An attempt that joined another app's (such as the
     * official one) can therefore end early through no fault of its own, so start a fresh one.
     */
    private suspend fun connectNow(device: BluetoothDevice): GattLink {
        while (true) {
            try {
                return GattLink.open(device, whenAvailable = false)
            } catch (e: LinkLostException) {
                Log.i(TAG, "Connection attempt ended: ${e.message}")
            }
            delay(MIN_BACKOFF)
        }
    }

    fun cancelPairing() {
        pairingJob?.cancel()
    }

    fun showMessage(message: Int?) = update { copy(message = message) }

    private fun pairingFailed(message: Int, cause: Exception) {
        Log.w(TAG, "Pairing failed", cause)
        showMessage(message)
    }

    /** Forgets the tracker here and, when it is connected, clears the key on it too. */
    fun release() {
        scope.launch {
            val tracker = store.tracker.first() ?: return@launch
            try {
                session?.release()
            } catch (e: IOException) {
                Log.i(TAG, "The tracker kept its key: ${e.message}")
            }
            connectionJob?.cancelAndJoin()
            alerts.cancelLeftBehind()
            store.clear()
            companion.disassociate(tracker.associationId)
            _state.value = TrackerState()
        }
    }

    fun alertIfLeftBehind(done: () -> Unit) {
        scope.launch {
            val lastSeen = store.settings.first().lastSeen
            if (session == null && lastSeen != null) alerts.showLeftBehind(lastSeen)
        }.invokeOnCompletion { done() }
    }

    fun setFindPhone(on: Boolean) = scope.launch { store.setFindPhone(on) }

    fun setLeftBehind(on: Boolean) = scope.launch {
        store.setLeftBehind(on)
        if (!on) alerts.cancelLeftBehind()
    }

    fun hasBluetoothPermission() =
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun update(change: TrackerState.() -> TrackerState) {
        _state.value = _state.value.change()
    }

    private companion object {
        const val TAG = "OneFinder"
        val CONNECT_TIMEOUT = 75.seconds // Another app's 30 s attempt, then a full one of our own.
        val MIN_BACKOFF = 1.seconds
        val MAX_BACKOFF = 5.minutes
    }
}
