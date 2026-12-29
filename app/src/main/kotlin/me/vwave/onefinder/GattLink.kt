package me.vwave.onefinder

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattConnectionSettings
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.vwave.onefinder.protocol.Endpoint
import me.vwave.onefinder.protocol.Notification
import me.vwave.onefinder.protocol.ProtocolException
import me.vwave.onefinder.protocol.TrackerLink
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executor
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class LinkLostException(val status: Int) : IOException("Bluetooth link lost (status $status)")

/**
 * One GATT connection as suspending calls. Android allows a single GATT operation at a time, so
 * [mutex] queues them. Any disconnect fails the running operation and closes [notifications], and
 * so does an operation Android never reports back on, because its late answer could be mistaken for
 * the next one's.
 */
@SuppressLint("MissingPermission") // TrackerController checks BLUETOOTH_CONNECT before opening a link.
class GattLink private constructor() : BluetoothGattCallback(), TrackerLink {
    override val notifications = Channel<Notification>(Channel.UNLIMITED)

    private lateinit var gatt: BluetoothGatt
    private val connected = CompletableDeferred<Unit>()
    private val ready = CompletableDeferred<Unit>()
    private val mutex = Mutex()

    @Volatile private var pending: CompletableDeferred<ByteArray>? = null
    @Volatile private var failure: Throwable? = null

    override suspend fun read(endpoint: Endpoint): ByteArray =
        operation {
            if (gatt.readCharacteristic(characteristic(endpoint))) BluetoothStatusCodes.SUCCESS
            else BluetoothStatusCodes.ERROR_UNKNOWN
        }

    override suspend fun write(endpoint: Endpoint, value: ByteArray) {
        operation {
            gatt.writeCharacteristic(
                characteristic(endpoint), value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            )
        }
    }

    override suspend fun subscribe(endpoint: Endpoint) {
        val characteristic = characteristic(endpoint)
        val descriptor = characteristic.getDescriptor(CLIENT_CONFIGURATION)
            ?: throw ProtocolException("$endpoint has no notifications")
        if (!gatt.setCharacteristicNotification(characteristic, true)) {
            throw IOException("Bluetooth refused notifications from $endpoint")
        }
        operation { gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }
    }

    fun close() {
        fail(LinkLostException(BluetoothGatt.GATT_SUCCESS))
        gatt.disconnect()
        gatt.close()
    }

    private suspend fun operation(start: () -> Int): ByteArray = mutex.withLock {
        val result = CompletableDeferred<ByteArray>()
        pending = result
        val waiting = TimeSource.Monotonic.markNow()
        while (true) {
            failure?.let { throw it }
            val status = start()
            if (status == BluetoothStatusCodes.SUCCESS) break
            // All apps connected to one device share its link and its single write slot, so another
            // app (such as the official one) can hold it. Android has no callback for its release.
            if (status != BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY || waiting.elapsedNow() > BUSY_TIMEOUT) {
                throw IOException("Bluetooth refused the operation (code $status)")
            }
            delay(BUSY_POLL)
        }
        withTimeoutOrNull(OPERATION_TIMEOUT) { result.await() }
            ?: throw IOException("Bluetooth did not finish the operation").also(::fail)
    }

    private fun characteristic(endpoint: Endpoint): BluetoothGattCharacteristic {
        val uuid = shortUuid(endpoint.shortUuid)
        return gatt.services.firstNotNullOfOrNull { it.getCharacteristic(uuid) }
            ?: throw ProtocolException("The device has no $endpoint characteristic")
    }

    private fun fail(cause: Throwable) {
        failure = failure ?: cause
        connected.completeExceptionally(cause)
        ready.completeExceptionally(cause)
        pending?.completeExceptionally(cause)
        notifications.close(cause)
    }

    private fun complete(status: Int, value: ByteArray = byteArrayOf()) {
        if (status == BluetoothGatt.GATT_SUCCESS) pending?.complete(value)
        else pending?.completeExceptionally(IOException("Bluetooth operation failed (status $status)"))
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        when {
            newState == BluetoothProfile.STATE_DISCONNECTED -> fail(LinkLostException(status))
            status != BluetoothGatt.GATT_SUCCESS -> fail(LinkLostException(status))
            newState == BluetoothProfile.STATE_CONNECTED -> {
                connected.complete(Unit)
                if (!gatt.discoverServices()) fail(IOException("Bluetooth refused service discovery"))
            }
        }
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (status == BluetoothGatt.GATT_SUCCESS) ready.complete(Unit) else fail(LinkLostException(status))
    }

    override fun onCharacteristicRead(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
        complete(status, value)

    override fun onCharacteristicWrite(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
        complete(status)

    override fun onDescriptorWrite(gatt: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
        complete(status)

    override fun onCharacteristicChanged(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
        val endpoint = Endpoint.entries.find { shortUuid(it.shortUuid) == c.uuid } ?: return
        notifications.trySend(Notification(endpoint, value))
    }

    companion object {
        private val DISCOVERY_TIMEOUT = 30.seconds
        private val OPERATION_TIMEOUT = 15.seconds
        private val BUSY_TIMEOUT = 5.seconds
        private val BUSY_POLL = 50.milliseconds
        private val CLIENT_CONFIGURATION = shortUuid(0x2902)

        // Callbacks only complete deferreds and enqueue, so the Bluetooth binder thread can run them.
        private val CALLBACK_EXECUTOR = Executor(Runnable::run)

        fun shortUuid(value: Int): UUID = UUID.fromString("%08x-0000-1000-8000-00805f9b34fb".format(value))

        /**
         * Connects and discovers services. With [whenAvailable] the Bluetooth controller waits for
         * the device by itself, for as long as it takes, without the app scanning.
         */
        suspend fun open(device: BluetoothDevice, whenAvailable: Boolean): GattLink {
            val link = GattLink()
            val settings = BluetoothGattConnectionSettings.Builder()
                .setTransport(BluetoothDevice.TRANSPORT_LE)
                .setAutoConnectEnabled(whenAvailable)
                .build()
            link.gatt = device.connectGatt(settings, CALLBACK_EXECUTOR, link)
                ?: throw IOException("Bluetooth is unavailable")
            try {
                link.connected.await()
                withTimeoutOrNull(DISCOVERY_TIMEOUT) { link.ready.await() }
                    ?: throw IOException("Bluetooth did not finish service discovery")
            } catch (e: Throwable) {
                link.close()
                throw e
            }
            return link
        }
    }
}
