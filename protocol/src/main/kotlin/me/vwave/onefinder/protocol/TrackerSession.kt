package me.vwave.onefinder.protocol

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

class Notification(val endpoint: Endpoint, val value: ByteArray)

/** A connected transport. [notifications] closes with the cause when the link drops. */
interface TrackerLink {
    val notifications: ReceiveChannel<Notification>
    suspend fun read(endpoint: Endpoint): ByteArray
    suspend fun write(endpoint: Endpoint, value: ByteArray)
    suspend fun subscribe(endpoint: Endpoint)
}

/** Speaks the Chipolo ONE protocol over one connection. Not reusable after the link drops. */
class TrackerSession(
    private val link: TrackerLink,
    private val key: PairingKey,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    /** Known once the handshake has started. */
    var version: ProtocolVersion? = null
        private set

    /** Reconnects to a tracker that already stores [key]. */
    suspend fun authenticate(doublePressEnabled: Boolean = true) {
        when (val status = answerChallenge()) {
            Status.KEY_ACCEPTED, Status.RECONNECT_ACCEPTED -> configure(doublePressEnabled)
            Status.KEY_REJECTED, Status.WAITING_FOR_KEY -> throw KeyRejectedException()
            else -> throw unexpected(status)
        }
    }

    /**
     * Stores [key] on the tracker. A tracker that already has an owner asks for a double-press
     * first, which proves the person pairing it is holding it; [onPressNeeded] reports that.
     * Fails with [FixedKeyException] on a tracker that knows neither [key] nor how to change keys.
     */
    suspend fun pair(doublePressEnabled: Boolean = true, onPressNeeded: () -> Unit) {
        val status = answerChallenge()
        when {
            status == Status.KEY_ACCEPTED || status == Status.RECONNECT_ACCEPTED -> Unit
            version?.acceptsNewKey != true -> throw FixedKeyException()
            status == Status.WAITING_FOR_KEY -> storeKey()
            status == Status.KEY_REJECTED -> changeOwner(onPressNeeded)
            else -> throw unexpected(status)
        }
        configure(doublePressEnabled)
    }

    suspend fun startSound() = setSound(LOUD_SOUND)

    suspend fun stopSound() = setSound(0)

    /** Enables or disables double-press reporting on the tracker itself to save battery when unused. */
    suspend fun setDoublePress(enabled: Boolean) {
        link.write(Endpoint.CONTROL, Hlv.encode(Hlv(Attribute.OPTIONS, byteArrayOf(optionsByte(enabled)))))
    }

    /**
     * Clears the key on V3 trackers so any app can pair again. On V4 trackers the key is fixed in
     * firmware, so ask the tracker to drop the link cleanly instead.
     */
    suspend fun release() {
        val command = if (version == ProtocolVersion.V4) StatusCommand.DROP_CONNECTION else StatusCommand.UNPAIR
        link.write(Endpoint.STATUS, byteArrayOf(command))
    }

    /** Emits tracker events until the link drops, then fails with its cause. */
    fun events(): Flow<TrackerEvent> = flow {
        var lastPress: TimeMark? = null
        for (notification in link.notifications) {
            when (notification.endpoint) {
                Endpoint.STATUS -> when (notification.status) {
                    Status.SOUND_STARTED -> emit(TrackerEvent.Sounding(true))
                    Status.SOUND_ENDED -> emit(TrackerEvent.Sounding(false))
                }

                Endpoint.CONTROL -> Hlv.decodeComplete(notification.value).forEach { record ->
                    when (record.handle) {
                        Attribute.SOUND -> {
                            // The tracker repeats the notification for a single double-press.
                            val repeated = lastPress?.let { it.elapsedNow() < PRESS_REPEAT } ?: false
                            lastPress = clock.markNow()
                            if (!repeated) emit(TrackerEvent.DoublePressed)
                        }

                        Attribute.BATTERY -> record.value.firstOrNull()?.let { raw ->
                            val reading = raw.toInt() and 0xFF
                            if (reading in VALID_BATTERY_RANGE) emit(TrackerEvent.Battery(reading))
                        }

                        Attribute.FIRMWARE -> emit(TrackerEvent.Firmware(record.value.decodeToString()))
                        Attribute.HARDWARE -> emit(TrackerEvent.Hardware(record.value.decodeToString()))
                    }
                }

                Endpoint.AUTH -> Unit
            }
        }
    }

    private suspend fun answerChallenge(): Int {
        val wire = link.read(Endpoint.STATUS).singleOrNull()?.toInt()
        val protocol = ProtocolVersion.entries.find { it.wire == wire } ?: throw UnsupportedTrackerException(wire)
        version = protocol
        link.subscribe(Endpoint.STATUS)
        awaitStatus(STEP_TIMEOUT, Status.CONNECTED, Status.CONNECTED_RESET)
        link.subscribe(Endpoint.CONTROL)
        val response = ChallengeResponse.compute(protocol, link.read(Endpoint.AUTH), key)
        link.write(Endpoint.AUTH, Hlv.encode(Hlv(AuthCommand.RESPONSE, response)))
        return awaitStatus(
            STEP_TIMEOUT,
            Status.KEY_ACCEPTED, Status.RECONNECT_ACCEPTED, Status.WAITING_FOR_KEY, Status.KEY_REJECTED,
        )
    }

    private suspend fun storeKey() {
        link.write(Endpoint.AUTH, Hlv.encode(Hlv(AuthCommand.STORE_KEY, key.bytes)))
        awaitStatus(STEP_TIMEOUT, Status.PAIRED)
    }

    private suspend fun changeOwner(onPressNeeded: () -> Unit) {
        link.write(Endpoint.AUTH, Hlv.encode(Hlv(AuthCommand.CHANGE_OWNER, key.bytes)))
        // Some firmware waits for the press without announcing WAITING_FOR_PRESS, so always ask.
        onPressNeeded()
        awaitStatus(PRESS_TIMEOUT, Status.OWNER_CHANGED, Status.PAIRED)
    }

    private suspend fun configure(doublePressEnabled: Boolean) {
        val options = Hlv(Attribute.OPTIONS, byteArrayOf(optionsByte(doublePressEnabled)))
        link.write(Endpoint.CONTROL, Hlv.encode(options, Hlv(Attribute.CONNECTION_INTERVAL, INTERVAL_550_MS)))
        val wanted = byteArrayOf(Attribute.FIRMWARE.toByte(), Attribute.HARDWARE.toByte(), Attribute.BATTERY.toByte())
        link.write(Endpoint.CONTROL, Hlv.encode(Hlv(Attribute.READ, wanted)))
    }

    private fun optionsByte(doublePressEnabled: Boolean): Byte =
        if (doublePressEnabled) DOUBLE_PRESS_ENABLED else DOUBLE_PRESS_DISABLED

    private suspend fun setSound(sound: Int) =
        link.write(Endpoint.CONTROL, Hlv.encode(Hlv(Attribute.SOUND, byteArrayOf(sound.toByte()))))

    private suspend fun awaitStatus(timeout: Duration, vararg expected: Int): Int {
        val ignored = mutableListOf<Int>()
        return try {
            withTimeout(timeout) { nextStatus(expected, ignored) }
        } catch (_: TimeoutCancellationException) {
            throw ProtocolException(
                "No status ${hex(expected.asList())} within $timeout, received ${hex(ignored)}",
            )
        }
    }

    private suspend fun nextStatus(expected: IntArray, ignored: MutableList<Int>): Int {
        while (true) {
            val notification = link.notifications.receive()
            if (notification.endpoint != Endpoint.STATUS) continue
            val status = notification.status
            when {
                status in expected -> return status
                status == Status.LOCKED -> throw TrackerLockedException()
                status == Status.PRESS_TIMED_OUT -> throw PressTimedOutException()
                status >= FIRST_ERROR -> throw unexpected(status)
                else -> ignored += status
            }
        }
    }

    private val Notification.status get() = value.firstOrNull()?.toInt()?.and(0xFF) ?: 0

    private fun unexpected(status: Int) = ProtocolException("Unexpected tracker status ${hex(listOf(status))}")

    private fun hex(statuses: List<Int>) = statuses.joinToString(prefix = "[", postfix = "]") { "0x%02X".format(it) }

    private companion object {
        val STEP_TIMEOUT = 10.seconds
        val PRESS_TIMEOUT = 60.seconds
        val PRESS_REPEAT = 300.milliseconds
        const val FIRST_ERROR = 0xE0
        const val LOUD_SOUND = 5
        const val DOUBLE_PRESS_ENABLED: Byte = 0x04
        const val DOUBLE_PRESS_DISABLED: Byte = 0x80.toByte()
        val VALID_BATTERY_RANGE = 1..254

        /** 0x01B8 little-endian, in 1.25 ms units: the interval the official app also requests. */
        val INTERVAL_550_MS = byteArrayOf(0xB8.toByte(), 0x01)
    }
}

private object StatusCommand {
    const val UNPAIR: Byte = 0xFE.toByte()
    const val DROP_CONNECTION: Byte = 0xFF.toByte()
}
