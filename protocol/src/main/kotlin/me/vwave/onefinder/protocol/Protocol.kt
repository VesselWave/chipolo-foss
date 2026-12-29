package me.vwave.onefinder.protocol

import java.security.SecureRandom

/** [acceptsNewKey] is false when the key is fixed and only Chipolo's servers hand it out. */
enum class ProtocolVersion(val wire: Int, val acceptsNewKey: Boolean) {
    V3(3, acceptsNewKey = true),
    V4(4, acceptsNewKey = false),
}

/** The 16-byte key a tracker stores when it is paired. Whoever holds it can connect. */
class PairingKey(val bytes: ByteArray) {
    init {
        require(bytes.size == SIZE) { "Pairing key has ${bytes.size} bytes, expected $SIZE" }
    }

    override fun toString() = "PairingKey(redacted)"

    companion object {
        const val SIZE = 16

        fun generate() = PairingKey(ByteArray(SIZE).also(SecureRandom()::nextBytes))

        /**
         * Reads a key written as 32 hex digits, in either case and with optional colons, dashes or
         * spaces: the shape Chipolo's own storage and support snippets use. Returns null when the
         * text is not a whole key.
         */
        fun parse(text: String): PairingKey? {
            val digits = text.filterNot { it == ':' || it == '-' || it.isWhitespace() }
            if (digits.length != SIZE * 2) return null
            if (digits.any { it.digitToIntOrNull(16) == null }) return null
            return PairingKey(ByteArray(SIZE) { digits.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
        }
    }
}

/** GATT characteristics (16-bit UUIDs) the tracker exposes. */
enum class Endpoint(val shortUuid: Int) {
    STATUS(0xFFF0),
    AUTH(0xFFE0),
    CONTROL(0xFFE1),
}

internal object Status {
    const val CONNECTED = 0x01
    const val CONNECTED_RESET = 0x02
    const val RECONNECT_ACCEPTED = 0x03
    const val KEY_ACCEPTED = 0x04
    const val WAITING_FOR_KEY = 0x05
    const val PAIRED = 0x06
    const val WAITING_FOR_PRESS = 0x07
    const val OWNER_CHANGED = 0x08
    const val SOUND_ENDED = 0x10
    const val SOUND_STARTED = 0x11
    const val KEY_REJECTED = 0xE1
    const val LOCKED = 0xE2
    const val PRESS_TIMED_OUT = 0xE5
}

internal object AuthCommand {
    const val RESPONSE = 0x02
    const val STORE_KEY = 0x03
    const val CHANGE_OWNER = 0x04
}

internal object Attribute {
    const val SOUND = 0x05
    const val BATTERY = 0x07
    const val OPTIONS = 0x08
    const val CONNECTION_INTERVAL = 0x09
    const val FIRMWARE = 0x0A
    const val HARDWARE = 0x0B
    const val READ = 0xFF
}

open class ProtocolException(message: String) : Exception(message)

/** The tracker holds a different key, so it was paired by another app since. */
class KeyRejectedException : ProtocolException("The tracker is paired with another app")

/** The tracker's owner lock is on. Only its current owner can release it. */
class TrackerLockedException : ProtocolException("The tracker is locked to its current owner")

/** This tracker cannot be given a new key, so pairing needs the one Chipolo's servers hold. */
class FixedKeyException : ProtocolException("The tracker only accepts the key Chipolo holds for it")

class PressTimedOutException : ProtocolException("The tracker was not double-pressed in time")

class UnsupportedTrackerException(version: Int?) :
    ProtocolException("Not a Chipolo ONE (protocol ${version ?: "unknown"})")

sealed interface TrackerEvent {
    data object DoublePressed : TrackerEvent
    data class Sounding(val on: Boolean) : TrackerEvent
    data class Battery(val reading: Int) : TrackerEvent
    data class Firmware(val version: String) : TrackerEvent
    data class Hardware(val revision: String) : TrackerEvent
}
