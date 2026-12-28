package me.vwave.onefinder

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class BackoffTest {
    @Test fun `the first retry is immediate and repeated failures are spaced out`() {
        val backoff = Backoff()
        assertEquals(listOf(Duration.ZERO, 1.seconds, 2.seconds, 4.seconds), List(4) { backoff.next(null) })
    }

    @Test fun `pauses never exceed five minutes`() {
        val backoff = Backoff()
        assertEquals(5.minutes, List(100) { backoff.next(null) }.last())
    }

    @Test fun `only a connection that lasted resets the pause`() {
        val backoff = Backoff()
        repeat(4) { backoff.next(null) }
        assertEquals(8.seconds, backoff.next(connectedFor = 30.seconds))
        assertEquals(Duration.ZERO, backoff.next(connectedFor = 1.minutes))
        assertEquals(1.seconds, backoff.next(connectedFor = null))
    }
}
