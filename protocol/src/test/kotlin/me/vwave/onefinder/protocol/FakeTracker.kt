package me.vwave.onefinder.protocol

import kotlinx.coroutines.channels.Channel

/** Simulates a Chipolo ONE's side of the handshake. */
internal class FakeTracker(
    var storedKey: PairingKey?,
    private val version: ProtocolVersion = ProtocolVersion.V3,
    private val locked: Boolean = false,
    private val pressed: Boolean = true,
    private val announcesPress: Boolean = true,
) : TrackerLink {
    override val notifications = Channel<Notification>(Channel.UNLIMITED)
    val controlWrites = mutableListOf<Hlv>()
    val statusWrites = mutableListOf<Byte>()
    private val challenge = byteArrayOf(0x10, 0x20, 0x30, 0x40)

    override suspend fun read(endpoint: Endpoint): ByteArray = when (endpoint) {
        Endpoint.STATUS -> byteArrayOf(version.wire.toByte())
        Endpoint.AUTH -> challenge
        Endpoint.CONTROL -> error("The tracker does not serve reads here")
    }

    override suspend fun subscribe(endpoint: Endpoint) {
        if (endpoint == Endpoint.STATUS) status(if (storedKey == null) 0x02 else 0x01)
    }

    override suspend fun write(endpoint: Endpoint, value: ByteArray) {
        when (endpoint) {
            Endpoint.AUTH -> Hlv.decode(value).forEach(::onAuth)
            Endpoint.CONTROL -> controlWrites += Hlv.decode(value)
            Endpoint.STATUS -> {
                value.singleOrNull()?.let { statusWrites += it }
                if (value.contentEquals(byteArrayOf(-2))) storedKey = null
            }
        }
    }

    fun status(code: Int) = notify(Endpoint.STATUS, byteArrayOf(code.toByte()))

    fun control(vararg records: Hlv) = notify(Endpoint.CONTROL, Hlv.encode(*records))

    private fun notify(endpoint: Endpoint, value: ByteArray) {
        notifications.trySend(Notification(endpoint, value)).getOrThrow()
    }

    private fun onAuth(message: Hlv) {
        when (message.handle) {
            0x02 -> {
                val key = storedKey
                status(
                    when {
                        key == null -> 0x05
                        ChallengeResponse.compute(version, challenge, key).contentEquals(message.value) -> 0x04
                        locked -> 0xE2
                        else -> 0xE1
                    },
                )
            }

            0x03 -> {
                check(storedKey == null) { "STORE_KEY is only valid on a reset tracker" }
                storedKey = PairingKey(message.value)
                status(0x06)
            }

            0x04 -> {
                if (announcesPress) status(0x07)
                if (pressed) {
                    storedKey = PairingKey(message.value)
                    status(0x08)
                } else {
                    status(0xE5)
                }
            }
        }
    }
}
