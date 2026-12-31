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
import android.location.LocationManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

enum class Connection { SEARCHING, CONNECTED, BLUETOOTH_OFF, NO_PERMISSION, KEY_REJECTED }

/** [CHANGING] lasts until the tracker answers, which takes a second or more. */
enum class Sound { OFF, CHANGING, ON }

enum class PairingStep { CONNECTING, WAITING_FOR_PRESS, PAIRED }

data class TrackerState(
    val connection: Connection = Connection.SEARCHING,
    val pairing: PairingStep? = null,
    /** A problem with pairing or access. The pairing screen shows it, and the paired screen shows its status instead. */
    val message: Int? = null,
    val sound: Sound = Sound.OFF,
    val soundFailed: Boolean = false,
    val fixedKey: Boolean = false,
    val firmware: String? = null,
    val hardware: String? = null,
    val blockedAlerts: Set<Alert> = emptySet(),
    val placeAccess: PlaceAccess = PlaceAccess.ALLOWED,
)

/** Owns the single connection to the tracker. All state changes happen on the main thread. */
class TrackerController(
    private val context: Context,
    val store: TrackerStore,
    val alerts: Alerts,
    private val places: Places,
    private val scope: CoroutineScope,
) {
    private val reconnects = ReconnectSchedule(context)
    private val companion = context.getSystemService(CompanionDeviceManager::class.java)
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java).adapter
    private val _state = MutableStateFlow(TrackerState())
    val state: StateFlow<TrackerState> = _state.asStateFlow()

    private var connectionJob: Job? = null

    /** Pairing or releasing. The app does not reconnect while this runs. */
    private var exclusiveJob: Job? = null

    /** Has no buffer, so a signal only counts during a pause and never cuts a later one short. */
    private val endPause = Channel<Unit>(Channel.RENDEZVOUS)
    private var session: TrackerSession? = null

    init {
        val bluetoothChanges = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    // A connection attempt from before a Bluetooth restart never completes.
                    BluetoothAdapter.STATE_ON -> scope.launch {
                        clearMessage(R.string.error_bluetooth_off)
                        connectionJob?.cancelAndJoin()
                        start()
                    }
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                        connectionJob?.cancel()
                        // Android does not report this to open links, so pairing would wait for its full timeout.
                        if (state.value.pairing != null && exclusiveJob?.isActive == true) {
                            cancelPairing()
                            showMessage(R.string.error_bluetooth_off)
                        }
                        update { copy(connection = Connection.BLUETOOTH_OFF) }
                        // Schedules the fallback, which was off while the tracker was connected.
                        start()
                    }
                }
            }
        }
        context.registerReceiver(
            bluetoothChanges, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), Context.RECEIVER_NOT_EXPORTED,
        )
        // Location can be switched off from the notification shade, without leaving the screen.
        val locationChanges = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = refreshAccess()
        }
        context.registerReceiver(
            locationChanges, IntentFilter(LocationManager.MODE_CHANGED_ACTION), Context.RECEIVER_NOT_EXPORTED,
        )
    }

    /**
     * Connects to the paired tracker and stays connected. Safe to call at any time. After the
     * tracker rejected the key it does nothing: trying again on every advert would only drain both
     * batteries, so that waits for [retryNow].
     */
    fun start() {
        if (connectionJob?.isActive == true || exclusiveJob?.isActive == true) return
        if (state.value.connection == Connection.KEY_REJECTED) return
        connectionJob = scope.launch {
            val tracker = store.tracker.first() ?: return@launch
            if (!hasBluetoothPermission()) {
                reconnects.stop()
                update { copy(connection = Connection.NO_PERMISSION) }
                return@launch
            }
            // Also while Bluetooth is off: Android can hold back the news that it is on again.
            reconnects.start()
            if (adapter?.isEnabled != true) {
                update { copy(connection = Connection.BLUETOOTH_OFF) }
                return@launch
            }
            update { copy(connection = Connection.SEARCHING) }
            stayConnected(tracker, adapter)
        }
    }

    /** Like [start], but also cuts short a pause and tries a rejected key again. */
    fun retryNow() {
        if (state.value.connection == Connection.KEY_REJECTED) update { copy(connection = Connection.SEARCHING) }
        endPause.trySend(Unit)
        start()
    }

    private suspend fun stayConnected(tracker: PairedTracker, adapter: BluetoothAdapter) {
        val device = adapter.getRemoteLeDevice(tracker.address, tracker.addressType)
        val backoff = Backoff()
        while (true) {
            var connectedAt: Long? = null
            try {
                holdConnection(device, tracker.key) { connectedAt = SystemClock.elapsedRealtime() }
            } catch (_: KeyRejectedException) {
                reconnects.stop()
                update { copy(connection = Connection.KEY_REJECTED) }
                return
            } catch (e: IOException) {
                Log.i(TAG, "Disconnected: ${e.message}")
            } catch (e: ProtocolException) {
                Log.w(TAG, "Handshake failed", e)
            }
            val connectedFor = connectedAt?.let { (SystemClock.elapsedRealtime() - it).milliseconds }
            if (connectedFor != null) onLinkLost()
            withTimeoutOrNull(backoff.next(connectedFor)) { endPause.receive() }
        }
    }

    /** Waits for the tracker, then handles its events until the link drops. */
    private suspend fun holdConnection(device: BluetoothDevice, key: PairingKey, onConnected: () -> Unit) {
        val link = GattLink.open(device, whenAvailable = true)
        try {
            val opened = TrackerSession(link, key)
            opened.authenticate(doublePressEnabled = store.settings.first().findPhone)
            session = opened
            onConnected()
            update {
                copy(
                    connection = Connection.CONNECTED,
                    fixedKey = opened.version?.acceptsNewKey == false,
                )
            }
            reconnects.stop()
            alerts.cancelLeftBehind()
            store.setLastSeen(System.currentTimeMillis())
            rememberPlace()
            opened.events().collect(::onEvent)
        } finally {
            link.close()
            if (session != null) {
                session = null
                update { copy(sound = Sound.OFF) }
                withContext(NonCancellable) {
                    store.setLastSeen(System.currentTimeMillis())
                    rememberPlace()
                }
            }
        }
    }

    /** Only for links that dropped by themselves, not ones this app closed. */
    private suspend fun onLinkLost() {
        update { copy(connection = Connection.SEARCHING) }
        reconnects.start()
        if (store.settings.first().leftBehind && adapter?.isEnabled == true) alerts.scheduleLeftBehind()
    }

    private suspend fun onEvent(event: TrackerEvent) {
        when (event) {
            TrackerEvent.DoublePressed -> if (store.settings.first().findPhone) alerts.ringPhone()
            // While a change is on its way, [setSound] waits for the answer to that instead.
            is TrackerEvent.Sounding -> if (state.value.sound != Sound.CHANGING) {
                update { copy(sound = if (event.on) Sound.ON else Sound.OFF) }
            }
            // Not shown: nothing defines what the reading means, so it would only raise questions.
            is TrackerEvent.Battery -> Unit
            is TrackerEvent.Firmware -> update { copy(firmware = event.version) }
            is TrackerEvent.Hardware -> update { copy(hardware = event.revision) }
        }
    }

    fun setSound(on: Boolean) {
        val current = session ?: return
        val before = state.value.sound
        if (before == Sound.CHANGING) return
        update { copy(sound = Sound.CHANGING, soundFailed = false) }
        scope.launch {
            val changed = try {
                if (on) current.startSound() else current.stopSound()
                true
            } catch (e: IOException) {
                Log.i(TAG, "Could not change the sound: ${e.message}")
                false
            } catch (e: ProtocolException) {
                Log.w(TAG, "Could not change the sound", e)
                false
            }
            val now = when {
                session !== current -> Sound.OFF // The link dropped meanwhile.
                changed -> if (on) Sound.ON else Sound.OFF
                else -> before
            }
            // Outlasts a dropped link: a tracker still in range connects again before anyone notices.
            update { copy(sound = now, soundFailed = !changed) }
        }
    }

    fun pair(association: AssociationInfo, advert: ScanResult, typedKey: String) {
        val device = advert.device
        Log.i(TAG, "Pairing: signal ${advert.rssi} dBm, address type ${device.addressType}, connectable ${advert.isConnectable}")
        val given = if (typedKey.isBlank()) null else PairingKey.parse(typedKey)
        if (typedKey.isNotBlank() && given == null) {
            companion.disassociate(association.id)
            showMessage(R.string.error_key_format)
            return
        }
        exclusiveJob?.cancel()
        exclusiveJob = scope.launch {
            connectionJob?.cancelAndJoin()
            update {
                TrackerState(pairing = PairingStep.CONNECTING, blockedAlerts = blockedAlerts, placeAccess = placeAccess)
            }
            var paired = false
            try {
                val key = given ?: PairingKey.generate()
                val link = withTimeoutOrNull(CONNECT_TIMEOUT) { connectNow(device) }
                    ?: throw IOException("Timed out connecting")
                try {
                    val opened = TrackerSession(link, key)
                    try {
                        opened.pair(doublePressEnabled = store.settings.first().findPhone) {
                            update { copy(pairing = PairingStep.WAITING_FOR_PRESS) }
                        }
                    } finally {
                        Log.i(TAG, "Tracker protocol ${opened.version}")
                    }
                    store.save(PairedTracker(device.address, device.addressType, association.id, key))
                    paired = true
                } finally {
                    link.close()
                }
                try {
                    companion.startObservingDevicePresence(
                        ObservingDevicePresenceRequest.Builder().setAssociationId(association.id).build(),
                    )
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Could not start companion presence observation", e)
                }
            } catch (e: IOException) {
                pairingFailed(if (bluetoothOn) R.string.error_connection else R.string.error_bluetooth_off, e)
            } catch (e: ProtocolException) {
                pairingFailed(
                    when (e) {
                        is TrackerLockedException -> R.string.error_locked
                        is FixedKeyException -> if (given != null) R.string.error_wrong_key else R.string.error_fixed_key
                        is PressTimedOutException -> R.string.error_press
                        is UnsupportedTrackerException -> R.string.error_unsupported
                        else -> R.string.error_connection
                    },
                    e,
                )
            } finally {
                update { copy(pairing = if (paired) PairingStep.PAIRED else null) }
                if (!paired) companion.disassociate(association.id)
            }
        }.also { job ->
            job.invokeOnCompletion {
                scope.launch {
                    start()
                    if (state.value.pairing == PairingStep.PAIRED) showPairedUntilConnected()
                }
            }
        }
    }

    /** Pairing closes its link and [start] opens a new one. "Not connected" in between would look like a failure. */
    private suspend fun showPairedUntilConnected() {
        withTimeoutOrNull(FIRST_CONNECTION) { state.first { it.connection != Connection.SEARCHING } }
        update { copy(pairing = null) }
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
            delay(CONNECT_RETRY)
        }
    }

    fun cancelPairing() {
        exclusiveJob?.cancel()
    }

    /** Access can change in system settings at any time, so the screen asks on each visit. */
    fun refreshAccess() {
        // A ring that failed earlier is old news on a new visit.
        update { copy(blockedAlerts = alerts.blocked, placeAccess = places.access, soundFailed = false) }
        if (hasBluetoothPermission()) clearMessage(R.string.error_no_permission)
    }

    fun showMessage(message: Int?) = update { copy(message = message) }

    /** Removes [message] once its cause is gone, but leaves a newer one alone. */
    private fun clearMessage(message: Int) {
        if (state.value.message == message) showMessage(null)
    }

    private fun pairingFailed(message: Int, cause: Exception) {
        Log.w(TAG, "Pairing failed", cause)
        showMessage(message)
    }

    /** Forgets the tracker here and, when it is connected, clears the key on it too. */
    fun release() {
        if (exclusiveJob?.isActive == true) return
        exclusiveJob = scope.launch {
            val tracker = store.tracker.first() ?: return@launch
            // Losing the link must not look up a place that nobody will need.
            store.setRememberPlace(false)
            try {
                session?.release()
            } catch (e: IOException) {
                Log.i(TAG, "The tracker kept its key: ${e.message}")
            } catch (e: ProtocolException) {
                Log.w(TAG, "The tracker kept its key", e)
            }
            connectionJob?.cancelAndJoin()
            reconnects.stop()
            alerts.cancelLeftBehind()
            store.clear()
            companion.disassociate(tracker.associationId)
            _state.value = TrackerState()
        }
    }

    /** Gives the tracker a last chance to connect, in case the app was paused or restarted meanwhile. */
    fun alertIfLeftBehind(done: () -> Unit) {
        scope.launch {
            val settings = store.settings.first()
            val lastSeen = settings.lastSeen
            if (!settings.leftBehind || lastSeen == null || store.tracker.first() == null) return@launch
            retryNow()
            val stillAway = withTimeoutOrNull(LAST_CHANCE) {
                state.first { it.connection != Connection.SEARCHING }
            } == null
            if (stillAway) alerts.showLeftBehind(lastSeen, hasPlace = settings.place?.matches(lastSeen) == true)
        }.invokeOnCompletion { done() }
    }

    fun setFindPhone(on: Boolean) = scope.launch {
        store.setFindPhone(on)
        val current = session ?: return@launch
        try {
            current.setDoublePress(on)
        } catch (e: IOException) {
            Log.i(TAG, "Could not update double-press setting: ${e.message}")
        } catch (e: ProtocolException) {
            Log.w(TAG, "Could not update double-press setting", e)
        }
    }

    fun setLeftBehind(on: Boolean) = scope.launch {
        store.setLeftBehind(on)
        if (!on) alerts.cancelLeftBehind()
    }

    fun setRememberPlace(on: Boolean) = scope.launch {
        store.setRememberPlace(on)
        // While the tracker is away, this phone's position is not the tracker's.
        if (session != null) rememberPlace()
    }

    private suspend fun rememberPlace() {
        if (!store.settings.first().rememberPlace) return
        // Without the service it still works while the app is open.
        if (!places.startSaving()) savePlace {}
    }

    /** Saves this phone's position, unless too much time passed since the tracker was with it. */
    fun savePlace(done: () -> Unit) {
        scope.launch {
            if (!store.settings.first().rememberPlace) return@launch
            val place = places.current() ?: return@launch
            val seen = if (session != null) System.currentTimeMillis() else store.settings.first().lastSeen
            if (seen != null && place.matches(seen)) store.setPlace(place)
        }.invokeOnCompletion { done() }
    }

    val bluetoothOn get() = adapter?.isEnabled == true

    fun hasBluetoothPermission() =
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun update(change: TrackerState.() -> TrackerState) {
        _state.value = _state.value.change()
    }

    private companion object {
        const val TAG = "OneFinder"
        val CONNECT_TIMEOUT = 75.seconds // Another app's 30 s attempt, then a full one of our own.
        val CONNECT_RETRY = 1.seconds
        val LAST_CHANCE = 20.seconds
        val FIRST_CONNECTION = 10.seconds
    }
}
