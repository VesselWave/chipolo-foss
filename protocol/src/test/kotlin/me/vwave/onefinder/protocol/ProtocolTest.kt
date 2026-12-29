package me.vwave.onefinder.protocol

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Test

class ProtocolTest {
    private val key = PairingKey(ByteArray(16) { (it + 1).toByte() })
    private val otherKey = PairingKey(ByteArray(16) { 0x55 })
    private val challenge = byteArrayOf(0x10, 0x20, 0x30, 0x40)

    @Test fun `challenge responses match vectors computed outside this code`() {
        assertEquals("142039460908", ChallengeResponse.compute(ProtocolVersion.V3, challenge, key).toHexString())
        assertEquals("e1d890c0450c", ChallengeResponse.compute(ProtocolVersion.V4, challenge, key).toHexString())
    }

    @Test fun `V4 challenge response matches independent CRC32 vector`() {
        val sample = PairingKey.parse("00112233445566778899aabbccddeeff")!!
        val captured = byteArrayOf(0xAE.toByte(), 0x12, 0x40, 0x35)
        assertEquals("350d27408332", ChallengeResponse.compute(ProtocolVersion.V4, captured, sample).toHexString())
    }

    @Test fun `typed keys are read in the shapes people paste and rejected when short`() {
        val bytes = PairingKey.parse("00112233:4455-6677 8899aabbccddeeff")
        assertEquals("00112233445566778899aabbccddeeff", bytes?.bytes?.toHexString())
        assertEquals(null, PairingKey.parse("0011"))
        assertEquals(null, PairingKey.parse("00112233445566778899aabbccddeezz"))
    }

    @Test fun `records survive a round trip and truncated ones are rejected`() {
        val bytes = Hlv.encode(Hlv(0x08, byteArrayOf(4)), Hlv(0xFF, byteArrayOf(7, 10)))
        assertEquals("080104ff02070a", bytes.toHexString())
        assertEquals(listOf(0x08, 0xFF), Hlv.decode(bytes).map { it.handle })
        assertThrows(ProtocolException::class.java) { Hlv.decode(bytes.copyOf(bytes.size - 1)) }
        assertThrows(ProtocolException::class.java) { Hlv.decode(byteArrayOf(8)) }
    }

    @Test fun `a reset tracker stores the key without a press`() = runTest {
        val tracker = FakeTracker(storedKey = null)
        TrackerSession(tracker, key).pair { fail("No press should be needed") }
        assertArrayEquals(key.bytes, tracker.storedKey?.bytes)
        assertEquals(listOf(0x08, 0x09, 0xFF), tracker.controlWrites.map { it.handle })
    }

    @Test fun `a V4 tracker pairs only with the key it already has`() = runTest {
        TrackerSession(FakeTracker(storedKey = key, version = ProtocolVersion.V4), key)
            .pair { fail("No press should be needed") }
        val other = FakeTracker(storedKey = otherKey, version = ProtocolVersion.V4)
        assertFails<FixedKeyException> {
            TrackerSession(other, key).pair { fail("A press cannot change a fixed key") }
        }
        assertArrayEquals(otherKey.bytes, other.storedKey?.bytes)
    }

    @Test fun `an owned tracker changes owner only after a press`() = runTest {
        val tracker = FakeTracker(storedKey = otherKey)
        var asked = false
        TrackerSession(tracker, key).pair { asked = true }
        assertEquals(true, asked)
        assertArrayEquals(key.bytes, tracker.storedKey?.bytes)
    }

    @Test fun `without a press the previous owner keeps the tracker`() = runTest {
        val tracker = FakeTracker(storedKey = otherKey, pressed = false)
        assertFails<PressTimedOutException> { TrackerSession(tracker, key).pair {} }
        assertArrayEquals(otherKey.bytes, tracker.storedKey?.bytes)
    }

    @Test fun `a locked tracker is refused`() = runTest {
        val tracker = FakeTracker(storedKey = otherKey, locked = true)
        assertFails<TrackerLockedException> { TrackerSession(tracker, key).pair {} }
        assertArrayEquals(otherKey.bytes, tracker.storedKey?.bytes)
    }

    @Test fun `reconnecting accepts the stored key and never replaces a different one`() = runTest {
        TrackerSession(FakeTracker(storedKey = key), key).authenticate()
        val taken = FakeTracker(storedKey = otherKey)
        assertFails<KeyRejectedException> { TrackerSession(taken, key).authenticate() }
        assertArrayEquals(otherKey.bytes, taken.storedKey?.bytes)
        val reset = FakeTracker(storedKey = null)
        assertFails<KeyRejectedException> { TrackerSession(reset, key).authenticate() }
        assertEquals(null, reset.storedKey)
    }

    @Test fun `asks for a press when the tracker waits for it silently`() = runTest {
        val tracker = FakeTracker(storedKey = PairingKey.generate(), announcesPress = false)
        var asked = false
        TrackerSession(tracker, key).pair { asked = true }
        assertEquals(true, asked)
        assertEquals(key.bytes.toList(), tracker.storedKey?.bytes?.toList())
    }

    @Test fun `events are decoded and a repeated press counts once`() = runTest {
        val tracker = FakeTracker(storedKey = key)
        val session = TrackerSession(tracker, key, testScheduler.timeSource)
        session.authenticate()
        tracker.control(Hlv(0x07, byteArrayOf(-56)), Hlv(0x0A, "12".encodeToByteArray()))
        repeat(3) { tracker.control(Hlv(0x05, byteArrayOf(1))) }
        tracker.status(0x11)
        tracker.status(0x10)
        tracker.notifications.close()
        assertEquals(
            listOf(
                TrackerEvent.Battery(200),
                TrackerEvent.Firmware("12"),
                TrackerEvent.DoublePressed,
                TrackerEvent.Sounding(true),
                TrackerEvent.Sounding(false),
            ),
            session.events().toList(),
        )
    }

    @Test fun `a cut-off notification keeps its complete records and the connection`() = runTest {
        val tracker = FakeTracker(storedKey = key)
        val bytes = Hlv.encode(Hlv(0x07, byteArrayOf(80)), Hlv(0x0A, "1.2.3".encodeToByteArray()))
        tracker.notifications.send(Notification(Endpoint.CONTROL, bytes.copyOf(bytes.size - 2)))
        tracker.status(0x11)
        tracker.notifications.close()
        assertEquals(
            listOf(TrackerEvent.Battery(80), TrackerEvent.Sounding(true)),
            TrackerSession(tracker, key).events().toList(),
        )
    }

    @Test fun `ringing and releasing write the expected bytes`() = runTest {
        val tracker = FakeTracker(storedKey = key)
        val session = TrackerSession(tracker, key)
        session.authenticate(doublePressEnabled = false)
        assertEquals(0x80, tracker.controlWrites.first { it.handle == 0x08 }.value.single().toInt() and 0xFF)
        session.setDoublePress(true)
        assertEquals(0x04, tracker.controlWrites.last { it.handle == 0x08 }.value.single().toInt() and 0xFF)
        tracker.controlWrites.clear()
        session.startSound()
        session.stopSound()
        assertEquals(listOf(5, 0), tracker.controlWrites.map { it.value.single().toInt() })
        session.release()
        assertEquals(listOf(0xFE.toByte()), tracker.statusWrites)
        assertEquals(null, tracker.storedKey)
    }

    @Test fun `releasing a V4 tracker drops the link instead of sending V3 unpair`() = runTest {
        val tracker = FakeTracker(storedKey = key, version = ProtocolVersion.V4)
        val session = TrackerSession(tracker, key)
        session.authenticate()
        session.release()
        assertEquals(listOf(0xFF.toByte()), tracker.statusWrites)
        assertArrayEquals(key.bytes, tracker.storedKey?.bytes)
    }

    @Test fun `out-of-range battery readings 0 and 255 are ignored`() = runTest {
        val tracker = FakeTracker(storedKey = key)
        val session = TrackerSession(tracker, key)
        session.authenticate()
        tracker.control(
            Hlv(0x07, byteArrayOf(0)),
            Hlv(0x07, byteArrayOf(0xFF.toByte())),
            Hlv(0x07, byteArrayOf(120)),
        )
        tracker.notifications.close()
        assertEquals(listOf(TrackerEvent.Battery(120)), session.events().toList())
    }

    private suspend inline fun <reified T : Throwable> assertFails(block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertEquals(T::class, failure?.let { it::class })
    }
}
